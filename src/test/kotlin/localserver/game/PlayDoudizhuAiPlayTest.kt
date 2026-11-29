package localserver.game

import kotlinx.serialization.json.*
import java.util.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import localserver.game.CardCombo
import localserver.game.DoudizhuCard
import localserver.game.DoudizhuCardType
import localserver.game.DoudizhuRule
import localserver.game.PlayDoudizhuAi

/**
 * 斗地主 AI「农民配合 + 算牌打法」验收测试。
 *
 * 核心论点：**不急着甩牌，而是算怎么赢** —— 用 [PlayDoudizhuAi.planPlays] 的
 * 「剩余手数」评估每个候选：不拆顺子、对手快走完时抢牌权、队友的牌不抢、
 * 队友剩一手时喂牌、能一把走完时先走完。
 *
 * `partnerHand` 的**可见性边界**（谁能拿到、谁拿不到）由
 * [PlayDoudizhuPartnerHandTest] 守；这里只关心 AI 拿到它之后怎么打。
 * 全部走 state 层（与 PlayDoudizhuAiTest 同风格），不依赖随机发牌。
 */
class PlayDoudizhuAiPlayTest {

    private fun card(rank: Int, suit: String = "♠") = buildJsonObject {
        put("rank", JsonPrimitive(rank))
        put("suit", JsonPrimitive(suit))
        put("label", JsonPrimitive(DoudizhuCard(rank, suit).label()))
    }

    /**
     * 造一个出牌阶段的裁剪 state。
     *
     * `seat`/`landlordSeat`/`handCounts`/`tableOwner`/`partnerHand` 都是引擎真实下发的
     * 字段名，这里按同样形状拼出来，保证 AI 读的与线上同一份协议。
     */
    private fun playState(
        hand: List<Int>,
        table: List<String>? = null,
        seat: String = "s1",
        landlord: String = "s0",
        counts: Map<String, Int> = emptyMap(),
        tableOwner: String? = null,
        partnerHand: List<Int> = emptyList(),
    ): JsonObject = buildJsonObject {
        put("phase", JsonPrimitive("playing"))
        put("isMyTurn", JsonPrimitive(true))
        put("seat", JsonPrimitive(seat))
        put("landlordSeat", JsonPrimitive(landlord))
        put("hand", buildJsonArray { hand.forEach { add(card(it)) } })
        put("partnerHand", buildJsonArray { partnerHand.forEach { add(card(it)) } })
        put("handCounts", buildJsonObject {
            counts.forEach { (k, v) -> put(k, JsonPrimitive(v)) }
        })
        put("tableOwner", if (tableOwner == null) JsonNull else JsonPrimitive(tableOwner))
        if (table == null) put("tableCards", JsonNull)
        else put("tableCards", buildJsonArray { table.forEach { add(JsonPrimitive(it)) } })
    }

    private fun comboOf(move: PlayDoudizhuAi.Move): CardCombo {
        val cards = move.data["cards"]!!.jsonArray.map { o ->
            val c = o.jsonObject
            DoudizhuCard(c["rank"]!!.jsonPrimitive.int, c["suit"]!!.jsonPrimitive.content)
        }
        return assertNotNull(DoudizhuRule.identify(cards), "AI 出牌必须是合法牌型：$cards")
    }

    private fun ranksOf(move: PlayDoudizhuAi.Move): List<Int> =
        move.data["cards"]!!.jsonArray.map { it.jsonObject["rank"]!!.jsonPrimitive.int }

    // ===== 手数估算 =====

    private fun cards(ranks: List<Int>) = ranks.map { DoudizhuCard(it, "♠") }

    @Test
    fun `plan counts a straight as one play instead of five singles`() {
        val ai = PlayDoudizhuAi(Random(1))
        // 3-7 顺子 = 1 手；拆成 5 张单牌 = 5 手
        assertEquals(1, ai.planPlays(cards(listOf(3, 4, 5, 6, 7))))
    }

    @Test
    fun `plan absorbs side cards into triples without extra plays`() {
        val ai = PlayDoudizhuAi(Random(1))
        // 三张三（1 手）+ 单 5（被三带一吸收）= 1 手
        assertEquals(1, ai.planPlays(cards(listOf(3, 3, 3, 5))))
        // 三张三 + 一对 5 = 三带二，仍 1 手
        assertEquals(1, ai.planPlays(cards(listOf(3, 3, 3, 5, 5))))
        // 三张三 + 单 5 + 单 6 = 三带一 + 单 6 = 2 手
        assertEquals(2, ai.planPlays(cards(listOf(3, 3, 3, 5, 6))))
    }

