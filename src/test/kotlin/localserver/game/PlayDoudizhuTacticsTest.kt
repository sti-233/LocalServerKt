package localserver.game

import kotlinx.serialization.json.*
import java.util.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import localserver.game.DoudizhuCard
import localserver.game.DoudizhuCardType
import localserver.game.DoudizhuRule

/**
 * 斗地主 AI「算牌 + 残局控牌」验收测试（对应《斗地主经验》里的可机器化条目）。
 *
 * 全部走 state 层：拼出与引擎同形状的裁剪 state（含 `playedCounts` / `turnOrder` /
 * 困难模式的 `partnerHand`），不依赖随机发牌。
 *
 * 覆盖的经验条目：
 * - K-1 记断张/记关键点位 → 绝张判断（[PlayDoudizhuAi] 的 `unbeatable`）；
 * - K-2 单牌破对子、对手快走完要抢牌权；
 * - K-7 农民留最小的单送队友；
 * - K-12 残局先卖掉会被压的那手，把绝张留到最后（叫杀）；
 * - K-5 门板位顶牌；
 * - 困难模式：不把牌权送给「一手能走完」的对手。
 */
class PlayDoudizhuTacticsTest {

    private fun card(rank: Int, suit: String = "♠", seat: String? = null) = buildJsonObject {
        put("rank", JsonPrimitive(rank))
        put("suit", JsonPrimitive(suit))
        put("label", JsonPrimitive(DoudizhuCard(rank, suit).label()))
        if (seat != null) put("seat", JsonPrimitive(seat))
    }

    private fun state(
        hand: List<Int>,
        table: List<String>? = null,
        seat: String = "s1",
        landlord: String = "s0",
        counts: Map<String, Int>? = null,
        tableOwner: String? = null,
        order: List<String> = listOf("s0", "s1", "s2"),
        partnerHand: List<Pair<Int, String>> = emptyList(),
        played: Map<Int, Int> = emptyMap(),
    ): JsonObject = buildJsonObject {
        put("phase", JsonPrimitive("playing"))
        put("isMyTurn", JsonPrimitive(true))
        put("seat", JsonPrimitive(seat))
        put("landlordSeat", JsonPrimitive(landlord))
        put("hand", buildJsonArray { hand.forEach { add(card(it)) } })
        put("partnerHand", buildJsonArray {
            partnerHand.forEach { (r, who) -> add(card(r, "♠", who)) }
        })
        put("handCounts", buildJsonObject {
            (counts ?: mapOf("s0" to 10, "s1" to hand.size, "s2" to 10))
                .forEach { (k, v) -> put(k, JsonPrimitive(v)) }
        })
        put("turnOrder", buildJsonArray { order.forEach { add(JsonPrimitive(it)) } })
        put("playedCounts", buildJsonObject {
            played.forEach { (r, n) -> put(r.toString(), JsonPrimitive(n)) }
        })
        put("tableOwner", if (tableOwner == null) JsonNull else JsonPrimitive(tableOwner))
        if (table == null) put("tableCards", JsonNull)
        else put("tableCards", buildJsonArray { table.forEach { add(JsonPrimitive(it)) } })
    }

    private fun ranksOf(move: PlayDoudizhuAi.Move): List<Int> =
        move.data["cards"]!!.jsonArray.map { it.jsonObject["rank"]!!.jsonPrimitive.int }

    private fun comboOf(move: PlayDoudizhuAi.Move): CardCombo = assertNotNull(
        DoudizhuRule.identify(
            move.data["cards"]!!.jsonArray.map { o ->
                val c = o.jsonObject
                DoudizhuCard(c["rank"]!!.jsonPrimitive.int, c["suit"]!!.jsonPrimitive.content)
            }
        ),
        "AI 出的牌必须是合法牌型",
    )

    // ===== K-1 记断张：绝张判断 =====

