package localserver.module

import localserver.module.Album.albumRoute
import localserver.store.AlbumStore
import localserver.store.PictureStore
import localserver.store.ReportStore
import localserver.types.User
import localserver.utils.Util

import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.application.install
import io.ktor.server.auth.Authentication
import io.ktor.server.auth.basic
import io.ktor.server.auth.form
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import io.ktor.server.websocket.WebSockets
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
 * 相册模块的端到端测试：上传 → 审核 → 进相册的整条链路，以及「只能动自己的」这条边界。
 *
 * 目录布局（见 [AlbumStore]）：
 * - `cache/album/<用户名>/`        已审核的相册；
 * - `cache/album/review/`          所有人共用的待审区 + `index.json` 归属表。
 *
 * 测试的 workingDir 是 build/test-work（见 build.gradle.kts），不碰仓库真实缓存。
 */
class AlbumRouteTest {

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

    /**
     * auth 与 control 都无条件放行：测试宿主的 remoteAddress 恒为 localhost，
     * 没法在路由层模拟 control 来源。所以涉及「control 能看全部」的分支要显式测
     * —— `Control.allowed("localhost")` 为 false，正是用来验隔离性的。
     * 需要按 control 身份跑的用例（通过/驳回/拉黑）用 [withControlApp]。
     */
    private fun withApp(block: suspend (io.ktor.client.HttpClient) -> Unit) = testApplication {
        application {
            // albumRoute 里挂着 /album/ws（页面用它问「服务端看到的我」），
            // 不装这个插件的话整棵路由树都注册不起来，所有用例一起报
            // MissingApplicationPluginException
            install(WebSockets)
            install(Authentication) {
                form("auth") { skipWhen { true } }
                basic("control") { skipWhen { true } }
            }
            routing { albumRoute() }
        }
        block(client)
    }

    /** 把 Control.allowed 临时改成恒真：模拟 control 白名单内的客户端 */
    private fun withControlApp(block: suspend (io.ktor.client.HttpClient) -> Unit) = testApplication {
        val original = Control.isControl
        Control.isControl = { true }
        try {
            application {
                install(WebSockets)
                install(Authentication) {
                    form("auth") { skipWhen { true } }
                    basic("control") { skipWhen { true } }
                }
                routing { albumRoute() }
            }
            block(client)
        } finally {
            Control.isControl = original
        }
    }

    private suspend fun io.ktor.client.HttpClient.upload(bytes: ByteArray = pngBytes): JsonObject {
        val resp = post("/album/upload") {
            contentType(ContentType.Application.Json)
            setBody(buildJsonObject { put("data", pngDataUrl(bytes)) }.toString())
        }
        assertEquals(HttpStatusCode.OK, resp.status)
        return json.parseToJsonElement(resp.bodyAsText()).jsonObject
    }

    private suspend fun io.ktor.client.HttpClient.approve(name: String): JsonObject =
        json.parseToJsonElement(
            post("/album/approve") {
                contentType(ContentType.Application.Json)
                setBody(buildJsonObject { put("name", name) }.toString())
            }.bodyAsText()
        ).jsonObject

    // ===== 上传与审核 =====

