package localserver.game

import kotlinx.serialization.json.*
import java.util.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import localserver.game.PlayUno
import localserver.game.Room
import localserver.game.Seat
import localserver.game.UnoCard
import localserver.module.Play

/**
 * UNO 非官方玩法（叠加开关打开）专项测试：
 *
 * - 乌龟牌：4 张/每色一张、同色可出、指定一名玩家 +3、可叠加并转指、分值 50；
 * - +4 质疑与叠加并存：质疑与出牌并行，文案讲清「质疑 = 指控出牌者手里还有旧色牌」；
 * - 每局开始打乱座次（生产默认开，测试用 shuffleSeats=false 保持既有确定性）。
 *
 * 全部走引擎层（与 PlayUnoTest 同风格），用固定种子 + 摆牌小门构造精确前提。
 */
class PlayUnoUnofficialTest {

    private fun room(vararg names: String, shuffle: Boolean = false, seed: Long = 20261122L): Room {
        val room = Room("UOFF", Play.UNO)
        names.forEachIndexed { i, n ->
            val id = "s$i"
            room.seats[id] = Seat(id).also { it.name = n; it.online = true }
        }
        room.hostSeat = "s0"
        val f = Room::class.java.getDeclaredField("engine")
        f.isAccessible = true
        f.set(room, PlayUno(Random(seed), shuffleSeats = shuffle))
        room.engine.voteSettleDelayMs = 0
        return room
    }

    private fun engine(r: Room): PlayUno = r.engine as PlayUno

    private fun card(id: Int, color: String, kind: String, num: Int = -1) =
        UnoCard(id, color, kind, num)

    private fun act(r: Room, seat: String, action: String, data: JsonObject = JsonObject(emptyMap())) =
        engine(r).action(r, seat, action, data).also { it.forEach(r::addLog) }

    private fun play(r: Room, seat: String, id: Int, color: String? = null, target: String? = null): List<String> {
        val data = buildJsonObject {
            put("cardId", JsonPrimitive(id))
            if (color != null) put("color", JsonPrimitive(color))
            if (target != null) put("target", JsonPrimitive(target))
        }
        return act(r, seat, "play", data)
    }

    private fun state(r: Room, seat: String): JsonObject = engine(r).gameState(r, seat)

    private fun JsonObject.bool(k: String): Boolean = this[k]!!.jsonPrimitive.boolean
    private fun JsonObject.int(k: String): Int = this[k]!!.jsonPrimitive.int
    private fun JsonObject.text(k: String): String? = this[k]?.jsonPrimitive?.contentOrNull

    // ===== 牌堆 =====

    @Test
    fun `unofficial deck adds exactly four turtle cards one per colour`() {
        val e = engine(room("甲", "乙"))
        val official = e.buildDeck()
        assertEquals(108, official.size)
        assertEquals(0, official.count { it.kind == PlayUno.KIND_TURTLE })

        val unofficial = e.buildDeck(unofficial = true)
        assertEquals(112, unofficial.size)
        assertEquals(4, unofficial.count { it.kind == PlayUno.KIND_TURTLE })
        PlayUno.COLOR_SUITS.forEach { color ->
            assertEquals(1, unofficial.count { it.kind == PlayUno.KIND_TURTLE && it.color == color })
        }
        assertEquals(112, unofficial.map { it.id }.distinct().size, "新增牌的 id 仍须唯一")
        assertEquals(50, e.cardScore(card(0, PlayUno.COLOR_RED, PlayUno.KIND_TURTLE)), "乌龟牌分值同 +4")
    }

    // ===== 座位打乱 =====

    @Test
    fun `each new round reshuffles the seat order`() {
        // shuffle 开：固定种子下也给出一个确定的排列，但不等于插入序
        val shuffled = room("甲", "乙", "丙", "丁", shuffle = true)
        engine(shuffled).start(shuffled)
        val st = state(shuffled, "s0")
        // 座次写进日志
        assertTrue(
            shuffled.log.any { it["text"]!!.jsonPrimitive.content.contains("座次已打乱") },
            "开局日志应写明座次打乱"
        )
        assertNotNull(st["turnSeat"]!!.jsonPrimitive.contentOrNull)
        // 座次日志含全员、顺序确实重排过（第一个出牌者从日志里的 order 推算）
        val shuffleLine = shuffled.log.first { it["text"]!!.jsonPrimitive.content.contains("座次已打乱") }
        val orderIds = shuffleLine["text"]!!.jsonPrimitive.content
            .substringAfter("：").split(" → ")
            .map { name -> shuffled.seats.entries.first { it.value.name == name }.key }
        assertEquals(4, orderIds.distinct().size, "座次应含全员")
        assertEquals(setOf("s0", "s1", "s2", "s3"), orderIds.toSet(), "打乱的是排列，不是成员")
    }