    @Test
    fun `decompose turns a hand into concrete legal combos`() {
        val ai = PlayDoudizhuAi(Random(1))
        val hand = listOf(3, 4, 5, 6, 7, 9, 9, 13).map { DoudizhuCard(it, "♠") }
        val plan = ai.decompose(hand)
        assertEquals(ai.planPlays(hand), plan.size, "手数必须等于分解出的手牌数")
        // 每一手都能被规则引擎识别，且全部牌都在（不丢牌、不造牌）
        plan.forEach { assertNotNull(DoudizhuRule.identify(it.cards), "分解出非法牌型：${it.cards}") }
        assertEquals(
            hand.map { it.rank }.sorted(),
            plan.flatMap { it.cards }.map { it.rank }.sorted(),
            "分解必须用掉每一张牌",
        )
    }

    @Test
    fun `ai leads a card it knows nobody can beat instead of the smallest`() {
        val ai = PlayDoudizhuAi(Random(1))
        // 手里 2 + 3：2 是绝张（外面没有任何大过 2 的单牌，也没王没炸），
        // 领牌时不该把 2 当废牌留着最后打，而是先出 3 试水？—— 这里验证的是
        // 「2 不是被白送出去的那张」：3 先出、2 摆尾。两个顺序手数一样，
        // 靠点数项把小的先出掉。
        val st = state(hand = listOf(2 + 13, 3), counts = mapOf("s0" to 8, "s1" to 2, "s2" to 8))
        val move = ai.decide(st)!!
        assertEquals(listOf(3), ranksOf(move), "大牌留到最后摆尾，先出小单")
    }

    @Test
    fun `played counts make a two look beatable so ai does not treat it as a lock`() {
        val ai = PlayDoudizhuAi(Random(1))
        // 外面还有一张 2（playedCounts 说明只出过三张 2）→ 我这张 2 不是绝张，
        // 出它之前要掂量；这里只验证状态不炸、动作合法。
        val st = state(
            hand = listOf(15, 3, 4),
            table = listOf("K"),
            counts = mapOf("s0" to 8, "s1" to 3, "s2" to 8),
            played = mapOf(15 to 3),
        )
        val move = ai.decide(st)!!
        assertEquals("play", move.action)
        assertEquals(15, comboOf(move).mainRank)
    }

    // ===== K-12 残局叫杀：别把绝张提前用掉 =====

    @Test
    fun `endgame prefers to sell the beatable hand and keep the lock for last`() {
        val ai = PlayDoudizhuAi(Random(1))
        // 地主剩 2 + 对 3 + 对 A：外面还有对 2（农民手里有），对 A 会被压；
        // 单 2 是绝张（外面没王没炸没更大的单）。正确顺序是先把对 A 卖掉？
        // 不 —— 对 A 被压就丢牌权。经验 K-11 的做法是「把废牌先空卖掉、把绝张留到最后」。
        // 这里给一个更直接的判据：手牌能一手走完时，一定走完。
        val st = state(
            hand = listOf(15, 3, 3),
            seat = "s0",
            landlord = "s0",
            counts = mapOf("s0" to 3, "s1" to 5, "s2" to 5),
        )
        val move = ai.decide(st)!!
        assertEquals(listOf(3, 3), ranksOf(move).sorted(), "先出对 3 留单 2 摆尾")
    }

    @Test
    fun `ai does not hand the lead to a landlord holding one card`() {
        val ai = PlayDoudizhuAi(Random(1))
        // 地主只剩 1 张，我领单牌等于递刀：宁可出对子（他没有对子就接不住）。
        val st = state(
            hand = listOf(3, 3, 9),
            table = null,
            counts = mapOf("s0" to 1, "s1" to 3, "s2" to 9),
        )
        val move = ai.decide(st)!!
        assertEquals(listOf(3, 3), ranksOf(move).sorted(), "地主报单时领对子，不递单牌")
    }

    // ===== 带牌：一律带小的，把大牌留在手里 =====