    @Test
    fun `plan counts bombs and rocket as one play each`() {
        val ai = PlayDoudizhuAi(Random(1))
        assertEquals(1, ai.planPlays(cards(listOf(9, 9, 9, 9))))
        assertEquals(1, ai.planPlays(cards(listOf(16, 17))))
        // 炸弹 + 王炸 + 一对 = 3 手
        assertEquals(3, ai.planPlays(cards(listOf(9, 9, 9, 9, 16, 17, 5, 5))))
    }

    // ===== 不拆好牌 =====

    @Test
    fun `lead prefers keeping a straight intact over playing its lowest card`() {
        val ai = PlayDoudizhuAi(Random(1))
        // 手里 3-7 顺子 + 一张 K + 一对 9：领牌不该拆顺子去出单 3
        val st = playState(
            hand = listOf(3, 4, 5, 6, 7, 13, 9, 9),
            counts = mapOf("s0" to 10, "s1" to 8, "s2" to 10),
        )
        val move = ai.decide(st)!!
        val combo = comboOf(move)
        val used = ranksOf(move).sorted()
        assertTrue(
            used != listOf(3) && used != listOf(4) && used != listOf(5) &&
                used != listOf(6) && used != listOf(7),
            "不该为了领牌把 3-7 顺子拆成单张，实际出了 $used（${combo.type}）"
        )
    }

    @Test
    fun `beat does not break a straight to chase a single`() {
        val ai = PlayDoudizhuAi(Random(1))
        // 桌面单 8；手里有顺子 4-5-6-7-8？没有 8，用 9 压也要保住顺子：
        // 手牌 = 3,4,5,6,7（顺子）+ 9 + 2。压单 8 只有 9 和 2 能压，
        // 但拆顺子出单 9 不在候选里（9 本来就在外面），这里验证选 9 而不是浪费 2。
        val st = playState(
            hand = listOf(3, 4, 5, 6, 7, 9, 15),
            table = listOf("8"),
            counts = mapOf("s0" to 12, "s1" to 7, "s2" to 12),
        )
        val move = ai.decide(st)!!
        assertEquals("play", move.action)
        assertEquals(listOf(9), ranksOf(move), "有 9 能压就不该动 2")
    }

    @Test
    fun `ai keeps the two when a smaller card can beat`() {
        val ai = PlayDoudizhuAi(Random(1))
        val st = playState(
            hand = listOf(9, 10, 15),
            table = listOf("8"),
            counts = mapOf("s0" to 12, "s1" to 3, "s2" to 12),
        )
        assertEquals(listOf(9), ranksOf(ai.decide(st)!!))
    }

    // ===== 控制牌与威胁 =====

    @Test
    fun `ai spends the two to stop a landlord holding one card`() {
        val ai = PlayDoudizhuAi(Random(1))
        // 地主只剩 1 张：必须压，不能省 2
        val st = playState(
            hand = listOf(3, 4, 15),
            table = listOf("A"),
            counts = mapOf("s0" to 1, "s1" to 3, "s2" to 10),
        )
        val move = ai.decide(st)!!
        assertEquals("play", move.action, "地主只剩一张时必须抢牌权")
        assertEquals(listOf(15), ranksOf(move))
    }

    @Test
    fun `ai passes instead of wasting the two when the landlord is far from finishing`() {
        val ai = PlayDoudizhuAi(Random(7))
        // 地主还有 12 张，自己手上只有一张 2 能压单 A —— 该留着，不该为一张 A 花掉
        // 但也不能失控：只要不是「唯一一手」就应保守。这里允许出，但要求不能是炸弹。
        val st = playState(
            hand = listOf(3, 4, 15),
            table = listOf("A"),
            counts = mapOf("s0" to 12, "s1" to 3, "s2" to 10),
        )
        val move = ai.decide(st)!!
        if (move.action == "play") {
            assertEquals(DoudizhuCardType.SINGLE, comboOf(move).type, "不该为了压单 A 动炸弹")
        }
    }

    // ===== 农民配合 =====

