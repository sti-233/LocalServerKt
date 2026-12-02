package localserver.store

import java.io.File
import java.util.Base64
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * [AlbumStore.fileFor] / [AlbumStore.fileRaw] 的权限边界。
 *
 * 相册出图（`/album/img/{user}/{name}`）与 AI 发图共用这两个函数，一处判错就等于
 * 猜个目录名就能翻别人的相册，或者把别人的图喂给模型。这里只测存储层的判定：
 * 路由层的同一套规则见 [localserver.module.AlbumRouteTest]。
 */
class AlbumFileForTest {

    private val root = File(AlbumStore.ROOT)
    private val reviewDir = File(root, AlbumStore.REVIEW)

    // 1x1 透明 PNG
    private val png: ByteArray = Base64.getDecoder().decode(
        "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNkYPhfDwAChwGA60e6kgAAAABJRU5ErkJggg=="
    )

    private val name = "a".repeat(64) + ".png"
    private val otherName = "b".repeat(64) + ".png"

    private fun seed(dir: File, fileName: String = name) {
        dir.mkdirs()
        File(dir, fileName).writeBytes(png)
    }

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

    @Test
    fun ownAlbumIsVisible() {
        seed(File(root, "tester"))
        val f = AlbumStore.fileFor("tester", name, user = "tester", control = false)
        assertEquals(File(File(root, "tester"), name).absolutePath, f?.absolutePath)
    }

    @Test
    fun otherUsersAlbumIsHidden() {
        seed(File(root, "someone-else"))
        // 不是 control、又不是自己的目录：连文件名对得上也不给
        assertNull(AlbumStore.fileFor("someone-else", name, user = "tester", control = false))
        assertNull(AlbumStore.fileFor("someone-else", name, user = null, control = false))
    }

    @Test
    fun controlSeesEveryAlbum() {
        seed(File(root, "someone-else"))
        val f = AlbumStore.fileFor("someone-else", name, user = "tester", control = true)
        assertEquals(File(File(root, "someone-else"), name).absolutePath, f?.absolutePath)
    }

    @Test
    fun reviewPhotoIsVisibleToSubmitterOnly() {
        // 文件名是内容哈希（submitBytes 里算的），不能拿外面那个假名去断言
        val submitted = AlbumStore.submit(
            "data:image/png;base64," + Base64.getEncoder().encodeToString(png),
            "tester"
        )
        val submittedName = (submitted as AlbumStore.Submit.Ok).name
        // 提交者本人看得到；别人看不到；control 看得到
        val mine = AlbumStore.fileFor(AlbumStore.REVIEW, submittedName, user = "tester", control = false)
        assertEquals(File(reviewDir, submittedName).absolutePath, mine?.absolutePath)
        assertNull(AlbumStore.fileFor(AlbumStore.REVIEW, submittedName, user = "other", control = false))
        val asControl = AlbumStore.fileFor(AlbumStore.REVIEW, submittedName, user = "other", control = true)
        assertEquals(File(reviewDir, submittedName).absolutePath, asControl?.absolutePath)
    }

    @Test
    fun unownedReviewPhotoIsControlOnly() {
        // 直接拷进审核区、index.json 里没有归属：按"无主"处理，只有 control 能看
        seed(reviewDir, otherName)
        assertNull(AlbumStore.fileFor(AlbumStore.REVIEW, otherName, user = "tester", control = false))
        val asControl = AlbumStore.fileFor(AlbumStore.REVIEW, otherName, user = "tester", control = true)
        assertEquals(File(reviewDir, otherName).absolutePath, asControl?.absolutePath)
    }

    @Test
    fun missingFileIsNull() {
        assertNull(AlbumStore.fileFor("tester", name, user = "tester", control = true))
    }

    @Test
    fun illegalNameIsRejected() {
        seed(File(root, "tester"))
        // 文件名必须是 64 位 hex + 短扩展名：带路径穿越/别的前缀一律不认
        assertNull(AlbumStore.fileFor("tester", "../secret.png", user = "tester", control = true))
        assertNull(AlbumStore.fileFor("tester", "not-a-hash.png", user = "tester", control = true))
    }

    @Test
    fun traversalOwnerIsRejected() {
        // owner 不是净化后的目录名（目录名只含字母/数字/下划线/点/横线）
        assertNull(AlbumStore.fileRaw("../..", name))
        assertNull(AlbumStore.fileRaw("a/b", name))
    }

    @Test
    fun mimeOfCoversStoredExtensions() {
        assertEquals("image/png", AlbumStore.mimeOf("x.png"))
        assertEquals("image/jpeg", AlbumStore.mimeOf("x.jpg"))
        assertEquals("image/jpeg", AlbumStore.mimeOf("x.jpeg"))
        assertEquals("image/webp", AlbumStore.mimeOf("x.webp"))
        assertNull(AlbumStore.mimeOf("x.txt"))
    }
}
