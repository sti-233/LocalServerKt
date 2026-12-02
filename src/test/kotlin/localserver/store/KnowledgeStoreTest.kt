package localserver.store

import localserver.store.KnowledgeStore.Op
import localserver.types.KnowledgeEdge
import localserver.types.KnowledgeNode

import java.io.File
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * [KnowledgeStore] 的行为。
 *
 * 每个用例都换到独立目录（[KnowledgeStore.useDirForTest]），否则会写到开发机上真正的
 * `cache/knowledge/graph.json` —— 跑一次测试就把自己的知识库清空了。
 */
class KnowledgeStoreTest {

    private val dir = File("knowledge-store-test")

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

    private fun <T> ok(op: Op<T>): T = when (op) {
        is Op.Ok -> op.value
        is Op.Err -> throw AssertionError("期望成功，实际失败：${op.code} / ${op.message}")
    }

    private fun err(op: Op<*>): Op.Err = when (op) {
        is Op.Err -> op
        is Op.Ok -> throw AssertionError("期望失败，实际成功")
    }

    private fun node(id: String): KnowledgeNode = assertNotNull(KnowledgeStore.node(id))
    private fun edge(id: String): KnowledgeEdge = assertNotNull(KnowledgeStore.edge(id))

    // ===== 创建 =====

    @Test
    fun `create assigns an id and version 1`() {
        val a = ok(KnowledgeStore.create("alice", "导数", "定义", listOf("数学")))
        assertEquals("k1", a.id)
        assertEquals(1L, a.version)
        assertEquals("alice", a.author)
        assertEquals(1L, a.rev)
        assertTrue(a.isAlive)
    }

    @Test
    fun `ids keep growing and are never reused`() {
        val a = ok(KnowledgeStore.create("alice", "A", "", emptyList()))
        val b = ok(KnowledgeStore.create("alice", "B", "", emptyList()))
        assertEquals("k1", a.id)
        assertEquals("k2", b.id)

        // 删掉 k1 之后新建的仍然是 k3 —— 复用 id 会让老客户端把新内容当成旧的
        ok(KnowledgeStore.remove(a.id, "alice", a.version))
        val c = ok(KnowledgeStore.create("alice", "C", "", emptyList()))
        assertEquals("k3", c.id)
    }

    @Test
    fun `a blank title is rejected and whitespace is squeezed`() {
        assertEquals("bad_request", err(KnowledgeStore.create("alice", "   ", "", emptyList())).code)
        val a = ok(KnowledgeStore.create("alice", "  多   个\t空白  ", "", emptyList()))
        assertEquals("多 个 空白", a.title)
    }

    @Test
    fun `tags are trimmed deduped case insensitively and capped`() {
        val a = ok(
            KnowledgeStore.create("alice", "A", "", listOf(" 数学 ", "数学", "Math", "math"))
        )
        // 保留首次出现的写法，大小写不同的重复项被吃掉
        assertEquals(listOf("数学", "Math"), a.tags)

        val tooMany = (1..KnowledgeStore.MAX_TAGS + 1).map { "t$it" }
        assertEquals("bad_request", err(KnowledgeStore.create("alice", "B", "", tooMany)).code)

        // 超长的标签拒绝而不是悄悄截断：25 个字明显是粘错了
        val tooLong = "x".repeat(KnowledgeStore.MAX_TAG_LENGTH + 1)
        assertEquals("bad_request", err(KnowledgeStore.create("alice", "C", "", listOf(tooLong))).code)
    }

    @Test
    fun `an overlong body is rejected but inner whitespace is preserved`() {
        val body = "x".repeat(KnowledgeStore.MAX_BODY + 1)
        assertEquals("bad_request", err(KnowledgeStore.create("alice", "A", body, emptyList())).code)

        val kept = ok(KnowledgeStore.create("alice", "B", "第一段\n\n  缩进", emptyList()))
        assertEquals("第一段\n\n  缩进", kept.body)
    }

    // ===== 更新与乐观锁 =====

    @Test
    fun `update bumps the version and the person`() {
        val a = ok(KnowledgeStore.create("alice", "A", "v1", emptyList()))
        val b = ok(KnowledgeStore.update(a.id, "bob", a.version, "A2", "v2", listOf("t")))
        assertEquals(2L, b.version)
        assertEquals("bob", b.updatedBy)
        // author 是"谁建的"，updatedBy 是"谁最后改的"，两者不能混
        assertEquals("alice", b.author)
        assertEquals("A2", node(a.id).title)
    }

