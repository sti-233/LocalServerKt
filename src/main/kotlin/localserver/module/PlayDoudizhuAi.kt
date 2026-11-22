package localserver.module

import kotlinx.serialization.json.*
import java.util.Random

/**
 * 斗地主机器人出牌决策模块（T6）。
 *
 * 两条硬约束（对齐 PlayUnoAi 的 HC-1 / 本任务质量要求）：
 * - **只读裁剪 state**：[decide] 的唯一输入是引擎按座位裁剪后的 gameState，
 *   绝不读 PlayDoudizhu 的 hands / bottom 等服务端内部状态，杜绝开天眼。
 * - **不复制规则**：候选牌一律先经 [DoudizhuRule.identify] 自检合法性，
 *   压牌一律经 [DoudizhuCompare.canBeat] 过滤；产出的动作与真人走同一个
 *   [PlayDoudizhu.action] 入口，由引擎的 rejectPlay 做最终合法性裁决。
 * - **不改共享手牌**：手牌是从 state 反序列化出的新对象，决策只读、产出 Move。
 *
 * 关键裁定（来自盘面核对）：gameState 的 tableCards 是 label 字符串数组
 * （如 ["J","A","大王"]），花色不下发且花色不参与比较，故 [comboFromLabels]
 * 用空花色重建 DoudizhuCard 再交给唯一识别入口，不复制任何牌型判据。
 *
 * 策略保守而确定：叫分按手牌强度启发式（王/2/A/炸弹），出牌选压得过桌面的
 * "最省一手"（非炸弹优先、张数少、点数低），首引出非炸弹里张数最多的一手快速减牌。
 * 注入 [Random] 仅在完全同档的候选间打破平局，按座位隔离即可复现。
 */
class PlayDoudizhuAi(private val random: Random = Random()) {

    /** 决策产物：动作名 + 参数，形状与真人 WS 帧完全一致。 */
    data class Move(val action: String, val data: JsonObject)

    /** 从裁剪 state 选一个动作；返回 null 表示当下无我的回合/局面已结束。 */
    fun decide(state: JsonObject): Move? = when (state.str("phase")) {
        "bidding" -> decideBid(state)
        "playing" -> decidePlay(state)
        else -> null
    }

    // ===== 叫分：严格高于已叫分才跟叫，否则不叫（0）——天然满足引擎约束 =====

    private fun decideBid(state: JsonObject): Move? {
        if (!state.bool("isMyTurn")) return null
        val highest = state.int("highestBid")
        val score = chooseBid(bidStrength(handOf(state)), highest)
        return Move("bid", buildJsonObject { put("score", JsonPrimitive(score)) })
    }

    /** 手牌强度启发式：大小王、火箭、2、A、炸弹加权（仅用于叫分，不参与规则判定）。 */
    internal fun bidStrength(hand: List<DoudizhuCard>): Int {
        val counts = hand.groupBy { it.rank }.mapValues { it.value.size }
        var score = 0
        if (DoudizhuCard.RANK_BIG_JOKER in counts) score += 3
        if (DoudizhuCard.RANK_SMALL_JOKER in counts) score += 2
        if (DoudizhuCard.RANK_BIG_JOKER in counts && DoudizhuCard.RANK_SMALL_JOKER in counts) {
            score += 3 // 火箭
        }
        score += (counts[DoudizhuCard.RANK_TWO] ?: 0) * 2
        score += counts[DoudizhuCard.RANK_A] ?: 0
        score += counts.count { it.value == 4 } * 4 // 每个炸弹
        return score
    }

    /** 强度映射的叫分上限；只有严格高于当前最高分才跟叫，否则不叫（合法且确定）。 */
    private fun chooseBid(strength: Int, highest: Int): Int {
        if (highest >= 3) return 0
        val ceiling = when {
            strength >= 12 -> 3
            strength >= 8 -> 2
            strength >= 4 -> 1
            else -> 0
        }
        return if (ceiling > highest) ceiling else 0
    }

    // ===== 出牌 =====

