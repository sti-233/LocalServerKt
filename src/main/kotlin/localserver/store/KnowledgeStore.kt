package localserver.store

import localserver.types.KnowledgeEdge
import localserver.types.KnowledgeGraph
import localserver.types.KnowledgeNode
import localserver.types.KnowledgeRemoval
import localserver.types.KnowledgeTombstone
import localserver.utils.Logger
import localserver.utils.Util

import kotlinx.serialization.json.Json
import java.io.File
import java.util.Locale

/**
 * 知识网络的内存 + 单文件存储。
 *
 * 为什么不用数据库：这个服务的全部状态都是"工作目录下一个 JSON 文件 + 内存里一份"
 * （见 [localserver.store.MuteStore] / [localserver.module.Prefs]），规模是几十个人、
 * 几千条知识点，一次全量重写也就一两 MB。上 SQLite 会多一个依赖、多一套迁移，
 * 换不来任何实际收益；真到几万条再谈。
 *
 * 落盘结构见 [KnowledgeGraph]。这里只关心三件事：
 * 1. **乐观锁**：每条知识点带 `version`，保存时回传，对不上就冲突而不是静默覆盖。
 * 2. **软删除**：删除只是打 `deleted` 标记，内容原样留着，作者 30 天内可恢复。
 * 3. **增量同步**：全库一个单调递增的 `rev`，任何变更都 +1；客户端拿 `since=上次的 rev`
 *    就能只取变化的那部分。物理删除（换标签、彻底删）没法靠"查不到"表达，所以另记
 *    `removedNodes` / `removedEdges` 两个环形表，被挤掉的记录会把 `deltaFloor` 抬上去。
 *
 * 所有公开方法都是 `@Synchronized` 且**返回 [Op] 而不是抛异常**：调用方是 HTTP 路由，
 * 需要的正是"哪个字段不合法"这种信息，用来映射状态码；抛异常会让每个分支都套 try。
 */
object KnowledgeStore {

    const val DIR = "cache/knowledge"
    const val FILE = "graph.json"

    // ===== 校验上限（服务端唯一权威，前端只做提前提示）=====

    const val MAX_TITLE = 120
    const val MAX_BODY = 20_000
    const val MAX_TAGS = 12
    const val MAX_TAG_LENGTH = 24
    const val MAX_NOTE = 200
    const val MAX_NODES = 20_000
    const val MAX_EDGES = 60_000

    /** 落盘上限：正常几千条只有 1~2MB，超过 16MB 一定是出了 bug，宁可拒绝也不写坏盘 */
    const val MAX_FILE_BYTES = 16 * 1024 * 1024

    /** 回收站可自助恢复的窗口 */
    const val RESTORE_DAYS = 30L

    /** 列表/摘要里的正文截断长度 */
    const val EXCERPT_LENGTH = 120

    /** 每个 removals 表最多留多少条；被挤掉的把 [KnowledgeGraph.deltaFloor] 抬走 */
    private const val REMOVAL_KEEP = 500

    /** id 形状：`k123` / `e45`。所有从外部进来的 id 都先过这个，别让它变成奇怪的键 */
    private val ID_REGEX = Regex("^[ke]\\d{1,12}$")

    // ===== 作者名 =====

    /**
     * AI 写入时在作者名后面加的标记。
     *
     * 不另开一个 `author` 之外的字段（`byAi: Boolean`）：那要给存档加字段、给前端加显示分支、
     * 给每条已有数据补默认值。名字本身就是给人看的，把它写成 `张三（AI）`，
     * 页面上的「创建 / 最后修改」、回收站、搜索结果全都不用改一行。
     *
     * 代价是**按名字判归属的地方要同时认这两种写法**（[authorMatches]），
     * 否则 AI 帮你写的条目你自己恢复不了。
     */
    const val AI_AUTHOR_SUFFIX = "（AI）"

    /** AI 代写的署名：`张三` → `张三（AI）` */
    fun aiAuthor(actor: String): String = actor + AI_AUTHOR_SUFFIX

    /** [author] 这条署名算不算 [actor] 的。人和 AI 代写的都算 */
    fun authorMatches(author: String, actor: String): Boolean =
        author == actor || author == aiAuthor(actor)

    // ===== 结果类型 =====

    /** 一次操作的结果。业务失败走 [Err]（带机器可读的 [Err.code]），调用方据此回状态码 */
    sealed class Op<out T> {
        class Ok<T>(val value: T) : Op<T>()

