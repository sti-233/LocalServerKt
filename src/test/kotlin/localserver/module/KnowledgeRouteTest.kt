package localserver.module

import localserver.module.Knowledge.knowledgeRoute
import localserver.store.KnowledgeStore
import localserver.types.User
import localserver.utils.Util

import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.application.install
import io.ktor.server.auth.Authentication
import io.ktor.server.auth.form
import io.ktor.server.http.content.staticResources
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import io.ktor.server.websocket.WebSockets
import kotlinx.serialization.json.*

import java.io.File
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * 知识网络 HTTP 接口。
 *
 * 与 [PrefsRouteTest] 同一套环境：`testApplication` 里 `remoteAddress` 恒为 `localhost`，
 * 所以 userList.json 按这个 IP 登记成 `tester`，作者名才可断言。
 * 存储目录换成测试目录 —— 用真的 `cache/knowledge` 会污染开发机上的知识库。
 */
class KnowledgeRouteTest {

    private val dir = File("knowledge-route-test")
    private val json = Json { ignoreUnknownKeys = true }

    @BeforeTest
    fun setUp() {
        dir.deleteRecursively()
        // setUserList 会清缓存；直接写文件的话 Util 那边的 (length, mtime) 缓存可能还留着旧值
        Util.setUserList(listOf(User(ip = "localhost", name = "tester")))
        KnowledgeStore.useDirForTest(dir)
    }

    @AfterTest
    fun tearDown() {
        KnowledgeStore.useDirForTest(null)
        dir.deleteRecursively()
        File("userList.json").delete()
    }

    private fun withApp(block: suspend (io.ktor.client.HttpClient) -> Unit) = testApplication {
        application {
            install(Authentication) { form("auth") { skipWhen { true } } }
            // knowledgeRoute() 里同时注册了 WS 端点：不装这个插件连路由都建不起来
            // （webSocket() 在注册时就要取插件，不是等到真的有人连）
            install(WebSockets)
            routing { knowledgeRoute() }
        }
        // followRedirects 关掉：默认客户端会自动跟 302，而测试里没有注册 staticResources，
        // 跟过去只会拿到 404，「重定向到哪个地址」就验不出来了
        block(createClient { followRedirects = false })
    }

    private suspend fun createNode(
        client: io.ktor.client.HttpClient,
        title: String,
        body: String = "",
        tags: List<String> = emptyList()
    ): JsonObject {
        val resp = client.post("/api/knowledge/node") {
            contentType(ContentType.Application.Json)
            setBody(buildJsonObject {
                put("title", title)
                put("body", body)
                put("tags", JsonArray(tags.map { JsonPrimitive(it) }))
            }.toString())
        }
        assertEquals(HttpStatusCode.OK, resp.status, resp.bodyAsText())
        return json.parseToJsonElement(resp.bodyAsText()).jsonObject["node"]!!.jsonObject
    }

    // ===== 读 =====

    @Test
    fun `whoami reports the registered name and no control rights`() = withApp { client ->
        val body = json.parseToJsonElement(
            client.get("/api/knowledge/whoami").bodyAsText()
        ).jsonObject
        assertEquals("tester", body["me"]!!.jsonPrimitive.content)
        // localhost 不在 control 白名单里（ControlIp 只放 192.168.* / 127.0.0.1 前缀）
        assertEquals(false, body["control"]!!.jsonPrimitive.boolean)
    }

    @Test
    fun `capabilities advertises the service worker hook as enabled`() = withApp { client ->
        val resp = client.get("/api/knowledge/capabilities")
        val body = json.parseToJsonElement(resp.bodyAsText()).jsonObject
        assertEquals(200, resp.status.value)
        assertEquals(true, body["sw"]!!.jsonPrimitive.boolean, "有 HTTPS 之后 SW 应当打开")
        // 端点表是 SW 的启动入口，必须一直在
        val endpoints = body["endpoints"]!!.jsonObject
        assertNotNull(endpoints["snapshot"])
        assertNotNull(endpoints["rev"])
        assertEquals("since", body["hints"]!!.jsonObject["deltaParam"]!!.jsonPrimitive.content)
        assertEquals(
            "Idempotency-Key",
            body["hints"]!!.jsonObject["idempotencyHeader"]!!.jsonPrimitive.content
        )
    }

