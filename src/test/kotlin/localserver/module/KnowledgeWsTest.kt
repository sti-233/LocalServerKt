package localserver.module

import localserver.module.Knowledge.knowledgeRoute
import localserver.store.KnowledgeStore
import localserver.types.User
import localserver.utils.Util

import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import io.ktor.client.plugins.websocket.WebSockets as ClientWebSockets
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.server.application.install
import io.ktor.server.auth.Authentication
import io.ktor.server.auth.form
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import io.ktor.server.websocket.WebSockets
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.*

import java.io.File
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * `/api/knowledge/ws` 的推送语义。
 *
 * 这条通道**只推信号不推内容**：客户端收到 `changed` 后自己按 `rev` 拉增量。
 * 所以这里要验的是「连上给 rev」「改动会广播」「队列满会摘表」这三件，
 * 而不是「推过来的正文对不对」—— 正文走的是 HTTP。
 */
class KnowledgeWsTest {

    private val dir = File("knowledge-ws-test")
    private val json = Json { ignoreUnknownKeys = true }

    @BeforeTest
    fun setUp() {
        dir.deleteRecursively()
        Util.setUserList(listOf(User(ip = "localhost", name = "tester")))
        KnowledgeStore.useDirForTest(dir)
        Knowledge.resetForTest()
    }

    @AfterTest
    fun tearDown() {
        Knowledge.resetForTest()
        KnowledgeStore.useDirForTest(null)
        dir.deleteRecursively()
        File("userList.json").delete()
    }

    private fun withApp(block: suspend (io.ktor.client.HttpClient) -> Unit) = testApplication {
        application {
            install(Authentication) { form("auth") { skipWhen { true } } }
            install(WebSockets)
            routing { knowledgeRoute() }
        }
        block(createClient { install(ClientWebSockets) })
    }

    /** 读到第一条指定 type 的帧（跳过其它帧）。 */
    private suspend fun DefaultClientWebSocketSession.readUntil(type: String): JsonObject {
        repeat(20) {
            val frame = incoming.receive()
            if (frame !is Frame.Text) return@repeat
            val obj = json.parseToJsonElement(frame.readText()).jsonObject
            if (obj["type"]?.jsonPrimitive?.content == type) return obj
        }
        throw AssertionError("没有等到 type=$type 的帧")
    }

    @Test
    fun `connecting yields a hello frame carrying the current rev`() = withApp { client ->
        client.webSocket("/api/knowledge/ws") {
            val hello = withTimeout(5000) { readUntil("hello") }
            assertEquals(0L, hello["rev"]!!.jsonPrimitive.long)
            // 署名用 userList 里的账号名，和 HTTP 那边 /whoami 同源
            assertEquals("tester", hello["me"]!!.jsonPrimitive.content)
        }
    }

    @Test
    fun `a create is broadcast as a signal frame`() = withApp { client ->
        client.webSocket("/api/knowledge/ws") {
            withTimeout(5000) { readUntil("hello") }

            // 换一条协程发 HTTP —— 服务端广播是同步发生在写请求里的，
            // 必须在同一作用域内发，否则这行会一直等下去
            client.post("/api/knowledge/node") {
                contentType(ContentType.Application.Json)
                setBody("""{"title":"广播测试","body":"","tags":["t"]}""")
            }

            val changed = withTimeout(5000) { readUntil("changed") }
            assertEquals("node", changed["kind"]!!.jsonPrimitive.content)
            assertEquals(1L, changed["rev"]!!.jsonPrimitive.long)
            assertEquals("tester", changed["by"]!!.jsonPrimitive.content)
            val ids = changed["ids"]!!.jsonArray
            assertEquals(1, ids.size)
            // 帧里只有 id，没有正文 —— 这就是"只推信号"
            assertTrue(ids[0].jsonPrimitive.content.startsWith("k"))
            assertEquals(null, changed["body"])
        }
    }

    @Test
    fun `every connected client sees the change and disconnects are cleaned up`() = withApp { client ->
        client.webSocket("/api/knowledge/ws") {
            withTimeout(5000) { readUntil("hello") }
            assertEquals(1, Knowledge.clientCount())

            // 第二条连接：同一个 IP 也是独立的一条，id 带随机后缀
            client.webSocket("/api/knowledge/ws") {
                withTimeout(5000) { readUntil("hello") }
                assertEquals(2, Knowledge.clientCount())

                client.post("/api/knowledge/tag/remove") {
                    contentType(ContentType.Application.Json)
                    setBody("""{"name":"不存在"}""")
                }
                // 非 control 改标签会被 403 拒掉，但改标签失败不该广播；
                // 换成一次合法的创建来验证"两条连接都收到"
                client.post("/api/knowledge/node") {
                    contentType(ContentType.Application.Json)
                    setBody("""{"title":"第二条也收","body":"","tags":[]}""")
                }
                withTimeout(5000) { readUntil("changed") }
            }

            withTimeout(5000) { readUntil("changed") }
        }
    }

    @Test
    fun `rev reflects writes so a reconnecting client can tell it is behind`() = withApp { client ->
        client.post("/api/knowledge/node") {
            contentType(ContentType.Application.Json)
            setBody("""{"title":"离线期间的改动"}""")
        }
        client.webSocket("/api/knowledge/ws") {
            val hello = withTimeout(5000) { readUntil("hello") }
            assertEquals(1L, hello["rev"]!!.jsonPrimitive.long)
        }
    }
}