        /**
         * @param code `bad_request` / `conflict` / `gone` / `not_found` / `forbidden` / `caps_exceeded`
         * @param current 冲突或已删除时，把**对方现在的样子**带回去，前端才能给「覆盖 / 另存」
         *                两个选项；不带就只剩"保存失败"四个字
         */
        class Err(
            val code: String,
            val message: String,
            val current: KnowledgeNode? = null
        ) : Op<Nothing>()
    }

    /**
     * 搜索命中。
     *
     * [match] 是给前端分组用的粗粒度标签（`tag`/`title`/`body`/`recent`）；
     * [score] 是同一档内的细分（标签完全相等 / 前缀 / 包含），排序靠它，
     * 不靠 `match` —— 否则"标签完全等于导数"和"标签包含导数"会被当成同分，
     * 谁排前面取决于 HashMap 的遍历顺序。
     */
    class SearchHit(
        val node: KnowledgeNode,
        val match: String,
        val score: Int,
        val tag: String? = null
    )

    /** 标签与它的使用次数 */
    class TagCount(val name: String, val count: Int)

    /**
     * 一次同步的结果。
     *
     * [full] 为 true 表示给的是**全量**（首次打开、`since` 比服务端还新说明服务端被重置过、
     * 或者早于 [deltaFloor]）；false 时只有 `rev > since` 的条目，外加被彻底删掉的 id。
     */
    class Snapshot(
        val rev: Long,
        val full: Boolean,
        val nodes: List<KnowledgeNode>,
        val edges: List<KnowledgeEdge>,
        val removedNodes: List<String>,
        val removedEdges: List<String>
    )

    // ===== 落盘 =====

    /** 测试替换目录用；生产恒为 null，走 [DIR] */
    @Volatile
    private var testDir: File? = null

    @Volatile
    private var cache: KnowledgeGraph? = null

    private val json: Json = Util.prettyJson

    private fun dir(): File = testDir ?: File(DIR)

    private fun file(): File = File(dir(), FILE)

    /** 测试用：换目录并丢掉内存副本。传 null 恢复正常目录 */
    @Synchronized
    internal fun useDirForTest(dir: File?) {
        testDir = dir
        cache = null
    }

    /** 当前数据库版本号（全库单调递增）。没有知识点时是 0 */
    @Synchronized
    fun currentRev(): Long = graph().rev

    /**
     * 读盘（带缓存）。
     *
     * 坏文件**不覆盖、不丢弃**：改名成 `graph.json.bad.<时间戳>` 留档，然后从空图开始。
     * 直接 `writeText` 一份空的会让人以为"知识库被清空了"，而原件其实只差一次手工修复。
     */
    private fun graph(): KnowledgeGraph {
        cache?.let { return it }
        val f = file()
        val loaded = if (!f.isFile) {
            KnowledgeGraph()
        } else {
            try {
                json.decodeFromString<KnowledgeGraph>(f.readText().trimStart('\uFEFF'))
            } catch (e: Exception) {
                val backup = File(f.parentFile, "${f.name}.bad.${System.currentTimeMillis()}")
                val moved = runCatching { f.renameTo(backup) }.getOrNull() ?: false
                Logger.error(
                    "KnowledgeStore: cannot parse ${f.path} (${e.message}); " +
                        if (moved) "backed up to ${backup.name}, starting empty"
                        else "backup failed, starting empty (original left untouched)"
                )
                KnowledgeGraph()
            }
        }
        cache = loaded
        return loaded
    }

    /** 写盘并更新内存副本。写失败返回 false，调用方把这次变更当成没发生（内存不推进） */
    private fun save(g: KnowledgeGraph): Boolean {
        val text = json.encodeToString(g)
        val bytes = text.toByteArray(Charsets.UTF_8).size
        if (bytes > MAX_FILE_BYTES) {
            Logger.error("KnowledgeStore: refuse to save ${bytes} bytes > $MAX_FILE_BYTES")
            return false
        }
        return try {
            dir().mkdirs()
            Util.writeAtomic(file(), text)
            cache = g
            true
        } catch (e: Exception) {
            Logger.error("KnowledgeStore: failed to save graph: ${e.message}")
            false
        }
    }

    /** 每次成功变更的 rev 推进。返回新 rev */
    private fun bump(g: KnowledgeGraph): Long = g.rev + 1

    // ===== 校验 =====

