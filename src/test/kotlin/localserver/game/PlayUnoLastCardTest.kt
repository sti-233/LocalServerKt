package localserver.game

import kotlinx.serialization.json.*
import java.util.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import localserver.game.PlayUno
import localserver.game.RejectCode
import localserver.game.Room
import localserver.game.Seat
import localserver.game.UnoCard
import localserver.module.Play

/**
 * UNO「最后一张功能牌不许直接打」规则测试（所有 UNO 局生效）。
 *
 * 规则：手里只剩 1 张牌且是功能牌（所有非数字牌：跳过/反转/+2/万能/万能+4/乌龟），
 * 不能直接打出，必须**先摸一张**；摸完手牌变 2 张，就能打出原来那张功能牌。
 * 数字牌作为最后一张不受限制，照常可出。
 */
class PlayUnoLastCardTest {

    private fun room(vararg names: String, seed: Long = 20261123L): Room {
        val r = Room("LAST", Play.UNO)
        names.forEachIndexed { i, n ->
            val id = "s$i"
            r.seats[id] = Seat(id).also { it.name = n; it.online = true }
        }
        r.hostSeat = "s0"
        val f = Room::class.java.getDeclaredField("engine")
        f.isAccessible = true
        f.set(r, PlayUno(Random(seed), shuffleSeats = false))
        r.engine.voteSettleDelayMs = 0
        // 开局让 phase=playing，再摆精确前提
        assertNull(r.engine.start(r))
        return r
    }

    private fun engine(r: Room): PlayUno = r.engine as PlayUno

    private fun card(id: Int, color: String, kind: String, num: Int = -1) =
        UnoCard(id, color, kind, num)

    private fun act(r: Room, seat: String, action: String, data: JsonObject = JsonObject(emptyMap())) =
        engine(r).action(r, seat, action, data).also { it.forEach(r::addLog) }

    private fun play(r: Room, seat: String, id: Int, color: String? = null): List<String> {
        val data = buildJsonObject {
            put("cardId", JsonPrimitive(id))
            if (color != null) put("color", JsonPrimitive(color))
        }
        return act(r, seat, "play", data)
    }

    private fun state(r: Room, seat: String): JsonObject = engine(r).gameState(r, seat)

    private fun JsonObject.bool(k: String): Boolean = this[k]!!.jsonPrimitive.boolean

    /** 摆前提：顶牌红 7（当前色红），回合给 s0，s0 手上只留一张指定牌。 */
    private fun rig(r: Room, onlyCard: UnoCard) {
        engine(r).setHandForTest("s0", listOf(onlyCard))
        engine(r).setTopForTest(card(900, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 7), PlayUno.COLOR_RED)
        engine(r).setTurnForTest("s0")
    }

    @Test
    fun `last card function types are all refused with a clear code`() {
        val functionCards = listOf(
            card(1, PlayUno.COLOR_RED, PlayUno.KIND_SKIP),
            card(2, PlayUno.COLOR_RED, PlayUno.KIND_REVERSE),
            card(3, PlayUno.COLOR_RED, PlayUno.KIND_DRAW2),
            card(4, PlayUno.COLOR_WILD, PlayUno.KIND_WILD),
            card(5, PlayUno.COLOR_WILD, PlayUno.KIND_WILD4),
            card(6, PlayUno.COLOR_RED, PlayUno.KIND_TURTLE)
        )
        functionCards.forEach { c ->
            val r = room("甲", "乙", "丙")
            rig(r, c)
            val reject = engine(r).rejectPlay(r, "s0", c)
            assertEquals(RejectCode.LAST_CARD_FUNCTION, reject?.code, "${c.kind} 作为最后一张必须被拒")
            assertTrue(reject!!.message.contains("摸"), "提示要告诉玩家先摸牌：${reject.message}")
            assertTrue(state(r, "s0").bool("mustDrawBeforeLastFunction"), "前端应收到提示标记")
            // playable 里不该有这张牌（前端按钮不亮）
            assertFalse(state(r, "s0")["playable"]!!.jsonArray.map { it.jsonPrimitive.int }.contains(c.id))
        }
    }