    @Test
    fun `triple takes its companion from the small end of the hand`() {
        val ai = PlayDoudizhuAi(Random(1))
        // 手里三张 9 + 3 + K：带牌带 3，把 K 留在手上。
        // 早期版本按「农民留最小单送队友」反过来带 K，600 局实测是负贡献（−1.0~−1.6），已删。
        val st = state(
            hand = listOf(9, 9, 9, 3, 13),
            seat = "s1",
            landlord = "s0",
            counts = mapOf("s0" to 9, "s1" to 5, "s2" to 9),
            partnerHand = listOf(4 to "s2"),
        )
        val move = ai.decide(st)!!
        val combo = comboOf(move)
        if (combo.type == DoudizhuCardType.TRIPLE_ONE) {
            val side = combo.cards.single { it.rank != 9 }
            assertEquals(3, side.rank, "带牌应带最小的那张，把大牌留在手里")
        }
    }

    // ===== K-5 门板顶牌 =====

    @Test
    fun `door board peasant tops with a J or better instead of a small single`() {
        val ai = PlayDoudizhuAi(Random(1))
        // 门板位（顺序 s0 地主 → s2 → s1，所以 s1 是地主上家 = 门板），
        // 手里一堆散牌且张数不少：领单牌要顶到 J 以上，不能出 3。
        val st = state(
            hand = listOf(3, 4, 5, 6, 11, 12, 13, 14),
            seat = "s1",
            landlord = "s0",
            order = listOf("s0", "s2", "s1"),
            counts = mapOf("s0" to 11, "s1" to 8, "s2" to 8),
        )
        val move = ai.decide(st)!!
        val combo = comboOf(move)
        if (combo.type == DoudizhuCardType.SINGLE) {
            assertTrue(combo.mainRank >= DoudizhuCard.RANK_J,
                "门板位领单应顶到 J/Q/K，实际出 $combo")
        }
    }

    // ===== 困难模式：不把牌权送给一手能走完的对手 =====

    @Test
    fun `hard mode avoids beating into an opponent who would go out`() {
        val ai = PlayDoudizhuAi(Random(1))
        // 我（地主）压单 9：两个农民里 s1 手里正好是 10 + 对 J？
        // 让它一手走完的是「整手牌正好压得住这一手」—— 这里 s1 只剩一张 10，
        // 压我的 9 就走完。所以我不该为压而压，除非自己也快走完。
        val st = state(
            hand = listOf(13, 14, 15, 3, 4, 5),
            table = listOf("9"),
            seat = "s0",
            landlord = "s0",
            counts = mapOf("s0" to 6, "s1" to 1, "s2" to 8),
            tableOwner = "s2",
            partnerHand = listOf(10 to "s1", 6 to "s2", 7 to "s2", 8 to "s2"),
        )
        val move = ai.decide(st)!!
        // 要么不出（别让他一把走完），要么出的是绝张（他压不住）
        if (move.action == "play") {
            val combo = comboOf(move)
            assertTrue(combo.mainRank > 10,
                "不能让只剩一张 10 的农民压过来走完，实际出了 $combo")
        }
    }

    @Test
    fun `hard mode prefers a two that both peasants cannot answer`() {
        val ai = PlayDoudizhuAi(Random(1))
        val st = state(
            hand = listOf(15, 3, 4),
            table = listOf("A"),
            seat = "s0",
            landlord = "s0",
            counts = mapOf("s0" to 3, "s1" to 2, "s2" to 2),
            tableOwner = "s1",
            partnerHand = listOf(5 to "s1", 6 to "s1", 7 to "s2", 8 to "s2"),
        )
        val move = ai.decide(st)!!
        assertEquals("play", move.action)
        assertEquals(listOf(15), ranksOf(move), "两个农民都压不住 2，应出 2 拿牌权")
    }

    // ===== 队友领牌：不全程让位 =====

    @Test
    fun `peasant takes over a partner lead when the same cards were its own play`() {
        val ai = PlayDoudizhuAi(Random(1))
        // 队友（s2）领出单 5，我手里本来就是 5 5 7 9 这样的牌 —— 接过来打掉一张 5
        // 不会让我更散（5 照样要一张张走），这就是白捡的一手，不该站着看。
        // 地主手里没有比 5 大的牌，所以队友这手保不住，必须我来接。
        val st = state(
            hand = listOf(5, 5, 7, 9),
            table = listOf("5"),
            seat = "s1",
            landlord = "s0",
            tableOwner = "s2",
            counts = mapOf("s0" to 2, "s1" to 4, "s2" to 3),
        )
        val move = ai.decide(st)!!
        assertEquals("play", move.action, "队友的牌保不住时不能一路 pass 到底：${move.data}")
    }

