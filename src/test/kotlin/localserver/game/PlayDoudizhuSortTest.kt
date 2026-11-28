package localserver.game

import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.int
import kotlin.test.Test
import kotlin.test.assertEquals
import localserver.game.PlayDoudizhu
import localserver.game.Room
import localserver.game.Seat
import localserver.module.Play

/**
 * 斗地主「自动理牌」测试。
 *
 * 发牌后与地主拿到底牌后，手牌必须是「点数从大到小」的有序序列 ——
 * 玩家一进房看到的就是理好的牌，不必自己在页面上拖。
 */
class PlayDoudizhuSortTest {

    private fun room(): Room {
        val r = Room("SORT", Play.DOUDIZHU)
        listOf("s0", "s1", "s2").forEachIndexed { i, id ->
            r.seats[id] = Seat(id).also { it.name = "玩家${i + 1}"; it.online = true }
        }
        r.hostSeat = "s0"
        return r
    }

    @Test
    fun `dealt hands are sorted from high rank to low`() {
        val r = room()
        assertEquals(null, r.engine.start(r))
        val e = r.engine as PlayDoudizhu
        // 通过 gameState 读手牌（与前端同一份数据），验证顺序已理好
        listOf("s0", "s1", "s2").forEach { seat ->
            val hand: List<Int> = e.gameState(r, seat)["hand"]!!.jsonArray.map {
                it.jsonObject["rank"]!!.jsonPrimitive.int
            }
            assertEquals(17, hand.size)
            assertEquals(hand.sortedDescending(), hand, "$seat 的手牌应已按点数降序理好")
        }
    }

    @Test
    fun `landlord hand stays sorted after taking the bottom cards`() {
        val r = room()
        assertEquals(null, r.engine.start(r))
        val e = r.engine as PlayDoudizhu
        // 座次每局打乱，先叫分的不一定是 s0：按服务端下发的 turnSeat 叫，再取实际地主验证
        val first = e.gameState(r, "s0")["turnSeat"]!!.jsonPrimitive.content
        e.action(r, first, "bid", kotlinx.serialization.json.buildJsonObject {
            put("score", kotlinx.serialization.json.JsonPrimitive(3))
        })
        val landlord = e.gameState(r, first)["landlordSeat"]!!.jsonPrimitive.content
        assertEquals(first, landlord, "叫到 3 分应立即成为地主")
        val hand: List<Int> = e.gameState(r, landlord)["hand"]!!.jsonArray.map {
            it.jsonObject["rank"]!!.jsonPrimitive.int
        }
        assertEquals(20, hand.size, "地主 17 + 底牌 3")
        assertEquals(hand.sortedDescending(), hand, "并入底牌后仍须保持降序")
    }
}