    @Test
    fun `upload lands in the review area and approve copies it into the album`() = withApp { client ->
        val file = name()
        val up = client.upload()
        assertEquals(true, up["ok"]?.jsonPrimitive?.boolean)
        assertEquals(file, up["name"]?.jsonPrimitive?.content)
        assertEquals(false, up["approved"]?.jsonPrimitive?.boolean)
        assertEquals(true, up["pending"]?.jsonPrimitive?.boolean)
        assertEquals("/album/img/${AlbumStore.REVIEW}/$file", up["ref"]?.jsonPrimitive?.content)

        // 审核区里有文件，相册目录里还没有
        assertTrue(File(reviewDir, file).isFile, "上传应落进 cache/album/review/")
        assertFalse(File(myDir, file).exists(), "审核通过前不该出现在相册里")

        // 自己的相册列表里能看到它，但标记为待审
        val mine = json.parseToJsonElement(client.get("/album/list").bodyAsText()).jsonObject
        val items = mine["items"]!!.jsonArray.map { it.jsonObject }
        assertEquals(1, items.size)
        assertEquals(file, items[0]["name"]?.jsonPrimitive?.content)
        assertEquals(true, items[0]["pending"]?.jsonPrimitive?.boolean, "待审图要在自己的相册里可见并标注")

        // 审核通过 → 复制进相册目录、从审核区删掉
        val approved = client.approve(file)
        assertEquals(true, approved["ok"]?.jsonPrimitive?.boolean)
        assertTrue(approved["users"]!!.jsonArray.any { it.jsonPrimitive.content == "tester" })
        assertTrue(File(myDir, file).isFile, "通过后应复制进 cache/album/tester/")
        assertFalse(File(reviewDir, file).exists(), "通过后审核区那份应删掉")

        val after = json.parseToJsonElement(client.get("/album/list").bodyAsText()).jsonObject
        val afterItems = after["items"]!!.jsonArray.map { it.jsonObject }
        assertEquals(1, afterItems.size)
        assertEquals(false, afterItems[0]["pending"]?.jsonPrimitive?.boolean)
        assertEquals("/album/img/tester/$file", afterItems[0]["ref"]?.jsonPrimitive?.content)
    }

    @Test
    fun `the same image submitted twice is stored once and approved once for both`() = withApp { client ->
        val file = name()
        client.upload()
        val again = client.upload()
        assertEquals(true, again["existed"]?.jsonPrimitive?.boolean, "同一张图第二次提交应命中已有文件")

        // 归属表里记了 tester（同一个人重复提交只算一次）
        val owners = AlbumStore.pending().first { it.name == file }.users
        assertEquals(listOf("tester"), owners)

        // 模拟第二个人也提交过同一张图
        AlbumStore.submit(pngDataUrl(), "other", "upload")
        val both = AlbumStore.pending().first { it.name == file }.users.sorted()
        assertEquals(listOf("other", "tester"), both)
        assertEquals(1, reviewDir.listFiles { f -> f.isFile && f.name == file }?.size, "磁盘上只该有一份")

        // 审一次，两个人都进相册
        val approved = client.approve(file)
        assertEquals(2, approved["users"]!!.jsonArray.size)
        assertTrue(File(myDir, file).isFile)
        assertTrue(File(File(albumDir, "other"), file).isFile)
    }

    @Test
    fun `an image already in my album is not queued for review again`() = withApp { client ->
        val file = name()
        myDir.mkdirs()
        File(myDir, file).writeBytes(pngBytes)

        val up = client.upload()
        assertEquals(true, up["approved"]?.jsonPrimitive?.boolean, "已在相册里就不必再审")
        assertEquals("/album/img/tester/$file", up["ref"]?.jsonPrimitive?.content)
        assertFalse(File(reviewDir, file).exists())
    }

    @Test
    fun `reject deletes the pending file and cancel only drops the caller`() = withApp { client ->
        val a = name(pngBytes)
        client.upload()

        // 撤回：文件与登记一起消失（cancel 不给 name 参数，名字走 JSON body）
        val cancel = client.post("/album/cancel?name=$a") {
            contentType(ContentType.Application.Json)
            setBody(buildJsonObject { put("name", a) }.toString())
        }
        assertEquals(HttpStatusCode.OK, cancel.status)
        assertFalse(File(reviewDir, a).exists(), "撤回后待审文件应被删掉")
        assertTrue(AlbumStore.pending().isEmpty())

        // 两个人提交同一张图，其中一个人撤回：文件留着，归属名单里只剩另一个人
        client.upload()
        AlbumStore.submit(pngDataUrl(), "other", "upload")
        val cancelOne = client.post("/album/cancel?name=$a") {
            contentType(ContentType.Application.Json)
            setBody(buildJsonObject { put("name", a) }.toString())
        }
        assertEquals(HttpStatusCode.OK, cancelOne.status)
        assertTrue(File(reviewDir, a).isFile, "还有别人在等审核，文件不能删")
        assertEquals(listOf("other"), AlbumStore.pending().first { it.name == a }.users)

        // 驳回：文件与登记都没了
        val rejected = client.post("/album/reject?name=$a") {
            contentType(ContentType.Application.Json)
            setBody(buildJsonObject { put("name", a) }.toString())
        }
        assertEquals(HttpStatusCode.OK, rejected.status)
        assertFalse(File(reviewDir, a).exists())
        assertTrue(AlbumStore.pending().isEmpty())
    }

