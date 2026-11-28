package localserver.game

import kotlinx.serialization.json.*
import java.util.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import localserver.game.PlayUno
import localserver.game.Room
import localserver.game.Seat
import localserver.game.UnoCard
import localserver.module.Play

/**
 * 「UNO」万能+4 质疑结算测试（AC-27 ~ AC-30 / T8b）。
 *
 * 与 [PlayUnoTest] 同一套写法、同一组测试小门（`setHandForTest` / `setTopForTest` /
 * `setTurnForTest`），但**刻意独立成文件、自带全部辅助**：
 * - 验收要求「不改动既有 PlayUnoTest.kt」，自带辅助就不必为了复用去动它；
 * - 质疑结算是一条独立子状态机（`challengerSeat` / `wild4Player` / `wild4WasLegal`
 *   出牌瞬间的快照），集中在一个文件里，读的人不必在 1400 行通用用例里翻。
 *
 * 规则出处：`docs/uno-support-scope.md` §5.6 AC-27 ~ AC-30、
 * `docs/uno-state-machine-design.md` §4.3（三个出口）与 §5.2（质疑待决子状态）。
 *
 * 摆牌前先钉死三条事实（它们决定了用例怎么写才不会假通过）：
 * 1. [PlayUno.wild4LegalFor] 数的是**出牌那一瞬**手上的同色牌，且快照在
 *    `hand.remove` **之前**取（`PlayUno.playCard` 的 `wasLegal`）；事后再算手牌已经变了。
 * 2. `currentColor` 在**出牌时**就写成出牌者指定的颜色，质疑流程只动手牌与回合，
 *    **从不回滚颜色**（设计 §4.3 末段）—— 所以成立/失败两组都必须仍然是 green。
 * 3. 质疑资格只有 `challengerSeat` 这一个座位，别人的 `challenge` 被
 *    「现在没有要你表态的 +4」挡掉，且**不改动任何状态**。
 *
 * 口径说明（AC-27 那一行与实现的差异，刻意按实现断言）：AC 表写「B 失去回合」，
 * 但设计 §4.3 ② 把成功分支写死为「质疑者**不摸牌**且**继续保持其回合**（可立即出牌）」，
 * 实现也是 `moveTo(质疑者)`。真正被罚的是出牌者（摸 4 张），质疑者的回合并未被剥夺 ——
 * 断言以实现与设计为准，不把「失去回合」写成对质疑者的断言。
 */
class PlayUnoChallengeTest {

    // ===== 辅助（与 PlayUnoTest 同风格，但本文件自带、零依赖） =====

    private fun newRoom(vararg names: String): Room {
        val room = Room("TEST", Play.UNO)
        names.forEachIndexed { i, n ->
            val id = "s$i"
            room.seats[id] = Seat(id).also {
                it.name = n
                it.online = true
            }
        }
        room.hostSeat = "s0"
        room.engine.voteSettleDelayMs = 0
        return room
    }

    /**
     * 建房间并换上**固定种子**的引擎。
     *
     * 卡牌用例必须能精确摆牌，但「同种子可复现」仍值得保留：发牌与首翻不随机器变化，
     * 失败时可复现。注入方式与 [PlayUnoTest] 一致（反射替换 `Room.engine`）。
     */
    private fun startedRoom(vararg names: String, seed: Long = 20261122L): Room {
        val room = newRoom(*names)
        val f = Room::class.java.getDeclaredField("engine")
        f.isAccessible = true
        f.set(room, PlayUno(Random(seed), shuffleSeats = false))
        room.engine.voteSettleDelayMs = 0
        return room
    }

    /**
     * 开局，并顺手关掉「首翻万能」的选色窗口。
     *
     * 首翻是万能牌时 `awaitingColor` 为真，**任何**出牌都会被 AWAITING_COLOR 挡住；
     * 首翻是随机的，把断言建立在「恰好不翻出万能」上太脆，所以这里显式兜住。
     */
    private fun startedGame(vararg names: String, seed: Long = 20261122L): Room {
        val room = startedRoom(*names, seed = seed)
        assertNull(engine(room).start(room), "开局不该失败")
        val turn = engine(room).currentTurn()
        if (stateOf(room, turn).bool("mustChooseColor")) {
            act(room, turn, "chooseColor", buildJsonObject {
                put("color", JsonPrimitive(PlayUno.COLOR_RED))
            })
        }
        return room
    }

