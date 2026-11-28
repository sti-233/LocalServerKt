package localserver.game

import kotlinx.serialization.json.*
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import localserver.game.CardCombo
import localserver.game.DoudizhuCard
import localserver.game.DoudizhuCardType
import localserver.game.DoudizhuRejectCode
import localserver.game.DoudizhuRejection
import localserver.game.PlayDoudizhu
import localserver.game.Room
import localserver.game.Seat
import localserver.module.Play

/**
 * T7 服务端不可出原因数据契约测试。
 *
 * 覆盖：
 * - A2 原因码字段可复核：DoudizhuRejectCode 四类 + PlayError.code 稳定码。
 * - 质量要求1：细分码与既有 PlayError code 语义一致（CANNOT_BEAT 前缀兼容）。
 * - 质量要求2：只细分原因、不改裁决判据（合法/非法 verdict 与旧实现一致）。
 * - 质量要求3：原因数据不携带任何手牌字段（数据类只有 code/message 两个字段）。
 * - 质量要求4：覆盖不可出四类原因路径。
 */
class DoudizhuRejectCodeTest {

    private fun engine(): PlayDoudizhu = PlayDoudizhu(Random(20261122L), shuffleSeats = false)

    private fun method(name: String, vararg types: Class<*>): Method =
        PlayDoudizhu::class.java.getDeclaredMethod(name, *types).also { it.isAccessible = true }

    private fun field(name: String): Field =
        PlayDoudizhu::class.java.getDeclaredField(name).also { it.isAccessible = true }

    private fun c(rank: Int, suit: String = "♠") = DoudizhuCard(rank, suit)

    /** 纯函数：调用私有的 classifyCannotBeat，验证压不过的四类细分。 */
    private fun classify(play: CardCombo, table: CardCombo): DoudizhuRejectCode {
        val m = method(
            "classifyCannotBeat",
            CardCombo::class.java, CardCombo::class.java,
        )
        return m.invoke(engine(), play, table) as DoudizhuRejectCode
    }

    private fun combo(type: DoudizhuCardType, rank: Int, n: Int): CardCombo =
        CardCombo(type, rank, List(n) { c(rank) }, n)

    @Test
    fun `cannot beat count differs is classified as count`() {
        // 桌面对 10（2 张），手上一张单 9（1 张）：张数不符
        val table = combo(DoudizhuCardType.PAIR, 10, 2)
        val play = combo(DoudizhuCardType.SINGLE, 9, 1)
        assertEquals(DoudizhuRejectCode.CANNOT_BEAT_COUNT, classify(play, table))
    }

    @Test
    fun `cannot beat same length different type is classified as type`() {
        // 桌面三张 10（TRIPLE，长 3），手上 3-4-5 顺子（STRAIGHT，长 3）：同张数不同牌型
        val table = combo(DoudizhuCardType.TRIPLE, 10, 3)
        val play = CardCombo(DoudizhuCardType.STRAIGHT, 5, listOf(c(3), c(4), c(5)), 3)
        assertEquals(DoudizhuRejectCode.CANNOT_BEAT_TYPE, classify(play, table))
    }

    @Test
    fun `cannot beat same type same count lower rank is classified as rank`() {
        val table = combo(DoudizhuCardType.SINGLE, 10, 1)
        val play = combo(DoudizhuCardType.SINGLE, 6, 1)
        assertEquals(DoudizhuRejectCode.CANNOT_BEAT_RANK, classify(play, table))
    }

    @Test
    fun `cannot beat bomb table non bomb is classified as type`() {
        val table = combo(DoudizhuCardType.BOMB, 10, 4)
        val play = combo(DoudizhuCardType.PAIR, 12, 2)
        assertEquals(DoudizhuRejectCode.CANNOT_BEAT_TYPE, classify(play, table))
    }

    @Test
    fun `cannot beat bomb table lower bomb is classified as rank`() {
        val table = combo(DoudizhuCardType.BOMB, 10, 4)
        val play = combo(DoudizhuCardType.BOMB, 8, 4)
        assertEquals(DoudizhuRejectCode.CANNOT_BEAT_RANK, classify(play, table))
    }

    @Test
    fun `cannot beat rocket table is classified as rank`() {
        val table = combo(DoudizhuCardType.ROCKET, 17, 2)
        val play = combo(DoudizhuCardType.BOMB, 15, 4)
        assertEquals(DoudizhuRejectCode.CANNOT_BEAT_RANK, classify(play, table))
    }