    private fun isAliveId(id: String?): Boolean = id != null && ID_REGEX.matches(id)

    /** 标题：去控制字符、把换行与连续空白压成一个空格，再 trim */
    private fun normalizeTitle(raw: String): String =
        raw.filterNot { it.isISOControl() && it != '\n' && it != '\t' }
            .replace(Regex("\\s+"), " ")
            .trim()

    private fun normalizeBody(raw: String): String = raw.trim()

    /**
     * 标签规范化：trim → 去控制字符与路径分隔符 → 去空 → 大小写不敏感去重（保留首次出现的写法）。
     *
     * 不合法时返回 null（而不是悄悄截断）：一个 25 个字的标签明显是粘贴错了，
     * 悄悄砍到 24 个字会让人以为自己打对了。
     */
    private fun normalizeTags(raw: List<String>): List<String>? {
        val out = ArrayList<String>()
        val seen = HashSet<String>()
        for (item in raw) {
            val tag = item.trim()
                .filterNot { it.isISOControl() || it == '/' || it == '\\' }
                .trim()
            if (tag.isEmpty()) continue
            if (tag.length > MAX_TAG_LENGTH) return null
            val key = tag.lowercase(Locale.ROOT)
            if (!seen.add(key)) continue
            out += tag
        }
        if (out.size > MAX_TAGS) return null
        return out
    }

    private fun normalizeNote(raw: String): String =
        raw.filterNot { it.isISOControl() && it != '\n' && it != '\t' }
            .trim()
            .take(MAX_NOTE)

    /** 一对端点归一化成"小的在前"，保证无向边的唯一性 */
    private fun pairKeyOf(a: String, b: String): String = if (a <= b) "$a|$b" else "$b|$a"

    // ===== 读 =====

    @Synchronized
    fun node(id: String?): KnowledgeNode? {
        if (!isAliveId(id)) return null
        return graph().nodes[id]
    }

    @Synchronized
    fun edge(id: String?): KnowledgeEdge? {
        if (!isAliveId(id)) return null
        return graph().edges[id]
    }

    @Synchronized
    fun snapshot(since: Long = 0L): Snapshot {
        val g = graph()
        val full = since <= 0L || since > g.rev || since < g.deltaFloor
        if (full) {
            return Snapshot(
                rev = g.rev,
                full = true,
                nodes = g.nodes.values.sortedBy { it.id },
                edges = g.edges.values.sortedBy { it.id },
                removedNodes = emptyList(),
                removedEdges = emptyList()
            )
        }
        return Snapshot(
            rev = g.rev,
            full = false,
            nodes = g.nodes.values.filter { it.rev > since }.sortedBy { it.id },
            edges = g.edges.values.filter { it.rev > since }.sortedBy { it.id },
            removedNodes = g.removedNodes.filter { it.rev > since }.map { it.id },
            removedEdges = g.removedEdges.filter { it.rev > since }.map { it.id }
        )
    }

    /** 回收站：作者看自己的，control 看全部。按删除时间倒序 */
    @Synchronized
    fun trash(actor: String, isControl: Boolean): List<KnowledgeNode> =
        graph().nodes.values
            // 用 authorMatches 而不是 ==：AI 代你写的那条署名是「你（AI）」，
            // 按等号判的话它一进回收站你就再也看不见、也恢复不了自己的东西
            .filter { !it.isAlive && (isControl || authorMatches(it.author, actor)) }
            .sortedByDescending { it.deleted?.at ?: 0L }

    @Synchronized
    fun tags(): List<TagCount> {
        val counts = HashMap<String, Int>()
        val display = HashMap<String, String>()
        for (node in graph().nodes.values) {
            if (!node.isAlive) continue
            for (tag in node.tags) {
                val key = tag.lowercase(Locale.ROOT)
                counts[key] = (counts[key] ?: 0) + 1
                if (!display.containsKey(key)) display[key] = tag
            }
        }
        return counts.entries
            .sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
            .map { TagCount(display[it.key] ?: it.key, it.value) }
    }

