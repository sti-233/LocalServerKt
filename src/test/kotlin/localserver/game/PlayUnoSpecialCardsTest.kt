package localserver.game

import kotlinx.serialization.json.*
import java.util.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import localserver.game.PlayUno
import localserver.game.RejectCode
import localserver.game.Room
import localserver.game.Seat
import localserver.game.UnoCard
import localserver.module.Play

/**
 * UNO 特殊牌结算专项测试（AC-18 ~ AC-21）。
 *
 * 与 [PlayUnoTest] 的分工：那边按「牌堆 / 合法性 / 叠加 / 质疑 / 超时」横向铺开，
 * 这里只盯**特殊牌打出之后的那一步结算**——谁被跳过、方向翻没翻、谁摸了几张、
 * 回合最终落在哪个座位、万能牌把当前颜色改成了什么。所有断言都必须落在
 * **具体张数**与**具体座位**上，不允许只断言「没抛异常」。
 *
 * 规则出处：`docs/uno-support-scope.md` §5.4（AC-18 ~ AC-21），
 * 前置条款见 §5.1 Skip / §5.2 Reverse / §5.3 Draw Two / §5.4 Wild。
 *
 * 独立性：本文件自带一套 helper，完全不依赖 `PlayUnoTest.kt`（那个文件一行都不改），
 * 两边任一处被删除或重构都不会让这里编译失败。
 */
class PlayUnoSpecialCardsTest {

    // ===== 测试脚手架（自带，不引用 PlayUnoTest） =====

