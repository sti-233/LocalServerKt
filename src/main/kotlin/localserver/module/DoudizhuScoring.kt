package localserver.module

/**
 * 斗地主倍数与得分结算（T5 规则引擎）。
 *
 * 规则依据：docs/doudizhu-rules-evidence.md R-33~R-36，
 * docs/doudizhu-scope-ac.md §2 D-06（首版以抽象「分」结算、不设封顶）与 SC-12/13/14。
 *
 * - 每个炸弹或火箭使倍数 ×2；春天（两农民一张未出）与反春（地主只出过一手农民即出完）
 *   各再 ×2（R-34）。倍数只由这些翻倍项决定，与底分无关；每份得分 = 底分 × 倍数。
 *   首版不接平台货币、不封顶。
 * - 结算对两农民对称（R-35）：地主胜 = 地主 +2×底分×倍数、两农民各 −1×底分×倍数；
 *   农民胜则三者符号取反。
 *
 * 验算（R-36 / SC-13）：底分 2、1 炸弹 + 1 火箭（×4）、农民先出完 →
 * 地主 −16、两农民各 +8。
 */
object DoudizhuScoring {

    /**
     * 只计算「倍数」（底分之外的连乘系数），底分不在此处乘入。
     *
     * 规则依据 R-33/R-34：结算 = 底分 × 倍数，倍数由炸弹/火箭/春天/反春各 ×2 得到，
     * 倍数本身与底分无关。R-36 算例：底分 2、1 炸弹 + 1 火箭 → 倍数 ×4（=1×2×2），
     * 每份 = 2×4 = 8，地主 −16、两农民各 +8。
     *
     * 曾经的实现从 base 起乘，得到倍数 8，再由 [settle] 算 base×mult=16，
     * 等于把底分平方（−32/+16/+16），与 R-36 冲突；此处修正为从 1 起乘。
     */
    fun multiplier(
        bombCount: Int,
        rocketCount: Int,
        spring: Boolean,
        antiSpring: Boolean,
    ): Int {
        var mult = 1
        repeat(kotlin.math.max(0, bombCount)) { mult *= 2 }
        repeat(kotlin.math.max(0, rocketCount)) { mult *= 2 }
        if (spring) mult *= 2
        if (antiSpring) mult *= 2
        return mult
    }

    /** 返回 [地主, 农民1, 农民2] 三人本局得分。 */
    fun settle(landlordWon: Boolean, base: Int, mult: Int): List<Int> {
        val per = base * mult
        return if (landlordWon) {
            listOf(2 * per, -per, -per)
        } else {
            listOf(-2 * per, per, per)
        }
    }
}