    /**
     * 全局搜索。**标签优先**是需求的核心，所以分数是分层的，不是加权求和：
     *
     * | 命中方式 | 分数 |
     * |---|---|
     * | 标签完全等于 q | 1000 |
     * | 标签以 q 开头 | 800 |
     * | 标签包含 q | 600 |
     * | 标题包含 q | 400 |
     * | 正文包含 q | 200 |
     *
     * 分层而不是加权，是为了让"标签里就有这个词"的条目**永远**压过"正文里提了一句"的条目 ——
     * 加权求和时一个长正文多命中几次就能反超，标签优先就形同虚设。
     */
    @Synchronized
    fun search(q: String, limit: Int = 30): List<SearchHit> {
        val per = limit.coerceIn(1, 100)
        val query = q.trim().lowercase(Locale.ROOT)
        val alive = graph().nodes.values.filter { it.isAlive }
        if (query.isEmpty()) {
            return alive.sortedWith(compareByDescending<KnowledgeNode> { it.updatedAt }.thenBy { it.id })
                .take(per)
                .map { SearchHit(it, "recent", 100) }
        }
        val hits = ArrayList<SearchHit>()
        for (node in alive) {
            // 只取最高档：同一条知识点既是标签命中又出现在正文里，也只算标签命中
            var best = 0
            var bestTag: String? = null
            for (tag in node.tags) {
                val t = tag.lowercase(Locale.ROOT)
                val score = when {
                    t == query -> 1000
                    t.startsWith(query) -> 800
                    t.contains(query) -> 600
                    else -> 0
                }
                if (score > best) {
                    best = score
                    bestTag = tag
                }
            }
            if (best == 0) {
                best = when {
                    node.title.lowercase(Locale.ROOT).contains(query) -> 400
                    node.body.lowercase(Locale.ROOT).contains(query) -> 200
                    else -> 0
                }
            }
            if (best == 0) continue
            hits += SearchHit(node, when {
                best >= 600 -> "tag"
                best == 400 -> "title"
                else -> "body"
            }, best, bestTag)
        }
        return hits.sortedWith(
            compareByDescending<SearchHit> { it.score }
                .thenByDescending { it.node.updatedAt }
                .thenBy { it.node.id }
        ).take(per)
    }

    /**
     * 正文摘要：去掉 markdown 记号、压掉空白，截断到 [limit] 字。
     *
     * 给列表与图谱用 —— 图上不需要几千字正文，全量快照带头条正文会让首屏慢一个量级。
     */
    fun excerpt(body: String, limit: Int = EXCERPT_LENGTH): String {
        var text = body
        text = text.replace(Regex("(?s)```.*?```"), " ")          // 代码块整段丢掉
        text = text.replace(Regex("`([^`]*)`"), "$1")             // 行内代码留内容
        text = text.replace(Regex("!\\[([^\\]]*)]\\([^)]*\\)"), "$1")
        text = text.replace(Regex("\\[([^\\]]*)]\\([^)]*\\)"), "$1") // 链接留文字
        text = text.replace(Regex("(?m)^\\s{0,3}#{1,6}\\s*"), "")  // 标题井号
        text = text.replace(Regex("(\\*\\*|__|~~|\\*|_)"), "")      // 强调记号
        text = text.replace(Regex("\\$\\$?"), "")                  // 公式定界符
        text = text.replace(Regex("\\s+"), " ").trim()
        if (text.length <= limit) return text
        return text.take(limit).trimEnd() + "…"
    }

    // ===== 写 =====

    @Synchronized
    fun create(author: String, title: String, body: String, tags: List<String>): Op<KnowledgeNode> {
        val g = graph()
        if (g.nodes.size >= MAX_NODES) {
            return Op.Err("caps_exceeded", "知识库已满（上限 $MAX_NODES 条），请先清理回收站")
        }
        val cleanTitle = normalizeTitle(title)
        if (cleanTitle.isEmpty()) return Op.Err("bad_request", "标题不能为空")
        if (cleanTitle.length > MAX_TITLE) return Op.Err("bad_request", "标题不能超过 $MAX_TITLE 个字")
        val cleanBody = normalizeBody(body)
        if (cleanBody.length > MAX_BODY) return Op.Err("bad_request", "正文不能超过 $MAX_BODY 个字")
        val cleanTags = normalizeTags(tags)
            ?: return Op.Err("bad_request", "标签最多 $MAX_TAGS 个，每个不超过 $MAX_TAG_LENGTH 个字")

        val now = System.currentTimeMillis()
        val rev = bump(g)
        val node = KnowledgeNode(
            id = "k${g.nextId}",
            title = cleanTitle,
            body = cleanBody,
            tags = cleanTags,
            author = author,
            createdAt = now,
            updatedAt = now,
            version = 1L,
            updatedBy = author,
            rev = rev
        )
        val next = g.copy(nextId = g.nextId + 1, rev = rev, nodes = g.nodes + (node.id to node))
        if (!save(next)) return Op.Err("bad_request", "保存失败，请稍后重试")
        return Op.Ok(node)
    }

