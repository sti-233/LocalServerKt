package localserver.module

import localserver.store.KnowledgeStore
import localserver.store.KnowledgeStore.Op
import localserver.types.KnowledgeEdge
import localserver.types.KnowledgeNode

import kotlinx.serialization.json.*
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * 知识网络给 AI 用的工具（tool calls）。
 *
 * 为什么单独一个文件：[Ai.kt](Ai.kt) 已经一千五百行，工具定义与执行再塞进去就没人读得动了。
 * 这里只做两件事 —— **声明工具**（[knowledgeTools]）与 **执行工具**（[runKnowledgeTool]），
 * 业务规则一律调 [KnowledgeStore]，与网页端点走同一套校验、同一把乐观锁。
 *
 * ## 为什么每次都广播
 * 网页端同步靠 WS 的 `changed` 信号 + `since=rev` 拉增量。AI 改完不广播，开着知识页的
 * 人就一直看着旧内容，还以为自己没保存。所以每个写操作成功后都调
 * [Knowledge.notifyChanged]，与 HTTP 端点里的广播是同一个出口。
 *
 * ## 作者署名
 * 写操作的 `author` 是 [`actor` + [KnowledgeStore.AI_AUTHOR_SUFFIX]][KnowledgeStore.aiAuthor]，
 * 页面上就能一眼看出这条是 AI 代写的。回收站与"作者可恢复"的判断已同步放宽
 * （[KnowledgeStore.authorMatches]），所以 AI 帮你写的东西你自己能恢复。
 *
 * ## 删除不在能力范围内
 * 用户明确只给了「查找 / 读取 / 添加 / 修改 / 连接」。删除是不可逆方向的操作，
 * 让模型顺手"清理"一下就够人找半天回收站了 —— 这件事留在网页上由人点。
 */
object KnowledgeTools {

    /** 工具定义，拼进请求的 `tools` 数组 */
    val knowledgeTools: JsonArray = buildJsonArray {
        add(fn(
            name = "knowledge_search",
            description = "搜索知识网络（本服务器的知识点库，所有人共享、可编辑）。" +
                "**标签优先**：标签里命中的条目永远排在正文里提了一句的前面。" +
                "找已有知识点、确认某条是否已经写过、动手创建前查重，都用它",
            props = mapOf(
                "query" to str("搜索词。空字符串返回最近更新的条目"),
                "limit" to int("返回条数，缺省 8，上限 30")
            ),
            required = listOf("query")
        ))
        add(fn(
            name = "knowledge_get",
            description = "读取一条知识点的完整正文，并列出与它相连的其他知识点。" +
                "修改前必须先用它拿到 body 与 version —— body 漏了就等于把那部分删掉了",
            props = mapOf("id" to str("知识点 id，形如 k12（从 knowledge_search 的结果里取）")),
            required = listOf("id")
        ))
        add(fn(
            name = "knowledge_create",
            description = "在知识网络里新建一条知识点。" +
                "创建前先 knowledge_search 查重，重复建两条同名知识点对后来的人只是噪音",
            props = mapOf(
                "title" to str("标题，不超过 ${KnowledgeStore.MAX_TITLE} 字，必填"),
                "body" to str("正文，Markdown + LaTeX（写法见系统提示里的格式要求），不超过 ${KnowledgeStore.MAX_BODY} 字"),
                "tags" to strList("标签，最多 ${KnowledgeStore.MAX_TAGS} 个、每个不超过 ${KnowledgeStore.MAX_TAG_LENGTH} 字；优先复用库里已有的标签")
            ),
            required = listOf("title")
        ))
        add(fn(
            name = "knowledge_update",
            description = "修改一条已有知识点。**只改传了的字段**：不传 body 就不会动正文。" +
                "改之前先 knowledge_get 拿 version 并一起传回来，别人在这期间改过就会报冲突而不是覆盖",
            props = mapOf(
                "id" to str("知识点 id"),
                "version" to int("改动基于的版本号（knowledge_get 返回的 version）。不传则按当前版本改，等同「谁最后写谁生效」"),
                "title" to str("新标题，不传则不变"),
                "body" to str("新正文，不传则不变"),
                "tags" to strList("新标签列表，不传则不变。传 [] 表示清空标签")
            ),
            required = listOf("id")
        ))
        add(fn(
            name = "knowledge_link",
            description = "把两条知识点连起来（无向边，同一对只会有一条）。这条连线会画进图谱里，" +
                "note 用来写清「为什么相关」",
            props = mapOf(
                "from" to str("一个知识点的 id"),
                "to" to str("另一个知识点的 id"),
                "note" to str("关系说明，可选，不超过 ${KnowledgeStore.MAX_NOTE} 字，例如「是它的特例」")
            ),
            required = listOf("from", "to")
        ))
        add(fn(
            name = "knowledge_tags",
            description = "列出知识库里现有的标签与各自的条目数。" +
                "给新条目选标签前先看一眼，避免同一个概念被写成「微积分」「高等数学」「calc」三个标签",
            props = emptyMap(),
            required = emptyList()
        ))
        add(fn(
            name = "knowledge_check_tikz",
            description = "检查一段 TikZ / circuitikz 代码能不能通过编译，**画完图就调它**。" +
                "它不走真编译（那要十几秒），查的是实测下来最容易出错的几类：元件名不存在（`to[A]`）、" +
                "库没声明（用了 calc/positioning/装饰/形状）、形状要库、分号漏写、环境没配对、" +
                "正文里写 \\usepackage。返回空表示没查出问题（不等于一定编译通过）",
            props = mapOf(
                "code" to str(
                    "要检查的代码：可以只贴 `\\begin{tikzpicture}…\\end{tikzpicture}` 这一段，" +
                        "也可以贴带 ```tikz 围栏的完整块。正文里的其它内容会被忽略"
                )
            ),
            required = listOf("code")
        ))
    }

