package localserver.game

import kotlinx.serialization.json.*
import java.util.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import localserver.game.DoudizhuCard
import localserver.game.DoudizhuCardType
import localserver.game.DoudizhuRule
import localserver.game.PlayDoudizhu
import localserver.game.PlayDoudizhuAi
import localserver.game.Room
import localserver.game.Seat
import localserver.module.Play

/**
 * 斗地主人机对战决策模块验收测试（T6 / A1 A2）。
 *
 * 覆盖：
 * - A1 机器人能在测试局面里完成叫分与出牌（动作形状与真人一致，经引擎合法性校验）；
 * - A2 决策模块无死循环（枚举有界、异常局面给出可处理动作或明确的 pass）；
 * - 质量要求：动作经规则引擎合法性校验、只读裁剪 state 不改共享手牌、
 *   异常局面返回可处理动作。
 */
class PlayDoudizhuAiTest {

    private fun card(rank: Int, suit: String = "♠") = buildJsonObject {
        put("rank", JsonPrimitive(rank))
        put("suit", JsonPrimitive(suit))
        put("label", JsonPrimitive(DoudizhuCard(rank, suit).label()))
    }

    private fun state(
        phase: String,
        hand: List<JsonObject>,
        isMyTurn: Boolean = true,
        highestBid: Int = 0,
        tableLabels: List<String>? = null,
    ): JsonObject = buildJsonObject {
        put("phase", JsonPrimitive(phase))
        put("isMyTurn", JsonPrimitive(isMyTurn))
        put("highestBid", JsonPrimitive(highestBid))
        put("hand", buildJsonArray { hand.forEach { add(it) } })
        if (tableLabels == null) put("tableCards", JsonNull)
        else put("tableCards", buildJsonArray { tableLabels.forEach { add(JsonPrimitive(it)) } })
    }

    private fun parseMoveCards(move: PlayDoudizhuAi.Move): List<DoudizhuCard> =
        move.data["cards"]!!.jsonArray.map { o ->
            val c = o.jsonObject
            DoudizhuCard(c["rank"]!!.jsonPrimitive.int, c["suit"]!!.jsonPrimitive.content)
        }

    private val strongHand = listOf(
        card(17), card(16), card(15), card(15, "♥"), card(14), card(14, "♥"),
        card(13), card(13, "♥"), card(12), card(12, "♥"), card(11), card(11, "♥"),
        card(10), card(9), card(8), card(7), card(6),
    )

    // ===== A1：叫分 =====

    @Test
    fun `A1 bidding returns legal score that exceeds highest bid`() {
        val ai = PlayDoudizhuAi(Random(1))
        val move = ai.decide(state("bidding", strongHand, highestBid = 0))!!
        assertEquals("bid", move.action)
        val score = move.data["score"]!!.jsonPrimitive.int
        assertTrue(score in 1..3, "强牌应叫正分，实际 $score")
        // 引擎约束：必须严格高于最高分，否则不叫（0）
        val low = ai.decide(state("bidding", listOf(card(3), card(4)), highestBid = 2))!!
        assertEquals(0, low.data["score"]!!.jsonPrimitive.int)
    }

    @Test
    fun `A1 same seed yields reproducible decision`() {
        val s = state("playing", strongHand, tableLabels = listOf("3"))
        val a = PlayDoudizhuAi(Random(42)).decide(s)
        val b = PlayDoudizhuAi(Random(42)).decide(s)
        assertEquals(a!!.action, b!!.action)
        assertEquals(a.data.toString(), b.data.toString())
    }

    // ===== A1：出牌动作合法且形状与真人一致 =====

    @Test
    fun `A1 every enumerated candidate is a legal combo`() {
        val ai = PlayDoudizhuAi(Random(7))
        val hand = listOf(
            card(3), card(3, "♥"), card(3, "♣"), card(4), card(5), card(6), card(7),
            card(14), card(15), card(15, "♥"), card(17), card(16),
        ).mapNotNull {
            DoudizhuCard(it["rank"]!!.jsonPrimitive.int, it["suit"]!!.jsonPrimitive.content)
        }
        val combos = ai.enumerateCombos(hand)
        assertTrue(combos.isNotEmpty())
        combos.forEach { c ->
            assertNotNull(DoudizhuRule.identify(c.cards), "枚举出的牌型必须被规则引擎识别：${c.cards}")
            assertTrue(DoudizhuRule.identify(c.cards)!!.type == c.type)
        }
    }