    // ===== 乌龟牌出牌 =====

    /** 摆好牌桌：先开局（拿到 playing 阶段），再顶牌红 7、当前色红，指定玩家出牌。 */
    private fun rig(r: Room, vararg hands: Pair<String, List<UnoCard>>, color: String = PlayUno.COLOR_RED) {
        r.unoStacking = true
        engine(r).start(r)
        hands.forEach { (seat, cards) -> engine(r).setHandForTest(seat, cards) }
        engine(r).setTopForTest(card(900, color, PlayUno.KIND_NUM, 7), color)
    }

    @Test
    fun `turtle card is playable on a same colour card and targets any other player for plus three`() {
        val r = room("甲", "乙", "丙")
        rig(
            r,
            // s0 多给一张，避免出完乌龟后触发结算清掉待摸状态
            "s0" to listOf(card(1, PlayUno.COLOR_RED, PlayUno.KIND_TURTLE), card(9, PlayUno.COLOR_BLUE, PlayUno.KIND_NUM, 1)),
            "s1" to listOf(card(2, PlayUno.COLOR_BLUE, PlayUno.KIND_NUM, 5)),
            "s2" to listOf(card(3, PlayUno.COLOR_BLUE, PlayUno.KIND_NUM, 6))
        )
        engine(r).setTurnForTest("s0")

        // 指定下家以外的 s2（证明可以指定任意人，不只是下家）
        val s2Before = engine(r).handOf("s2").size
        val lines = play(r, "s0", 1, target = "s2")

        assertTrue(lines.any { it.contains("指定") && it.contains("吃 +3") }, "日志应写明指定目标：$lines")
        // 乌龟牌把 3 张计入待摸累计，目标接手后再决定叠加或摸牌（不立即摸）
        assertEquals(3, state(r, "s2").int("pendingDraw"), "待摸累计 3")
        assertEquals(s2Before, engine(r).handOf("s2").size, "被指定者接手时手牌未变")
        assertEquals("s2", engine(r).currentTurn(), "回合拨给被指定者")
        assertEquals(1, engine(r).handOf("s1").size, "未被指定的下家不该被误罚")
        assertEquals("s2", state(r, "s0").text("pendingTurtleTarget"), "待摸目标下发前端")
    }

    @Test
    fun `turtle card requires a legal target and is not playable on a mismatched colour`() {
        val r = room("甲", "乙", "丙")
        rig(
            r,
            // 多给一张牌，避免出乌龟时被「最后一张功能牌」门禁先挡住
            "s0" to listOf(card(1, PlayUno.COLOR_BLUE, PlayUno.KIND_TURTLE), card(8, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 2)),
            "s1" to listOf(card(2, PlayUno.COLOR_BLUE, PlayUno.KIND_NUM, 5)),
            "s2" to listOf(card(3, PlayUno.COLOR_BLUE, PlayUno.KIND_NUM, 6))
        )
        engine(r).setTurnForTest("s0")

        // 颜色不匹配：蓝乌龟压红 7，不可出
        assertFalse(engine(r).canPlayCard(r, "s0", card(1, PlayUno.COLOR_BLUE, PlayUno.KIND_TURTLE)))

        // 颜色匹配时也必须指定合法目标
        engine(r).setTopForTest(card(901, PlayUno.COLOR_BLUE, PlayUno.KIND_NUM, 7), PlayUno.COLOR_BLUE)
        val err = assertFailsWith<PlayError> { play(r, "s0", 1, target = "s0") }
        assertTrue(err.message!!.contains("不能指定自己"))
        assertFailsWith<PlayError> { play(r, "s0", 1, target = "ghost") }
    }

