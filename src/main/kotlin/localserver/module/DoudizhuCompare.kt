package localserver.module

/**
 * 斗地主牌型大小比较（T5 规则引擎）。
 *
 * 规则依据：docs/doudizhu-rules-evidence.md R-27~R-30。
 * - 火箭（王炸）最大，炸弹次之，均压其他所有牌型；炸弹之间按点数比（R-27）。
 * - 除火箭/炸弹外，只有同牌型同张数才能比较（R-28）。
 * - 顺子按最大一张比，带牌型按主体三张/四张部分比，带牌不影响大小（R-30）——
 *   这些都在识别阶段写进了 [CardCombo.mainRank]，这里只比 mainRank。
 */
object DoudizhuCompare {

    /** play 能否压过 table（table 为 null = 自由首引，恒可出）。 */
    fun canBeat(play: CardCombo, table: CardCombo?): Boolean {
        if (table == null) return true
        if (table.type == DoudizhuCardType.ROCKET) return false
        if (play.type == DoudizhuCardType.ROCKET) return true
        if (play.type == DoudizhuCardType.BOMB && table.type != DoudizhuCardType.BOMB) return true
        if (table.type == DoudizhuCardType.BOMB) {
            return play.type == DoudizhuCardType.BOMB && play.mainRank > table.mainRank
        }
        return play.type == table.type &&
            play.length == table.length &&
            play.mainRank > table.mainRank
    }
}