    private fun newRoom(vararg names: String): Room {
        val room = Room("SPECIAL", Play.UNO)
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
     * 建一个已开局的房间，引擎换成固定种子的实例（牌堆与发牌可复现）。
     *
     * 用例随后一律用 rigTop / setHandForTest / turnTo 把牌桌摆成确定前提，
     * 种子只负责让「没被摆到的那几个座位」有一手稳定可比对的牌。
     *
     * **首翻必须钉死成一张普通数字牌**：首翻若是万能牌，开局就会进「等首个出牌者
     * 选色」窗口（`awaitingColor`），此后所有出牌都被拒——那会让本文件的每条用例
     * 变成「种子恰好没翻出万能」才能通过，脆且不自证。这里排好牌序走真实的首翻逻辑。
     */
    private fun startedRoom(vararg names: String, seed: Long = 20261122L): Room {
        val room = newRoom(*names)
        val f = Room::class.java.getDeclaredField("engine")
        f.isAccessible = true
        f.set(room, PlayUno(Random(seed), shuffleSeats = false))
        room.engine.voteSettleDelayMs = 0
        rigFirstFlipNumber(room.engine as PlayUno, names.size)
        assertNull((room.engine as PlayUno).start(room), "开局不应失败")
        assertEquals(false, (room.engine as PlayUno).gameState(room, "s0").bool("mustChooseColor"),
            "前置：首翻不是万能牌，不得停在选色窗口")
        return room
    }

    /**
     * 把首翻牌钉成牌堆里的第一张数字牌。
     *
     * 位置 = `size - 每人 7 张 * 人数`：发牌正好把前面那些摸走，末尾那张就是首翻牌。
     * 走的是**真实的** flipFirstCard，不是替换弃牌堆，所以开局颜色/顶牌仍由实现决定。
     */
    private fun rigFirstFlipNumber(eng: PlayUno, players: Int) {
        val chosen = eng.buildDeck().first { it.kind == PlayUno.KIND_NUM }
        val others = eng.buildDeck().filter { it.id != chosen.id }.toMutableList()
        eng.drawPileOverrideForTest = { pile ->
            pile.clear()
            pile.addAll(others)
            pile.add(others.size - PlayUno.HAND_SIZE * players, chosen)
        }
    }

    private fun engine(room: Room) = room.engine as PlayUno

    private fun card(id: Int, color: String, kind: String, num: Int = -1) =
        UnoCard(id, color, kind, num)

    /** 把牌桌摆成固定前提：顶牌是 [top]，当前颜色取 [color]。 */
    private fun rigTop(room: Room, top: UnoCard, color: String = top.color) {
        engine(room).setTopForTest(top, color)
    }

    /** 把回合拨到 [seat]（构造成指定玩家行动的确定场面）。 */
    private fun turnTo(room: Room, seat: String) {
        engine(room).setTurnForTest(seat)
    }

    private fun play(room: Room, seat: String, cardId: Int, color: String? = null): List<String> {
        val data = buildJsonObject {
            put("cardId", JsonPrimitive(cardId))
            if (color != null) put("color", JsonPrimitive(color))
        }
        val lines = engine(room).action(room, seat, "play", data)
        lines.forEach { room.addLog(it) }
        return lines
    }

    private fun stateOf(room: Room, seat: String): JsonObject =
        engine(room).gameState(room, seat)

    /** 某座位当前手牌张数（直接读引擎，断言「张数不变 / +N」用）。 */
    private fun handCount(room: Room, seat: String): Int = engine(room).handOf(seat).size

    private fun JsonObject.str(key: String): String? = this[key]?.jsonPrimitive?.contentOrNull

    private fun JsonObject.int(key: String): Int = this[key]!!.jsonPrimitive.int

    private fun JsonObject.bool(key: String): Boolean = this[key]!!.jsonPrimitive.boolean

    // ===== AC-18 · Skip：紧邻下一位失去回合，出牌者不得额外回合 =====

    /**
     * 3 人局 A 出 Skip。
     *
     * 座位表 [s0=A, s1=B, s2=C]，方向顺时针（+1）。A 打出 Skip 后：
     * B 被跳过（手牌张数一张都不能变、也不能获得回合）、回合落到 C；
     * A 自己的回合到此结束（不是「再来一回合」），手牌减 1。
     */
    @Test
    fun `ac18 skip makes the next player lose the turn and hands it to the third`() {
        val room = startedRoom("A", "B", "C")
        rigTop(room, card(900, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 7))
        engine(room).setHandForTest(
            "s0",
            listOf(
                card(1, PlayUno.COLOR_RED, PlayUno.KIND_SKIP),
                card(2, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 5)
            )
        )
        turnTo(room, "s0")
        val bBefore = handCount(room, "s1")
        val cBefore = handCount(room, "s2")
        assertEquals(7, bBefore, "前置：B 应持有发牌的 7 张")

        val lines = play(room, "s0", 1)

        // ① 被跳过者：一张牌都不摸（Skip 不是罚牌，只是丢回合）
        assertEquals(bBefore, handCount(room, "s1"), "B 被跳过，手牌张数必须不变")
        assertEquals(cBefore, handCount(room, "s2"), "C 的张数也不变（Skip 不罚摸）")
        // ② 回合落在再下一位 C（越过 B 一步）
        assertEquals("s2", engine(room).currentTurn(), "B 被跳过，回合应落到 C")
        assertTrue(stateOf(room, "s2").bool("isMyTurn"), "C 的下发状态里 isMyTurn 必须为真")
        assertTrue(!stateOf(room, "s1").bool("isMyTurn"), "B 不得获得回合")
        // ③ A 不获得额外回合
        assertTrue(!stateOf(room, "s0").bool("isMyTurn"), "出 Skip 不给 A 额外回合")
        // ④ 方向不变，出牌者手牌减 1
        assertEquals(1, engine(room).currentDir(), "Skip 不改变方向")
        assertEquals(1, handCount(room, "s0"), "A 打出 Skip 后手牌应减 1")
        assertTrue(lines.any { it.contains("被跳过") }, "日志应写明被跳过的人，实际=$lines")
    }

    /**
     * 双口径校验：叠加模式（`stacking=true`）只改变罚牌的传递方式，
     * **不得**把 Skip 变成「待摸」或改变其跳过语义。
     */
    @Test
    fun `ac18 skip semantics stay identical under stacking mode`() {
        val room = startedRoom("A", "B", "C")
        room.unoStacking = true
        rigTop(room, card(900, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 7))
        engine(room).setHandForTest(
            "s0",
            listOf(
                card(1, PlayUno.COLOR_RED, PlayUno.KIND_SKIP),
                card(2, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 5)
            )
        )
        turnTo(room, "s0")
        val bBefore = handCount(room, "s1")

        play(room, "s0", 1)

        assertEquals(0, stateOf(room, "s1").int("pendingDraw"), "Skip 不产生待摸累计")
        assertEquals(bBefore, handCount(room, "s1"), "叠加模式下 Skip 同样不罚摸")
        assertEquals("s2", engine(room).currentTurn(), "叠加模式不改变 Skip 的跳过目标")
    }

    // ===== AC-19 · Reverse：方向翻转，回合交给反向邻位 =====

    /**
     * 4 人局，方向向左（+1），B 出 Reverse。
     *
     * 座位表 [s0=A, s1=B, s2=C, s3=D]。B 打出反转后方向由 +1 变 -1，
     * 沿新方向走一步正好是 A（B 的反向邻位）。其余人手牌张数一律不变。
     */
    @Test
    fun `ac19 reverse in a four player game flips direction and hands the turn to the opposite neighbour`() {
        val room = startedRoom("A", "B", "C", "D")
        rigTop(room, card(900, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 7))
        engine(room).setHandForTest(
            "s1",
            listOf(
                card(1, PlayUno.COLOR_RED, PlayUno.KIND_REVERSE),
                card(2, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 5)
            )
        )
        turnTo(room, "s1")
        assertEquals(1, engine(room).currentDir(), "前置：方向顺时针 +1")
        val others = listOf("s0", "s2", "s3").associateWith { handCount(room, it) }

        play(room, "s1", 1)

        // ① 方向必须真的翻转（不是只换个回合座位）
        assertEquals(-1, engine(room).currentDir(), "4 人局反转后 dir 必须由 +1 变 -1")
        assertEquals(-1, stateOf(room, "s0")["dir"]!!.jsonPrimitive.int, "下发状态里的 dir 同步为 -1")
        // ② 回合落到 B 的反向邻位 A
        assertEquals("s0", engine(room).currentTurn(), "B 的反向邻位是 A")
        assertTrue(stateOf(room, "s0").bool("isMyTurn"), "A 拿到回合")
        // ③ 4 人局反转**不**给本人额外回合
        assertTrue(!stateOf(room, "s1").bool("isMyTurn"), "4 人局反转不得让 B 再来一回合")
        // ④ 其余人张数不变，出牌者减 1
        others.forEach { (seat, n) -> assertEquals(n, handCount(room, seat), "$seat 的张数不应变化") }
        assertEquals(1, handCount(room, "s1"), "B 打出 Reverse 后手牌应减 1")
    }

    /**
     * 反向防护：两人局那条「反转等同跳过」的特例不得外溢到 3 人局。
     *
     * 3 人局 B 出反转 → 方向翻成 -1、回合交给 A；B 不能再来一回合。
     */
    @Test
    fun `ac19 reverse in a three player game never grants an extra turn`() {
        val room = startedRoom("A", "B", "C")
        rigTop(room, card(900, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 7))
        engine(room).setHandForTest(
            "s1",
            listOf(
                card(1, PlayUno.COLOR_RED, PlayUno.KIND_REVERSE),
                card(2, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 5)
            )
        )
        turnTo(room, "s1")
        val aBefore = handCount(room, "s0")

        play(room, "s1", 1)

        assertEquals(-1, engine(room).currentDir(), "3 人局反转同样翻转方向")
        assertEquals("s0", engine(room).currentTurn(), "逆序下 B 的邻位是 A")
        assertTrue(!stateOf(room, "s1").bool("isMyTurn"), "3 人局反转不给 B 额外回合")
        assertEquals(aBefore, handCount(room, "s0"), "A 只是拿到回合，不该摸牌")
    }

    // ===== AC-20 · Draw Two：下一位摸 2 张并失去回合 =====

    /**
     * 官方模式（`stacking=false`，默认）A 出 +2。
     *
     * B 手牌 +2、B 失去回合、回合落到 C；待摸累计当场结清为 0。
     */
    @Test
    fun `ac20 draw two in official mode makes the next player draw two and skip`() {
        val room = startedRoom("A", "B", "C")
        room.unoStacking = false
        rigTop(room, card(900, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 7))
        engine(room).setHandForTest(
            "s0",
            listOf(
                card(1, PlayUno.COLOR_RED, PlayUno.KIND_DRAW2),
                card(2, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 5)
            )
        )
        turnTo(room, "s0")
        val bBefore = handCount(room, "s1")
        val cBefore = handCount(room, "s2")
        val deckBefore = engine(room).drawPileSize()
        val discardBefore = engine(room).discardSize()

        play(room, "s0", 1)

        // ① B 手牌精确 +2
        assertEquals(bBefore + 2, handCount(room, "s1"), "B 应正好摸 2 张")
        assertEquals(bBefore + 2, stateOf(room, "s0")["handCounts"]!!.jsonObject.int("s1"),
            "下发的 handCounts 必须与真实手牌一致")
        // ② B 失去回合，回合落到 C
        assertEquals("s2", engine(room).currentTurn(), "被罚者失去回合，轮到再下一位 C")
        assertTrue(!stateOf(room, "s1").bool("isMyTurn"), "B 不得获得回合")
        assertTrue(stateOf(room, "s2").bool("isMyTurn"), "C 拿到回合")
        // ③ 官方模式不存在待摸累计
        assertEquals(0, stateOf(room, "s1").int("pendingDraw"), "官方模式罚牌当场结清，pendingDraw 必须为 0")
        // ④ 张数守恒：B 摸 2 张 = 抽牌堆 -2；C 与出牌者手牌不变（出牌者 -1）
        assertEquals(deckBefore - 2, engine(room).drawPileSize(), "抽牌堆应减少 2 张")
        assertEquals(cBefore, handCount(room, "s2"), "C 不该被摸牌")
        assertEquals(1, handCount(room, "s0"), "A 打出 +2 后手牌减 1")
        assertEquals(discardBefore + 1, engine(room).discardSize(), "弃牌堆 +1 张")
    }

    /**
     * 双口径校验（叠加模式）：同一张 +2 在 `stacking=true` 下**不**当场罚摸，
     * 而是把 2 记进待摸累计、把决定权交给下一位。
     */
    @Test
    fun `ac20 draw two in stacking mode accumulates instead of punishing immediately`() {
        val room = startedRoom("A", "B", "C")
        room.unoStacking = true
        rigTop(room, card(900, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 7))
        engine(room).setHandForTest(
            "s0",
            listOf(
                card(1, PlayUno.COLOR_RED, PlayUno.KIND_DRAW2),
                card(2, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 5)
            )
        )
        turnTo(room, "s0")
        val bBefore = handCount(room, "s1")

        play(room, "s0", 1)

        assertEquals(2, stateOf(room, "s1").int("pendingDraw"), "叠加模式应累计 2 张待摸")
        assertEquals(PlayUno.KIND_DRAW2, stateOf(room, "s1").str("pendingKind"), "待摸类型必须是 +2")
        assertEquals(bBefore, handCount(room, "s1"), "叠加模式下 B 此时还没摸牌")
        assertEquals("s1", engine(room).currentTurn(), "决定权交给下一位 B，而不是越过他")
        assertEquals(1, handCount(room, "s0"), "A 的手牌照样减 1")
    }

    // ===== AC-21 · Wild：由出牌者指定颜色，指定「当前颜色」同样合法 =====

    /**
     * A 出万能并指定 blue。
     *
     * ① 当前颜色 = blue；② B 出 red 5 被拒、状态不被污染；③ B 出 blue 5 成功。
     */
    @Test
    fun `ac21 wild sets the chosen colour and the next player must follow it`() {
        val room = startedRoom("A", "B", "C")
        rigTop(room, card(900, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 7))
        engine(room).setHandForTest(
            "s0",
            listOf(
                card(1, PlayUno.COLOR_WILD, PlayUno.KIND_WILD),
                card(2, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 5),
                card(3, PlayUno.COLOR_BLUE, PlayUno.KIND_NUM, 5)
            )
        )
        engine(room).setHandForTest(
            "s1",
            listOf(
                card(10, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 5),
                card(11, PlayUno.COLOR_BLUE, PlayUno.KIND_NUM, 5)
            )
        )
        turnTo(room, "s0")

        play(room, "s0", 1, PlayUno.COLOR_BLUE)

        // ① 当前颜色被改成指定色，回合交给 B
        assertEquals(PlayUno.COLOR_BLUE, stateOf(room, "s0").str("currentColor"), "当前颜色必须变为 blue")
        assertEquals("s1", engine(room).currentTurn(), "万能牌不跳过，回合交给下一位 B")
        assertEquals(2, handCount(room, "s0"), "A 摆 3 张、打出万能后应剩 2 张（精确减 1，不是清零）")

        // ② B 出 red 5 被拒（颜色既不等于 blue，数字/符号也对不上 wild）
        val redFive = engine(room).handOf("s1").first { it.id == 10 }
        val rejection = engine(room).rejectPlay(room, "s1", redFive)
        assertEquals(RejectCode.MISMATCH, rejection?.code, "red 5 应因不匹配被拒")
        assertFailsWith<PlayError> { play(room, "s1", 10) }
        // 被拒之后状态不被污染：颜色仍 blue、B 仍持 2 张、顶牌仍是 wild
        assertEquals(PlayUno.COLOR_BLUE, stateOf(room, "s1").str("currentColor"), "非法出牌不得改颜色")
        assertEquals(2, handCount(room, "s1"), "非法出牌不得动 B 的手牌")
        assertEquals(PlayUno.KIND_WILD, stateOf(room, "s1")["top"]!!.jsonObject.str("kind"), "非法出牌不得改顶牌")

        // ③ B 出 blue 5 成功，回合交给 C
        play(room, "s1", 11)
        assertEquals(1, handCount(room, "s1"), "打出 blue 5 后 B 手牌减 1")
        assertEquals("s2", engine(room).currentTurn(), "B 出牌后轮到 C")
    }

    /**
     * AC-21 第三条断言：万能牌指定「当前颜色」也合法（可以重复选当前色）。
     *
     * 前置当前颜色就是 red，A 出万能仍指定 red —— 必须放行，且当前颜色保持 red。
     */
    @Test
    fun `ac21 wild may name the colour that is already in effect`() {
        val room = startedRoom("A", "B", "C")
        rigTop(room, card(900, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 7), PlayUno.COLOR_RED)
        engine(room).setHandForTest(
            "s0",
            listOf(
                card(1, PlayUno.COLOR_WILD, PlayUno.KIND_WILD),
                card(2, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 5)
            )
        )
        engine(room).setHandForTest(
            "s1",
            listOf(
                card(10, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 5),
                card(11, PlayUno.COLOR_BLUE, PlayUno.KIND_NUM, 5)
            )
        )
        turnTo(room, "s0")
        assertEquals(PlayUno.COLOR_RED, stateOf(room, "s0").str("currentColor"), "前置：当前颜色为 red")

        val lines = play(room, "s0", 1, PlayUno.COLOR_RED)

        assertEquals(PlayUno.COLOR_RED, stateOf(room, "s0").str("currentColor"), "重复指定当前色必须生效")
        assertEquals(1, handCount(room, "s0"), "万能牌应被正常打出")
        assertTrue(lines.any { it.contains("指定") }, "日志应记录指定颜色，实际=$lines")
        // 同色牌照常可出 —— 说明「指定当前色」不是无效操作
        play(room, "s1", 10)
        assertEquals(1, handCount(room, "s1"), "red 5 在 red 生效时应当可出")
    }

    /**
     * 防护：万能牌缺省颜色时必须被拒，且手牌一张都不能少（AC-21 的前置校验）。
     *
     * 这条守的是「先校验颜色、再动状态」的顺序：早先版本先把手牌移出才校验颜色，
     * 玩家会看到牌少了一张却没进弃牌堆。
     */
    @Test
    fun `ac21 wild without a colour is rejected and the hand is untouched`() {
        val room = startedRoom("A", "B", "C")
        rigTop(room, card(900, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 7))
        engine(room).setHandForTest(
            "s0",
            listOf(
                card(1, PlayUno.COLOR_WILD, PlayUno.KIND_WILD),
                card(2, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 5)
            )
        )
        turnTo(room, "s0")
        val discardBefore = engine(room).discardSize()

        assertFailsWith<PlayError> { play(room, "s0", 1) }

        assertEquals(2, handCount(room, "s0"), "缺省颜色的失败出牌不得移走手牌")
        assertEquals(discardBefore, engine(room).discardSize(), "失败出牌不得进弃牌堆")
        assertEquals("s0", engine(room).currentTurn(), "失败出牌不得换回合")
    }
}