    private fun engine(room: Room) = room.engine as PlayUno

    private fun card(id: Int, color: String, kind: String, num: Int = -1) =
        UnoCard(id, color, kind, num)

    private fun act(
        room: Room,
        seat: String,
        action: String,
        data: JsonObject = JsonObject(emptyMap())
    ): List<String> = engine(room).action(room, seat, action, data)
        .also { lines -> lines.forEach { room.addLog(it) } }

    private fun play(room: Room, seat: String, cardId: Int, color: String? = null): List<String> {
        val data = buildJsonObject {
            put("cardId", JsonPrimitive(cardId))
            if (color != null) put("color", JsonPrimitive(color))
        }
        return act(room, seat, "play", data)
    }

    private fun stateOf(room: Room, seat: String): JsonObject =
        engine(room).gameState(room, seat)

    private fun JsonObject.str(key: String): String? =
        this[key]?.jsonPrimitive?.contentOrNull

    private fun JsonObject.int(key: String): Int = this[key]!!.jsonPrimitive.int

    private fun JsonObject.bool(key: String): Boolean = this[key]!!.jsonPrimitive.boolean

    private fun playableIds(room: Room, seat: String): Set<Int> =
        stateOf(room, seat)["playable"]!!.jsonArray.map { it.jsonPrimitive.int }.toSet()

    private fun logText(room: Room): String =
        room.log.joinToString("\n") { it["text"]!!.jsonPrimitive.content }

    /**
     * 摆好牌桌并由 [player] 打出 +4（指定 green），返回出牌日志。
     *
     * 前置一律钉死、不靠牌堆碰运气：
     * - 顶牌换成**红色 7**、`currentColor` = 红 —— 只有「手上还有红牌」才构成违例
     *   （范围单 S-13 只管同色，同数字/同符号不算）；
     * - [hands] 里的座位手牌整体替换成指定牌；
     * - 回合拨给 [player]，以 green 打出万能+4，并断言表态权落到 [challenger]。
     */
    private fun rigWild4(
        room: Room,
        player: String,
        challenger: String,
        hands: Map<String, List<UnoCard>>
    ): List<String> {
        val e = engine(room)
        room.unoStacking = false
        hands.forEach { (seat, cards) -> e.setHandForTest(seat, cards) }
        e.setTopForTest(
            card(TOP_ID, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 7),
            PlayUno.COLOR_RED
        )
        e.setTurnForTest(player)
        val wild4 = e.handOf(player).first { it.kind == PlayUno.KIND_WILD4 }
        val lines = play(room, player, wild4.id, PlayUno.COLOR_GREEN)
        assertEquals(challenger, e.awaitingChallenger(), "前置：应由 +4 的下家 $challenger 表态")
        return lines
    }

    // ===== AC-27：质疑成立 → 出牌者自己摸 4 =====

    /**
     * AC-27：`stacking=false`，A 手上还有当前颜色（红）的牌仍出 +4，B 质疑。
     *
     * 结算要点：A 手牌 +4；B **不摸**；B 不因质疑被剥夺回合（设计 §4.3 ②），
     * 且质疑窗口必须关闭、罚牌不得再累计到 B 身上。
     */
    @Test
    fun `AC-27 a challenge that stands moves the four card penalty onto the wild four player`() {
        val room = startedGame("甲", "乙", "丙")
        val lines = rigWild4(
            room,
            player = "s1",
            challenger = "s2",
            hands = mapOf(
                // s1 手上留着红 5：当前颜色是红 → 这张 +4 属违例，质疑必成立
                "s1" to listOf(
                    card(1, PlayUno.COLOR_WILD, PlayUno.KIND_WILD4),
                    card(2, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 5)
                ),
                "s2" to listOf(
                    card(3, PlayUno.COLOR_GREEN, PlayUno.KIND_NUM, 3),
                    card(4, PlayUno.COLOR_BLUE, PlayUno.KIND_NUM, 4)
                ),
                "s0" to listOf(card(5, PlayUno.COLOR_GREEN, PlayUno.KIND_NUM, 6))
            )
        )
        assertTrue(lines.any { it.contains("指定") }, "出牌日志应写明指定颜色：$lines")

        // 出牌后、质疑前：A 手牌只剩红 5 一张，B 是待表态者
        val playerBefore = engine(room).handOf("s1").size
        val challengerBefore = engine(room).handOf("s2").size
        assertEquals(1, playerBefore, "前置：+4 出掉后 s1 手上只剩红 5")
        assertTrue(stateOf(room, "s2").bool("mustDecide"), "前置：s2 应看到表态提示")

        val challengeLines = act(room, "s2", "challenge")

        assertTrue(challengeLines.any { it.contains("质疑成立") }, "应判定质疑成立：$challengeLines")
        assertEquals(playerBefore + 4, engine(room).handOf("s1").size, "违例者改为自己摸 4 张")
        assertEquals(challengerBefore, engine(room).handOf("s2").size, "质疑成立时质疑者不摸牌")
        assertNull(engine(room).awaitingChallenger(), "质疑窗口必须关闭")
        assertEquals(0, stateOf(room, "s2").int("pendingDraw"), "不接受罚牌时不该留下待摸")
        // 设计 §4.3 ②：质疑者继续保持回合（真正被罚的是出牌者）
        assertEquals("s2", engine(room).currentTurn(), "质疑成立后应仍由质疑者出牌")
        assertTrue(stateOf(room, "s2").bool("isMyTurn"), "质疑者应能立即出牌")
        assertFalse(stateOf(room, "s0").bool("isMyTurn"), "第三人不得越过质疑者")
    }

