package localserver.game

import kotlinx.serialization.json.*
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import localserver.game.DoudizhuScoring
import localserver.game.PlayDoudizhu
import localserver.game.Room
import localserver.game.Seat
import localserver.module.Play

/**
 * 斗地主规则引擎流程自测（T5 / A1）。
 *
 * 规则依据：docs/doudizhu-scope-ac.md SC-01~SC-07、SC-12~SC-14。
 * 说明：Room 的 game 字段用 UNO 构造（T5 不改 Play.kt 的游戏工厂，T7 才接入 doudizhu），
 * 再反射替换 engine 为 [PlayDoudizhu]，与 PlayUnoTest 的做法一致。
 */
class PlayDoudizhuTest {

    private fun newRoom(): Room {
        val room = Room("TEST", Play.UNO)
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
        f.set(room, PlayDoudizhu(java.util.Random(20261122L), shuffleSeats = false))
        return room
    }

    private fun engine(room: Room) = room.engine as PlayDoudizhu

    private fun act(
        room: Room,
        seat: String,
        action: String,
        data: JsonObject = JsonObject(emptyMap()),
    ): List<String> = engine(room).action(room, seat, action, data)

    private fun state(room: Room, seat: String): JsonObject =
        engine(room).gameState(room, seat)

    private fun bid(room: Room, seat: String, score: Int) =
        act(room, seat, "bid", buildJsonObject { put("score", JsonPrimitive(score)) })

    /** 从本人手牌里取一张，构造出牌 data。 */
    private fun singlePlayData(room: Room, seat: String, handIndex: Int = 0): JsonObject {
        val hand = state(room, seat)["hand"]!!.jsonArray
        val card = hand[handIndex].jsonObject
        return buildJsonObject {
            put("cards", buildJsonArray {
                add(buildJsonObject {
                    put("rank", JsonPrimitive(card["rank"]!!.jsonPrimitive.int))
                    put("suit", JsonPrimitive(card["suit"]!!.jsonPrimitive.content))
                })
            })
        }
    }

    @Test
    fun `deal gives each 17 cards and hides bottom and others`() {
        val room = newRoom()
        assertEquals(null, engine(room).start(room))
        assertEquals("bidding", engine(room).phase)
        val s0 = state(room, "s0")
        assertEquals(17, s0["hand"]!!.jsonArray.size)
        assertEquals(17, s0["handCounts"]!!.jsonObject["s0"]!!.jsonPrimitive.int)
        assertEquals(17, s0["handCounts"]!!.jsonObject["s1"]!!.jsonPrimitive.int)
        assertEquals(17, s0["handCounts"]!!.jsonObject["s2"]!!.jsonPrimitive.int)
        assertNull(s0["bottom"]?.takeIf { it !is JsonNull }) // 定地主前底牌不可见
        // 52 张普通牌 + 3 底牌：三人手牌合计 51，底牌 3（总数由牌模型保证 54）
        assertEquals(51, listOf("s0", "s1", "s2").sumOf {
            state(room, it)["hand"]!!.jsonArray.size
        })
    }

    @Test
    fun `bidding must exceed highest score`() {
        val room = newRoom()
        engine(room).start(room)
        bid(room, "s0", 1)
        // s1 叫 1 不高于已叫分，必须被拒
        val e = assertFailsWith<PlayError> { bid(room, "s1", 1) }
        assertTrue(e.message!!.contains("必须比已叫分高"))
        bid(room, "s1", 3)
        // 叫到 3 分立即定地主
        assertEquals("playing", engine(room).phase)
        assertEquals("s1", state(room, "s0")["landlordSeat"]!!.jsonPrimitive.content)
    }

    @Test
    fun `all pass redeals`() {
        val room = newRoom()
        engine(room).start(room)
        bid(room, "s0", 0)
        bid(room, "s1", 0)
        bid(room, "s2", 0)
        // 全不叫重发：仍在叫分阶段，三人重新各 17 张
        assertEquals("bidding", engine(room).phase)
        assertEquals(17, state(room, "s0")["hand"]!!.jsonArray.size)
    }

    @Test
    fun `landlord takes bottom and leads first`() {
        val room = newRoom()
        engine(room).start(room)
        bid(room, "s0", 3)
        val st = state(room, "s0")
        assertEquals(20, st["hand"]!!.jsonArray.size) // 17 + 3 底牌
        assertEquals(3, st["bottom"]!!.jsonArray.size)
        assertEquals("s0", st["turnSeat"]!!.jsonPrimitive.content)
        assertEquals("s0", st["landlordSeat"]!!.jsonPrimitive.content)
    }

    @Test
    fun `illegal play returns identifiable error`() {
        val room = newRoom()
        engine(room).start(room)
        bid(room, "s0", 3)
        // 不是本人回合
        val e1 = assertFailsWith<PlayError> { act(room, "s1", "play", singlePlayData(room, "s1")) }
        assertTrue(e1.message!!.contains("NOT_YOUR_TURN"))
        // 空出牌
        val e2 = assertFailsWith<PlayError> {
            act(room, "s0", "play", buildJsonObject { put("cards", buildJsonArray {}) })
        }
        assertTrue(e2.message!!.contains("EMPTY_PLAY"))
    }