    @Test
    fun `last card number is still allowed to be played`() {
        val r = room("甲", "乙", "丙")
        val num = card(1, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 5)
        rig(r, num)
        assertNull(engine(r).rejectPlay(r, "s0", num), "最后一张数字牌照常可出")
        val lines = play(r, "s0", 1)
        assertTrue(lines.any { it.contains("获胜") }, "数字牌作为最后一张应能胡牌：$lines")
        assertEquals("finished", r.engine.phase)
    }

    @Test
    fun `after the unlock draw the original function card can be played`() {
        val r = room("甲", "乙", "丙")
        // 最后一张是红 skip（同色可出，但被门禁挡住）
        val skip = card(1, PlayUno.COLOR_RED, PlayUno.KIND_SKIP)
        rig(r, skip)
        // 先摸牌（牌堆顶放一张蓝 5）：unlockDrawForLastCard 生效
        engine(r).setDrawPileForTest(listOf(card(7, PlayUno.COLOR_BLUE, PlayUno.KIND_NUM, 5)))
        val drawLines = act(r, "s0", "draw")
        assertTrue(drawLines.any { it.contains("最后一张是功能牌") }, "摸牌日志应说明解锁：$drawLines")
        assertEquals(2, engine(r).handOf("s0").size, "摸完手牌变 2 张")
        assertTrue(state(r, "s0").bool("unlockDrawActive"), "前端应知道这次摸牌是为解锁")
        // 现在红 skip 不再是最后一张，可以打出（且不再触发胡牌）
        assertNull(engine(r).rejectPlay(r, "s0", skip), "摸完后原功能牌应可出")
        val lines = play(r, "s0", 1)
        assertTrue(lines.any { it.contains("跳过") }, "应打出 skip 并结算其效果：$lines")
        assertEquals("playing", r.engine.phase, "打出后手里还有一张，不该结束")
        assertEquals(1, engine(r).handOf("s0").size)
    }

    @Test
    fun `a last function card that does not match is a mismatch not an unlock case`() {
        val r = room("甲", "乙", "丙")
        // 最后一张是蓝 skip，但当前色是红、顶牌红 7（也不是 skip），本来就不匹配
        val blueSkip = card(1, PlayUno.COLOR_BLUE, PlayUno.KIND_SKIP)
        rig(r, blueSkip)
        val reject = engine(r).rejectPlay(r, "s0", blueSkip)
        assertEquals(RejectCode.MISMATCH, reject?.code, "出不了的牌不该触发「先摸牌」门禁")
        assertFalse(state(r, "s0").bool("mustDrawBeforeLastFunction"), "不该给一张出不了的牌误提示先摸牌")

        // 为这张出不了的牌摸牌，不应视为「解锁摸牌」（否则会放行它）
        engine(r).setDrawPileForTest(listOf(card(7, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 5)))
        act(r, "s0", "draw")
        assertFalse(state(r, "s0").bool("unlockDrawActive"), "不匹配的功能牌摸牌不该置解锁标记")
        // 蓝 skip 仍不可出（红 5 摸进来后锁只允许出红 5）
        assertFalse(engine(r).canPlayCard(r, "s0", blueSkip))
    }

    @Test
    fun `a plain voluntary draw still locks the player to the drawn card`() {
        // 对照用例：手上有 2 张牌时主动摸牌，仍只能出刚摸到的那张（解锁标记不误伤普通摸牌）
        val r = room("甲", "乙", "丙")
        engine(r).setHandForTest(
            "s0",
            listOf(card(1, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 5), card(2, PlayUno.COLOR_BLUE, PlayUno.KIND_NUM, 9))
        )
        engine(r).setTopForTest(card(900, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 7), PlayUno.COLOR_RED)
        engine(r).setTurnForTest("s0")
        // 摸一张红 3（同色可出）：这样摸完回合还在，才能验证「只能出刚摸到那张」的锁
        engine(r).setDrawPileForTest(listOf(card(7, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 3)))
        act(r, "s0", "draw")
        assertEquals("s0", engine(r).currentTurn(), "摸到可出的牌，回合应还在")
        assertFalse(state(r, "s0").bool("unlockDrawActive"), "普通摸牌不该置解锁标记")
        assertEquals(
            RejectCode.VOLUNTARY_DRAW_LOCKED,
            engine(r).rejectPlay(r, "s0", card(1, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 5))?.code,
            "普通主动摸牌后仍只能出刚摸到的那张"
        )
    }
}
