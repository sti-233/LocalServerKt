package localserver.types

import kotlinx.serialization.Serializable

/**
 * 一条知识点（`cache/knowledge/graph.json` 里的存档格式）。
 *
 * 全部字段都有默认值或可空，是为了让**旧文件能读进新代码**：这份存档是长期存在的数据，
 * 而 [KnowledgeNode] 会变。哪天加一个 `pinned`，用严格解析去读旧文件就会抛
 * `Encountered an unknown key` —— 读失败发生在"读全文 → 改 → 覆写"的第一步，
 * 后果是整个知识库被当成空图重建。[localserver.utils.Util.prettyJson] 已开
 * `ignoreUnknownKeys`，这里再给每个字段留默认值，双向都不炸。
 *
 * 几个不复用 [localserver.types.Message] 设计的原因：
 * - [version] 是**乐观锁**版本号：每次内容变更 +1，保存时前端回传它，不一致就是有人改过。
 * - [rev] 是**全库单调递增序号**：增量同步与 WS 通知都按它算，与 version 不是一回事
 *   （改名标签会动很多条、每条 version 都变，但 rev 只涨一次）。
 * - [deleted] 非空表示**软删除**（进回收站），内容是完整保留的，只有删除人与时刻。
 */
@Serializable
data class KnowledgeNode(
    val id: String,
    val title: String,
    val body: String = "",
    val tags: List<String> = emptyList(),
    val author: String,
    val createdAt: Long = 0L,
    val updatedAt: Long = 0L,
    val version: Long = 1L,
    val updatedBy: String = "",
    val rev: Long = 0L,
    val deleted: KnowledgeTombstone? = null
) {
    /** 是否已进回收站。恢复后原样回来，[rev] 与 [version] 都保留 */
    val isAlive: Boolean get() = deleted == null
}

/**
 * 知识点之间的连线。
 *
 * **无向**：`from`/`to` 在建边时就按字典序归一化（小的在前），所以同一对知识点
 * 无论从哪边连都只有一条边、也只存一份。`note` 是可选的「为什么相关」。
 *
 * 断线是**物理删除**（边只是关系，没有需要恢复的正文），因此删掉的 id 要记进
 * [KnowledgeGraph.removedEdges] 才能让增量同步的客户端知道该摘掉哪条。
 */
@Serializable
data class KnowledgeEdge(
    val id: String,
    val from: String,
    val to: String,
    val note: String = "",
    val author: String,
    val createdAt: Long = 0L,
    val rev: Long = 0L
)

/** 软删除的记账：谁在什么时候删的。恢复时按这个判 30 天窗口 */
@Serializable
data class KnowledgeTombstone(
    val by: String,
    val at: Long
)

/**
 * 一次物理删除的记录，供增量同步下发。
 *
 * 只在 [KnowledgeGraph] 里用，前端拿到 `{rev, id}` 就知道「这条从上次同步之后被彻底删了」。
 * 环形表只留最近若干条；超出被丢弃时把 `deltaFloor` 抬到被丢弃的最大 rev，
 * 早于它的客户端一律改发全量（宁可多传一次，也不能让它留着一个幽灵节点）。
 */
@Serializable
data class KnowledgeRemoval(
    val rev: Long,
    val id: String
)

/**
 * 整个知识库的存档根对象，落在 `cache/knowledge/graph.json`。
 *
 * [rev] 是**唯一的时钟**：客户端的 `since` 就是它上次见到的 rev。
 * [deltaFloor] 与两个 removals 表一起决定「能不能发增量」，见 [KnowledgeRemoval]。
 */
@Serializable
data class KnowledgeGraph(
    val version: Int = 1,
    val rev: Long = 0L,
    val nextId: Long = 1L,
    val nodes: Map<String, KnowledgeNode> = emptyMap(),
    val edges: Map<String, KnowledgeEdge> = emptyMap(),
    val removedNodes: List<KnowledgeRemoval> = emptyList(),
    val removedEdges: List<KnowledgeRemoval> = emptyList(),
    val deltaFloor: Long = 0L
)