    private fun decidePlay(state: JsonObject): Move? {
        if (!state.bool("isMyTurn")) return null
        val hand = handOf(state)
        if (hand.isEmpty()) return Move("pass", JsonObject(emptyMap()))

        val table = state["tableCards"]
        val combos = enumerateCombos(hand)
        if (combos.isEmpty()) {
            // 异常兜底：手里有牌却没枚举出组合时，至少出一张单牌（引擎必合法）
            val c = hand[0]
            return playMove(CardCombo(DoudizhuCardType.SINGLE, c.rank, listOf(c)))
        }

        if (table == null || table is JsonNull) {
            // 自由首引：出非炸弹里张数最多的一手（快速减牌），只剩大牌才动用
            return playMove(pickBest(combos, leadOrder))
        }
        val tableCombo = comboFromLabels(table.jsonArray)
            ?: return Move("pass", JsonObject(emptyMap())) // 桌面牌无法解析 → 保守不出
        val beatable = combos.filter { DoudizhuCompare.canBeat(it, tableCombo) }
        if (beatable.isEmpty()) return Move("pass", JsonObject(emptyMap()))
        return playMove(pickBest(beatable, beatOrder))
    }

    /** 把桌面 label 字符串还原成 CardCombo；任一 label 不可解析则返回 null。 */
    private fun comboFromLabels(arr: JsonArray): CardCombo? {
        val cards = arr.mapNotNull { el ->
            val label = el.jsonPrimitive.contentOrNull ?: return@mapNotNull null
            labelToRank(label)?.let { DoudizhuCard(it, "") }
        }
        if (cards.size != arr.size) return null
        return DoudizhuRule.identify(cards)
    }

    /**
     * 枚举手牌能组成的所有合法牌型候选：按点数分组套各牌型模板生成，
     * 每一组都先过 [DoudizhuRule.identify] 自检（返回 null 即丢弃），绝不自造非法牌。
     * 以 type|mainRank|length 去重——比较时同档等价，压牌选代表足够。
     */
    internal fun enumerateCombos(hand: List<DoudizhuCard>): List<CardCombo> {
        val out = LinkedHashMap<String, CardCombo>()
        val groups = hand.groupBy { it.rank }.mapValues { it.value.toList() }
        val ranks = groups.keys.sorted()

        fun add(cards: List<DoudizhuCard>) {
            if (cards.isEmpty()) return
            val combo = DoudizhuRule.identify(cards) ?: return
            val key = "${combo.type}|${combo.mainRank}|${combo.length}"
            if (key !in out) out[key] = combo
        }

        // 单 / 对 / 三 / 炸弹
        for (r in ranks) {
            add(listOf(groups[r]!![0]))
            if (groups[r]!!.size >= 2) add(groups[r]!!.take(2))
            if (groups[r]!!.size >= 3) add(groups[r]!!.take(3))
            if (groups[r]!!.size == 4) add(groups[r]!!.take(4))
        }
        // 王炸
        if (DoudizhuCard.RANK_BIG_JOKER in groups && DoudizhuCard.RANK_SMALL_JOKER in groups) {
            add(listOf(groups[DoudizhuCard.RANK_BIG_JOKER]!![0], groups[DoudizhuCard.RANK_SMALL_JOKER]!![0]))
        }
        // 三带一 / 三带二
        for (t in ranks.filter { groups[it]!!.size >= 3 }) {
            val three = groups[t]!!.take(3)
            for (side in ranks) {
                if (side == t) continue
                add(three + groups[side]!![0])
                if (groups[side]!!.size >= 2 && side < DoudizhuCard.RANK_SMALL_JOKER) {
                    add(three + groups[side]!!.take(2))
                }
            }
        }
        // 四带二
        for (q in ranks.filter { groups[it]!!.size == 4 }) {
            val side = ranks.filter { it != q }.flatMap { groups[it]!!.take(2) }.take(2)
            if (side.size == 2) add(groups[q]!!.take(4) + side)
        }
        // 单顺（3..A 每点数一张，≥5）
        for (len in 5..12) {
            for (start in DoudizhuCard.STRAIGHT_MIN..(DoudizhuCard.STRAIGHT_MAX - len + 1)) {
                val seq = (start..start + len - 1).toList()
                if (seq.all { it in groups }) add(seq.map { groups[it]!![0] })
            }
        }
        // 连对（≥3 对）
        for (len in 3..12) {
            for (start in DoudizhuCard.STRAIGHT_MIN..(DoudizhuCard.STRAIGHT_MAX - len + 1)) {
                val seq = (start..start + len - 1).toList()
                if (seq.all { (groups[it]?.size ?: 0) >= 2 }) add(seq.flatMap { groups[it]!!.take(2) })
            }
        }
        // 飞机 / 飞机带单 / 飞机带对（≥2 组连续三张）
        for (len in 2..12) {
            for (start in DoudizhuCard.STRAIGHT_MIN..(DoudizhuCard.STRAIGHT_MAX - len + 1)) {
                val seq = (start..start + len - 1).toList()
                if (seq.all { (groups[it]?.size ?: 0) >= 3 }) {
                    val body = seq.flatMap { groups[it]!!.take(3) }
                    add(body)
                    val sides = ranks.filter { it !in seq }.flatMap { groups[it]!!.take(1) }
                    if (sides.size >= len) add(body + sides.take(len))
                    val sidePairs = ranks.filter { it !in seq && it < DoudizhuCard.RANK_SMALL_JOKER }
                        .filter { groups[it]!!.size >= 2 }.flatMap { groups[it]!!.take(2) }
                    if (sidePairs.size >= len * 2) add(body + sidePairs.take(len * 2))
                }
            }
        }
        return out.values.toList()
    }