    // ===== AC-28：质疑失败 → 质疑者摸 6 =====

    /** AC-28：A 手上没有当前颜色（红）的牌，B 质疑 → B 摸 **6**（4+2）并失去回合，A 不摸。 */
    @Test
    fun `AC-28 a challenge that fails costs the challenger six cards and spares the player`() {
        val room = startedGame("甲", "乙", "丙")
        rigWild4(
            room,
            player = "s1",
            challenger = "s2",
            hands = mapOf(
                // s1 一张红牌都没有（只有蓝牌）：+4 合规，质疑应当失败
                "s1" to listOf(
                    card(1, PlayUno.COLOR_WILD, PlayUno.KIND_WILD4),
                    card(2, PlayUno.COLOR_BLUE, PlayUno.KIND_NUM, 5),
                    card(3, PlayUno.COLOR_BLUE, PlayUno.KIND_NUM, 9)
                ),
                "s2" to listOf(
                    card(4, PlayUno.COLOR_YELLOW, PlayUno.KIND_NUM, 2),
                    card(5, PlayUno.COLOR_YELLOW, PlayUno.KIND_NUM, 3)
                ),
                "s0" to listOf(card(6, PlayUno.COLOR_GREEN, PlayUno.KIND_NUM, 6))
            )
        )

        val playerBefore = engine(room).handOf("s1").size
        val challengerBefore = engine(room).handOf("s2").size
        assertEquals(2, playerBefore, "前置：s1 出掉 +4 后手上是两张蓝牌")

        val challengeLines = act(room, "s2", "challenge")

        assertTrue(challengeLines.any { it.contains("质疑失败") }, "应判定质疑失败：$challengeLines")
        assertEquals(
            challengerBefore + PlayUno.CHALLENGE_FAIL_DRAW,
            engine(room).handOf("s2").size,
            "质疑失败应罚摸 6 张（4 张罚牌 + 2 张惩罚）"
        )
        assertEquals(playerBefore, engine(room).handOf("s1").size, "质疑失败时出牌者不摸牌")
        assertNull(engine(room).awaitingChallenger(), "质疑窗口必须关闭")
        assertEquals("s0", engine(room).currentTurn(), "质疑者摸完牌并失去回合，轮到再下一位")
        assertFalse(stateOf(room, "s2").bool("isMyTurn"), "质疑失败后不应还是质疑者的回合")
    }

    // ===== AC-29：非被罚者无权质疑，罚牌按接受路径结算 =====

