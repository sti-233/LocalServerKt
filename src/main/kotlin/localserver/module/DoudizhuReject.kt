package localserver.module

/**
 * 斗地主「当前选中牌不可出」的原因码（T7 服务端原因数据契约）。
 *
 * 设计口径：
 * - 与既有 `PlayError("CODE:文案")` 的 code 语义一一对应，稳定码供机器/测试识别，
 *   [DoudizhuRejection.message] 才是给人看的文案，两者不混用（对齐 UNO 的 RejectCode 先例）。
 * - 不可出四类（T2 §1）落在 [ILLEGAL_COMBO] 与三个 `CANNOT_BEAT_*` 细分码上；
 *   三个细分码统一以 `CANNOT_BEAT` 为前缀，保证既有 `contains("CANNOT_BEAT")` 断言继续成立。
 * - 本枚举只描述「为什么不能出」，不参与出牌/压牌判定——判定仍只有
 *   [DoudizhuRule.identify] 与 [DoudizhuCompare.canBeat] 两个来源（零规则双源铁律）。
 */
enum class DoudizhuRejectCode {
    /** 没有选择任何牌。 */
    EMPTY_PLAY,

    /** 不是这个座位的回合。 */
    NOT_YOUR_TURN,

    /** 该座位不在本局中。 */
    NOT_IN_GAME,

    /** 选中的牌不在本人手牌里（凭空造牌）。 */
    CARD_NOT_IN_HAND,

    /** 这组牌本身不构成合法牌型（含首引牌型不成立，T2 第四类）。 */
    ILLEGAL_COMBO,

    /** 跟牌张数与桌面牌不同且不能压炸弹/王炸（T2 第一类）。 */
    CANNOT_BEAT_COUNT,

    /** 跟牌牌型与桌面牌不同且不能压炸弹/王炸（T2 第二类）。 */
    CANNOT_BEAT_TYPE,

    /** 同型同张数但点数不足以压过桌面牌（T2 第三类，含王炸不可压与炸弹点数不足）。 */
    CANNOT_BEAT_RANK,
}

/**
 * 一次「不可出」判定结果：[code] 给机器与测试，[message] 给玩家。
 *
 * 数据类刻意不含任何手牌字段：原因数据只表达拒绝原因，绝不携带他人手牌或底牌（防泄漏铁律）。
 */
data class DoudizhuRejection(val code: DoudizhuRejectCode, val message: String)