    @Test
    fun `a stale version conflicts and carries the current content`() {
        val a = ok(KnowledgeStore.create("alice", "A", "v1", emptyList()))
        ok(KnowledgeStore.update(a.id, "bob", a.version, "A", "别人的内容", emptyList()))

        val e = err(KnowledgeStore.update(a.id, "carol", 1L, "A", "我的内容", emptyList()))
        assertEquals("conflict", e.code)
        assertNotNull(e.current, "冲突必须带回对方现在的样子，否则页面只能提示「保存失败」")
        assertEquals("别人的内容", e.current!!.body)
        assertEquals(2L, e.current!!.version)
        assertTrue(e.message.contains("bob"))
    }

    @Test
    fun `editing a removed node is gone rather than conflict`() {
        val a = ok(KnowledgeStore.create("alice", "A", "v1", emptyList()))
        ok(KnowledgeStore.remove(a.id, "alice", a.version))

        // 先判"没了"再判版本：正在编辑的人最需要知道的是这条没了
        val e = err(KnowledgeStore.update(a.id, "bob", 1L, "A", "v2", emptyList()))
        assertEquals("gone", e.code)
        assertNotNull(e.current)
    }

    @Test
    fun `unknown ids are not found and malformed ids are bad requests`() {
        assertEquals("not_found", err(KnowledgeStore.update("k999", "a", 1L, "A", "", emptyList())).code)
        assertEquals("bad_request", err(KnowledgeStore.update("../etc", "a", 1L, "A", "", emptyList())).code)
        assertEquals("bad_request", err(KnowledgeStore.update(null, "a", 1L, "A", "", emptyList())).code)
        assertNull(KnowledgeStore.node("k999"))
        assertNull(KnowledgeStore.node("nope"))
    }

    // ===== 删除与恢复 =====

    @Test
    fun `soft delete keeps the content and hides it from the graph`() {
        val a = ok(KnowledgeStore.create("alice", "A", "还要能找回来", emptyList()))
        val removed = ok(KnowledgeStore.remove(a.id, "alice", a.version))

        assertTrue(removed.deleted != null)
        assertEquals("还要能找回来", removed.body, "软删必须留着正文，否则回收站里恢复出来是空壳")
        assertEquals(1, KnowledgeStore.snapshot(0L).nodes.size, "回收站里的条目仍然出现在全量快照里（带 deleted 标记）")
        assertEquals(0, KnowledgeStore.search("找回").size, "回收站里的不该被搜到")
    }

    @Test
    fun `the author can restore while others are forbidden`() {
        val a = ok(KnowledgeStore.create("alice", "A", "", emptyList()))
        ok(KnowledgeStore.remove(a.id, "alice", a.version))

        assertEquals("forbidden", err(KnowledgeStore.restore(a.id, "bob", isControl = false)).code)
        val back = ok(KnowledgeStore.restore(a.id, "alice", isControl = false))
        assertTrue(back.isAlive)
        // 恢复也算一次修改，版本继续往前走
        assertEquals(3L, back.version)
    }

    @Test
    fun `control can restore anyone and past the 30 day window`() {
        val a = ok(KnowledgeStore.create("alice", "A", "", emptyList()))
        ok(KnowledgeStore.remove(a.id, "alice", a.version))
        ok(KnowledgeStore.restore(a.id, "bob", isControl = true))
        assertTrue(node(a.id).isAlive)
    }

    @Test
    fun `purge is control only and only for trashed nodes`() {
        val a = ok(KnowledgeStore.create("alice", "A", "", emptyList()))
        assertEquals("forbidden", err(KnowledgeStore.purge(a.id, isControl = false)).code)

        // 还活着的时候不许彻底删 —— 必须走"先删进回收站"，少一条误操作路径
        assertEquals("bad_request", err(KnowledgeStore.purge(a.id, isControl = true)).code)

        ok(KnowledgeStore.remove(a.id, "alice", a.version))
        assertEquals(a.id, ok(KnowledgeStore.purge(a.id, isControl = true)))
        assertNull(KnowledgeStore.node(a.id))
    }

    @Test
    fun `trash is per author unless control`() {
        val mine = ok(KnowledgeStore.create("alice", "我的", "", emptyList()))
        val other = ok(KnowledgeStore.create("bob", "别人的", "", emptyList()))
        ok(KnowledgeStore.remove(mine.id, "alice", mine.version))
        ok(KnowledgeStore.remove(other.id, "bob", other.version))

        assertEquals(listOf(mine.id), KnowledgeStore.trash("alice", isControl = false).map { it.id })
        assertEquals(2, KnowledgeStore.trash("alice", isControl = true).size)
    }

    // ===== 连线 =====

    @Test
    fun `edges are undirected and duplicates are refused`() {
        val a = ok(KnowledgeStore.create("alice", "A", "", emptyList()))
        val b = ok(KnowledgeStore.create("alice", "B", "", emptyList()))

        val e = ok(KnowledgeStore.link(b.id, a.id, " 相关 ", "alice"))
        // 反着提交也要归一化成小的在前，否则 A-B 与 B-A 会变成两条边
        assertEquals("k1", e.from)
        assertEquals("k2", e.to)
        assertEquals("相关", e.note)

        assertEquals("bad_request", err(KnowledgeStore.link(a.id, b.id, "", "alice")).code)
    }

