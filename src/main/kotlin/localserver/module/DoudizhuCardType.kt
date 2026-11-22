package localserver.module

/**
 * 斗地主牌型枚举与基础牌型识别（T5 规则引擎）。
 *
 * 规则依据：docs/doudizhu-rules-evidence.md R-15~R-21/R-26/R-31，
 * docs/doudizhu-scope-ac.md §2 D-03（三带一与三带二分列）。
 *
 * [CardCombo] 是识别结果，也是比较模块 [DoudizhuCompare] 的输入：
 * - type：牌型；
 * - mainRank：权重点数（王炸=17，其余取主体张的点数，带牌不影响）；
 * - length：总张数（比较须同型同张数，R-28）；
 * - cards：原始牌列表（结算统计炸弹/火箭数时复用）。
 */
enum class DoudizhuCardType {
    SINGLE,          // 单牌 R-17
    PAIR,            // 对牌 R-18
    TRIPLE,          // 三张 R-19
    TRIPLE_ONE,      // 三带一 R-20
    TRIPLE_PAIR,     // 三带二 R-21（D-03 裁决：与三带一分列）
    STRAIGHT,        // 单顺 R-22
    DOUBLE_STRAIGHT, // 连对 R-23
    AIRPLANE,        // 飞机（纯三顺）R-24
    AIRPLANE_SINGLE, // 飞机带单 R-25
    AIRPLANE_PAIR,   // 飞机带对 R-25
    FOUR_TWO,        // 四带二 R-26（不是炸弹）
    BOMB,            // 炸弹 R-16
    ROCKET,          // 王炸 R-15
}

data class CardCombo(
    val type: DoudizhuCardType,
    val mainRank: Int,
    val cards: List<DoudizhuCard>,
    val length: Int = cards.size,
)

/** 基础牌型识别：单/对/三/三带一/三带二/炸弹/王炸/四带二；连续牌型交给 [identifySequence]。 */
internal object DoudizhuCardTypeBasic {

    /** 同点数的分组：rank -> 该点数的牌。 */
    internal fun groupsByRank(cards: List<DoudizhuCard>): Map<Int, List<DoudizhuCard>> =
        cards.groupBy { it.rank }

    fun identifyBasic(cards: List<DoudizhuCard>): CardCombo? {
        if (cards.isEmpty()) return null
        val g = groupsByRank(cards)
        val counts = g.mapValues { it.value.size }
        val n = cards.size

        // 王炸 R-15：大王+小王各一，恰好两张
        if (n == 2 && counts[DoudizhuCard.RANK_BIG_JOKER] == 1 &&
            counts[DoudizhuCard.RANK_SMALL_JOKER] == 1
        ) {
            return CardCombo(DoudizhuCardType.ROCKET, DoudizhuCard.RANK_BIG_JOKER, cards)
        }

        // 单牌 R-17 / 对牌 R-18 / 三张 R-19
        when (n) {
            1 -> return CardCombo(DoudizhuCardType.SINGLE, cards[0].rank, cards)
            2 -> if (counts.size == 1) {
                return CardCombo(DoudizhuCardType.PAIR, cards[0].rank, cards)
            }
            3 -> if (counts.size == 1) {
                return CardCombo(DoudizhuCardType.TRIPLE, cards[0].rank, cards)
            }
        }

        // 炸弹 R-16：四张同点数
        if (n == 4 && counts.size == 1 && counts.values.first() == 4) {
            return CardCombo(DoudizhuCardType.BOMB, cards[0].rank, cards)
        }

        // 三带一 R-20 / 三带二 R-21：3 同点 + 1 单 或 3 同点 + 1 对（共 4 或 5 张）
        val triples = counts.filterValues { it == 3 }.keys
        if (triples.size == 1) {
            val main = triples.first()
            if (n == 4) {
                // 第四张必须是单牌且不与主体同点数（R-31 带牌不得与主体同点数）
                val side = cards.filter { it.rank != main }
                if (side.size == 1) {
                    return CardCombo(DoudizhuCardType.TRIPLE_ONE, main, cards)
                }
            }
            if (n == 5) {
                // 带一对：另外两张同点数且与主体不同（王不能成对作带，R-31）
                val side = cards.filter { it.rank != main }
                if (side.size == 2 && side[0].rank == side[1].rank &&
                    side[0].rank < DoudizhuCard.RANK_SMALL_JOKER
                ) {
                    return CardCombo(DoudizhuCardType.TRIPLE_PAIR, main, cards)
                }
            }
        }

        // 四带二 R-26：4 同点 + 两单 或 + 两对（6 或 8 张），作为此牌型时不是炸弹
        val quads = counts.filterValues { it >= 4 }.keys
        if (quads.size == 1) {
            val main = quads.first()
            if (counts[main] == 4) {
                val side = cards.filter { it.rank != main }
                if (n == 6 && side.size == 2) {
                    // 四带两张单牌：两张任意非主体单牌即可（可同点数，如 4444+55），
                    // 按 R-26 作为四带二而非炸弹处理。
                    return CardCombo(DoudizhuCardType.FOUR_TWO, main, cards)
                }
                if (n == 8 && side.size == 4) {
                    val sideCounts = side.groupBy { it.rank }.mapValues { it.value.size }
                    // 四带两对：两对分别成对，且不与主体同点数；王不能成对
                    if (sideCounts.size == 2 && sideCounts.values.all { it == 2 } &&
                        sideCounts.keys.all { it < DoudizhuCard.RANK_SMALL_JOKER }
                    ) {
                        return CardCombo(DoudizhuCardType.FOUR_TWO, main, cards)
                    }
                }
            }
        }

        return null
    }
}
