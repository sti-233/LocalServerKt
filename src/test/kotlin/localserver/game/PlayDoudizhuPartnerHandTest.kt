package localserver.game

import kotlinx.serialization.json.*
import java.util.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import localserver.game.DoudizhuCard
import localserver.game.DoudizhuRule
import localserver.game.PlayDoudizhu
import localserver.game.PlayDoudizhuAi
import localserver.game.Room
import localserver.game.Seat
import localserver.module.Play

/**
 * 斗地主「机器人农民能看到队友手牌」的可见性契约测试。
 *
 * 这条功能只在**引擎侧**开口子：`gameState` 按座位裁剪后多下发一个 `partnerHand`。
 * 测试守住三个边界，防泄漏铁律不被它破坏：
 * 1. 只有「AI + 农民」拿得到，真人座位恒为空数组；
 * 2. 地主是对手，恒为空数组；
 * 3. 叫分阶段还没定阵营，一律为空数组。
 */
class PlayDoudizhuPartnerHandTest {

    private fun card(rank: Int, suit: String = "♠") = buildJsonObject {
        put("rank", JsonPrimitive(rank))
        put("suit", JsonPrimitive(suit))
        put("label", JsonPrimitive(DoudizhuCard(rank, suit).label()))
    }

    /** s0 地主 / s1 机器人农民 / s2 真人农民；关掉座次打乱以固定阵营。 */
    private fun engineRoom(): Room {
        val room = Room("AI1", Play.DOUDIZHU)
        listOf("地主", "AI农民", "真人农民").forEachIndexed { i, n ->
            room.seats["s$i"] = Seat("s$i").also {
                it.name = n
                it.online = true
                it.isAI = i == 1
            }
        }
        room.hostSeat = "s0"
        val f = Room::class.java.getDeclaredField("engine")
        f.isAccessible = true
        f.set(room, PlayDoudizhu(Random(20261122L), shuffleSeats = false))
        return room
    }

    @Test
    fun `only ai peasants can see the partner hand`() {
        val room = engineRoom()
        val e = room.engine as PlayDoudizhu
        assertNull(e.start(room))
        // s0 叫 3 分成为地主，进入出牌阶段
        e.action(room, "s0", "bid", buildJsonObject { put("score", JsonPrimitive(3)) })

        val aiPeasant = e.gameState(room, "s1")
        val humanPeasant = e.gameState(room, "s2")
        val landlord = e.gameState(room, "s0")

        assertTrue(aiPeasant["partnerHand"]!!.jsonArray.isNotEmpty(),
            "机器人农民应能看到另一个农民的手牌")
        assertTrue(humanPeasant["partnerHand"]!!.jsonArray.isEmpty(),
            "真人农民不能拿到别人的手牌（防泄漏）")
        assertTrue(landlord["partnerHand"]!!.jsonArray.isEmpty(),
            "地主是对手，不能看农民手牌")

        // 只给「另一个农民」那一份，内容与其本人 hand 一致。
        // partnerHand 每张牌额外带 `seat` 标明归属（困难模式下会混着多人的牌），
        // 比较时只比牌面三要素。
        fun faces(arr: JsonArray) = arr.map {
            val o = it.jsonObject
            listOf(
                o["rank"]!!.jsonPrimitive.int,
                o["suit"]!!.jsonPrimitive.content,
                o["label"]!!.jsonPrimitive.content,
            )
        }
        assertEquals(faces(humanPeasant["hand"]!!.jsonArray),
            faces(aiPeasant["partnerHand"]!!.jsonArray),
            "下发的应是队友手牌的完整副本")
        // 且每张都标了归属，AI 才能分清是谁的牌
        aiPeasant["partnerHand"]!!.jsonArray.forEach {
            assertEquals("s2", it.jsonObject["seat"]!!.jsonPrimitive.content,
                "常规模式下只有队友 s2 的那一份")
        }
    }

    @Test
    fun `bidding phase never exposes a partner hand`() {
        val room = engineRoom()
        val e = room.engine as PlayDoudizhu
        assertNull(e.start(room))
        // 还没定地主，没有阵营也就没有队友
        listOf("s0", "s1", "s2").forEach { seat ->
            assertTrue(e.gameState(room, seat)["partnerHand"]!!.jsonArray.isEmpty(),
                "$seat 在叫分阶段不该拿到 partnerHand")
        }
    }

    @Test
    fun `partner hand is gone again once the game ends`() {
        val room = engineRoom()
        val e = room.engine as PlayDoudizhu
        assertNull(e.start(room))
        e.action(room, "s0", "bid", buildJsonObject { put("score", JsonPrimitive(3)) })
        assertTrue(e.gameState(room, "s1")["partnerHand"]!!.jsonArray.isNotEmpty())

        e.endGame(room)
        assertTrue(e.gameState(room, "s1")["partnerHand"]!!.jsonArray.isEmpty(),
            "收局回到 waiting 后不该再留着上一局的队友手牌")
    }

    @Test
    fun `ai peasant drives a legal move from a state carrying the partner hand`() {
        val room = engineRoom()
        val e = room.engine as PlayDoudizhu
        assertNull(e.start(room))
        e.action(room, "s0", "bid", buildJsonObject { put("score", JsonPrimitive(3)) })

        // 地主首引，出一张最小的单牌把回合交给下游
        val lead = e.gameState(room, "s0")["hand"]!!.jsonArray.minByOrNull {
            it.jsonObject["rank"]!!.jsonPrimitive.int
        }!!.jsonObject
        e.action(room, "s0", "play", buildJsonObject {
            put("cards", buildJsonArray {
                add(buildJsonObject {
                    put("rank", JsonPrimitive(lead["rank"]!!.jsonPrimitive.int))
                    put("suit", JsonPrimitive(lead["suit"]!!.jsonPrimitive.content))
                })
            })
        })

        val st = e.gameState(room, "s1")
        assertTrue(st["isMyTurn"]!!.jsonPrimitive.boolean, "回合应已轮到 s1")
        assertTrue(st["partnerHand"]!!.jsonArray.isNotEmpty(), "机器人农民此刻应看得到队友的牌")
        val move = PlayDoudizhuAi(Random(5)).decide(st)
        assertNotNull(move)
        if (move.action == "play") {
            assertNotNull(DoudizhuRule.identify(move.data["cards"]!!.jsonArray.map { o ->
                val c = o.jsonObject
                DoudizhuCard(c["rank"]!!.jsonPrimitive.int, c["suit"]!!.jsonPrimitive.content)
            }), "带 partnerHand 的 state 产出的动作仍须是合法牌型")
        }
    }
}