    /**
     * 执行一个知识工具，返回**纯文本**结果。
     *
     * 失败一律返回以「knowledge_xxx: 」开头的说明而不是抛异常：工具结果是要喂回模型的，
     * 抛出去整轮请求就断了，模型也就没机会改参数重试。
     */
    fun runKnowledgeTool(name: String, argsJson: String, actor: String, isControl: Boolean): String {
        val args = parseArgs(argsJson)
        return when (name) {
            "knowledge_search" -> search(args)
            "knowledge_get" -> get(args, isControl)
            "knowledge_create" -> create(args, actor)
            "knowledge_update" -> update(args, actor)
            "knowledge_link" -> link(args, actor)
            "knowledge_tags" -> tags()
            "knowledge_check_tikz" -> checkTikz(args)
            else -> "unknown tool: $name"
        }
    }

    // ===== 各工具 =====

    private fun search(args: JsonObject): String {
        val q = args.str("query")
        val limit = (args.int("limit") ?: 8).coerceIn(1, 30)
        val hits = KnowledgeStore.search(q, limit)
        if (hits.isEmpty()) {
            return if (q.isBlank()) "knowledge_search: 知识库还是空的"
            else "knowledge_search: 没有匹配「$q」的条目。可以换关键词，或直接 knowledge_create 新建一条"
        }
        return buildString {
            appendLine("knowledge_search: 「$q」命中 ${hits.size} 条（标签优先）")
            for (hit in hits) {
                val n = hit.node
                val why = when (hit.match) {
                    "tag" -> "标签命中「${hit.tag}」"
                    "title" -> "标题命中"
                    "body" -> "正文命中"
                    else -> "最近更新"
                }
                appendLine("- ${n.id} | ${n.title} | $why | 标签: ${tagText(n)} | 版本 ${n.version}")
                val ex = KnowledgeStore.excerpt(n.body)
                if (ex.isNotEmpty()) appendLine("  摘要: $ex")
            }
        }.trim()
    }

    private fun get(args: JsonObject, isControl: Boolean): String {
        val id = args.str("id")
        val node = KnowledgeStore.node(id)
            ?: return "knowledge_get: 找不到知识点 $id（可能已被删除，用 knowledge_search 重新找）"
        // 回收站里的条目对普通用户是不存在的；control 例外（他要能核对"是不是被谁删了"）
        if (!node.isAlive && !isControl) {
            return "knowledge_get: $id 已被 ${node.deleted?.by.orEmpty()} 删除（在回收站里），" +
                "需要恢复请到知识页面的回收站操作"
        }
        val trashed = if (node.isAlive) "" else "（在回收站里，${node.deleted?.by.orEmpty()} 于 ${stamp(node.deleted?.at ?: 0L)} 删除）"
        val related = relatedOf(node.id)
        return buildString {
            appendLine("knowledge_get: ${node.id}")
            appendLine("标题: ${node.title}$trashed")
            appendLine("标签: ${tagText(node)}")
            appendLine("版本: ${node.version}（knowledge_update 要原样传回来）")
            appendLine("作者: ${node.author} | 最后修改: ${node.updatedBy.ifEmpty { node.author }} ${stamp(node.updatedAt)}")
            appendLine("--- 正文开始 ---")
            appendLine(node.body.ifEmpty { "（这条还没有正文）" })
            appendLine("--- 正文结束 ---")
            if (related.isEmpty()) {
                appendLine("关联: 无（可以用 knowledge_link 连上相关知识点）")
            } else {
                appendLine("关联 ${related.size} 条:")
                related.forEach { (edge, other) ->
                    append(" - ${other.id} | ${other.title}")
                    if (edge.note.isNotEmpty()) append(" | ${edge.note}")
                    appendLine()
                }
            }
        }.trim()
    }