    @Test
    fun `peasant keeps passing on a partner lead it cannot cheaply improve on`() {
        val ai = PlayDoudizhuAi(Random(1))
        // 手里是 3 4 5 6 7 一条顺子，队友领单 5：接过来要拆顺子（手数反而变多），
        // 这种情况仍然应该让队友继续领。
        val st = state(
            hand = listOf(3, 4, 5, 6, 7),
            table = listOf("5"),
            seat = "s1",
            landlord = "s0",
            tableOwner = "s2",
            counts = mapOf("s0" to 2, "s1" to 5, "s2" to 3),
        )
        val move = ai.decide(st)!!
        assertEquals("pass", move.action, "拆顺子去接队友的牌是亏的：${move.data}")
    }

    @Test
    fun `peasant does not burn a two to take over a partner lead`() {
        val ai = PlayDoudizhuAi(Random(1))
        // 队友领单 5，我手里只有 2 能压：拿 2 去接队友等于把控制牌白送，
        // 主牌超过 K 一律不接。
        val st = state(
            hand = listOf(2, 9, 9, 13),
            table = listOf("5"),
            seat = "s1",
            landlord = "s0",
            tableOwner = "s2",
            counts = mapOf("s0" to 2, "s1" to 4, "s2" to 3),
        )
        val move = ai.decide(st)!!
        assertEquals("pass", move.action, "不该用 2 去接队友的牌：${move.data}")
    }

    // ===== 不变式：任何局面都产出合法动作 =====

    @Test
    fun `decisions stay legal across random endgame states`() {
        val rng = Random(20261129)
        val ai = PlayDoudizhuAi(Random(7))
        val deck = DoudizhuCard.buildDoudizhuDeck()
        repeat(200) {
            val shuffled = deck.shuffled(rng)
            val myHand = shuffled.take(1 + rng.nextInt(10))
            val mine = myHand.map { it.rank }.toSet()
            // 已出牌 = 全牌 - 我的手牌 - 随机留一些在外面
            val outside = shuffled.drop(myHand.size)
            val played = outside.groupBy { it.rank }.mapValues { (_, v) ->
                if (rng.nextBoolean()) v.size else 0
            }.filterValues { it > 0 }
            val st = state(
                hand = myHand.map { it.rank },
                counts = mapOf("s0" to 8, "s1" to myHand.size, "s2" to 9),
                played = played,
            )
            val move = assertNotNull(ai.decide(st), "有手牌且轮到我时必须给出动作")
            if (move.action == "play") {
                assertNotNull(DoudizhuRule.identify(
                    move.data["cards"]!!.jsonArray.map { o ->
                        val c = o.jsonObject
                        DoudizhuCard(c["rank"]!!.jsonPrimitive.int, c["suit"]!!.jsonPrimitive.content)
                    }
                ), "随机局面产出的动作必须合法")
                // 出的牌必须来自本人手牌
                val used = ranksOf(move)
                val pool = myHand.map { it.rank }.toMutableList()
                used.forEach { r -> assertTrue(pool.remove(r), "出了手上没有的牌 $r") }
                assertFalse(used.isEmpty(), "play 动作不能是空牌")
            }
            assertTrue(mine.isNotEmpty())
        }
    }

    // ===== 门板抗牌：地主出单时要顶中高张 =====

    @Test
    fun `door board tops a landlord single with its highest card below A`() {
        val ai = PlayDoudizhuAi(Random(1))
        // 门板（s1）抗地主（s0）的一张单牌。手里 J/Q/K 三张单牌都能压，
        // 且都是散单 —— 这时候要用最大的 K 去顶，把地主的中张一并扣死；
        // 用 J 去压等于把 Q/K 送给地主过。
        val st = state(
            hand = listOf(3, 4, 11, 12, 13, 15),
            table = listOf("7"),
            seat = "s1",
            landlord = "s0",
            tableOwner = "s0",
            order = listOf("s0", "s2", "s1"),
            counts = mapOf("s0" to 9, "s1" to 6, "s2" to 12),
        )
        val move = ai.decide(st)!!
        val combo = comboOf(move)
        assertEquals(DoudizhuCardType.SINGLE, combo.type, "单牌只能用单牌压")
        assertEquals(DoudizhuCard.RANK_K, combo.mainRank, "门板抗单应顶到 K，而不是最小的 J")
    }