    /**
     * AC-29：A 无同色牌出 +4，C（**不是**被罚者 B）尝试质疑。
     *
     * 两段断言：①质疑被拒且整张牌桌原样未动（手牌/顶牌/表态权都不许变）；
     * ②随后由 B 走「接受」路径，罚牌按接受结算：B 摸 4、B 失去回合。
     */
    @Test
    fun `AC-29 only the penalised player may challenge and the accept path still settles`() {
        val room = startedGame("甲", "乙", "丙")
        rigWild4(
            room,
            player = "s1",
            challenger = "s2",
            hands = mapOf(
                "s1" to listOf(
                    card(1, PlayUno.COLOR_WILD, PlayUno.KIND_WILD4),
                    card(2, PlayUno.COLOR_BLUE, PlayUno.KIND_NUM, 5)
                ),
                "s2" to listOf(card(3, PlayUno.COLOR_GREEN, PlayUno.KIND_NUM, 3)),
                // s0 是「非被罚者」：他手上正好有绿牌，出牌权轮到别人时才用得上
                "s0" to listOf(
                    card(4, PlayUno.COLOR_GREEN, PlayUno.KIND_NUM, 6),
                    card(5, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 6)
                )
            )
        )

        // 前置：表态权只在 s2 手上，s0 连提示都不该看到
        assertEquals("s2", engine(room).awaitingChallenger())
        assertTrue(stateOf(room, "s2").bool("mustDecide"), "被罚者应看到表态提示")
        assertFalse(stateOf(room, "s0").bool("mustDecide"), "非被罚者不该看到表态提示")

        val topBefore = engine(room).discardIds().last()
        val s0Before = engine(room).handOf("s0").size
        val s1Before = engine(room).handOf("s1").size
        val s2Before = engine(room).handOf("s2").size

        val rejected = assertFailsWith<PlayError> { act(room, "s0", "challenge") }
        assertTrue(
            rejected.message!!.contains("表态"),
            "非被罚者提交质疑应被拒并说明原因：${rejected.message}"
        )

        // ① 被拒之后状态一处都不能动：质疑窗口、顶牌、三家手牌
        assertEquals("s2", engine(room).awaitingChallenger(), "被拒不得关掉质疑窗口")
        assertEquals(topBefore, engine(room).discardIds().last(), "被拒不得改动顶牌")
        assertEquals(s0Before, engine(room).handOf("s0").size, "非被罚者不得因被拒而摸牌")
        assertEquals(s1Before, engine(room).handOf("s1").size, "出牌者不得因这次被拒而摸牌")
        assertEquals(s2Before, engine(room).handOf("s2").size, "被罚者手牌也不该被动过")

        // ② 罚牌按「接受」路径结算
        val acceptLines = act(room, "s2", "acceptDraw")
        assertTrue(acceptLines.any { it.contains("接受罚牌") }, "应按接受路径结算：$acceptLines")
        assertEquals(s2Before + 4, engine(room).handOf("s2").size, "接受者摸 4 张")
        assertEquals(s1Before, engine(room).handOf("s1").size, "接受路径下出牌者不摸牌")
        assertEquals("s0", engine(room).currentTurn(), "接受者失去回合，轮到下一位")
        assertNull(engine(room).awaitingChallenger(), "接受之后质疑窗口关闭")
        assertEquals(0, stateOf(room, "s0").int("pendingDraw"), "官方模式不留下待摸累计")
        // 颜色同样不回滚：接受路径也不动 currentColor
        assertEquals(PlayUno.COLOR_GREEN, stateOf(room, "s0").str("currentColor"))
        assertEquals(PlayUno.COLOR_GREEN, stateOf(room, "s2").str("currentColor"))
    }

    // ===== AC-30：质疑结果不影响出牌者指定的颜色（成立 / 失败两组） =====