    /**
     * 更新内容。**乐观锁**：`version` 与存档里的不一致就回 [Op.Err] 带 `conflict`，
     * 并把对方现在的样子放在 `current` 里 —— 前端要拿它显示"李四 3 分钟前改了什么"。
     *
     * 先判"是否已被删"再判版本：正在编辑的人最需要知道的是"这条没了"，
     * 而不是"版本号不对"（后者会让人以为改坏了文件、去刷新重试）。
     */
    @Synchronized
    fun update(
        id: String?,
        actor: String,
        version: Long,
        title: String,
        body: String,
        tags: List<String>
    ): Op<KnowledgeNode> {
        if (!isAliveId(id)) return Op.Err("bad_request", "缺少有效的知识点 id")
        val g = graph()
        val node = g.nodes[id!!] ?: return Op.Err("not_found", "知识点不存在")
        if (!node.isAlive) {
            return Op.Err("gone", "这条知识点已被 ${node.deleted?.by.orEmpty()} 删除", node)
        }
        if (node.version != version) {
            return Op.Err("conflict", "这条已被 ${node.updatedBy.ifEmpty { node.author }} 修改过", node)
        }
        val cleanTitle = normalizeTitle(title)
        if (cleanTitle.isEmpty()) return Op.Err("bad_request", "标题不能为空")
        if (cleanTitle.length > MAX_TITLE) return Op.Err("bad_request", "标题不能超过 $MAX_TITLE 个字")
        val cleanBody = normalizeBody(body)
        if (cleanBody.length > MAX_BODY) return Op.Err("bad_request", "正文不能超过 $MAX_BODY 个字")
        val cleanTags = normalizeTags(tags)
            ?: return Op.Err("bad_request", "标签最多 $MAX_TAGS 个，每个不超过 $MAX_TAG_LENGTH 个字")

        val now = System.currentTimeMillis()
        val rev = bump(g)
        val updated = node.copy(
            title = cleanTitle,
            body = cleanBody,
            tags = cleanTags,
            updatedAt = now,
            version = node.version + 1,
            updatedBy = actor,
            rev = rev
        )
        val next = g.copy(rev = rev, nodes = g.nodes + (updated.id to updated))
        if (!save(next)) return Op.Err("bad_request", "保存失败，请稍后重试")
        return Op.Ok(updated)
    }

    /**
     * 局部更新。传 `null` 的字段保持原样，只改真正传了的那些。
     *
     * 给 AI 用：模型改一条知识点时通常只想动一句正文或加一个标签，
     * 要求它把两万字正文原样重发一遍，只要漏一段就等于删掉了那一段。
     * 网页编辑器仍然走 [update] 的全量覆盖（人在眼前看着，改了什么心里有数）。
     *
     * `version` 仍传现在的版本号（乐观锁照旧生效）：AI 也要先读后写，不能盲目覆盖。
     */
    @Synchronized
    fun patch(
        id: String?,
        actor: String,
        version: Long,
        title: String? = null,
        body: String? = null,
        tags: List<String>? = null
    ): Op<KnowledgeNode> {
        if (!isAliveId(id)) return Op.Err("bad_request", "缺少有效的知识点 id")
        val node = graph().nodes[id!!] ?: return Op.Err("not_found", "知识点不存在")
        return update(
            id = id,
            actor = actor,
            version = version,
            title = title ?: node.title,
            body = body ?: node.body,
            tags = tags ?: node.tags
        )
    }

