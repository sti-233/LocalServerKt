package localserver.module

import localserver.store.KnowledgeStore
import localserver.types.User
import localserver.utils.Util

import kotlinx.serialization.json.*

import java.io.File
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * AI 的知识网络工具（`knowledge_*`）。
 *
 * 这一层没有 HTTP，直接调 [KnowledgeTools.runKnowledgeTool] —— 它要验的是
 * 「模型传来的参数会被怎么解释」，路由与广播另有 [KnowledgeRouteTest] 覆盖。
 *
 * 环境同 [KnowledgeRouteTest]：存储换到测试目录，作者名按 `tester` 断言。
 */
class KnowledgeToolsTest {

    private val dir = File("knowledge-tools-test")

    @BeforeTest
    fun setUp() {
        dir.deleteRecursively()
        Util.setUserList(listOf(User(ip = "localhost", name = "tester")))
        KnowledgeStore.useDirForTest(dir)
    }

    @AfterTest
    fun tearDown() {
        KnowledgeStore.useDirForTest(null)
        dir.deleteRecursively()
        File("userList.json").delete()
    }

    private fun run(name: String, args: String, actor: String = "tester") =
        KnowledgeTools.runKnowledgeTool(name, args, actor, isControl = false)

    /** 参数一律走 JSON 构造器：正文里有换行与引号，手拼字符串会拼出非法 JSON */
    private fun run(name: String, args: JsonObject, actor: String = "tester") =
        KnowledgeTools.runKnowledgeTool(name, args.toString(), actor, isControl = false)

    private fun create(title: String, body: String = "", tags: List<String> = emptyList()): String {
        val out = run("knowledge_create", buildJsonObject {
            put("title", title)
            put("body", body)
            put("tags", JsonArray(tags.map { JsonPrimitive(it) }))
        })
        assertTrue(out.startsWith("knowledge_create: 已创建"), out)
        // 形如 "knowledge_create: 已创建 k1「导数」"
        val id = Regex("已创建 (k\\d+)").find(out)!!.groupValues[1]
        return id
    }

    // ===== 声明 =====

    @Test
    fun `tool declarations are well formed and cover the whole surface`() {
        val names = KnowledgeTools.knowledgeTools.map { it.jsonObject["function"]!!.jsonObject["name"]!!.jsonPrimitive.content }
        assertEquals(
            listOf(
                "knowledge_search", "knowledge_get", "knowledge_create", "knowledge_update",
                "knowledge_link", "knowledge_tags", "knowledge_check_tikz"
            ),
            names
        )
        // 删除刻意不给 AI：这是个不可逆方向的操作，留在网页上由人点
        assertFalse(names.any { it.contains("delete") || it.contains("remove") })
        for (tool in KnowledgeTools.knowledgeTools) {
            val fn = tool.jsonObject["function"]!!.jsonObject
            assertTrue(fn["description"]!!.jsonPrimitive.content.length > 20, "描述太短模型不会用")
            val params = fn["parameters"]!!.jsonObject
            assertEquals("object", params["type"]!!.jsonPrimitive.content)
            // 每个参数都要有说明，否则模型只能猜
            params["properties"]!!.jsonObject.forEach { (key, spec) ->
                assertNotNull(spec.jsonObject["description"], "$key 缺 description")
            }
        }
    }

    // ===== 查找 / 读取 =====

    @Test
    fun `search puts tag matches ahead of body mentions`() {
        create("链式法则", "复合函数求导时把各层导数相乘", listOf("微积分"))
        create("换元积分法", "正文里顺便提一句微积分、微积分、微积分", emptyList())

        // 第二条正文里提了三次「微积分」，但第一条是标签命中 —— 标签优先必须压住次数
        val out = run("knowledge_search", buildJsonObject { put("query", "微积分") })
        assertTrue(out.contains("标签命中「微积分」"), out)
        val first = out.lines().first { it.startsWith("- k") }
        assertTrue(first.contains("链式法则"), "标签命中应当排第一：$out")

        // 标题命中（400）也该压在正文命中（200）之上
        val byTitle = run("knowledge_search", buildJsonObject { put("query", "链式法则") })
        val firstByTitle = byTitle.lines().first { it.startsWith("- k") }
        assertTrue(firstByTitle.contains("标题命中"), byTitle)
    }

    @Test
    fun `search on an empty library says so instead of returning nothing`() {
        assertTrue(run("knowledge_search", """{"query":"导数"}""").contains("没有匹配"))
        assertTrue(run("knowledge_search", """{"query":""}""").contains("还是空的"))
    }