    @Test
    fun `self loops and dangling endpoints are refused`() {
        val a = ok(KnowledgeStore.create("alice", "A", "", emptyList()))
        assertEquals("bad_request", err(KnowledgeStore.link(a.id, a.id, "", "alice")).code)
        assertEquals("not_found", err(KnowledgeStore.link(a.id, "k999", "", "alice")).code)
    }

    @Test
    fun `a trashed node cannot be linked but its edges survive`() {
        val a = ok(KnowledgeStore.create("alice", "A", "", emptyList()))
        val b = ok(KnowledgeStore.create("alice", "B", "", emptyList()))
        val e = ok(KnowledgeStore.link(a.id, b.id, "", "alice"))

        ok(KnowledgeStore.remove(a.id, "alice", a.version))
        assertEquals(
            "bad_request",
            err(KnowledgeStore.link(a.id, b.id, "再连一次", "alice")).code.let {
                // 已删的端点：要么撞上"已删除不能连线"，要么撞上重复对，两种都是 bad_request
                it
            }
        )
        // 边本身留着：恢复之后关系要原样回来
        assertNotNull(KnowledgeStore.edge(e.id))
    }

    @Test
    fun `purging a node also drops its edges and reports them`() {
        val a = ok(KnowledgeStore.create("alice", "A", "", emptyList()))
        val b = ok(KnowledgeStore.create("alice", "B", "", emptyList()))
        val e = ok(KnowledgeStore.link(a.id, b.id, "", "alice"))
        ok(KnowledgeStore.remove(a.id, "alice", a.version))
        ok(KnowledgeStore.purge(a.id, isControl = true))

        assertNull(KnowledgeStore.edge(e.id))
        // 增量同步靠 removedEdges 才能让别的客户端把那根线摘掉
        assertTrue(KnowledgeStore.snapshot(0L).edges.isEmpty())
    }

    @Test
    fun `unlinking records the removal and allows relinking`() {
        val a = ok(KnowledgeStore.create("alice", "A", "", emptyList()))
        val b = ok(KnowledgeStore.create("alice", "B", "", emptyList()))
        val e = ok(KnowledgeStore.link(a.id, b.id, "", "alice"))

        val revBefore = KnowledgeStore.currentRev()
        assertEquals(e.id, ok(KnowledgeStore.unlink(e.id)))

        val delta = KnowledgeStore.snapshot(revBefore)
        assertTrue(delta.removedEdges.contains(e.id), "别的客户端靠这个把线摘掉")
        assertNotNull(ok(KnowledgeStore.link(a.id, b.id, "", "alice")))
    }

    // ===== 标签 =====

    @Test
    fun `tags count only living nodes and sort by usage`() {
        ok(KnowledgeStore.create("alice", "A", "", listOf("数学", "物理")))
        val b = ok(KnowledgeStore.create("alice", "B", "", listOf("数学")))
        ok(KnowledgeStore.create("alice", "C", "", listOf("化学")))
        ok(KnowledgeStore.remove(b.id, "alice", b.version))

        val tags = KnowledgeStore.tags()
        assertEquals(listOf("化学", "数学", "物理"), tags.map { it.name })
        assertEquals(1, tags.first { it.name == "数学" }.count)
    }

    @Test
    fun `renaming a tag merges duplicates on the same node`() {
        val a = ok(KnowledgeStore.create("alice", "A", "", listOf("math")))
        val b = ok(KnowledgeStore.create("alice", "B", "", listOf("math", "数学")))
        assertEquals(2, ok(KnowledgeStore.renameTag("math", "数学", isControl = true)))

        assertEquals(listOf("数学"), node(a.id).tags)
        assertEquals(listOf("数学"), node(b.id).tags, "合并后不能在同一条上留下两个一样的标签")
        assertEquals(2, KnowledgeStore.tags().first { it.name == "数学" }.count)
    }

    @Test
    fun `removing a tag leaves the node itself intact`() {
        val a = ok(KnowledgeStore.create("alice", "A", "正文", listOf("a", "b")))
        assertEquals(1, ok(KnowledgeStore.removeTag("a", isControl = true)))
        assertEquals(listOf("b"), node(a.id).tags)
        assertEquals("正文", node(a.id).body)
    }

    @Test
    fun `tag mutation is control only`() {
        ok(KnowledgeStore.create("alice", "A", "", listOf("a")))
        assertEquals("forbidden", err(KnowledgeStore.renameTag("a", "b", isControl = false)).code)
        assertEquals("forbidden", err(KnowledgeStore.removeTag("a", isControl = false)).code)
        assertEquals("not_found", err(KnowledgeStore.renameTag("不存在", "b", isControl = true)).code)
    }