    /**
     * 软删除（进回收站）。
     *
     * 任何登录用户都能删：需求是"所有人都能编辑"，加一条"只有作者能删"会让别人
     * 发现错别字却只能干看着。代价是可能被误删/恶意删 —— 所以删除只是打标记，
     * 作者与 control 都能一键恢复，30 天内不丢任何内容。
     */
    @Synchronized
    fun remove(id: String?, actor: String, version: Long): Op<KnowledgeNode> {
        if (!isAliveId(id)) return Op.Err("bad_request", "缺少有效的知识点 id")
        val g = graph()
        val node = g.nodes[id!!] ?: return Op.Err("not_found", "知识点不存在")
        if (!node.isAlive) return Op.Err("gone", "这条已经在回收站里了", node)
        if (node.version != version) {
            return Op.Err("conflict", "这条已被 ${node.updatedBy.ifEmpty { node.author }} 修改过", node)
        }
        val rev = bump(g)
        val removed = node.copy(
            deleted = KnowledgeTombstone(actor, System.currentTimeMillis()),
            version = node.version + 1,
            rev = rev
        )
        // 与它相连的边**不动**：删掉再恢复时关系应该原样回来，为此在读取时按端点是否存活过滤
        val next = g.copy(rev = rev, nodes = g.nodes + (removed.id to removed))
        if (!save(next)) return Op.Err("bad_request", "保存失败，请稍后重试")
        return Op.Ok(removed)
    }

    /**
     * 从回收站恢复。
     *
     * 30 天的窗口只约束**作者自助恢复**：过期不等于数据没了，control 仍可恢复或彻底删。
     * 不做"过期自动清理"—— 自动删用户数据是这世上最没必要冒的险。
     */
    @Synchronized
    fun restore(id: String?, actor: String, isControl: Boolean): Op<KnowledgeNode> {
        if (!isAliveId(id)) return Op.Err("bad_request", "缺少有效的知识点 id")
        val g = graph()
        val node = g.nodes[id!!] ?: return Op.Err("not_found", "知识点不存在")
        if (node.isAlive) return Op.Err("bad_request", "这条没有被删除")
        if (!isControl && !authorMatches(node.author, actor)) {
            return Op.Err("forbidden", "只有作者或管理员能恢复")
        }
        val age = System.currentTimeMillis() - (node.deleted?.at ?: 0L)
        if (!isControl && age > RESTORE_DAYS * 24 * 3600 * 1000L) {
            return Op.Err("forbidden", "已超过 $RESTORE_DAYS 天，需要管理员恢复")
        }
        val rev = bump(g)
        val restored = node.copy(
            deleted = null,
            version = node.version + 1,
            updatedAt = System.currentTimeMillis(),
            updatedBy = actor,
            rev = rev
        )
        val next = g.copy(rev = rev, nodes = g.nodes + (restored.id to restored))
        if (!save(next)) return Op.Err("bad_request", "保存失败，请稍后重试")
        return Op.Ok(restored)
    }

    /**
     * 彻底删除（control，且只能删回收站里的）。
     *
     * 物理删除后 `nodes` 里就再也没有这条了，增量同步没法靠"查不到"区分"没变化"与"被删了"，
     * 所以记一条 [KnowledgeRemoval]。
     */
    @Synchronized
    fun purge(id: String?, isControl: Boolean): Op<String> {
        if (!isControl) return Op.Err("forbidden", "只有管理员能彻底删除")
        if (!isAliveId(id)) return Op.Err("bad_request", "缺少有效的知识点 id")
        val g = graph()
        val node = g.nodes[id!!] ?: return Op.Err("not_found", "知识点不存在")
        if (node.isAlive) return Op.Err("bad_request", "只能彻底删除回收站里的条目")
        val rev = bump(g)
        val restEdges = HashMap(g.edges)
        val removedEdges = ArrayList(g.removedEdges)
        for (edge in g.edges.values) {
            if (edge.from == node.id || edge.to == node.id) {
                restEdges.remove(edge.id)
                removedEdges += KnowledgeRemoval(rev, edge.id)
            }
        }
        val next = trimRemovals(
            g.copy(
                rev = rev,
                nodes = g.nodes - node.id,
                edges = restEdges,
                removedNodes = g.removedNodes + KnowledgeRemoval(rev, node.id),
                removedEdges = removedEdges
            )
        )
        if (!save(next)) return Op.Err("bad_request", "保存失败，请稍后重试")
        return Op.Ok(node.id)
    }