    /**
     * AC-30（第一组：质疑**成立**）：A 出 +4 指定 green，B 质疑成立。
     *
     * 结算完成后当前颜色**仍是 green**（`currentColor` 在出牌时写入、质疑流程不回滚），
     * 且下一位（此处为继续出牌的质疑者）只认绿色：手里的绿 3 可出、蓝 3 不可出。
     */
    @Test
    fun `AC-30 the called colour survives a successful challenge`() {
        val room = startedGame("甲", "乙", "丙")
        rigWild4(
            room,
            player = "s1",
            challenger = "s2",
            hands = mapOf(
                "s1" to listOf(
                    card(1, PlayUno.COLOR_WILD, PlayUno.KIND_WILD4),
                    card(2, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 5)
                ),
                "s2" to listOf(
                    card(3, PlayUno.COLOR_GREEN, PlayUno.KIND_NUM, 3),
                    card(4, PlayUno.COLOR_BLUE, PlayUno.KIND_NUM, 3)
                ),
                "s0" to listOf(card(5, PlayUno.COLOR_GREEN, PlayUno.KIND_NUM, 8))
            )
        )
        act(room, "s2", "challenge")

        // 颜色对所有座位一致：不因视角不同而不同
        assertEquals(PlayUno.COLOR_GREEN, stateOf(room, "s2").str("currentColor"), "质疑成立后当前颜色仍为 green")
        assertEquals(PlayUno.COLOR_GREEN, stateOf(room, "s0").str("currentColor"), "同一份颜色对旁观座位也一致")
        // 顶牌自身仍是万能色 —— currentColor 与顶牌 color 不是一回事
        val top = stateOf(room, "s2")["top"]!!.jsonObject
        assertEquals(PlayUno.KIND_WILD4, top.str("kind"), "顶牌就是刚打出的 +4")
        assertEquals(PlayUno.COLOR_WILD, top.str("color"), "万能牌自身颜色是 wild，不等于生效颜色")

        // 结算后由下一位出牌，且出牌能力确实按 green 判：绿 3 可出、蓝 3 不可出
        assertEquals("s2", engine(room).currentTurn(), "质疑成立后由质疑者继续出牌")
        val playable = playableIds(room, "s2")
        assertTrue(playable.contains(3), "绿色牌必须可出（当前颜色 green）：$playable")
        assertFalse(playable.contains(4), "蓝色牌不得可出（与 green 不匹配）：$playable")
    }

    /**
     * AC-30（第二组：质疑**失败**）：A 出 +4 指定 green，B 质疑失败。
     *
     * 结算后由下一位（C）出牌，当前颜色**仍是 green**：C 手里的绿 8 可出、红 8 不可出。
     */
    @Test
    fun `AC-30 the called colour survives a failed challenge`() {
        val room = startedGame("甲", "乙", "丙")
        rigWild4(
            room,
            player = "s1",
            challenger = "s2",
            hands = mapOf(
                // 一张红牌都没有 → +4 合规，质疑失败
                "s1" to listOf(
                    card(1, PlayUno.COLOR_WILD, PlayUno.KIND_WILD4),
                    card(2, PlayUno.COLOR_BLUE, PlayUno.KIND_NUM, 5)
                ),
                "s2" to listOf(card(3, PlayUno.COLOR_YELLOW, PlayUno.KIND_NUM, 2)),
                "s0" to listOf(
                    card(4, PlayUno.COLOR_GREEN, PlayUno.KIND_NUM, 8),
                    card(5, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 8)
                )
            )
        )
        val lines = act(room, "s2", "challenge")
        assertTrue(lines.any { it.contains("质疑失败") }, "本组前置是质疑失败：$lines")

        // 失败分支同样不回滚颜色
        assertEquals(PlayUno.COLOR_GREEN, stateOf(room, "s0").str("currentColor"), "质疑失败后当前颜色仍为 green")
        assertEquals(PlayUno.COLOR_GREEN, stateOf(room, "s1").str("currentColor"), "出牌者视角同样是 green")
        val top = stateOf(room, "s0")["top"]!!.jsonObject
        assertEquals(PlayUno.KIND_WILD4, top.str("kind"), "顶牌就是刚打出的 +4")
        assertEquals(PlayUno.COLOR_WILD, top.str("color"), "万能牌自身颜色是 wild，不等于生效颜色")

        // 结算后由下一位出牌（质疑者失去回合 → 再下一位 s0），只认绿色
        assertEquals("s0", engine(room).currentTurn(), "质疑失败后质疑者失去回合，轮到再下一位")
        val playable = playableIds(room, "s0")
        assertTrue(playable.contains(4), "绿色牌必须可出（当前颜色 green）：$playable")
        assertFalse(playable.contains(5), "红色牌不得可出（与 green 不匹配）：$playable")
        // 颜色真的左右了结算：日志里写明下一位能按绿牌走（这里只核对颜色提示存在）
        assertTrue(logText(room).contains("指定绿色"), "日志应记录出牌者指定的颜色：${logText(room)}")
    }

    private companion object {
        /**
         * 摆牌用的顶牌 id：不占用真实牌堆（0..107）里的任何 id，
         * 避免「顶牌」与某张手牌撞号后被 `handOf` 的 id 断言误伤。
         */
        const val TOP_ID = 900
    }
}