    @Test
    fun `ban removes every copy and blocks re-upload`() = withApp { client ->
        val file = name()
        client.upload()
        // 相册里也放一份，验证拉黑会连相册一起清
        myDir.mkdirs()
        File(myDir, file).writeBytes(pngBytes)

        val banned = client.post("/album/ban") {
            contentType(ContentType.Application.Json)
            setBody(buildJsonObject { put("name", file) }.toString())
        }
        assertEquals(HttpStatusCode.OK, banned.status)
        assertTrue(ReportStore.isBanned(file))
        assertFalse(File(reviewDir, file).exists(), "审核区那份应被删")
        assertFalse(File(myDir, file).exists(), "相册那份应被删")

        // 再上传同一张：403
        val again = client.post("/album/upload") {
            contentType(ContentType.Application.Json)
            setBody(buildJsonObject { put("data", pngDataUrl()) }.toString())
        }
        assertEquals(HttpStatusCode.Forbidden, again.status)
        assertTrue(again.bodyAsText().contains("已被举报"))
    }

    // ===== 隔离与入口 =====

    @Test
    fun `album images of other users are not served to ordinary callers`() = withApp { client ->
        val file = name()
        val otherDir = File(albumDir, "someone-else")
        otherDir.mkdirs()
        File(otherDir, file).writeBytes(pngBytes)

        // 别人的相册目录：测试宿主不在 control 白名单里 → 404
        assertEquals(HttpStatusCode.NotFound, client.get("/album/img/someone-else/$file").status)

        // 自己的目录能取到（放一份同名的）
        myDir.mkdirs()
        File(myDir, file).writeBytes(pngBytes)
        val mine = client.get("/album/img/tester/$file")
        assertEquals(HttpStatusCode.OK, mine.status)
        assertTrue(mine.bodyAsBytes().contentEquals(pngBytes))
    }

    @Test
    fun `a pending image is only served to its submitter`() = withApp { client ->
        val file = name()
        client.upload()

        // 自己提交的：能看（还在审核中）
        assertEquals(HttpStatusCode.OK, client.get("/album/img/${AlbumStore.REVIEW}/$file").status)

        // 别人提交的：测试宿主不在 control 里 → 404
        val other = name("other-image".toByteArray())
        AlbumStore.submitBytes("other-image".toByteArray(), "png", "other", "upload")
        assertEquals(HttpStatusCode.NotFound, client.get("/album/img/${AlbumStore.REVIEW}/$other").status)
    }

    @Test
    fun `album endpoints reject names outside the content addressed format`() = withApp { client ->
        for (bad in listOf("../x.png", "../../userList.json", "x.png", "a".repeat(63) + ".png", "")) {
            val r = client.post("/album/delete") {
                contentType(ContentType.Application.Json)
                setBody(buildJsonObject { put("name", bad) }.toString())
            }
            assertEquals(HttpStatusCode.BadRequest, r.status, "应拒绝非法名字：$bad")
        }
    }

    // ===== 与表情包互搬 =====

    @Test
    fun `album and sticker directories can exchange images without deleting the source`() = withApp { client ->
        val file = name()
        myDir.mkdirs()
        File(myDir, file).writeBytes(pngBytes)
        val stickerDir = File(PictureStore.DIR, "tester")
        stickerDir.mkdirs()
        File(stickerDir, file).writeBytes(pngBytes)

        // 相册 → 表情包：表情包目录里已有同名的也没关系，两边都留一份
        val toSticker = client.post("/album/toSticker") {
            contentType(ContentType.Application.Json)
            setBody(buildJsonObject { put("name", file) }.toString())
        }
        assertEquals(HttpStatusCode.OK, toSticker.status)
        assertTrue(File(stickerDir, file).isFile)
        assertTrue(File(myDir, file).isFile, "搬去表情包不该动相册那份")

        // 表情包 → 相册：走审核，表情包那份仍然保留
        val fromSticker = client.post("/album/fromSticker") {
            contentType(ContentType.Application.Json)
            setBody(buildJsonObject { put("name", file) }.toString())
        }
        assertEquals(HttpStatusCode.OK, fromSticker.status)
        val obj = json.parseToJsonElement(fromSticker.bodyAsText()).jsonObject
        // 相册里已经有这张（上面放的），所以直接算已通过
        assertEquals(true, obj["approved"]?.jsonPrimitive?.boolean)
        assertTrue(File(stickerDir, file).isFile, "从表情包搬进相册不该删表情包那份")
    }