    /**
     * 连线。无向：`from`/`to` 归一化成小的在前，同一对知识点只会有一条边。
     *
     * 拒绝自环、重复对、以及任一端不在（或已进回收站）的情况 —— 悬空边会让图上
     * 出现一个连不到任何东西的线段，画出来像 bug。
     */
    @Synchronized
    fun link(from: String?, to: String?, note: String, author: String): Op<KnowledgeEdge> {
        if (!isAliveId(from) || !isAliveId(to)) return Op.Err("bad_request", "缺少有效的知识点 id")
        if (from == to) return Op.Err("bad_request", "不能把知识点连到自己")
        val g = graph()
        val a = g.nodes[from!!] ?: return Op.Err("not_found", "知识点不存在")
        val b = g.nodes[to!!] ?: return Op.Err("not_found", "知识点不存在")
        if (!a.isAlive || !b.isAlive) return Op.Err("bad_request", "已删除的知识点不能连线")
        val key = pairKeyOf(a.id, b.id)
        if (g.edges.values.any { pairKeyOf(it.from, it.to) == key }) {
            return Op.Err("bad_request", "这两个知识点已经连过了")
        }
        if (g.edges.size >= MAX_EDGES) {
            return Op.Err("caps_exceeded", "连线已达上限 $MAX_EDGES 条")
        }
        val rev = bump(g)
        val edge = KnowledgeEdge(
            id = "e${g.nextId}",
            from = minOf(a.id, b.id),
            to = maxOf(a.id, b.id),
            note = normalizeNote(note),
            author = author,
            createdAt = System.currentTimeMillis(),
            rev = rev
        )
        val next = g.copy(nextId = g.nextId + 1, rev = rev, edges = g.edges + (edge.id to edge))
        if (!save(next)) return Op.Err("bad_request", "保存失败，请稍后重试")
        return Op.Ok(edge)
    }

    /** 改连线上的关系说明。短文本、无版本号，按"最后写入的生效"处理 */
    @Synchronized
    fun updateEdge(id: String?, note: String, actor: String): Op<KnowledgeEdge> {
        if (!isAliveId(id)) return Op.Err("bad_request", "缺少有效的连线 id")
        val g = graph()
        val edge = g.edges[id!!] ?: return Op.Err("not_found", "连线不存在")
        val rev = bump(g)
        val updated = edge.copy(note = normalizeNote(note), rev = rev)
        val next = g.copy(rev = rev, edges = g.edges + (updated.id to updated))
        if (!save(next)) return Op.Err("bad_request", "保存失败，请稍后重试")
        return Op.Ok(updated)
    }

    /** 断线（物理删除，关系本身没有内容需要恢复），记进 removedEdges 供增量同步 */
    @Synchronized
    fun unlink(id: String?): Op<String> {
        if (!isAliveId(id)) return Op.Err("bad_request", "缺少有效的连线 id")
        val g = graph()
        val edge = g.edges[id!!] ?: return Op.Err("not_found", "连线不存在")
        val rev = bump(g)
        val next = trimRemovals(
            g.copy(
                rev = rev,
                edges = g.edges - edge.id,
                removedEdges = g.removedEdges + KnowledgeRemoval(rev, edge.id)
            )
        )
        if (!save(next)) return Op.Err("bad_request", "保存失败，请稍后重试")
        return Op.Ok(edge.id)
    }

    /**
     * 标签改名（control）。撞上已存在的标签时**合并去重**：只删掉旧标签，不会在某条
     * 知识点上留下两个一样的标签。
     *
     * 一次操作只推进一个 rev，但所有被改动的节点 version 都会 +1 —— 这正是
     * "version 管单条、rev 管全库"的用途差别。
     */
    @Synchronized
    fun renameTag(from: String, to: String, isControl: Boolean): Op<Int> {
        if (!isControl) return Op.Err("forbidden", "只有管理员能重命名标签")
        val oldTag = from.trim()
        val newTag = to.trim().filterNot { it.isISOControl() || it == '/' || it == '\\' }.trim()
        if (oldTag.isEmpty()) return Op.Err("bad_request", "缺少标签名")
        if (newTag.isEmpty()) return Op.Err("bad_request", "新标签名不能为空")
        if (newTag.length > MAX_TAG_LENGTH) return Op.Err("bad_request", "标签不能超过 $MAX_TAG_LENGTH 个字")
        return retag(oldTag, newTag)
    }

    /** 删掉一个标签（control）。与改名同样的合并规则，只是没有替换值（[to] 为 null） */
    @Synchronized
    fun removeTag(name: String, isControl: Boolean): Op<Int> {
        if (!isControl) return Op.Err("forbidden", "只有管理员能删除标签")
        val target = name.trim()
        if (target.isEmpty()) return Op.Err("bad_request", "缺少标签名")
        return retag(target, null)
    }