    @Test
    fun `stacked turtle cards accumulate and can be redirected by the target`() {
        val r = room("甲", "乙", "丙")
        rig(
            r,
            "s0" to listOf(card(1, PlayUno.COLOR_RED, PlayUno.KIND_TURTLE), card(8, PlayUno.COLOR_BLUE, PlayUno.KIND_NUM, 2)),
            "s2" to listOf(card(2, PlayUno.COLOR_RED, PlayUno.KIND_TURTLE), card(3, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 9)),
            "s1" to listOf(card(4, PlayUno.COLOR_BLUE, PlayUno.KIND_NUM, 5))
        )
        engine(r).setTurnForTest("s0")

        play(r, "s0", 1, target = "s2")
        assertEquals(3, state(r, "s2").int("pendingDraw"))
        assertEquals("s2", engine(r).currentTurn(), "回合拨到被指定者")

        // s2 接一张同类乌龟，把累计转指给 s1
        val before = engine(r).handOf("s1").size
        play(r, "s2", 2, target = "s1")
        assertEquals(6, state(r, "s1").int("pendingDraw"), "累计 3+3=6")
        assertEquals("s1", state(r, "s1").text("pendingTurtleTarget"))
        assertEquals("s1", engine(r).currentTurn())
        assertEquals(before, engine(r).handOf("s1").size, "转指只是换目标，还没摸牌")

        // s1 接不住：一次摸完 6 张
        act(r, "s1", "draw")
        assertEquals(before + 6, engine(r).handOf("s1").size)
        assertEquals(0, state(r, "s0").int("pendingDraw"))
        assertNull(state(r, "s0").text("pendingTurtleTarget"))
    }

    // ===== 非官方模式的 +4 质疑 =====

    @Test
    fun `unofficial mode keeps the wild four challenge and explains what is questioned`() {
        val r = room("甲", "乙", "丙")
        r.unoStacking = true
        engine(r).start(r)
        engine(r).setHandForTest(
            "s0",
            listOf(card(1, PlayUno.COLOR_WILD, PlayUno.KIND_WILD4), card(2, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 5))
        )
        engine(r).setHandForTest("s1", listOf(card(3, PlayUno.COLOR_GREEN, PlayUno.KIND_NUM, 5)))
        engine(r).setHandForTest("s2", listOf(card(4, PlayUno.COLOR_GREEN, PlayUno.KIND_NUM, 6)))
        engine(r).setTopForTest(card(900, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 7), PlayUno.COLOR_RED)
        engine(r).setTurnForTest("s0")

        // s0 手上还有红牌却打 +4（指定绿）→ 违规，质疑应成立
        play(r, "s0", 1, color = PlayUno.COLOR_GREEN)

        val s1 = state(r, "s1")
        assertTrue(s1.bool("canChallengeStack"), "被罚者应有并行质疑入口")
        assertTrue(s1.bool("isMyTurn"), "质疑不夺走出牌权")
        val question = s1.text("challengeQuestion")!!
        assertTrue(question.contains("指控"), "质疑文案应讲清是「指控」：$question")
        assertTrue(question.contains("还有"), "质疑文案应讲清查的是「手里还有」：$question")
        assertTrue(question.contains("红色"), "查的颜色应是出牌前旧色红，而不是新指定的绿：$question")
        assertEquals(4, s1.int("pendingDraw"))

        val beforeS0 = engine(r).handOf("s0").size
        val lines = act(r, "s1", "challenge")
        assertTrue(lines.any { it.contains("指控") }, "日志应写明质疑方向：$lines")
        assertTrue(lines.any { it.contains("质疑成立") }, "违规出 +4 应质疑成立：$lines")
        assertEquals(beforeS0 + 4, engine(r).handOf("s0").size, "违规者自己摸 4")
        assertEquals(0, state(r, "s1").int("pendingDraw"), "罚牌清零")
        assertFalse(state(r, "s1").bool("canChallengeStack"), "质疑窗口关闭")
        assertEquals("s1", engine(r).currentTurn(), "质疑成立者继续出牌")
    }

    @Test
    fun `unofficial mode failed challenge adds two penalty cards on top of the stack`() {
        val r = room("甲", "乙", "丙")
        r.unoStacking = true
        engine(r).start(r)
        engine(r).setHandForTest(
            "s0",
            listOf(card(1, PlayUno.COLOR_WILD, PlayUno.KIND_WILD4), card(2, PlayUno.COLOR_BLUE, PlayUno.KIND_NUM, 5))
        )
        engine(r).setHandForTest("s1", listOf(card(3, PlayUno.COLOR_GREEN, PlayUno.KIND_NUM, 5)))
        engine(r).setHandForTest("s2", listOf(card(4, PlayUno.COLOR_GREEN, PlayUno.KIND_NUM, 6)))
        engine(r).setTopForTest(card(900, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 7), PlayUno.COLOR_RED)
        engine(r).setTurnForTest("s0")

        play(r, "s0", 1, color = PlayUno.COLOR_GREEN)
        val beforeS1 = engine(r).handOf("s1").size
        val lines = act(r, "s1", "challenge")

        assertTrue(lines.any { it.contains("质疑失败") }, "清白出 +4 应质疑失败：$lines")
        assertEquals(beforeS1 + 4 + PlayUno.CHALLENGE_PENALTY, engine(r).handOf("s1").size)
        assertEquals(0, state(r, "s1").int("pendingDraw"))
    }
}