    @Test
    fun `fromSticker queues a review when the album does not have the image yet`() = withApp { client ->
        val bytes = "sticker-only".toByteArray()
        val file = name(bytes)
        val stickerDir = File(PictureStore.DIR, "tester")
        stickerDir.mkdirs()
        File(stickerDir, file).writeBytes(bytes)

        val resp = client.post("/album/fromSticker") {
            contentType(ContentType.Application.Json)
            setBody(buildJsonObject { put("name", file) }.toString())
        }
        assertEquals(HttpStatusCode.OK, resp.status)
        val obj = json.parseToJsonElement(resp.bodyAsText()).jsonObject
        assertEquals(false, obj["approved"]?.jsonPrimitive?.boolean)
        assertTrue(File(reviewDir, file).isFile)
        assertEquals("sticker", AlbumStore.pending().first { it.name == file }.source)

        // 表情包里不存在的图 → 404
        val missing = client.post("/album/fromSticker") {
            contentType(ContentType.Application.Json)
            setBody(buildJsonObject { put("name", name("nope".toByteArray())) }.toString())
        }
        assertEquals(HttpStatusCode.NotFound, missing.status)
    }

    @Test
    fun `migrateAlbum moves every sticker directory into the album`() = withApp { client ->
        val a = name("a".toByteArray())
        val b = name("b".toByteArray())
        val stickerDir = File(PictureStore.DIR, "tester")
        stickerDir.mkdirs()
        File(stickerDir, a).writeBytes(pngBytes)
        val otherSticker = File(PictureStore.DIR, "someone")
        otherSticker.mkdirs()
        File(otherSticker, b).writeBytes(pngBytes)
        // 相册里已经有同内容的一份：迁移时应当去重（删源、不复制）
        myDir.mkdirs()
        File(myDir, a).writeBytes(pngBytes)

        val stat = json.parseToJsonElement(client.get("/migrateAlbum").bodyAsText()).jsonObject
        assertEquals(2, stat["scanned"]?.jsonPrimitive?.int)
        assertEquals(1, stat["moved"]?.jsonPrimitive?.int)
        assertEquals(1, stat["deduped"]?.jsonPrimitive?.int)

        assertTrue(File(myDir, a).isFile, "相册里原有的那份保留")
        assertFalse(File(stickerDir, a).exists(), "重复的那份从表情包删掉")
        assertTrue(File(File(albumDir, "someone"), b).isFile, "别人的表情包也搬进各自的相册")

        // 幂等：再跑一遍没有可搬的
        val again = json.parseToJsonElement(client.get("/migrateAlbum").bodyAsText()).jsonObject
        assertEquals(0, again["scanned"]?.jsonPrimitive?.int)
    }

    // ===== 分页与管理视角 =====