    private fun playMove(combo: CardCombo): Move = Move("play", buildJsonObject {
        put("cards", buildJsonArray {
            combo.cards.forEach { c ->
                add(buildJsonObject {
                    put("rank", JsonPrimitive(c.rank))
                    put("suit", JsonPrimitive(c.suit))
                })
            }
        })
    })

    /** 取最优候选；完全同档的用注入随机源打破平局，保证同种子可复现。 */
    private fun <T> pickBest(items: List<T>, cmp: Comparator<T>): T {
        var best = items[0]
        for (i in 1 until items.size) if (cmp.compare(items[i], best) < 0) best = items[i]
        val pool = items.filter { cmp.compare(it, best) == 0 }
        return pool[random.nextInt(pool.size)]
    }

    private fun priority(type: DoudizhuCardType): Int = when (type) {
        DoudizhuCardType.ROCKET -> 3
        DoudizhuCardType.BOMB -> 2
        else -> 0
    }

    /** 压牌：非炸弹优先、张数少优先、点数低优先。 */
    private val beatOrder: Comparator<CardCombo> =
        compareBy<CardCombo> { priority(it.type) }.thenBy { it.length }.thenBy { it.mainRank }

    /** 首引：非炸弹优先、张数多优先（快减牌）、点数低优先。 */
    private val leadOrder: Comparator<CardCombo> =
        compareBy<CardCombo> { priority(it.type) }.thenByDescending { it.length }.thenBy { it.mainRank }

    /** 只读 state 里的本人手牌，构造全新对象，不碰引擎内部 hands。 */
    private fun handOf(state: JsonObject): List<DoudizhuCard> =
        (state["hand"] as? JsonArray).orEmpty().mapNotNull { el ->
            val o = el as? JsonObject ?: return@mapNotNull null
            val rank = o["rank"]?.jsonPrimitive?.intOrNull ?: return@mapNotNull null
            val suit = o["suit"]?.jsonPrimitive?.contentOrNull ?: ""
            DoudizhuCard(rank, suit)
        }

    /** gameState 下发的 label → rank（3..10 原样，J/Q/K/A/2/大小王）。 */
    private fun labelToRank(label: String): Int? = when (label) {
        "J" -> DoudizhuCard.RANK_J
        "Q" -> DoudizhuCard.RANK_Q
        "K" -> DoudizhuCard.RANK_K
        "A" -> DoudizhuCard.RANK_A
        "2" -> DoudizhuCard.RANK_TWO
        "小王" -> DoudizhuCard.RANK_SMALL_JOKER
        "大王" -> DoudizhuCard.RANK_BIG_JOKER
        else -> label.toIntOrNull()?.takeIf { it in 3..10 }
    }

    private fun JsonObject.str(key: String): String? = this[key]?.jsonPrimitive?.contentOrNull
    private fun JsonObject.bool(key: String): Boolean = this[key]?.jsonPrimitive?.booleanOrNull == true
    private fun JsonObject.int(key: String): Int = this[key]?.jsonPrimitive?.intOrNull ?: 0
}