    @Test
    fun `get returns the full body and the neighbours`() {
        // 原始字符串：公式里的反斜杠原样保留（普通字符串里 \f 会被当成分页符）
        val body = """## 定义
$$
f'(x)=\lim_{h\to 0}\frac{f(x+h)-f(x)}{h}
$$"""
        val a = create("导数", body, listOf("微积分"))
        val b = create("连续", "极限存在且等于函数值")
        run("knowledge_link", buildJsonObject {
            put("from", a)
            put("to", b)
            put("note", "可导必连续")
        })

        val out = run("knowledge_get", buildJsonObject { put("id", a) })
        // 正文里的 $$ 与中文都得原样带回去，模型改它才不至于把公式写坏
        assertTrue(out.contains("f'(x)=\\lim"), out)
        assertTrue(out.contains("--- 正文开始 ---"))
        // 版本号必须给，knowledge_update 要用
        assertTrue(out.contains("版本: 1"), out)
        assertTrue(out.contains("关联 1 条"), out)
        assertTrue(out.contains("可导必连续"), out)
        // 关联列表里要带对方标题，不然模型只知道有个 k 编号
        assertTrue(out.contains("连续"), out)
    }

    @Test
    fun `get on a missing id points at search instead of throwing`() {
        val out = run("knowledge_get", """{"id":"k999"}""")
        assertTrue(out.startsWith("knowledge_get: 找不到"), out)
    }

    // ===== 新建 =====

    @Test
    fun `create signs the note as the caller plus an ai marker`() {
        val id = create("洛必达法则", "0/0 与 ∞/∞ 型可直接求导相比")
        assertEquals("tester（AI）", KnowledgeStore.node(id)!!.author)
        assertEquals("tester（AI）", KnowledgeStore.node(id)!!.updatedBy)
    }

    @Test
    fun `create warns about a duplicate title but still creates it`() {
        create("泰勒展开")
        val out = run("knowledge_create", """{"title":"泰勒展开","body":"再说一遍"}""")
        assertTrue(out.contains("已创建"), out)
        // 提示而不是静默合并：合并两条不同的人写的东西不可逆，多一条人一眼能看见
        assertTrue(out.contains("库里还有同名/相近的条目"), out)
    }

    @Test
    fun `create rejects a missing title without throwing`() {
        val out = run("knowledge_create", """{"body":"只有正文"}""")
        assertTrue(out.startsWith("knowledge_create: 缺少 title"), out)
    }

    // ===== 修改 =====

    @Test
    fun `update only touches the fields that were passed`() {
        val id = create("积分", "原文正文", listOf("微积分"))
        val out = run("knowledge_update", """{"id":"$id","version":1,"tags":["数学","微积分"]}""")
        assertTrue(out.contains("已更新"), out)

        val node = KnowledgeStore.node(id)!!
        // 没传 body：正文必须原封不动 —— 模型"顺手"改标题时最容易把正文洗掉
        assertEquals("原文正文", node.body)
        assertEquals("积分", node.title)
        assertEquals(listOf("数学", "微积分"), node.tags)
        assertEquals(2L, node.version)
        assertEquals("tester（AI）", node.updatedBy)
    }

    @Test
    fun `update without a title keeps the old one and still bumps the version`() {
        val id = create("极限", "旧正文")
        val out = run("knowledge_update", """{"id":"$id","body":"新正文"}""")
        assertTrue(out.contains("已更新"), out)
        assertEquals("极限", KnowledgeStore.node(id)!!.title)
        assertEquals("新正文", KnowledgeStore.node(id)!!.body)
        assertEquals(2L, KnowledgeStore.node(id)!!.version)
    }

    @Test
    fun `update refuses to overwrite when someone else got there first`() {
        val id = create("导数", "最初")
        // 别人（网页）先改成版本 2
        KnowledgeStore.update(id, "李四", 1L, "导数", "李四改过", emptyList())

        val out = run("knowledge_update", """{"id":"$id","version":1,"body":"AI 的版本"}""")
        assertTrue(out.contains("冲突"), out)
        // 冲突时必须告诉模型"对方现在是什么"，否则它只能盲目重试
        assertTrue(out.contains("李四改过"), out)
        assertEquals("李四改过", KnowledgeStore.node(id)!!.body)
    }

    @Test
    fun `update on a trashed note tells the model to restore it first`() {
        val id = create("待删", "内容")
        KnowledgeStore.remove(id, "tester", 1L)
        val out = run("knowledge_update", """{"id":"$id","body":"改"}""")
        assertTrue(out.contains("回收站"), out)
    }

