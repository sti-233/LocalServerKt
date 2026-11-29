package localserver.module

import localserver.module.Album.albumRoute
import localserver.store.AlbumStore
import localserver.store.PictureStore
import localserver.store.ReportStore
import localserver.types.User
import localserver.utils.Util

import io.ktor.client.plugins.websocket.WebSockets as ClientWebSockets
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.server.application.install
import io.ktor.server.auth.Authentication
import io.ktor.server.auth.basic
import io.ktor.server.auth.form
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import io.ktor.server.websocket.WebSockets
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import kotlinx.serialization.json.*
import java.io.File
import java.security.MessageDigest
import java.util.Base64
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 相册的 **WS 上传通道**（`/album/ws` 的 `upload` 帧）。
 *
 * 为什么要有这条通道：有一种客户端把 HTTP 走本机反向代理、WS 走直连，于是 HTTP 请求到了
 * 服务端，源地址是代理自己的 —— 按 `remoteAddress` 推导用户名会把图存进"服务器"的相册里。
 * WS 握手是唯一看得到真实地址的地方，所以上传也搬上来，身份直接取握手地址。
 *
 * 顺带它还绕开了反代的请求体上限（`client_max_body_size`），10MB 的图不会被 413 挡下。
 */
class AlbumWsUploadTest {

    private val json = Json { ignoreUnknownKeys = true }
    private val albumDir = File(AlbumStore.ROOT)
    private val reviewDir = File(albumDir, AlbumStore.REVIEW)
    private val myDir = File(albumDir, "tester")

    // 1x1 透明 PNG
    private val pngBytes: ByteArray = Base64.getDecoder().decode(
        "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNkYPhfDwAChwGA60e6kgAAAABJRU5ErkJggg=="
    )

    private fun pngDataUrl(bytes: ByteArray = pngBytes): String =
        "data:image/png;base64," + Base64.getEncoder().encodeToString(bytes)