    @Test
    fun `service worker scope only covers the knowledge page`() = withApp { client ->
        val body = json.parseToJsonElement(
            client.get("/api/knowledge/capabilities").bodyAsText()
        ).jsonObject
        val hints = body["hints"]!!.jsonObject
        val scope = hints["scope"]!!.jsonPrimitive.content
        val script = hints["script"]!!.jsonPrimitive.content
        // 作用域必须窄到只吞知识页：脚本在 /resources/ 下，默认作用域是整个 /resources/，
        // 那样会把聊天/相册/视频页一起接管
        assertTrue(scope.startsWith("/resources/knowledge"), "scope 太宽：$scope")
        assertTrue(
            "/resources/knowledge.html".startsWith(scope),
            "页面必须落在作用域内：scope=$scope"
        )
        for (other in listOf("/resources/chat.html", "/resources/album.html", "/resources/video/index.html")) {
            assertTrue(!other.startsWith(scope), "作用域不该覆盖 $other")
        }
        assertEquals("/resources/knowledge-sw.js", script)
    }

    @Test
    fun `service worker script exists and handles the offline paths`() {
        // 脚本本身是静态资源，withApp 里没注册 staticResources，所以直接读 classpath。
        // 这里防的是「capabilities 说 sw:true、脚本却不存在」——那种情况下页面注册会
        // 静默失败，离线功能看起来开了但没效果。
        val body = javaClass.classLoader.getResourceAsStream("knowledge-sw.js")
            ?.use { it.readBytes().toString(Charsets.UTF_8) }
            ?: error("knowledge-sw.js 不在 resources 根目录")
        assertTrue(body.contains("addEventListener('install'"), "缺 install 处理")
        assertTrue(body.contains("addEventListener('fetch'"), "缺 fetch 处理")
        assertTrue(body.contains("addEventListener('activate'"), "缺 activate 处理")
        assertTrue(body.contains("/api/knowledge/node"), "缺新建接口的离线排队")
        assertTrue(body.contains("/api/knowledge/"), "缺读接口的离线兜底")
        // 页面壳必须预缓存，否则断网连页面都打不开
        assertTrue(body.contains("/resources/knowledge.html"), "缺页面壳预缓存")
    }

    @Test
    fun `service worker script is served from the resources route`() = testApplication {
        application {
            install(Authentication) { form("auth") { skipWhen { true } } }
            routing { staticResources("/resources", "") }
        }
        val resp = client.get("/resources/knowledge-sw.js")
        assertEquals(HttpStatusCode.OK, resp.status)
        assertTrue(
            resp.headers["Content-Type"].orEmpty().contains("javascript"),
            "Content-Type 不对：${resp.headers["Content-Type"]}"
        )
    }

    @Test
    fun `the page redirects to the html file`() = withApp { client ->
        val resp = client.get("/knowledge")
        assertEquals(HttpStatusCode.Found, resp.status)
        assertEquals("/resources/knowledge.html", resp.headers["Location"])
    }

    @Test
    fun `graph returns a full snapshot without full bodies`() = withApp { client ->
        createNode(client, "导数", "很长很长的正文".repeat(50), listOf("数学"))
        val body = json.parseToJsonElement(
            client.get("/api/knowledge/graph?since=0").bodyAsText()
        ).jsonObject
        assertEquals(true, body["full"]!!.jsonPrimitive.boolean)
        val node = body["nodes"]!!.jsonArray.first().jsonObject
        assertEquals("导数", node["title"]!!.jsonPrimitive.content)
        // 图上一屏几百个节点，全量快照里只该有摘要
        assertEquals(null, node["body"])
        assertNotNull(node["excerpt"])
        assertTrue(node["excerpt"]!!.jsonPrimitive.content.length <= KnowledgeStore.EXCERPT_LENGTH + 1)
        assertTrue(node["bodyLength"]!!.jsonPrimitive.int > KnowledgeStore.EXCERPT_LENGTH)
    }

    @Test
    fun `node detail carries the full body and its edges`() = withApp { client ->
        val a = createNode(client, "A", "正文 A")
        val b = createNode(client, "B", "正文 B")
        client.post("/api/knowledge/edge") {
            contentType(ContentType.Application.Json)
            setBody("""{"from":"${a["id"]!!.jsonPrimitive.content}","to":"${b["id"]!!.jsonPrimitive.content}"}""")
        }

        val body = json.parseToJsonElement(
            client.get("/api/knowledge/node?id=${a["id"]!!.jsonPrimitive.content}").bodyAsText()
        ).jsonObject
        assertEquals("正文 A", body["node"]!!.jsonObject["body"]!!.jsonPrimitive.content)
        assertEquals(1, body["edges"]!!.jsonArray.size)
    }

    @Test
    fun `a missing node returns 404 with a code`() = withApp { client ->
        val resp = client.get("/api/knowledge/node?id=k999")
        assertEquals(HttpStatusCode.NotFound, resp.status)
        assertEquals("not_found", json.parseToJsonElement(resp.bodyAsText()).jsonObject["code"]!!.jsonPrimitive.content)
    }

