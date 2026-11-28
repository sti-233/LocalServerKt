package localserver.game

import kotlinx.serialization.json.*
import java.util.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import localserver.game.PlayDoudizhu
import localserver.game.Room
import localserver.game.Seat
import localserver.module.Play

/**
 * 斗地主「每局开始打乱座次」测试（与 UNO 同口径）。
 *
 * 生产引擎默认 [PlayDoudizhu] 的 `shuffleSeats = true`：发牌前把参战座位重排一次，
 * 叫分顺序、出牌方向、前端玩家列表都跟着新序走。这里从**真实工厂**造房，
 * 验证三件事：① 日志写明座次；② 洗的是排列不是成员；③ `view` 的玩家列表按新序展示；
 * ④ 连开两局座次会重排；⑤ `shuffleSeats = false` 仍保持插入序（既有固定种子用例的确定性来源）。
 */
class PlayDoudizhuSeatShuffleTest {

    private fun newRoom(engineShuffle: Boolean = true, seed: Long = 20261122L): Room {
        val room = Room("SHUF", Play.DOUDIZHU)
        listOf("甲", "乙", "丙").forEachIndexed { i, n ->
            val id = "s$i"
            room.seats[id] = Seat(id).also {
                it.name = n
                it.online = true
            }
        }
        room.hostSeat = "s0"
        val f = Room::class.java.getDeclaredField("engine")
        f.isAccessible = true
        f.set(room, PlayDoudizhu(Random(seed), shuffleSeats = engineShuffle))
        return room
    }

    /** 从「本局座次已打乱：甲 → 丙 → 乙」这条日志里还原座位 id 顺序（取最近一条）。 */
    private fun loggedOrder(room: Room): List<String> {
        val line = room.log.lastOrNull {
            it["text"]!!.jsonPrimitive.content.contains("座次已打乱")
        } ?: error("开局日志应写明座次打乱：${room.log.map { it["text"]!!.jsonPrimitive.content }}")
        val names = line["text"]!!.jsonPrimitive.content.substringAfter("：").split(" → ")
        return names.map { name -> room.seats.entries.first { it.value.name == name }.key }
    }

    @Test
    fun `each new round reshuffles the seat order`() {
        val room = newRoom()
        assertEquals(null, room.engine.start(room))
        val orderIds = loggedOrder(room)
        assertEquals(3, orderIds.distinct().size, "座次应含全员且互不重复")
        assertEquals(setOf("s0", "s1", "s2"), orderIds.toSet(), "打乱的是排列，不是成员")
        // 叫分从座次第一位开始，不再固定为入座序的 s0
        val st = room.engine.view(room, "s0")
        assertEquals(orderIds.first(), st["turnSeat"]!!.jsonPrimitive.content)
    }

    @Test
    fun `player list follows the shuffled seat order instead of insertion order`() {
        val room = newRoom()
        assertEquals(null, room.engine.start(room))
        val viewOrder = room.engine.view(room, "s0")["players"]!!.jsonArray.map {
            it.jsonObject["id"]!!.jsonPrimitive.content
        }
        assertEquals(loggedOrder(room), viewOrder, "前端玩家列表应反映打乱后的座次")
    }

    @Test
    fun `two consecutive games do not keep the same seat order`() {
        // 3 人只有 6 种排列，单局撞上同一序的概率是 1/6；连开 8 局全撞上才判失败，
        // 用固定种子保证可复现，同时容忍随机本身偶尔给出同一排列。
        val room = newRoom()
        val orders = mutableListOf<List<String>>()
        repeat(8) {
            room.engine.endGame(room)
            assertEquals(null, room.engine.start(room))
            orders.add(loggedOrder(room))
        }
        assertTrue(
            orders.distinct().size > 1,
            "连开 8 局座次应当重排过，实际始终是：${orders.first()}"
        )
    }

    @Test
    fun `redeal after nobody bids also reshuffles`() {
        val room = newRoom()
        assertEquals(null, room.engine.start(room))
        // 依当前叫分顺序依次不叫，触发全不叫重发（D-02）
        repeat(3) {
            val seat = room.engine.view(room, "s0")["turnSeat"]!!.jsonPrimitive.content
            room.engine.action(room, seat, "bid", buildJsonObject { put("score", JsonPrimitive(0)) })
        }
        assertEquals("bidding", room.engine.phase, "全不叫应重发并回到叫分阶段")
        val shuffleLines = room.log.filter {
            it["text"]!!.jsonPrimitive.content.contains("座次已打乱")
        }
        assertEquals(2, shuffleLines.size, "重发牌应当再洗一次座次并再写一条日志")
        shuffleLines.forEach { line ->
            assertEquals(3, line["text"]!!.jsonPrimitive.content.substringAfter("：").split(" → ").size)
        }
    }

    @Test
    fun `shuffle can be turned off for deterministic tests`() {
        val room = newRoom(engineShuffle = false)
        assertEquals(null, room.engine.start(room))
        val viewOrder = room.engine.view(room, "s0")["players"]!!.jsonArray.map {
            it.jsonObject["id"]!!.jsonPrimitive.content
        }
        assertEquals(listOf("s0", "s1", "s2"), viewOrder, "关闭打乱时应保持入座序")
        assertTrue(room.log.none { it["text"]!!.jsonPrimitive.content.contains("座次已打乱") })
        assertEquals("s0", room.engine.view(room, "s0")["turnSeat"]!!.jsonPrimitive.content)
    }
}
