package localserver.module

/**
 * 斗地主牌模型（T5 规则引擎）。
 *
 * 规则依据：docs/doudizhu-rules-evidence.md R-01/R-02/R-29。
 * - 一副 54 张：52 普通牌 + 大王 + 小王；三人局每人 17 张、留 3 张底牌（R-01/R-04）。
 * - 花色不参与任何大小比较，只比点数（R-02）；本模型保留 suit 仅用于展示，判定一律只用 rank。
 * - 点数序 3<4<...<A<2<小王<大王（R-29），直接用 rank 数值表达该顺序。
 *
 * 与普通扑克不同，斗地主里 2（rank=15）大于 A（rank=14），王最大，故 rank 不是「牌面数字」
 * 而是「比较序位」：14=A、15=2、16=小王、17=大王。
 */
data class DoudizhuCard(val rank: Int, val suit: String) {

    /** 稳定展示标签：3..10 原样，11=J，12=Q，13=K，14=A，15=2，16=小王，17=大王。 */
    fun label(): String = when (rank) {
        11 -> "J"
        12 -> "Q"
        13 -> "K"
        14 -> "A"
        15 -> "2"
        16 -> "小王"
        17 -> "大王"
        else -> rank.toString()
    }

    override fun toString(): String = if (suit.isEmpty()) label() else "$suit${label()}"

    companion object {
        const val RANK_J = 11
        const val RANK_Q = 12
        const val RANK_K = 13
        const val RANK_A = 14
        const val RANK_TWO = 15
        const val RANK_SMALL_JOKER = 16
        const val RANK_BIG_JOKER = 17

        /** 顺子/连对/飞机的连续段只允许 3..A，2 与双王不参与（R-22/R-23/R-24/R-31）。 */
        const val STRAIGHT_MIN = 3
        const val STRAIGHT_MAX = 14

        private val SUITS = listOf("♠", "♥", "♣", "♦")

        /** 构建一副标准 54 张斗地主牌。花色不参与比较，只作展示。 */
        fun buildDoudizhuDeck(): List<DoudizhuCard> = buildList(54) {
            for (r in 3..15) for (s in SUITS) add(DoudizhuCard(r, s))
            add(DoudizhuCard(RANK_SMALL_JOKER, ""))
            add(DoudizhuCard(RANK_BIG_JOKER, ""))
        }
    }
}