    /**
     * 改/删标签的共用实现。
     *
     * 只动**存活**的节点：回收站里的条目保持原样，恢复时标签也就跟着原样回来 ——
     * 顺手把回收站里的标签也改了，会让"恢复"变成一个会悄悄改写历史的操作。
     */
    private fun retag(from: String, to: String?): Op<Int> {
        val key = from.lowercase(Locale.ROOT)
        val g = graph()
        var touched = 0
        val nodes = HashMap(g.nodes)
        for (node in g.nodes.values) {
            if (!node.isAlive) continue
            if (node.tags.none { it.lowercase(Locale.ROOT) == key }) continue
            val tags = if (to == null) {
                node.tags.filterNot { it.lowercase(Locale.ROOT) == key }
            } else {
                dedupeTags(node.tags.map { if (it.lowercase(Locale.ROOT) == key) to else it })
            }
            nodes[node.id] = node.copy(tags = tags, version = node.version + 1)
            touched++
        }
        if (touched == 0) return Op.Err("not_found", "没有这个标签")
        val rev = bump(g)
        // 一次性把 rev 盖到所有被改的节点上（version 已经各自 +1，rev 是这次操作的序号）
        val stamped = nodes.mapValues { (id, node) ->
            if (node.version != g.nodes[id]?.version) node.copy(rev = rev) else node
        }
        val next = g.copy(rev = rev, nodes = stamped)
        if (!save(next)) return Op.Err("bad_request", "保存失败，请稍后重试")
        return Op.Ok(touched)
    }

    /** 全量导出（control 备份用）。就是落盘文件的内容，不重新序列化免得和磁盘上不一致 */
    @Synchronized
    fun exportJson(): String = json.encodeToString(graph())

    /**
     * 改名迁移：`/resetName` 改完名单后调它，把作者/最后修改人/删除人一起改掉。
     *
     * 不做这一步的后果：改了名的人回头看不见自己创建的知识点（回收站按作者过滤），
     * 而旧名字还会显示在"最后修改人"上，像是个已经不存在的人。
     */
    @Synchronized
    fun renameUser(from: String, to: String): Map<String, Int> {
        val stats = mutableMapOf("nodes" to 0, "edges" to 0)
        if (from.isEmpty() || to.isEmpty() || from == to) return stats
        val g = graph()
        var touched = false
        val nodes = HashMap(g.nodes)
        for (node in g.nodes.values) {
            val nodeHit = node.author == from || node.updatedBy == from || node.deleted?.by == from
            if (!nodeHit) continue
            nodes[node.id] = node.copy(
                author = if (node.author == from) to else node.author,
                updatedBy = if (node.updatedBy == from) to else node.updatedBy,
                deleted = node.deleted?.let { if (it.by == from) it.copy(by = to) else it }
            )
            stats["nodes"] = stats["nodes"]!! + 1
            touched = true
        }
        val edges = HashMap(g.edges)
        for (edge in g.edges.values) {
            if (edge.author != from) continue
            edges[edge.id] = edge.copy(author = to)
            stats["edges"] = stats["edges"]!! + 1
            touched = true
        }
        if (touched) save(g.copy(nodes = nodes, edges = edges))
        return stats
    }

    // ===== 内部工具 =====

    /** 标签去重（大小写不敏感，保留首次出现的写法），顺序不变 */
    private fun dedupeTags(tags: List<String>): List<String> {
        val seen = HashSet<String>()
        return tags.filter { seen.add(it.lowercase(Locale.ROOT)) }
    }

    /**
     * 挤掉过老的物理删除记录，并把 `deltaFloor` 抬到被挤掉的最大 rev。
     *
     * 抬高 floor 的效果是"更早的客户端一律拿全量"：它可能正显示着一个已经被彻底删掉的
     * 节点，而我们没有别的办法告诉它"那条没了"。多传一次全量远比留个幽灵节点强。
     */
    private fun trimRemovals(g: KnowledgeGraph): KnowledgeGraph {
        var floor = g.deltaFloor
        fun trim(list: List<KnowledgeRemoval>): List<KnowledgeRemoval> {
            if (list.size <= REMOVAL_KEEP) return list
            val dropped = list.subList(0, list.size - REMOVAL_KEEP)
            floor = maxOf(floor, dropped.maxOf { it.rev })
            return list.subList(list.size - REMOVAL_KEEP, list.size).toList()
        }
        val nodes = trim(g.removedNodes)
        val edges = trim(g.removedEdges)
        return g.copy(removedNodes = nodes, removedEdges = edges, deltaFloor = floor)
    }
}