    @Test
    fun `update with no fields is rejected instead of bumping the version`() {
        val id = create("空改", "内容")
        val out = run("knowledge_update", """{"id":"$id"}""")
        assertTrue(out.contains("没有传任何要改的字段"), out)
        assertEquals(1L, KnowledgeStore.node(id)!!.version)
    }

    // ===== 连接 / 标签 =====

    @Test
    fun `link creates one undirected edge and reports a repeat as a failure`() {
        val a = create("A")
        val b = create("B")
        val out = run("knowledge_link", """{"from":"$a","to":"$b","note":"相关"}""")
        assertTrue(out.contains("已连接"), out)

        val again = run("knowledge_link", """{"from":"$b","to":"$a"}""")
        assertTrue(again.startsWith("knowledge_link: 失败"), again)

        val self = run("knowledge_link", """{"from":"$a","to":"$a"}""")
        assertTrue(self.startsWith("knowledge_link: 失败"), self)

        assertEquals(1, KnowledgeStore.snapshot(0L).edges.size)
    }

    @Test
    fun `tags lists what the library already uses`() {
        assertTrue(run("knowledge_tags", "{}").contains("还没有任何标签"))
        create("A", "", listOf("微积分", "数学"))
        create("B", "", listOf("微积分"))
        val out = run("knowledge_tags", "{}")
        assertTrue(out.contains("- 微积分 (2)"), out)
        assertTrue(out.contains("- 数学 (1)"), out)
    }

    // ===== 兜底 =====

    @Test
    fun `malformed arguments fail as text, never as an exception`() {
        // 模型偶尔会把 arguments 发成空串或半截 JSON：工具结果要能把话说完，
        // 抛出去整轮请求就断了，模型连"参数错了"都看不到
        assertTrue(run("knowledge_search", "").startsWith("knowledge_search:"))
        assertTrue(run("knowledge_link", "{oops").startsWith("knowledge_link:"))
        assertTrue(run("knowledge_get", "null").startsWith("knowledge_get: 找不到"))
    }

    @Test
    fun `unknown tool names are reported back`() {
        assertEquals("unknown tool: nope", run("nope", "{}"))
    }

    // ===== 署名与回收站 =====

    @Test
    fun `notes written by the ai stay visible and recoverable for their author`() {
        // 署名是「tester（AI）」而不是「tester」：按等号判的话，
        // AI 代你写的东西一进回收站你就再也看不见、也恢复不了
        assertTrue(KnowledgeStore.authorMatches("tester（AI）", "tester"))
        assertFalse(KnowledgeStore.authorMatches("tester（AI）", "李四"))

        val id = create("AI 代写", "内容")
        KnowledgeStore.remove(id, "tester", 1L)
        assertTrue(KnowledgeStore.trash("tester", isControl = false).any { it.id == id })
        assertTrue(KnowledgeStore.trash("李四", isControl = false).none { it.id == id })

        val restored = KnowledgeStore.restore(id, "tester", isControl = false)
        assertTrue(restored is KnowledgeStore.Op.Ok, "作者应当能恢复 AI 代写的条目")
        assertNotNull(KnowledgeStore.node(id))
        assertNull(KnowledgeStore.node(id)!!.deleted)
    }

    // ===== knowledge_check_tikz =====

    @Test
    fun `check tikz reports a broken component name`() {
        val out = run("knowledge_check_tikz", buildJsonObject {
            put("code", "\\begin{circuitikz}\n\\draw (0,0) to[A] (2,0);\n\\end{circuitikz}")
        })
        assertTrue(out.contains("查出 1 处问题"), out)
        assertTrue(out.contains("ammeter"), out)
    }

    @Test
    fun `check tikz passes clean code`() {
        val out = run("knowledge_check_tikz", buildJsonObject {
            put(
                "code",
                "```tikz\n\\begin{tikzpicture}\n\\draw (0,0) -- (1,0);\n\\end{tikzpicture}\n```"
            )
        })
        assertTrue(out.contains("没查出问题"), out)
    }

    @Test
    fun `check tikz needs code`() {
        val out = run("knowledge_check_tikz", buildJsonObject { })
        assertTrue(out.contains("缺少 code"), out)
    }

    @Test
    fun `check tikz is wired into the tool list`() {
        val names = KnowledgeTools.knowledgeTools.map {
            (it as JsonObject)["function"]!!.jsonObject["name"]!!.jsonPrimitive.content
        }
        assertTrue(names.contains("knowledge_check_tikz"), names.toString())
    }
}