    @Test
    fun `search puts tag hits first through the http layer too`() = withApp { client ->
        createNode(client, "无关标题", "正文里提到导数", emptyList())
        createNode(client, "导数的定义", "", listOf("数学"))
        createNode(client, "随便", "", listOf("导数"))

        val body = json.parseToJsonElement(
            client.get("/api/knowledge/search?q=导数").bodyAsText()
        ).jsonObject
        val hits = body["hits"]!!.jsonArray.map { it.jsonObject }
        assertEquals("随便", hits.first()["node"]!!.jsonObject["title"]!!.jsonPrimitive.content)
        assertEquals("tag", hits.first()["match"]!!.jsonPrimitive.content)
    }

    @Test
    fun `tags endpoint counts usage`() = withApp { client ->
        createNode(client, "A", "", listOf("数学", "物理"))
        createNode(client, "B", "", listOf("数学"))
        val tags = json.parseToJsonElement(
            client.get("/api/knowledge/tags").bodyAsText()
        ).jsonObject["tags"]!!.jsonArray.map { it.jsonObject }
        val byName = tags.associate {
            it["name"]!!.jsonPrimitive.content to it["count"]!!.jsonPrimitive.int
        }
        assertEquals(2, byName["数学"])
        assertEquals(1, byName["物理"])
    }

    // ===== 写 =====

    @Test
    fun `creating a node returns it with the server side author`() = withApp { client ->
        val node = createNode(client, "标题", "正文", listOf("t"))
        assertEquals("标题", node["title"]!!.jsonPrimitive.content)
        assertEquals("tester", node["author"]!!.jsonPrimitive.content)
        assertEquals(1, node["version"]!!.jsonPrimitive.int)
    }

    @Test
    fun `an idempotency key makes a retried create a no-op`() = withApp { client ->
        val payload = """{"title":"只会有一条","body":"","tags":[]}"""
        val first = client.post("/api/knowledge/node") {
            contentType(ContentType.Application.Json)
            header("Idempotency-Key", "abc123")
            setBody(payload)
        }
        val second = client.post("/api/knowledge/node") {
            contentType(ContentType.Application.Json)
            header("Idempotency-Key", "abc123")
            setBody(payload)
        }
        assertEquals(200, first.status.value)
        assertEquals(200, second.status.value)

        val id1 = json.parseToJsonElement(first.bodyAsText()).jsonObject["node"]!!.jsonObject["id"]!!.jsonPrimitive.content
        val id2 = json.parseToJsonElement(second.bodyAsText()).jsonObject["node"]!!.jsonObject["id"]!!.jsonPrimitive.content
        assertEquals(id1, id2, "重试必须回原来那条，而不是造出第二条")

        val all = json.parseToJsonElement(
            client.get("/api/knowledge/graph?since=0").bodyAsText()
        ).jsonObject["nodes"]!!.jsonArray
        assertEquals(1, all.size)
    }

    @Test
    fun `a bad body is 400 rather than a crash`() = withApp { client ->
        val resp = client.post("/api/knowledge/node") {
            contentType(ContentType.Application.Json)
            setBody("not json at all")
        }
        assertEquals(HttpStatusCode.BadRequest, resp.status)
        val body = json.parseToJsonElement(resp.bodyAsText()).jsonObject
        assertEquals(false, body["ok"]!!.jsonPrimitive.boolean)
        assertEquals("bad_request", body["code"]!!.jsonPrimitive.content)
    }

    @Test
    fun `an empty title is rejected with a readable message`() = withApp { client ->
        val resp = client.post("/api/knowledge/node") {
            contentType(ContentType.Application.Json)
            setBody("""{"title":"   ","body":"x","tags":[]}""")
        }
        assertEquals(HttpStatusCode.BadRequest, resp.status)
        val body = json.parseToJsonElement(resp.bodyAsText()).jsonObject
        assertTrue(body["error"]!!.jsonPrimitive.content.contains("标题"))
    }

    @Test
    fun `a stale version is 409 and carries the current node`() = withApp { client ->
        val node = createNode(client, "T", "v1")
        val id = node["id"]!!.jsonPrimitive.content

        // 别人先改了一次
        client.post("/api/knowledge/node/update") {
            contentType(ContentType.Application.Json)
            setBody("""{"id":"$id","version":1,"title":"T","body":"v2","tags":[]}""")
        }

        val resp = client.post("/api/knowledge/node/update") {
            contentType(ContentType.Application.Json)
            setBody("""{"id":"$id","version":1,"title":"T","body":"v3","tags":[]}""")
        }
        assertEquals(HttpStatusCode.Conflict, resp.status)
        val body = json.parseToJsonElement(resp.bodyAsText()).jsonObject
        assertEquals("conflict", body["code"]!!.jsonPrimitive.content)
        assertEquals("v2", body["current"]!!.jsonObject["body"]!!.jsonPrimitive.content,
            "冲突响应必须带对方现在的样子，否则页面没法给「覆盖 / 另存」两个选项")
    }

