package localserver.module

/**
 * 斗地主牌型识别**唯一入口**（T5 规则引擎）。
 *
 * 规则依据：docs/doudizhu-rules-evidence.md R-15~R-31。
 *
 * 引擎判定出牌合法性与单元测试都只调这个函数：基础牌型与连续牌型各写一份判据、
 * 由这里统一收敛，杜绝「两处判定漂移」（历史教训：同一规则在动作校验与可出集合两处
 * 各写一遍，改一处忘一处）。返回 null = 非法牌型，上层据此给出可识别的拒绝结果。
 */
object DoudizhuRule {
    fun identify(cards: List<DoudizhuCard>): CardCombo? {
        if (cards.isEmpty()) return null
        return DoudizhuCardTypeBasic.identifyBasic(cards)
            ?: DoudizhuSequence.identifySequence(cards)
    }
}