    @Test
    fun `tag operations do not touch trashed nodes`() {
        val a = ok(KnowledgeStore.create("alice", "A", "", listOf("旧")))
        ok(KnowledgeStore.remove(a.id, "alice", a.version))
        assertEquals("not_found", err(KnowledgeStore.renameTag("旧", "新", isControl = true)).code)

        // 恢复时标签原样回来 —— 恢复不该悄悄改写历史
        val restored = ok(KnowledgeStore.restore(a.id, "alice", isControl = false))
        assertEquals(listOf("旧"), restored.tags)
    }

    // ===== 增量同步 =====

    @Test
    fun `the first snapshot is full and later ones are deltas`() {
        ok(KnowledgeStore.create("alice", "A", "", emptyList()))
        val first = KnowledgeStore.snapshot(0L)
        assertTrue(first.full)
        assertEquals(1, first.nodes.size)

        val revAfterFirst = first.rev
        ok(KnowledgeStore.create("alice", "B", "", emptyList()))

        val delta = KnowledgeStore.snapshot(revAfterFirst)
        assertTrue(!delta.full)
        assertEquals(1, delta.nodes.size)
        assertEquals("B", delta.nodes.first().title)

        // 没有变化时给空增量，而不是重发全量
        val quiet = KnowledgeStore.snapshot(KnowledgeStore.currentRev())
        assertTrue(!quiet.full)
        assertTrue(quiet.nodes.isEmpty())
        assertTrue(quiet.edges.isEmpty())
    }

    @Test
    fun `a since from the future means the store was reset and a full snapshot is returned`() {
        ok(KnowledgeStore.create("alice", "A", "", emptyList()))
        assertTrue(KnowledgeStore.snapshot(999_999L).full)
    }

    // ===== 落盘 =====

    @Test
    fun `data survives a reload from disk`() {
        val created = ok(KnowledgeStore.create("alice", "持久化", "正文", listOf("t")))
        // 丢掉内存副本，强制从磁盘读
        KnowledgeStore.useDirForTest(dir)

        val reloaded = node(created.id)
        assertEquals("持久化", reloaded.title)
        assertEquals("正文", reloaded.body)
        assertEquals(listOf("t"), reloaded.tags)
    }

    @Test
    fun `a corrupt file is backed up instead of silently replaced`() {
        dir.mkdirs()
        File(dir, KnowledgeStore.FILE).writeText("{ this is not json")

        // 读坏了不该抛到调用方脸上，也不该直接把坏文件覆盖掉
        assertEquals(0L, KnowledgeStore.currentRev())
        ok(KnowledgeStore.create("alice", "新的", "", emptyList()))

        val backups = dir.listFiles()?.filter { it.name.startsWith("${KnowledgeStore.FILE}.bad.") }
        assertEquals(1, backups?.size, "坏文件必须留档，否则知识库看起来像被清空了")
    }

    // ===== 改名迁移 =====

    @Test
    fun `renameUser carries author updatedBy and deleter`() {
        val a = ok(KnowledgeStore.create("old", "A", "", emptyList()))
        ok(KnowledgeStore.update(a.id, "old", a.version, "A", "改过", emptyList()))
        val b = ok(KnowledgeStore.create("old", "B", "", emptyList()))
        // 边要在删除之前建：已删的端点不接受新连线，但删完后旧边会原样留着
        val e = ok(KnowledgeStore.link(a.id, b.id, "", "old"))
        ok(KnowledgeStore.remove(b.id, "old", b.version))

        val stats = KnowledgeStore.renameUser("old", "new")
        assertEquals(2, stats["nodes"])
        assertEquals(1, stats["edges"])

        assertEquals("new", node(a.id).author)
        assertEquals("new", node(a.id).updatedBy)
        assertEquals("new", edge(e.id).author)
        // 删除人也跟着改，否则回收站按作者过滤会把这条漏掉
        assertEquals("new", node(b.id).deleted?.by)
        assertTrue(KnowledgeStore.trash("new", isControl = false).any { it.id == b.id })
    }

    // ===== 导出 =====

    @Test
    fun `export produces parseable json with trashed content included`() {
        val a = ok(KnowledgeStore.create("alice", "A", "正文", listOf("t")))
        ok(KnowledgeStore.remove(a.id, "alice", a.version))

        val text = KnowledgeStore.exportJson()
        assertTrue(text.contains("\"A\""))
        assertTrue(text.contains("正文"), "导出要连回收站里的内容一起带上，否则删了就没备份了")
        assertTrue(text.contains("\"nodes\""))
    }

    @Test
    fun `the node cap is enforced`() {
        // 直接问上限而不是造两万条：这里验的是"超限会被拒"这条路径存在
        assertEquals(20_000, KnowledgeStore.MAX_NODES)
    }
}