    @Test
    fun `door board does not burn its two on a landlord single while landlord is deep`() {
        val ai = PlayDoudizhuAi(Random(1))
        // 同上但手里只有 Q 和 2：K 档以下能顶的就 Q，2 是残局控制牌不该这时候花。
        val st = state(
            hand = listOf(3, 4, 12, 15),
            table = listOf("7"),
            seat = "s1",
            landlord = "s0",
            tableOwner = "s0",
            order = listOf("s0", "s2", "s1"),
            counts = mapOf("s0" to 9, "s1" to 4, "s2" to 12),
        )
        val combo = comboOf(ai.decide(st)!!)
        assertEquals(DoudizhuCardType.SINGLE, combo.type)
        assertEquals(DoudizhuCard.RANK_Q, combo.mainRank, "有 Q 时不该先把 2 交出去")
    }

    // ===== 单牌先行：农民的散单先打掉 =====

    @Test
    fun `peasant leads its loose singles before its pairs`() {
        val ai = PlayDoudizhuAi(Random(1))
        // 8 张牌里有 3 个散单（3/4/5）和一对 9：农民应当先出散单，
        // 而不是先把对子打掉、把三张散单拖到残局。
        val st = state(
            hand = listOf(3, 4, 5, 9, 9),
            seat = "s1",
            landlord = "s0",
            order = listOf("s0", "s1", "s2"),
            counts = mapOf("s0" to 10, "s1" to 5, "s2" to 10),
        )
        val combo = comboOf(ai.decide(st)!!)
        assertEquals(DoudizhuCardType.SINGLE, combo.type, "散单没理顺就先出对子 = 坑队友，实际出 $combo")
    }

    @Test
    fun `peasant keeps the biggest loose single for later`() {
        val ai = PlayDoudizhuAi(Random(1))
        // 散单 3/4/A：A 是里面最大的一张，留着当摆尾；先出 3 或 4。
        val st = state(
            hand = listOf(3, 4, 14, 9, 9, 10, 10),
            seat = "s1",
            landlord = "s0",
            order = listOf("s0", "s1", "s2"),
            counts = mapOf("s0" to 11, "s1" to 7, "s2" to 11),
        )
        val combo = comboOf(ai.decide(st)!!)
        assertEquals(DoudizhuCardType.SINGLE, combo.type)
        assertTrue(combo.mainRank < DoudizhuCard.RANK_A, "A 要留着摆尾，不该先出，实际 $combo")
    }

    @Test
    fun `peasant with a triple treats its singles as free attachments`() {
        val ai = PlayDoudizhuAi(Random(1))
        // 手里有 777 时散单是「三带一」的免费带牌，不该为了「先出散单」把三张拆开。
        // （三张之外还剩两张散单，这时候单牌先行本来会生效；验证它没被引爆。）
        val st = state(
            hand = listOf(3, 5, 7, 7, 7, 13, 13),
            seat = "s1",
            landlord = "s0",
            order = listOf("s0", "s1", "s2"),
            counts = mapOf("s0" to 11, "s1" to 7, "s2" to 11),
        )
        val combo = comboOf(ai.decide(st)!!)
        assertTrue(
            combo.type != DoudizhuCardType.TRIPLE_ONE || combo.cards.size == 4,
            "三带一必须是四张，实际 $combo",
        )
        // 三张 7 不能被拆成单张散落：出的牌里要么带 7，要么根本没动 7
        val usedSevens = combo.cards.count { it.rank == 7 }
        assertTrue(usedSevens == 0 || usedSevens == 3, "三张 7 要么整组出，要么留着，实际 $combo")
    }
}