    private fun create(args: JsonObject, actor: String): String {
        val title = args.str("title")
        if (title.isBlank()) return "knowledge_create: 缺少 title"
        val op = KnowledgeStore.create(
            author = KnowledgeStore.aiAuthor(actor),
            title = title,
            body = args.str("body"),
            tags = args.strList("tags")
        )
        return when (op) {
            is Op.Ok -> {
                Knowledge.notifyChanged("node", listOf(op.value.id), KnowledgeStore.aiAuthor(actor), op.value.rev)
                buildString {
                    appendLine("knowledge_create: 已创建 ${op.value.id}「${op.value.title}」")
                    appendLine("标签: ${tagText(op.value)} | 版本 ${op.value.version}")
                    val similar = similarTitles(op.value)
                    if (similar.isNotEmpty()) {
                        appendLine("注意：库里还有同名/相近的条目，确认不是重复：" + similar.joinToString("；"))
                    }
                }.trim()
            }
            is Op.Err -> "knowledge_create: 失败（${op.code}）${op.message}"
        }
    }

    private fun update(args: JsonObject, actor: String): String {
        val id = args.str("id")
        val current = KnowledgeStore.node(id)
            ?: return "knowledge_update: 找不到知识点 $id"
        if (!current.isAlive) return "knowledge_update: $id 已在回收站里，先到网页上恢复再改"
        // 没传 version 就拿当前的：模型不必维护版本号，代价是省略时退化成"最后写者生效"
        val version = args.long("version") ?: current.version
        val title = args.optStr("title")
        val body = args.optStr("body")
        val tags = args.optStrList("tags")
        if (title == null && body == null && tags == null) {
            return "knowledge_update: 没有传任何要改的字段（title/body/tags 至少给一个）"
        }
        val op = KnowledgeStore.patch(
            id = id,
            actor = KnowledgeStore.aiAuthor(actor),
            version = version,
            title = title,
            body = body,
            tags = tags
        )
        return when (op) {
            is Op.Ok -> {
                Knowledge.notifyChanged("node", listOf(op.value.id), KnowledgeStore.aiAuthor(actor), op.value.rev)
                buildString {
                    appendLine("knowledge_update: 已更新 ${op.value.id}「${op.value.title}」→ 版本 ${op.value.version}")
                    val changed = ArrayList<String>()
                    if (title != null) changed += "标题"
                    if (body != null) changed += "正文（${op.value.body.length} 字）"
                    if (tags != null) changed += "标签"
                    appendLine("改动: ${changed.joinToString("、")}")
                    appendLine("标签: ${tagText(op.value)}")
                }.trim()
            }
            is Op.Err -> when (op.code) {
                "conflict" -> buildString {
                    appendLine("knowledge_update: 冲突 —— 这条在你读取之后被别人改过，没有覆盖。")
                    val c = op.current
                    if (c != null) {
                        appendLine("对方版现在: 版本 ${c.version}，标题「${c.title}」，最后修改 ${c.updatedBy} ${stamp(c.updatedAt)}")
                        appendLine("正文: ${KnowledgeStore.excerpt(c.body, 300)}")
                    }
                    append("请 knowledge_get 重新读取，把想改的部分重做一遍")
                }.trim()
                else -> "knowledge_update: 失败（${op.code}）${op.message}"
            }
        }
    }

    private fun link(args: JsonObject, actor: String): String {
        val from = args.str("from").ifBlank { return "knowledge_link: 缺少 from" }
        val to = args.str("to").ifBlank { return "knowledge_link: 缺少 to" }
        val op = KnowledgeStore.link(from, to, args.str("note"), KnowledgeStore.aiAuthor(actor))
        return when (op) {
            is Op.Ok -> {
                Knowledge.notifyChanged("edge", listOf(op.value.id), KnowledgeStore.aiAuthor(actor), op.value.rev)
                val a = KnowledgeStore.node(op.value.from)
                val b = KnowledgeStore.node(op.value.to)
                "knowledge_link: 已连接「${a?.title ?: op.value.from}」—「${b?.title ?: op.value.to}」" +
                    (if (op.value.note.isNotEmpty()) "（${op.value.note}）" else "")
            }
            is Op.Err -> "knowledge_link: 失败（${op.code}）${op.message}"
        }
    }

    private fun tags(): String {
        val all = KnowledgeStore.tags()
        if (all.isEmpty()) return "knowledge_tags: 还没有任何标签"
        return buildString {
            appendLine("knowledge_tags: 共 ${all.size} 个标签（按条目数降序，最多列 60 个）")
            all.take(60).forEach { appendLine("- ${it.name} (${it.count})") }
        }.trim()
    }

