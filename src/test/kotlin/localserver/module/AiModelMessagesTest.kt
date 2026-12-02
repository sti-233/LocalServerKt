package localserver.module

import localserver.store.AlbumStore
import localserver.store.PictureStore
import localserver.store.ReportStore
import localserver.types.AiMessage
import kotlinx.serialization.json.*

import java.io.File
import java.util.Base64
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 「带图消息如何发给模型」的单元测试。
 *
 * 这里只关心 [toModelMessages] 的输出形状与权限边界：
 * - 没图的消息照旧是字符串 content（不能因为加了图片支持就把整段历史都改成数组，
 *   有些上游对 `content` 为数组的消息支持得并不好）；
 * - 有图时是 `[{type:text}, {type:image_url, image_url:{url:"data:..."}}]`；
 * - **别人的图读不出来**——宁可当没发，也不能把别人相册里的字节喂给模型；
 * - 越权/不存在/扩展名不认识的引用全部静默丢弃（发图是增强功能，不该让整轮请求失败）。
 */
class AiModelMessagesTest {

    private val root = File(AlbumStore.ROOT)

    // 1x1 透明 PNG
    private val png: ByteArray = Base64.getDecoder().decode(
        "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNkYPhfDwAChwGA60e6kgAAAABJRU5ErkJggg=="
    )

    @BeforeTest
    fun setUp() {
        root.deleteRecursively()
        File(PictureStore.DIR).deleteRecursively()
        File(ReportStore.DIR).deleteRecursively()
    }

    @AfterTest
    fun tearDown() {
        root.deleteRecursively()
        File(PictureStore.DIR).deleteRecursively()
        File(ReportStore.DIR).deleteRecursively()
    }

    /** 往某个用户的相册里放一张图，返回 `<目录>/<文件名>` 形式的引用 */
    private fun seedAlbum(user: String): String {
        val dir = File(root, user).apply { mkdirs() }
        // 文件名必须是内容哈希（AlbumStore.fileRaw 会按 IMAGE_NAME 校验格式）
        val hex = java.security.MessageDigest.getInstance("SHA-256").digest(png)
            .joinToString("") { "%02x".format(it) }
        val name = "$hex.png"
        File(dir, name).writeBytes(png)
        return "$user/$name"
    }

    @Test
    fun textOnlyMessageKeepsStringContent() {
        val out = listOf(AiMessage(role = "user", content = "你好")).toModelMessages(user = "tester")
        val msg = out.single().jsonObject
        assertEquals("user", msg["role"]!!.jsonPrimitive.content)
        assertTrue(msg["content"] is JsonPrimitive)
        assertEquals("你好", msg["content"]!!.jsonPrimitive.content)
    }

    @Test
    fun messageWithImageSendsParts() {
        val ref = seedAlbum("tester")
        val out = listOf(
            AiMessage(role = "user", content = "这是什么", images = listOf(ref))
        ).toModelMessages(user = "tester")

        val parts = out.single().jsonObject["content"]!!.jsonArray
        assertEquals(2, parts.size)
        assertEquals("text", parts[0].jsonObject["type"]!!.jsonPrimitive.content)
        assertEquals("这是什么", parts[0].jsonObject["text"]!!.jsonPrimitive.content)

        val img = parts[1].jsonObject
        assertEquals("image_url", img["type"]!!.jsonPrimitive.content)
        val url = img["image_url"]!!.jsonObject["url"]!!.jsonPrimitive.content
        assertTrue(url.startsWith("data:image/png;base64,"))
        // 解码回来必须是原字节，否则模型看到的就是坏图
        val b64 = url.removePrefix("data:image/png;base64,")
        assertTrue(png.contentEquals(Base64.getDecoder().decode(b64)))
    }

    @Test
    fun imageOnlyMessageHasNoTextPart() {
        // 只选图、不写字也要能发出去：这时 content 数组里只有图片项
        val ref = seedAlbum("tester")
        val out = listOf(
            AiMessage(role = "user", content = "", images = listOf(ref))
        ).toModelMessages(user = "tester")

        val parts = out.single().jsonObject["content"]!!.jsonArray
        assertEquals(1, parts.size)
        assertEquals("image_url", parts[0].jsonObject["type"]!!.jsonPrimitive.content)
    }

    @Test
    fun otherUsersAlbumImageIsNotSent() {
        val ref = seedAlbum("someone-else")
        // tester 发的引用指向别人的相册：文件明明在盘上，也必须当作没发
        val out = listOf(
            AiMessage(role = "user", content = "看看这张", images = listOf(ref))
        ).toModelMessages(user = "tester", control = false)

        // 文本仍在，但没有任何图片 part
        val msg = out.single().jsonObject
        assertEquals("看看这张", msg["content"]!!.jsonPrimitive.content)
    }

    @Test
    fun controlUserCanSendOthersImage() {
        val ref = seedAlbum("someone-else")
        val out = listOf(
            AiMessage(role = "user", content = "x", images = listOf(ref))
        ).toModelMessages(user = "tester", control = true)
        val parts = out.single().jsonObject["content"]!!.jsonArray
        assertEquals(2, parts.size)
        assertEquals("image_url", parts[1].jsonObject["type"]!!.jsonPrimitive.content)
    }

    @Test
    fun missingAndMalformedRefsAreDropped() {
        val bad = listOf(
            "tester/" + "0".repeat(64) + ".png",  // 文件不存在
            "not-a-ref",                          // 没有斜杠
            "a/b/c.png",                          // 两段斜杠
            "tester/../../etc/passwd"             // 穿越尝试
        )
        val out = listOf(
            AiMessage(role = "user", content = "无图正文", images = bad)
        ).toModelMessages(user = "tester")
        val msg = out.single().jsonObject
        assertEquals("无图正文", msg["content"]!!.jsonPrimitive.content)
    }

    @Test
    fun messageWithOnlyDroppedImagesIsOmitted() {
        // 正文为空、图又全部越权：这条消息不该以空 content 发给上游（会被 400）
        val out = listOf(
            AiMessage(role = "user", content = "", images = listOf("someone-else/nope.png"))
        ).toModelMessages(user = "tester")
        assertTrue(out.isEmpty())
    }

    @Test
    fun imagesAreResolvedPerMessageNotOmittedFromHistory() {
        // 历史里带图的消息要能被模型回看到：第二轮对话里第一轮的图仍以 image_url 出现
        val ref = seedAlbum("tester")
        val history = listOf(
            AiMessage(role = "user", content = "第一轮", images = listOf(ref)),
            AiMessage(role = "assistant", content = "第一轮回答"),
            AiMessage(role = "user", content = "第二轮")
        )
        val out = history.toModelMessages(user = "tester")
        assertEquals(3, out.size)
        assertTrue(out[0].jsonObject["content"] is JsonArray)
        assertTrue(out[2].jsonObject["content"] is JsonPrimitive)
    }
}