    @Test
    fun `editing a trashed node is 410 gone`() = withApp { client ->
        val node = createNode(client, "T", "v1")
        val id = node["id"]!!.jsonPrimitive.content
        client.post("/api/knowledge/node/delete") {
            contentType(ContentType.Application.Json)
            setBody("""{"id":"$id","version":1}""")
        }
        val resp = client.post("/api/knowledge/node/update") {
            contentType(ContentType.Application.Json)
            setBody("""{"id":"$id","version":2,"title":"T","body":"v2","tags":[]}""")
        }
        assertEquals(HttpStatusCode.Gone, resp.status)
    }

    @Test
    fun `delete moves the node to trash and restore brings it back`() = withApp { client ->
        val node = createNode(client, "会被删的", "内容")
        val id = node["id"]!!.jsonPrimitive.content

        client.post("/api/knowledge/node/delete") {
            contentType(ContentType.Application.Json)
            setBody("""{"id":"$id","version":1}""")
        }
        val trash = json.parseToJsonElement(
            client.get("/api/knowledge/trash").bodyAsText()
        ).jsonObject["items"]!!.jsonArray
        assertEquals(1, trash.size)
        assertEquals("会被删的", trash[0].jsonObject["node"]!!.jsonObject["title"]!!.jsonPrimitive.content)
        // 30 天窗口要一并下发，页面才知道还能不能点"恢复"
        assertTrue(trash[0].jsonObject["restoreLeftMs"]!!.jsonPrimitive.long > 0)

        client.post("/api/knowledge/node/restore") {
            contentType(ContentType.Application.Json)
            setBody("""{"id":"$id"}""")
        }
        val graph = json.parseToJsonElement(
            client.get("/api/knowledge/graph?since=0").bodyAsText()
        ).jsonObject
        val alive = graph["nodes"]!!.jsonArray.map { it.jsonObject }
            .filter { !it["deleted"]!!.jsonPrimitive.boolean }
        assertEquals(1, alive.size)
    }

    @Test
    fun `purging is refused for a non control client`() = withApp { client ->
        val node = createNode(client, "T")
        val resp = client.post("/api/knowledge/node/purge") {
            contentType(ContentType.Application.Json)
            setBody("""{"id":"${node["id"]!!.jsonPrimitive.content}"}""")
        }
        assertEquals(HttpStatusCode.Forbidden, resp.status)
    }

    @Test
    fun `export is refused for a non control client`() = withApp { client ->
        val resp = client.get("/api/knowledge/export")
        assertEquals(HttpStatusCode.Forbidden, resp.status)
    }

    @Test
    fun `linking through http returns the normalized edge`() = withApp { client ->
        val a = createNode(client, "A")
        val b = createNode(client, "B")
        val resp = client.post("/api/knowledge/edge") {
            contentType(ContentType.Application.Json)
            setBody(
                """{"from":"${b["id"]!!.jsonPrimitive.content}",""" +
                    """"to":"${a["id"]!!.jsonPrimitive.content}","note":"相关"}"""
            )
        }
        assertEquals(200, resp.status.value)
        val edge = json.parseToJsonElement(resp.bodyAsText()).jsonObject["edge"]!!.jsonObject
        // 反向提交也要归一化成小的在前
        assertEquals("k1", edge["from"]!!.jsonPrimitive.content)
        assertEquals("k2", edge["to"]!!.jsonPrimitive.content)
        assertEquals("相关", edge["note"]!!.jsonPrimitive.content)

        // 重复连线 400
        val dup = client.post("/api/knowledge/edge") {
            contentType(ContentType.Application.Json)
            setBody("""{"from":"k1","to":"k2"}""")
        }
        assertEquals(HttpStatusCode.BadRequest, dup.status)
    }

    @Test
    fun `tag mutation is refused for a non control client`() = withApp { client ->
        createNode(client, "A", "", listOf("旧"))
        val resp = client.post("/api/knowledge/tag/rename") {
            contentType(ContentType.Application.Json)
            setBody("""{"from":"旧","to":"新"}""")
        }
        assertEquals(HttpStatusCode.Forbidden, resp.status)
    }

    @Test
    fun `rev endpoint changes after a write and is never cached`() = withApp { client ->
        val before = json.parseToJsonElement(
            client.get("/api/knowledge/rev").bodyAsText()
        ).jsonObject["rev"]!!.jsonPrimitive.long

        val resp = client.get("/api/knowledge/rev")
        assertEquals("no-store", resp.headers["Cache-Control"])

        createNode(client, "A")
        val after = json.parseToJsonElement(
            client.get("/api/knowledge/rev").bodyAsText()
        ).jsonObject["rev"]!!.jsonPrimitive.long
        assertTrue(after > before)
    }
}
