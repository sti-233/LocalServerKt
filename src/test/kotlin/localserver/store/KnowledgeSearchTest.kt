package localserver.store

import localserver.store.KnowledgeStore.Op

import java.io.File
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 搜索排序：**标签命中必须压过标题与正文**。
 *
 * 这是需求的核心（"全局搜索知识点内容，优先匹配标签"），所以单独一个测试类把每一档都钉住，
 * 免得哪天有人把分层改成加权求和 —— 那种改法在单条数据上看起来一样，
 * 只有在"标签命中一条"对比"长正文里提了十次"时才会露馅。
 */
class KnowledgeSearchTest {

    private val dir = File("knowledge-search-test")

    @BeforeTest
    fun setUp() {
        dir.deleteRecursively()
        KnowledgeStore.useDirForTest(dir)
    }

    @AfterTest
    fun tearDown() {
        KnowledgeStore.useDirForTest(null)
        dir.deleteRecursively()
    }

    private fun node(title: String, body: String, tags: List<String>): String {
        val op = KnowledgeStore.create("alice", title, body, tags)
        assertTrue(op is Op.Ok, "创建失败：$op")
        return (op as Op.Ok).value.id
    }

    @Test
    fun `a tag hit outranks a title hit outranks a body hit`() {
        val tagId = node("完全无关的标题", "", listOf("导数"))
        val titleId = node("导数的定义", "", listOf("数学"))
        val bodyId = node("极限", "导数是极限的一种", listOf("数学"))

        val order = KnowledgeStore.search("导数").map { it.node.id }
        assertEquals(listOf(tagId, titleId, bodyId), order)
    }

    @Test
    fun `match labels are coarse grained for grouping`() {
        node("导数", "", listOf("数学"))
        node("极限", "导数是极限", emptyList())

        val byTitle = KnowledgeStore.search("导数").associateBy { it.node.title }
        assertEquals("title", byTitle["导数"]!!.match)
        assertEquals("body", byTitle["极限"]!!.match)
    }

    @Test
    fun `exact tag beats prefix beats contains`() {
        node("C", "", listOf("高阶导数"))   // 包含但不是前缀
        node("B", "", listOf("导数公式"))   // 前缀
        node("A", "", listOf("导数"))       // 完全相等

        val hits = KnowledgeStore.search("导数")
        assertEquals(listOf("A", "B", "C"), hits.map { it.node.title })
        // 三个都落在标签档里，排序靠 score 细分而不是靠遍历顺序
        assertTrue(hits.all { it.match == "tag" })
        assertEquals(1000, hits[0].score)
        assertEquals(800, hits[1].score)
        assertEquals(600, hits[2].score)
    }

    @Test
    fun `a long body repeating the word cannot outrank a tag match`() {
        // 正文里出现十次 vs 标签里正好有一个：标签必须赢。
        // 加权求和会按出现次数累加，于是长正文提到几次就能反超 —— 所以这里是分层。
        node("长文", "导数 ".repeat(10), emptyList())
        node("短文", "", listOf("导数"))

        assertEquals("短文", KnowledgeStore.search("导数").first().node.title)
    }

    @Test
    fun `search is case insensitive`() {
        node("A", "", listOf("Math"))
        assertEquals(1, KnowledgeStore.search("math").size)
        assertEquals(1, KnowledgeStore.search("MATH").size)
        assertEquals(1, KnowledgeStore.search("MaTh").size)
    }

    @Test
    fun `trashed nodes never show up in search`() {
        val id = node("导数", "", listOf("数学"))
        val created = KnowledgeStore.node(id)!!
        KnowledgeStore.remove(id, "alice", created.version)

        val titles = KnowledgeStore.search("导数").map { it.node.title }
        assertTrue(titles.none { it == "导数" }, "回收站里的条目不应该能被搜出来")
    }

    @Test
    fun `an empty query returns the most recently touched nodes`() {
        val a = node("A", "", emptyList())
        node("B", "", emptyList())
        val created = KnowledgeStore.node(a)!!
        KnowledgeStore.update(a, "alice", created.version, "A", "刚改过", emptyList())

        val hits = KnowledgeStore.search("")
        assertEquals("A", hits.first().node.title, "空查询给最近变动，第一条应该是刚改过的")
        assertTrue(hits.all { it.match == "recent" })
    }

    @Test
    fun `limit is clamped`() {
        repeat(5) { node("T$it", "", listOf("同一标签")) }
        assertEquals(2, KnowledgeStore.search("同一标签", limit = 2).size)
        // 0 与负数被夹到 1，而不是"回全部"
        assertEquals(1, KnowledgeStore.search("同一标签", limit = 0).size)
        assertEquals(1, KnowledgeStore.search("同一标签", limit = -5).size)
    }

    @Test
    fun `the hit carries which tag matched`() {
        node("A", "", listOf("数学", "导数"))
        assertEquals("导数", KnowledgeStore.search("导数").first().tag)
    }

    @Test
    fun `excerpt strips markdown noise and respects the length limit`() {
        val text = KnowledgeStore.excerpt(
            "# 标题\n\n**加粗** 与 `code` 以及 [链接](https://example.com) 还有 \$x^2\$\n\n" +
                "```\n代码块整段丢掉\n```\n" + "尾巴".repeat(200)
        )
        assertTrue(text.startsWith("标题"), "井号要去掉：$text")
        assertFalse(text.contains("**"))
        assertFalse(text.contains("```"))
        assertFalse(text.contains("代码块整段丢掉"))
        assertTrue(text.contains("链接"))
        assertTrue(text.length <= KnowledgeStore.EXCERPT_LENGTH + 1)
    }
}