    @Test
    fun `list pages and control views report every user`() = withApp { client ->
        // 三个用户各一张（tester 用真实上传，其余直接落盘模拟）
        val mine = name(pngBytes)
        myDir.mkdirs()
        File(myDir, mine).writeBytes(pngBytes)
        for ((user, bytes) in listOf("alice" to "alice-img", "bob" to "bob-img")) {
            val d = File(albumDir, user)
            d.mkdirs()
            File(d, name(bytes.toByteArray())).writeBytes(bytes.toByteArray())
        }
        // 一张待审
        client.upload("pending-bytes".toByteArray())

        // 分页：每页 1 张，共 3 张已审
        val all1 = json.parseToJsonElement(client.get("/album/all?page=1&size=1").bodyAsText()).jsonObject
        assertEquals(3, all1["total"]?.jsonPrimitive?.int)
        assertEquals(1, all1["items"]!!.jsonArray.size)
        assertEquals(3, all1["pages"]?.jsonPrimitive?.int)
        assertEquals(3, all1["users"]!!.jsonArray.size, "用户统计里应列出三个有图的用户")

        // 按用户过滤
        val filtered = json.parseToJsonElement(client.get("/album/all?user=alice").bodyAsText()).jsonObject
        assertEquals(1, filtered["total"]?.jsonPrimitive?.int)
        assertEquals("alice", filtered["items"]!!.jsonArray[0].jsonObject["user"]?.jsonPrimitive?.content)

        // 审核队列
        val review = json.parseToJsonElement(client.get("/album/review").bodyAsText()).jsonObject
        assertEquals(1, review["total"]?.jsonPrimitive?.int)
        val item = review["items"]!!.jsonArray[0].jsonObject
        assertEquals(true, item["pending"]?.jsonPrimitive?.boolean)
        assertEquals("tester", item["user"]?.jsonPrimitive?.content, "待审项要带提交者")
        assertEquals(1, review["owners"]!!.jsonObject.size)

        // whoami：测试宿主不在 control 白名单，所以 control=false
        val who = json.parseToJsonElement(client.get("/album/whoami").bodyAsText()).jsonObject
        assertEquals(false, who["control"]?.jsonPrimitive?.boolean)
        assertEquals("tester", who["me"]?.jsonPrimitive?.content)
    }

    @Test
    fun `control callers can read and manage other users albums`() = withControlApp { client ->
        val file = name()
        val otherDir = File(albumDir, "someone-else")
        otherDir.mkdirs()
        File(otherDir, file).writeBytes(pngBytes)

        // control 能看别人的相册图（普通用户是 404，见上一个用例）
        val resp = client.get("/album/img/someone-else/$file")
        assertEquals(HttpStatusCode.OK, resp.status)
        assertTrue(resp.bodyAsBytes().contentEquals(pngBytes))

        // whoami 也会说自己有审核权限
        val who = json.parseToJsonElement(client.get("/album/whoami").bodyAsText()).jsonObject
        assertEquals(true, who["control"]?.jsonPrimitive?.boolean)

        // 全站列表里能看到它
        val all = json.parseToJsonElement(client.get("/album/all").bodyAsText()).jsonObject
        assertEquals(1, all["total"]?.jsonPrimitive?.int)
        assertEquals("someone-else", all["items"]!!.jsonArray[0].jsonObject["user"]?.jsonPrimitive?.content)

        // control 可以把它收进自己的相册（复制，不动源文件）
        val saved = client.post("/album/save") {
            contentType(ContentType.Application.Json)
            setBody(buildJsonObject { put("name", file); put("user", "someone-else") }.toString())
        }
        assertEquals(HttpStatusCode.OK, saved.status)
        assertTrue(File(myDir, file).isFile)
        assertTrue(File(otherDir, file).isFile, "别人的那份不动")
    }

    @Test
    fun `delete only removes my own copy and adminDelete targets the named user`() = withApp { client ->
        val file = name()
        myDir.mkdirs()
        File(myDir, file).writeBytes(pngBytes)
        val otherDir = File(albumDir, "someone-else")
        otherDir.mkdirs()
        File(otherDir, file).writeBytes(pngBytes)

        val own = client.post("/album/delete") {
            contentType(ContentType.Application.Json)
            setBody(buildJsonObject { put("name", file) }.toString())
        }
        assertEquals(HttpStatusCode.OK, own.status)
        assertFalse(File(myDir, file).exists())
        assertTrue(File(otherDir, file).isFile, "别人的同名副本不能被连带删掉")

        // 再删一次：没了就是 404
        val again = client.post("/album/delete") {
            contentType(ContentType.Application.Json)
            setBody(buildJsonObject { put("name", file) }.toString())
        }
        assertEquals(HttpStatusCode.NotFound, again.status)

        // control 删除指定用户的那份
        val admin = client.post("/album/adminDelete") {
            contentType(ContentType.Application.Json)
            setBody(buildJsonObject { put("name", file); put("user", "someone-else") }.toString())
        }
        assertEquals(HttpStatusCode.OK, admin.status)
        assertFalse(File(otherDir, file).exists())
    }
}