    private fun sha256Hex(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
        .digest(bytes).joinToString("") { "%02x".format(it) }

    private fun name(bytes: ByteArray = pngBytes): String = sha256Hex(bytes) + ".png"

    @BeforeTest
    fun setUp() {
        File("userList.json").writeText(
            Util.prettyJson.encodeToString(listOf(User(ip = "localhost", name = "tester")))
        )
        albumDir.deleteRecursively()
        File(PictureStore.DIR).deleteRecursively()
        File(ReportStore.DIR).deleteRecursively()
    }

    @AfterTest
    fun tearDown() {
        albumDir.deleteRecursively()
        File(PictureStore.DIR).deleteRecursively()
        File(ReportStore.DIR).deleteRecursively()
        File("userList.json").delete()
    }

    private fun withApp(block: suspend (io.ktor.client.HttpClient) -> Unit) = testApplication {
        application {
            install(WebSockets)
            install(Authentication) {
                form("auth") { skipWhen { true } }
                basic("control") { skipWhen { true } }
            }
            routing { albumRoute() }
        }
        block(client)
    }

    private suspend fun io.ktor.websocket.WebSocketSession.readJson(): JsonObject =
        json.parseToJsonElement((incoming.receive() as Frame.Text).readText()).jsonObject

    @Test
    fun `hello frame carries a token and my name`() = withApp { client ->
        val wsClient = client.config { install(ClientWebSockets) }
        wsClient.webSocket("/album/ws") {
            val hello = readJson()
            assertEquals("hello", hello["type"]?.jsonPrimitive?.content)
            assertTrue((hello["token"]?.jsonPrimitive?.content ?: "").length >= 32)
            // 身份是服务端从握手地址推出来的，不接受客户端自报
            assertEquals("tester", hello["me"]?.jsonPrimitive?.content)
            // 直连时（测试宿主恒为 localhost）令牌不该把身份改到别处
            assertEquals("localhost", hello["ip"]?.jsonPrimitive?.content)
        }
        wsClient.close()
    }

    @Test
    fun `an upload frame lands in the review area`() = withApp { client ->
        val file = name()
        val wsClient = client.config { install(ClientWebSockets) }
        wsClient.webSocket("/album/ws") {
            readJson() // hello

            send(Frame.Text(json.encodeToString(buildJsonObject {
                put("type", "upload")
                put("data", pngDataUrl())
            })))

            val r = readJson()
            assertEquals("submitted", r["type"]?.jsonPrimitive?.content)
            assertEquals(true, r["ok"]?.jsonPrimitive?.boolean)
            assertEquals(file, r["name"]?.jsonPrimitive?.content)
            // 与 HTTP 版同一套字段：进的是审核区，不是自己的相册
            assertEquals(false, r["approved"]?.jsonPrimitive?.boolean)
            assertEquals(true, r["pending"]?.jsonPrimitive?.boolean)
            assertEquals("/album/img/${AlbumStore.REVIEW}/$file", r["ref"]?.jsonPrimitive?.content)
        }
        wsClient.close()

        assertTrue(File(reviewDir, file).isFile, "WS 上传也该落进 cache/album/review/")
        assertFalse(File(myDir, file).exists(), "审核通过前不该出现在相册里")
        // 归属表里记的是这条连接的用户名，不是"未知"
        assertEquals(listOf("tester"), AlbumStore.pending().first { it.name == file }.users)
    }

    @Test
    fun `an image already in my album is reported as approved over ws`() = withApp { client ->
        val file = name()
        myDir.mkdirs()
        File(myDir, file).writeBytes(pngBytes)

        val wsClient = client.config { install(ClientWebSockets) }
        wsClient.webSocket("/album/ws") {
            readJson()
            send(Frame.Text(json.encodeToString(buildJsonObject {
                put("type", "upload")
                put("data", pngDataUrl())
            })))
            val r = readJson()
            assertEquals(true, r["approved"]?.jsonPrimitive?.boolean)
            assertEquals("/album/img/tester/$file", r["ref"]?.jsonPrimitive?.content)
        }
        wsClient.close()
        assertFalse(File(reviewDir, file).exists(), "已在相册里就不该再进审核区")
    }

    @Test
    fun `a bad frame answers an error and keeps the connection usable`() = withApp { client ->
        val file = name()
        val wsClient = client.config { install(ClientWebSockets) }
        wsClient.webSocket("/album/ws") {
            readJson()

            // 不是 dataURL：回一句错误，别把连接拆掉
            send(Frame.Text(json.encodeToString(buildJsonObject {
                put("type", "upload")
                put("data", "not-an-image")
            })))
            val bad = readJson()
            assertEquals("submitted", bad["type"]?.jsonPrimitive?.content)
            assertEquals(false, bad["ok"]?.jsonPrimitive?.boolean)
            assertEquals(400, bad["status"]?.jsonPrimitive?.int)
            assertTrue((bad["error"]?.jsonPrimitive?.content ?: "").isNotEmpty())

            // 同一连接继续传：一次传错不该把队列里剩下的图一起废掉
            send(Frame.Text(json.encodeToString(buildJsonObject {
                put("type", "upload")
                put("data", pngDataUrl())
            })))
            val ok = readJson()
            assertEquals(true, ok["ok"]?.jsonPrimitive?.boolean)
            assertEquals(file, ok["name"]?.jsonPrimitive?.content)
        }
        wsClient.close()
    }

    @Test
    fun `several images can be uploaded over one connection`() = withApp { client ->
        val a = "first-image".toByteArray()
        val b = "second-image".toByteArray()
        val wsClient = client.config { install(ClientWebSockets) }
        wsClient.webSocket("/album/ws") {
            readJson()
            for (bytes in listOf(a, b)) {
                send(Frame.Text(json.encodeToString(buildJsonObject {
                    put("type", "upload")
                    put("data", pngDataUrl(bytes))
                })))
                val r = readJson()
                assertEquals(name(bytes), r["name"]?.jsonPrimitive?.content)
            }
        }
        wsClient.close()

        assertTrue(File(reviewDir, name(a)).isFile)
        assertTrue(File(reviewDir, name(b)).isFile)
        // 两张都归到同一个人名下 —— 归属表是读改写，连续提交不能互相覆盖
        val users = AlbumStore.pending().associate { it.name to it.users }
        assertEquals(listOf("tester"), users[name(a)])
        assertEquals(listOf("tester"), users[name(b)])
    }

    @Test
    fun `frames that are not uploads are ignored`() = withApp { client ->
        val wsClient = client.config { install(ClientWebSockets) }
        wsClient.webSocket("/album/ws") {
            readJson()
            send(Frame.Text("""{"type":"ping"}"""))
            send(Frame.Text("not json at all"))
            // 之后的 upload 仍然正常工作：无关帧不该把连接弄坏
            send(Frame.Text(json.encodeToString(buildJsonObject {
                put("type", "upload")
                put("data", pngDataUrl())
            })))
            val r = readJson()
            assertEquals("submitted", r["type"]?.jsonPrimitive?.content)
            assertEquals(true, r["ok"]?.jsonPrimitive?.boolean)
        }
        wsClient.close()
    }

    @Test
    fun `whoami reports the proxy flag only when the token moves my address`() = withApp { client ->
        // 没有令牌：HTTP 源地址就是真身，不是反代
        val plain = json.parseToJsonElement(client.get("/album/whoami").bodyAsText()).jsonObject
        assertEquals(false, plain["proxy"]?.jsonPrimitive?.boolean)
        assertEquals("tester", plain["me"]?.jsonPrimitive?.content)
    }
}