    @Test
    fun `rejection data class carries only code and message no hand data`() {
        // 原因数据不携带任何手牌/底牌字段——防泄漏（质量要求3）
        val fields = DoudizhuRejection::class.java.declaredFields.map { it.name }.toSet()
        assertEquals(setOf("code", "message"), fields)
    }

    @Test
    fun `rejection text keeps CANNOT_BEAT prefix for backward compatible asserts`() {
        // 既有测试 contains("CANNOT_BEAT") 必须继续成立（质量要求1）
        val m = method("rejectionText", DoudizhuRejection::class.java)
        val r = DoudizhuRejection(
            DoudizhuRejectCode.CANNOT_BEAT_RANK, "点数不足以压过")
        val text = m.invoke(engine(), r) as String
        assertTrue(text.startsWith("CANNOT_BEAT_RANK:"), text)
        assertTrue(text.contains("CANNOT_BEAT"), text)
    }

    /** 用真实牌局驱动到 playing 阶段，构造一次非法出牌，断言 PlayError 带稳定 code。 */
    private fun playingRoom(): Room {
        val room = Room("RJT", Play.UNO)
        listOf("甲", "乙", "丙").forEachIndexed { i, n ->
            val id = "s$i"
            room.seats[id] = Seat(id).also { it.name = n; it.online = true }
        }
        room.hostSeat = "s0"
        val f = Room::class.java.getDeclaredField("engine")
        f.isAccessible = true
        f.set(room, engine())
        room.engine.start(room)
        room.engine.action(room, "s0", "bid", buildJsonObject { put("score", JsonPrimitive(3)) })
        assertEquals("playing", room.engine.phase)
        return room
    }

    @Test
    fun `empty play carries EMPTY_PLAY code through PlayError`() {
        val room = playingRoom()
        val e = assertFailsWith<PlayError> {
            room.engine.action(room, "s0", "play",
                buildJsonObject { put("cards", buildJsonArray {}) })
        }
        assertEquals("EMPTY_PLAY", e.code)
        assertTrue(e.message!!.startsWith("EMPTY_PLAY:"))
    }

    @Test
    fun `not your turn carries NOT_YOUR_TURN code and verdict unchanged`() {
        val room = playingRoom()
        // 非当前回合 s1 出单张：code 稳定、文案含既有 code（verdict 未变）
        val card = (room.engine as PlayDoudizhu).gameState(room, "s1")["hand"]!!.jsonArray[0].jsonObject
        val e = assertFailsWith<PlayError> {
            room.engine.action(room, "s1", "play", buildJsonObject {
                put("cards", buildJsonArray {
                    add(buildJsonObject {
                        put("rank", JsonPrimitive(card["rank"]!!.jsonPrimitive.int))
                        put("suit", JsonPrimitive(card["suit"]!!.jsonPrimitive.content))
                    })
                })
            })
        }
        assertEquals("NOT_YOUR_TURN", e.code)
        assertTrue(e.message!!.contains("NOT_YOUR_TURN"))
    }

    @Test
    fun `card not in hand carries CARD_NOT_IN_HAND code`() {
        val room = playingRoom()
        val e = assertFailsWith<PlayError> {
            room.engine.action(room, "s0", "play", buildJsonObject {
                put("cards", buildJsonArray {
                    add(buildJsonObject {
                        put("rank", JsonPrimitive(99))
                        put("suit", JsonPrimitive(""))
                    })
                })
            })
        }
        assertEquals("CARD_NOT_IN_HAND", e.code)
    }

    @Test
    fun `typed and legacy reject share the same verdict on sample cards`() {
        // 单一判据：typed 与旧签名对同一输入给出一致的「合法/非法」结论（质量要求2）
        val room = playingRoom()
        val ddz = room.engine as PlayDoudizhu
        val legacy = method("rejectPlay", Room::class.java, String::class.java, List::class.java)
        val typed = method(
            "rejectPlayTyped",
            Room::class.java, String::class.java, List::class.java,
        )
        val hand = ddz.gameState(room, "s0")["hand"]!!.jsonArray
        val cards = listOf(
            DoudizhuCard(hand[0].jsonObject["rank"]!!.jsonPrimitive.int,
                hand[0].jsonObject["suit"]!!.jsonPrimitive.content)
        )
        val legacyReject = legacy.invoke(ddz, room, "s0", cards) as String?
        val typedReject = typed.invoke(ddz, room, "s0", cards)
        assertEquals(legacyReject == null, typedReject == null,
            "typed 与 legacy 的合法/非法结论必须一致")
        if (typedReject != null) {
            assertNotNull((typedReject as DoudizhuRejection).code)
        }
    }
}