    /**
     * 静态预检一段 TikZ 代码。
     *
     * 结果里**只有问题，没有问题也明说**：模型看到空白输出容易以为工具没跑，
     * 于是把同样的错再犯一遍。
     */
    private fun checkTikz(args: JsonObject): String {
        val code = args.optStr("code")
        if (code.isNullOrBlank()) {
            return "knowledge_check_tikz: 缺少 code（贴要检查的 TikZ 代码，可以只贴 `\\begin{tikzpicture}…\\end{tikzpicture}`）"
        }
        val findings = TikzLint.check(code)
        if (findings.isEmpty()) {
            return "knowledge_check_tikz: 没查出问题。\n" +
                "（这是静态检查，覆盖的是元件名、库声明、形状、分号、环境配对这几类常见错，" +
                "不保证一定编译通过；出图后仍要人看效果）"
        }
        return buildString {
            appendLine("knowledge_check_tikz: 查出 ${findings.size} 处问题")
            findings.forEach { appendLine("- $it") }
            append("改完再查一遍。")
        }.trim()
    }

    // ===== 小工具 =====

    /**
     * 创建后回头找有没有同名条目。
     *
     * 只在**已经建成之后**才提示，而不是事前静默合并：合并两条不同的人写的东西
     * 是不可逆的，而"多了一条"人一眼就能看见并删掉。
     */
    private fun similarTitles(created: KnowledgeNode): List<String> =
        KnowledgeStore.search(created.title, 6)
            .filter { it.node.id != created.id && it.node.title.trim() == created.title.trim() }
            .map { it.node.id + "「" + it.node.title + "」" }

    private fun relatedOf(id: String): List<Pair<KnowledgeEdge, KnowledgeNode>> {
        val out = ArrayList<Pair<KnowledgeEdge, KnowledgeNode>>()
        for (edge in KnowledgeStore.snapshot(0L).edges) {
            if (edge.from != id && edge.to != id) continue
            val other = KnowledgeStore.node(if (edge.from == id) edge.to else edge.from) ?: continue
            if (!other.isAlive) continue
            out += edge to other
        }
        return out
    }

    private fun tagText(n: KnowledgeNode): String =
        if (n.tags.isEmpty()) "无" else n.tags.joinToString("、")

    /**
     * 存档里的时刻是毫秒时间戳，直接念给模型听只是一串数字；
     * 换成「2026-12-05 19:40」它才能和对话里的时间对上。
     */
    private fun stamp(ms: Long): String {
        if (ms <= 0L) return "（未知）"
        val fmt = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")
        return Instant.ofEpochMilli(ms).atZone(ZoneId.of("Asia/Shanghai")).format(fmt)
    }

    private fun parseArgs(raw: String): JsonObject =
        runCatching { Json.parseToJsonElement(raw) as? JsonObject }.getOrNull() ?: buildJsonObject {}

    private fun JsonObject.str(key: String): String =
        (this[key] as? JsonPrimitive)?.contentOrNull.orEmpty().trim()

    private fun JsonObject.optStr(key: String): String? {
        val el = this[key] ?: return null
        if (el is JsonNull) return null
        return (el as? JsonPrimitive)?.contentOrNull
    }

    private fun JsonObject.int(key: String): Int? =
        (this[key] as? JsonPrimitive)?.intOrNull

    private fun JsonObject.long(key: String): Long? =
        (this[key] as? JsonPrimitive)?.longOrNull

    private fun JsonObject.strList(key: String): List<String> = optStrList(key) ?: emptyList()

    private fun JsonObject.optStrList(key: String): List<String>? {
        val arr = this[key] as? JsonArray ?: return null
        return arr.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf(String::isNotEmpty) }
    }

    // ===== 工具声明的拼装 =====

    private fun fn(
        name: String,
        description: String,
        props: Map<String, JsonObject>,
        required: List<String>
    ): JsonObject = buildJsonObject {
        put("type", "function")
        put("function", buildJsonObject {
            put("name", name)
            put("description", description)
            put("parameters", buildJsonObject {
                put("type", "object")
                put("properties", JsonObject(props))
                if (required.isNotEmpty()) {
                    put("required", JsonArray(required.map { JsonPrimitive(it) }))
                }
            })
        })
    }

    private fun str(description: String): JsonObject = buildJsonObject {
        put("type", "string")
        put("description", description)
    }

    private fun int(description: String): JsonObject = buildJsonObject {
        put("type", "integer")
        put("description", description)
    }

    private fun strList(description: String): JsonObject = buildJsonObject {
        put("type", "array")
        put("description", description)
        put("items", buildJsonObject { put("type", "string") })
    }
}