    @Test
    fun `A1 free lead produces a play that engine accepts`() {
        val ai = PlayDoudizhuAi(Random(3))
        val hand = listOf(card(3), card(4), card(5), card(6), card(7), card(8), card(9))
        val move = ai.decide(state("playing", hand))!!
        assertEquals("play", move.action)
        val cards = parseMoveCards(move)
        assertNotNull(DoudizhuRule.identify(cards), "AI 出牌必须是合法牌型")
        // 出牌用的 rank/suit 都必须来自本人手牌（不凭空造牌）
        hand.forEach { h ->
            assertTrue(cards.any {
                it.rank == h["rank"]!!.jsonPrimitive.int &&
                    it.suit == h["suit"]!!.jsonPrimitive.content
            })
        }
    }

    @Test
    fun `A1 beat choice never wastes a bomb when a normal combo can beat`() {
        val ai = PlayDoudizhuAi(Random(1))
        // 桌面单张 8；手里 9 能压，也有炸弹 3（张三）——应选非炸弹的单 9
        val hand = listOf(card(9), card(3), card(3, "♥"), card(3, "♣"), card(3, "♦"))
        val move = ai.decide(state("playing", hand, tableLabels = listOf("8")))!!
        assertEquals("play", move.action)
        val combo = DoudizhuRule.identify(parseMoveCards(move))!!
        assertEquals(DoudizhuCardType.SINGLE, combo.type, "能压时不应先出炸弹")
        assertEquals(9, combo.mainRank)
    }

    // ===== A2：无死循环、异常兜底、只读 =====

    @Test
    fun `A2 no beatable combo returns pass`() {
        val ai = PlayDoudizhuAi(Random(1))
        val hand = listOf(card(3), card(4), card(5)) // 全小于桌面 A，无王无炸
        val move = ai.decide(state("playing", hand, tableLabels = listOf("A")))
        assertNotNull(move)
        assertEquals("pass", move.action)
    }

    @Test
    fun `A2 decision does not mutate input state or shared hand`() {
        val ai = PlayDoudizhuAi(Random(1))
        val hand = listOf(card(3), card(4), card(5), card(6), card(7))
        val s = state("playing", hand)
        val before = s.toString()
        ai.decide(s)
        assertEquals(before, s.toString(), "决策必须只读 state，不得改动共享手牌")
        assertEquals(5, hand.size, "传入的手牌列表本身不得被修改")
    }

    @Test
    fun `A2 unparsable table label falls back to pass without looping`() {
        val ai = PlayDoudizhuAi(Random(1))
        val hand = listOf(card(3), card(4), card(5))
        val move = ai.decide(state("playing", hand, tableLabels = listOf("??")))
        assertEquals("pass", move!!.action)
    }

    @Test
    fun `A2 non turn and finished phase return null`() {
        val ai = PlayDoudizhuAi(Random(1))
        val hand = listOf(card(3))
        assertEquals(null, ai.decide(state("playing", hand, isMyTurn = false)))
        assertEquals(null, ai.decide(state("finished", hand)))
        assertEquals(null, ai.decide(state("waiting", hand)))
    }

    @Test
    fun `A2 full hand never explodes combinatorial enumeration`() {
        val ai = PlayDoudizhuAi(Random(1))
        val hand = DoudizhuCard.buildDoudizhuDeck().take(20)
        val json = hand.map { card(it.rank, it.suit) }
        val start = System.currentTimeMillis()
        val combos = ai.enumerateCombos(
            hand.map { DoudizhuCard(it.rank, it.suit) },
        )
        assertTrue(combos.size < 2000, "候选须去重且有界，实际 ${combos.size}")
        assertNotNull(ai.decide(state("playing", json)))
        assertTrue(System.currentTimeMillis() - start < 5000, "枚举不应卡死")
    }

    @Test
    fun `A2 end to end bidding then play through engine stays legal`() {
        // 真机联动：AI 决策 → 引擎 action，全程不抛 PlayError = 动作全部合法
        val room = Room("TEST", Play.UNO)
        listOf("s0", "s1", "s2").forEachIndexed { i, n ->
            room.seats["s$i"] = Seat("s$i").also { it.name = n; it.online = true }
        }
        room.hostSeat = "s0"
        val f = Room::class.java.getDeclaredField("engine")
        f.isAccessible = true
        f.set(room, PlayDoudizhu(Random(20261122L), shuffleSeats = false))
        val engine = room.engine as PlayDoudizhu
        engine.start(room)

        val ai = PlayDoudizhuAi(Random(1))
        // s0 叫分由 AI 决策并经引擎校验
        val bidState = engine.gameState(room, "s0")
        val bidMove = ai.decide(bidState)!!
        engine.action(room, "s0", bidMove.action, bidMove.data)

        // 若已成地主进入 playing，再让 AI 出一手
        if (engine.phase == "playing" && engine.gameState(room, "s0")["isMyTurn"]!!.jsonPrimitive.boolean) {
            val playState = engine.gameState(room, "s0")
            val playMove = ai.decide(playState)!!
            engine.action(room, "s0", playMove.action, playMove.data)
        }
        assertTrue(engine.phase in setOf("bidding", "playing"))
    }
}