    @Test
    fun `pass is allowed when table has cards and turn rotates`() {
        val room = newRoom()
        engine(room).start(room)
        bid(room, "s0", 3)
        act(room, "s0", "play", singlePlayData(room, "s0", 0))
        // s1 选择不出，回合应轮到 s2
        val lines = act(room, "s1", "pass")
        assertTrue(lines.any { it.contains("不出") })
        assertEquals("s2", state(room, "s1")["turnSeat"]!!.jsonPrimitive.content)
        // 桌面无牌时不能不出（自由首引）
        act(room, "s2", "pass")
        val e = assertFailsWith<PlayError> { act(room, "s0", "pass") }
        assertTrue(e.message!!.contains("PASS_NO_TABLE_CARDS"))
    }

    @Test
    fun `engine spring and anti-spring settlement`() {
        val room = newRoom()
        engine(room).start(room)
        bid(room, "s0", 2) // s0 叫 2 分
        bid(room, "s1", 0)
        bid(room, "s2", 0) // 三人叫完，s0 以 2 分成为地主，底分 2
        // 通过反射调用私有 settle，直接构造结算场景，避免依赖随机发牌
        val m = PlayDoudizhu::class.java.getDeclaredMethod(
            "settle", Room::class.java, String::class.java, java.util.List::class.java,
        )
        m.isAccessible = true

        // 场景 a：地主出完、两农民一张未出 = 春天。倍数仅由春天 ×2（=mult 2），
        // 每份 = 底分2 × 倍数2 = 4，地主得 +8、两农民各 -4（R-34/R-35 对称口径）。
        // 注意：春天本身只翻一倍，底分不得重复乘入倍数（否则底分被平方）。
        val linesA = mutableListOf<String>()
        m.invoke(engine(room), room, "s0", linesA)
        val stA = state(room, "s0")
        assertEquals("finished", stA["phase"]!!.jsonPrimitive.content)
        assertEquals(8, stA["scores"]!!.jsonObject["s0"]!!.jsonPrimitive.int)
        assertEquals(-4, stA["scores"]!!.jsonObject["s1"]!!.jsonPrimitive.int)
        assertTrue(stA["result"]!!.jsonPrimitive.content.contains("地主胜"))
        assertTrue(linesA.any { it.contains("春天") })
    }

    @Test
    fun `settle scores are symmetric and sum to zero`() {
        // 直接用计分模块验证对称与算例（R-35/R-36 / SC-12/13）
        val landlordWin = DoudizhuScoring.settle(true, 2, 4)
        assertEquals(listOf(16, -8, -8), landlordWin)
        assertEquals(0, landlordWin.sum())
        val peasantWin = DoudizhuScoring.settle(false, 2, 4)
        assertEquals(listOf(-16, 8, 8), peasantWin)
        assertEquals(0, peasantWin.sum())
        // 倍数只由翻倍项决定，与底分无关：1 炸弹 + 1 火箭 = ×4，再加春天 = ×8
        assertEquals(4, DoudizhuScoring.multiplier(1, 1, false, false))
        assertEquals(8, DoudizhuScoring.multiplier(1, 1, true, false))
    }

    @Test
    fun `R36 example multiplier feeds settle without squaring the base`() {
        // 端到端对拍：倍数 → 结算，锁死两函数口径一致，防止底分被重复乘入。
        // R-36：底分 2、1 炸弹 + 1 火箭（×4）、农民先出完 → 地主 -16、两农民各 +8。
        val mult = DoudizhuScoring.multiplier(bombCount = 1, rocketCount = 1, spring = false, antiSpring = false)
        assertEquals(4, mult)
        assertEquals(listOf(-16, 8, 8), DoudizhuScoring.settle(false, 2, mult))

        // 春天场景：底分 2、春天 ×2 → 每份 4，地主胜 = [+8, -4, -4]
        val springMult = DoudizhuScoring.multiplier(bombCount = 0, rocketCount = 0, spring = true, antiSpring = false)
        assertEquals(2, springMult)
        assertEquals(listOf(8, -4, -4), DoudizhuScoring.settle(true, 2, springMult))
    }

    @Test
    fun `anti-spring branch doubles multiplier and settles symmetrically`() {
        // SC-14(c) 反春：地主只出过一手、农民先出完 → 反春 ×2。
        // 与春天分支分别断言，防止 antiSpring 参数被忽略时旧用例仍全绿（T9 补覆盖缺口）。
        val antiMult = DoudizhuScoring.multiplier(
            bombCount = 0, rocketCount = 0, spring = false, antiSpring = true,
        )
        assertEquals(2, antiMult)
        // 底分 2 × 倍数 2 = 每份 4；农民胜 → 地主 -8、两农民各 +4
        assertEquals(listOf(-8, 4, 4), DoudizhuScoring.settle(false, 2, antiMult))
        // 反春 + 一炸弹：倍数连乘为 ×4（反春 ×2 叠加炸弹 ×2），每份 8，农民胜对称得分
        val withBomb = DoudizhuScoring.multiplier(
            bombCount = 1, rocketCount = 0, spring = false, antiSpring = true,
        )
        assertEquals(4, withBomb)
        assertEquals(listOf(-16, 8, 8), DoudizhuScoring.settle(false, 2, withBomb))
    }
}