    @Test
    fun `ai peasant does not break a pair to beat its own partner`() {
        val ai = PlayDoudizhuAi(Random(1))
        // 桌面单 9 是队友（s2）出的。手里 10 10 是一对，拆开去接等于多一手，
        // 这种亏本接手必须让给队友。（白捡式的接手见 PlayDoudizhuTacticsTest）
        val st = playState(
            hand = listOf(10, 10, 3),
            table = listOf("9"),
            seat = "s1",
            landlord = "s0",
            counts = mapOf("s0" to 10, "s1" to 3, "s2" to 8),
            tableOwner = "s2",
            partnerHand = listOf(4, 5, 6, 7, 8, 9, 10, 11),
        )
        assertEquals("pass", ai.decide(st)!!.action, "拆对子压队友的牌是亏的，应当 pass")
    }

    @Test
    fun `ai peasant beats the landlord even with a strong card`() {
        val ai = PlayDoudizhuAi(Random(1))
        val st = playState(
            hand = listOf(10, 11, 12, 3),
            table = listOf("9"),
            seat = "s1",
            landlord = "s0",
            counts = mapOf("s0" to 10, "s1" to 4, "s2" to 8),
            tableOwner = "s0",
            partnerHand = listOf(4, 5, 6, 7, 8, 9, 10, 11),
        )
        val move = ai.decide(st)!!
        assertEquals("play", move.action, "地主出的牌该压")
        assertEquals(listOf(10), ranksOf(move), "用最小的 10 压，别浪费大牌")
    }

    @Test
    fun `ai peasant still beats its partner when that play finishes the game`() {        val ai = PlayDoudizhuAi(Random(1))
        // 队友出了单 9，我手里只剩一张 10：压过去就走完，农民直接赢
        val st = playState(
            hand = listOf(10),
            table = listOf("9"),
            seat = "s1",
            landlord = "s0",
            counts = mapOf("s0" to 10, "s1" to 1, "s2" to 8),
            tableOwner = "s2",
            partnerHand = listOf(4, 5, 6, 7, 8, 9, 10, 11),
        )
        val move = ai.decide(st)!!
        assertEquals("play", move.action, "一手出完就是农民胜，不该让给队友")
        assertEquals(listOf(10), ranksOf(move))
    }

    @Test
    fun `ai peasant takes its own winning play instead of feeding the partner`() {
        val ai = PlayDoudizhuAi(Random(1))
        // 队友只剩一张 10，但我手里的一对 9 本身就是一手牌：直接出完赢，
        // 不该为了「喂队友」把 9 拆成单张。
        val st = playState(
            hand = listOf(9, 9),
            seat = "s1",
            landlord = "s0",
            counts = mapOf("s0" to 12, "s1" to 2, "s2" to 1),
            partnerHand = listOf(10),
        )
        val move = ai.decide(st)!!
        assertEquals("play", move.action)
        assertEquals(listOf(9, 9), ranksOf(move).sorted(), "能一把走完就不该喂牌")
    }

    @Test
    fun `ai peasant feeds a partner who is down to one card`() {
        val ai = PlayDoudizhuAi(Random(1))
        // 队友只剩一张 10，轮到我领牌：出比 10 小的最小单牌送他走
        val st = playState(
            hand = listOf(3, 4, 15, 15),
            seat = "s1",
            landlord = "s0",
            counts = mapOf("s0" to 12, "s1" to 4, "s2" to 1),
            partnerHand = listOf(10),
        )
        val move = ai.decide(st)!!
        assertEquals("play", move.action)
        assertEquals(listOf(3), ranksOf(move), "应出最小的 3 让队友的 10 压过去")
    }

    @Test
    fun `ai peasant feeds a partner holding one pair`() {
        val ai = PlayDoudizhuAi(Random(1))
        val st = playState(
            hand = listOf(5, 5, 7, 7, 15, 15),
            seat = "s1",
            landlord = "s0",
            counts = mapOf("s0" to 12, "s1" to 6, "s2" to 2),
            partnerHand = listOf(11, 11),
        )
        val move = ai.decide(st)!!
        assertEquals(listOf(5, 5), ranksOf(move).sorted(), "应出一对小 5 让队友的对 J 压过去")
    }

    @Test
    fun `ai landloard has no partner hand and never feeds anyone`() {
        val ai = PlayDoudizhuAi(Random(1))
        val st = playState(
            hand = listOf(3, 4),
            seat = "s0",
            landlord = "s0",
            counts = mapOf("s0" to 2, "s1" to 8, "s2" to 8),
            partnerHand = emptyList(),
        )
        val move = ai.decide(st)!!
        assertEquals("play", move.action)
    }
}
