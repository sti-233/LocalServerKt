package localserver.game

import kotlinx.serialization.json.*
import java.util.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import localserver.game.PlayRejection
import localserver.game.PlayUno
import localserver.game.RejectCode
import localserver.game.Room
import localserver.game.Seat
import localserver.game.UnoCard
import localserver.module.Play

/**
 * 「UNO 特殊牌结算 · 叠加双口径」专项测试（T8b，覆盖 AC-23 ~ AC-26）。
 *
 * 与 [PlayUnoTest] 的分工：那份是引擎总表，叠加部分只覆盖了「+2 接 +2 累加」与
 * 「+4 接 +2 跨类拒绝」两个方向，**+4 接 +4 与 +2 接 +4 这两个组合当时是空白的**，
 * 而且没有一条「累计三次以上后一次摸完且张数确切」的用例。本文件只补这些缺口，
 * 并刻意**不修改** [PlayUnoTest]（它已作为既有契约存在）。
 *
 * 双口径（`docs/uno-support-scope.md` S-23 ~ S-25）：
 * - `stacking=false`（默认，官方模式）：+2/+4 罚牌**当场结清**，根本不存在「待摸累计」，
 *   因此也不存在任何「接住罚牌」的通道 —— 这是 AC-23 的判据，不是靠一条 if 拦下来的；
 * - `stacking=true`（房规）：**只允许同类累加**，跨类型一律拒绝（AC-24）；
 *   叠加模式下 +4 无颜色限制、违例无从判定，故**不提供质疑**（AC-25，互斥而非可选）；
 *   接不住的人一次性摸完累计值并失去回合（AC-26）。
 *
 * 写法与既有引擎测试同构但**自包含**：固定种子 + 反射换装引擎 + `setXxxForTest` 摆前提，
 * 不依赖 [PlayUnoTest] 的任何私有辅助，单独跑这个类就能立住。
 */
class PlayUnoStackingTest {

    // ===== 自包含的夹具（与既有测试同构，但刻意独立，避免动旧文件） =====

    /**
     * 建一个用固定种子引擎、已开局、全员在线的房间。
     *
     * 种子固定的用途只有一个：让「牌堆/发牌可复现」这件事对断言不产生干扰 ——
     * 本文件的每个用例都会用 `setHandForTest` / `setTopForTest` 把牌桌摆成精确前提，
     * 张数断言因此不依赖随机牌序。换种子也不该改变任何结果。
     */
    private fun startedRoom(vararg names: String, seed: Long = 20261121L): Room {
        val room = Room("STACK", Play.UNO)
        names.forEachIndexed { i, n ->
            val id = "s$i"
            room.seats[id] = Seat(id).also {
                it.name = n
                it.online = true
            }
        }
        room.hostSeat = "s0"
        val f = Room::class.java.getDeclaredField("engine")
        f.isAccessible = true
        f.set(room, PlayUno(Random(seed), shuffleSeats = false))
        room.engine.voteSettleDelayMs = 0
        return room
    }

    /** 开局（`start` 返回 null 表示成功）。 */
    private fun opened(vararg names: String, seed: Long = 20261121L): Room {
        val room = startedRoom(*names, seed = seed)
        assertNull(engine(room).start(room), "开局应当成功（全员在线、人数合法）")
        return room
    }

    private fun engine(room: Room): PlayUno = room.engine as PlayUno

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

    /** 摆前提：顶牌是 [top]，生效颜色默认取顶牌颜色。 */
    private fun rigTop(room: Room, top: UnoCard, color: String = top.color) {
        engine(room).setTopForTest(top, color)
    }

    private fun turnTo(room: Room, seat: String) {
        engine(room).setTurnForTest(seat)
    }

    private fun stateOf(room: Room, seat: String): JsonObject =
        engine(room).gameState(room, seat)

    private fun JsonObject.int(key: String): Int = this[key]!!.jsonPrimitive.int

    private fun JsonObject.bool(key: String): Boolean = this[key]!!.jsonPrimitive.boolean

    private fun JsonObject.text(key: String): String? = this[key]?.jsonPrimitive?.contentOrNull

    /** 只读判定：返回拒绝原因（null = 允许出）。 */
    private fun judge(room: Room, seat: String, c: UnoCard): PlayRejection? =
        engine(room).rejectPlay(room, seat, c)

    /** 顶牌用一张谁都不沾的红色 7：让「能不能出」只由被测规则决定。 */
    private fun redSeven() = card(900, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 7)

    // ===== AC-23 · 默认模式（stacking=false）：不存在叠加通道 =====

    /**
     * AC-23 ①：默认模式下 +2 接 +2。
     *
     * 判据是「**没有可接的累计**」：+2 的罚牌当场结清（被罚者立刻摸 2 并失去回合），
     * `pendingDraw` 恒 0、`pendingKind` 恒 null，所以被罚者根本没机会「接」——
     * 他此时不是行动者，出牌必然被拒。这条同时守住「不得退化为任意接」。
     */
    @Test
    fun `AC-23 official mode gives no channel to stack a draw two on a draw two`() {
        val room = opened("甲", "乙", "丙")
        room.unoStacking = false
        engine(room).setHandForTest(
            "s1",
            listOf(card(1, PlayUno.COLOR_RED, PlayUno.KIND_DRAW2), card(2, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 5))
        )
        engine(room).setHandForTest(
            "s2",
            listOf(card(3, PlayUno.COLOR_BLUE, PlayUno.KIND_DRAW2), card(4, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 2))
        )
        rigTop(room, redSeven())
        turnTo(room, "s1")

        val before = engine(room).handOf("s2").size
        play(room, "s1", 1)

        // 罚牌当场结清：被罚者摸 2、待摸字段仍是 0、回合越过他
        assertEquals(before + 2, engine(room).handOf("s2").size, "官方模式 +2 当场结清，被罚者摸 2 张")
        val s2View = stateOf(room, "s2")
        assertEquals(0, s2View.int("pendingDraw"), "官方模式不存在待摸累计")
        assertNull(s2View.text("pendingKind"), "没有待摸类型")
        assertEquals("s0", engine(room).currentTurn(), "被罚者失去回合，轮到再下一位")

        // 被罚者手上那张 +2 此刻不是「接住罚牌」，而是硬拒
        assertEquals(
            RejectCode.NOT_YOUR_TURN,
            judge(room, "s2", card(3, PlayUno.COLOR_BLUE, PlayUno.KIND_DRAW2))?.code,
            "官方模式没有叠加通道：+2 接 +2 根本不是可选项"
        )
        val err = assertFailsWith<PlayError> { play(room, "s2", 3) }
        assertTrue(err.message!!.contains("还没轮到你"), "应被当作越权出牌拒掉：${err.message}")
        assertEquals(before + 2, engine(room).handOf("s2").size, "被拒的出牌不得改变手牌")
    }

    /**
     * AC-23 ②：默认模式下 +4 接 +4。
     *
     * 官方模式里 +4 走的是「质疑窗口」而不是「累计罚牌」：出牌后 `pendingDraw` 仍是 0，
     * 接牌者被要求表态（接受 / 质疑），此时他手上的第二张 +4 既不能接也不能抢先出；
     * 接受罚牌后回合越过他，第二张 +4 依旧出不去。
     */
    @Test
    fun `AC-23 official mode gives no channel to stack a wild four on a wild four`() {
        val room = opened("甲", "乙", "丙")
        room.unoStacking = false
        engine(room).setHandForTest(
            "s1",
            listOf(card(1, PlayUno.COLOR_WILD, PlayUno.KIND_WILD4), card(2, PlayUno.COLOR_BLUE, PlayUno.KIND_NUM, 5))
        )
        engine(room).setHandForTest(
            "s2",
            listOf(card(3, PlayUno.COLOR_WILD, PlayUno.KIND_WILD4), card(4, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 2))
        )
        rigTop(room, redSeven())
        turnTo(room, "s1")

        play(room, "s1", 1, PlayUno.COLOR_GREEN)

        assertEquals("s2", engine(room).awaitingChallenger(), "官方模式 +4 进入质疑表态")
        assertEquals(0, stateOf(room, "s2").int("pendingDraw"), "质疑窗口不写待摸累计")
        assertNull(stateOf(room, "s2").text("pendingKind"), "没有待摸类型")
        assertEquals(
            RejectCode.PENDING_CHALLENGE,
            judge(room, "s2", card(3, PlayUno.COLOR_WILD, PlayUno.KIND_WILD4))?.code,
            "表态窗口内不能靠「+4 接 +4」继续叠加"
        )
        val err = assertFailsWith<PlayError> { play(room, "s2", 3, PlayUno.COLOR_BLUE) }
        assertTrue(err.message!!.contains("表态"), "应提示正在等待 +4 表态：${err.message}")

        // 接受罚牌：摸 4、失去回合；第二张 +4 依旧出不去（累计仍不存在）
        val before = engine(room).handOf("s2").size
        act(room, "s2", "acceptDraw")
        assertEquals(before + 4, engine(room).handOf("s2").size, "接受者摸 4 张")
        assertEquals(0, stateOf(room, "s0").int("pendingDraw"), "官方模式始终没有累计")
        assertEquals("s0", engine(room).currentTurn(), "接受者失去回合")
        assertEquals(
            RejectCode.NOT_YOUR_TURN,
            judge(room, "s2", card(3, PlayUno.COLOR_WILD, PlayUno.KIND_WILD4))?.code,
            "回合已过，第二张 +4 只能等自己的回合"
        )
    }

    /**
     * AC-23 ③：默认模式下混合同样被拒（两个方向各验一次）。
     *
     * 之所以要单独一条：+2 与 +4 在官方模式的结清通路完全不同（当场摸 vs 质疑窗口），
     * 混合场景必须两边都证明「没有累计可接」，否则「不得退化为任意接」只覆盖了一半。
     */
    @Test
    fun `AC-23 official mode rejects the mixed penalty chain in both directions`() {
        // 方向一：顶牌 +2 出过之后，+4 接不上（当场结清，没有累计）
        val a = opened("甲", "乙", "丙")
        a.unoStacking = false
        engine(a).setHandForTest(
            "s1",
            listOf(card(1, PlayUno.COLOR_RED, PlayUno.KIND_DRAW2), card(2, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 5))
        )
        engine(a).setHandForTest(
            "s2",
            listOf(card(3, PlayUno.COLOR_WILD, PlayUno.KIND_WILD4), card(4, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 2))
        )
        rigTop(a, redSeven())
        turnTo(a, "s1")
        play(a, "s1", 1)
        assertEquals(0, stateOf(a, "s2").int("pendingDraw"), "+2 已当场结清")
        assertEquals(
            RejectCode.NOT_YOUR_TURN,
            judge(a, "s2", card(3, PlayUno.COLOR_WILD, PlayUno.KIND_WILD4))?.code,
            "+4 接 +2：官方模式没有累计，只能按越权拒"
        )

        // 方向二：顶牌 +4 出过之后，+2 接不上（质疑窗口，没有累计）
        val b = opened("甲", "乙", "丙")
        b.unoStacking = false
        engine(b).setHandForTest(
            "s1",
            listOf(card(1, PlayUno.COLOR_WILD, PlayUno.KIND_WILD4), card(2, PlayUno.COLOR_BLUE, PlayUno.KIND_NUM, 5))
        )
        engine(b).setHandForTest(
            "s2",
            listOf(card(3, PlayUno.COLOR_RED, PlayUno.KIND_DRAW2), card(4, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 2))
        )
        rigTop(b, redSeven())
        turnTo(b, "s1")
        play(b, "s1", 1, PlayUno.COLOR_GREEN)
        assertEquals(
            RejectCode.PENDING_CHALLENGE,
            judge(b, "s2", card(3, PlayUno.COLOR_RED, PlayUno.KIND_DRAW2))?.code,
            "+2 接 +4：官方模式走质疑窗口，不能叠加"
        )
        assertEquals(0, stateOf(b, "s2").int("pendingDraw"), "质疑窗口不产生累计")
    }

    // ===== AC-24 · 叠加模式：同类允许、跨类拒绝 =====

    /** AC-24 ①：叠加模式下 +2 接 +2 成功累加（2 → 4），并推进回合。 */
    @Test
    fun `AC-24 stacking mode accumulates a draw two on a draw two`() {
        val room = opened("甲", "乙", "丙")
        room.unoStacking = true
        engine(room).setHandForTest(
            "s1",
            listOf(card(1, PlayUno.COLOR_RED, PlayUno.KIND_DRAW2), card(2, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 5))
        )
        engine(room).setHandForTest(
            "s2",
            listOf(card(3, PlayUno.COLOR_BLUE, PlayUno.KIND_DRAW2), card(4, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 2))
        )
        rigTop(room, redSeven())
        turnTo(room, "s1")

        play(room, "s1", 1)
        assertEquals(2, stateOf(room, "s2").int("pendingDraw"), "首张 +2 累计 2 张")
        assertEquals(PlayUno.KIND_DRAW2, stateOf(room, "s2").text("pendingKind"))
        assertEquals("s2", engine(room).currentTurn(), "轮到下家决定接不接")

        // 颜色刻意不同（蓝接红）：累加只认类型，不认颜色
        play(room, "s2", 3)
        assertEquals(4, stateOf(room, "s0").int("pendingDraw"), "同类再接一张应累计到 4")
        assertEquals(PlayUno.KIND_DRAW2, stateOf(room, "s0").text("pendingKind"), "类型仍是 +2")
        assertEquals("s0", engine(room).currentTurn())
    }

    /** AC-24 ②：叠加模式下 +4 接 +4 成功累加（4 → 8）—— 本文件要补的空白组合之一。 */
    @Test
    fun `AC-24 stacking mode accumulates a wild four on a wild four`() {
        val room = opened("甲", "乙", "丙")
        room.unoStacking = true
        engine(room).setHandForTest(
            "s1",
            listOf(card(1, PlayUno.COLOR_WILD, PlayUno.KIND_WILD4), card(2, PlayUno.COLOR_BLUE, PlayUno.KIND_NUM, 5))
        )
        engine(room).setHandForTest(
            "s2",
            listOf(card(3, PlayUno.COLOR_WILD, PlayUno.KIND_WILD4), card(4, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 2))
        )
        rigTop(room, redSeven())
        turnTo(room, "s1")

        play(room, "s1", 1, PlayUno.COLOR_GREEN)
        assertEquals(4, stateOf(room, "s2").int("pendingDraw"), "首张 +4 累计 4 张")
        assertEquals(PlayUno.KIND_WILD4, stateOf(room, "s2").text("pendingKind"))
        assertEquals("s2", engine(room).currentTurn())

        play(room, "s2", 3, PlayUno.COLOR_BLUE)
        assertEquals(8, stateOf(room, "s0").int("pendingDraw"), "+4 接 +4 应累计到 8")
        assertEquals(PlayUno.KIND_WILD4, stateOf(room, "s0").text("pendingKind"), "类型仍是 +4")
        assertEquals("s0", engine(room).currentTurn())
        // 叠加模式下 +4 不产生质疑窗口（AC-25），所以这里也不该有 challenger
        assertNull(engine(room).awaitingChallenger(), "叠加模式的 +4 不进入质疑")
    }

    /** AC-24 ③：+2 接在待摸的 +4 上 → 跨类型，一律拒绝 —— 另一个空白组合。 */
    @Test
    fun `AC-24 stacking mode rejects a draw two on a pending wild four`() {
        val room = opened("甲", "乙", "丙")
        room.unoStacking = true
        engine(room).setHandForTest(
            "s1",
            listOf(card(1, PlayUno.COLOR_WILD, PlayUno.KIND_WILD4), card(2, PlayUno.COLOR_BLUE, PlayUno.KIND_NUM, 5))
        )
        engine(room).setHandForTest(
            "s2",
            listOf(card(3, PlayUno.COLOR_RED, PlayUno.KIND_DRAW2), card(4, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 2))
        )
        rigTop(room, redSeven())
        turnTo(room, "s1")
        play(room, "s1", 1, PlayUno.COLOR_GREEN)

        val handBefore = engine(room).handOf("s2").size
        val discardBefore = engine(room).discardSize()
        assertEquals(
            RejectCode.STACKING_KIND_MISMATCH,
            judge(room, "s2", card(3, PlayUno.COLOR_RED, PlayUno.KIND_DRAW2))?.code,
            "待摸 +4 时 +2 属于跨类型，必须拒"
        )
        val err = assertFailsWith<PlayError> { play(room, "s2", 3) }
        assertTrue(err.message!!.contains("同类型"), "应说明只能接同类型：${err.message}")
        assertEquals(4, stateOf(room, "s2").int("pendingDraw"), "被拒的叠加不得改变累计")
        assertEquals(handBefore, engine(room).handOf("s2").size, "被拒的出牌不得动的手牌")
        assertEquals(discardBefore, engine(room).discardSize(), "被拒的出牌不得落进弃牌堆")
        assertEquals("s2", engine(room).currentTurn(), "被拒后回合仍在原处")
    }

    /** AC-24 ④：+4 接在待摸的 +2 上 → 跨类型，同样拒绝（反方向补齐）。 */
    @Test
    fun `AC-24 stacking mode rejects a wild four on a pending draw two`() {
        val room = opened("甲", "乙", "丙")
        room.unoStacking = true
        engine(room).setHandForTest(
            "s1",
            listOf(card(1, PlayUno.COLOR_RED, PlayUno.KIND_DRAW2), card(2, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 5))
        )
        engine(room).setHandForTest(
            "s2",
            listOf(card(3, PlayUno.COLOR_WILD, PlayUno.KIND_WILD4), card(4, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 2))
        )
        rigTop(room, redSeven())
        turnTo(room, "s1")
        play(room, "s1", 1)

        assertEquals(
            RejectCode.STACKING_KIND_MISMATCH,
            judge(room, "s2", card(3, PlayUno.COLOR_WILD, PlayUno.KIND_WILD4))?.code,
            "待摸 +2 时 +4 属于跨类型，必须拒（不得退化为任意接）"
        )
        val err = assertFailsWith<PlayError> { play(room, "s2", 3, PlayUno.COLOR_BLUE) }
        assertTrue(err.message!!.contains("同类型"), "应说明只能接同类型：${err.message}")
        assertEquals(2, stateOf(room, "s2").int("pendingDraw"), "累计保持 2 张")
        assertEquals(PlayUno.KIND_DRAW2, stateOf(room, "s2").text("pendingKind"), "类型保持 +2")
    }

    // ===== AC-25' · 非官方玩法：叠加与 +4 质疑并存 =====

    /**
     * 非官方玩法（叠加开关打开）：+4 既进入待摸累计，又给出**并行**的质疑窗口。
     *
     * 与官方模式不同，质疑不夺走出牌权：接牌者照常可叠一张 +4 或摸牌，质疑只是同帧
     * 挂着的另一个决定（canChallengeStack / stackChallengeIn）。判据落在可观测状态上。
     */
    @Test
    fun `AC-25 non official mode keeps stacking and offers a parallel wild four challenge`() {
        val room = opened("甲", "乙", "丙")
        room.unoStacking = true
        engine(room).setHandForTest(
            "s1",
            listOf(card(1, PlayUno.COLOR_WILD, PlayUno.KIND_WILD4), card(2, PlayUno.COLOR_BLUE, PlayUno.KIND_NUM, 5))
        )
        engine(room).setHandForTest(
            "s2",
            listOf(card(3, PlayUno.COLOR_WILD, PlayUno.KIND_WILD4), card(4, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 2))
        )
        rigTop(room, redSeven())
        turnTo(room, "s1")

        play(room, "s1", 1, PlayUno.COLOR_GREEN)

        val s2View = stateOf(room, "s2")
        assertNull(engine(room).awaitingChallenger(), "叠加模式的质疑不占用官方质疑窗口")
        assertTrue(!s2View.bool("mustDecide"), "质疑与出牌并行，不要求先表态才能出牌")
        assertTrue(s2View.bool("canChallengeStack"), "接牌者应看到并行质疑入口")
        assertTrue(s2View.int("stackChallengeIn") > 0, "质疑有倒计时")
        assertEquals(4, s2View.int("pendingDraw"), "罚牌照常进入待摸累计")
        assertTrue(s2View.bool("unofficial"), "状态如实反映非官方玩法")

        // 质疑文案讲清方向：指控上家手里【还有】旧色牌，而不是含糊地问「有没有」
        val question = s2View["challengeQuestion"]?.jsonPrimitive?.contentOrNull ?: ""
        assertTrue(question.contains("指控") && question.contains("还有"),
            "质疑应讲清是「指控还有」：${s2View["challengeQuestion"]}")

        // 接牌者仍能叠加同类 +4（质疑不挡出牌）
        val playable = s2View["playable"]!!.jsonArray.map { it.jsonPrimitive.int }
        assertTrue(playable.contains(3), "同类 +4 仍是叠加模式给出的出路")
        assertTrue(s2View.bool("isMyTurn"), "叠加模式下质疑窗口不夺走出牌权")

        // 非被罚者不能质疑
        assertFailsWith<PlayError> { act(room, "s0", "challenge") }
    }

    // ===== AC-26 · 累计三次以上，接不住者一次性摸完（张数确切） =====

    /**
     * AC-26 ①：+2 连续叠加 3 次（累计 6），接不住者**一次摸 6 张**并失去回合。
     *
     * 用例刻意断言三个确切量：手牌 +6、抽牌堆 -6、累计归 0。只断言手牌 +6 会在
     * 「摸到一半牌堆空了」这类边界下静默放过 —— 抽牌堆张数一起断言才谈得上「确切」。
     */
    @Test
    fun `AC-26 three stacked draw twos are drawn at once with the exact count`() {
        val room = opened("甲", "乙", "丙")
        room.unoStacking = true
        engine(room).setHandForTest(
            "s1",
            listOf(card(1, PlayUno.COLOR_RED, PlayUno.KIND_DRAW2), card(2, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 5))
        )
        engine(room).setHandForTest(
            "s2",
            listOf(card(3, PlayUno.COLOR_BLUE, PlayUno.KIND_DRAW2), card(4, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 2))
        )
        engine(room).setHandForTest(
            "s0",
            listOf(card(5, PlayUno.COLOR_GREEN, PlayUno.KIND_DRAW2), card(6, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 3))
        )
        rigTop(room, redSeven())
        turnTo(room, "s1")

        // 三次叠加：s1 → s2 → s0，累计 2 + 2 + 2 = 6
        play(room, "s1", 1)
        play(room, "s2", 3)
        play(room, "s0", 5)

        assertEquals(6, stateOf(room, "s1").int("pendingDraw"), "三次 +2 累计 6 张")
        assertEquals(PlayUno.KIND_DRAW2, stateOf(room, "s1").text("pendingKind"))
        assertEquals("s1", engine(room).currentTurn(), "累计轮到 s1 接")

        val handBefore = engine(room).handOf("s1").size
        val pileBefore = engine(room).drawPileSize()
        act(room, "s1", "draw")

        assertEquals(handBefore + 6, engine(room).handOf("s1").size, "接不住者必须一次摸完累计 6 张")
        assertEquals(pileBefore - 6, engine(room).drawPileSize(), "抽牌堆恰好少 6 张")
        assertEquals(0, stateOf(room, "s2").int("pendingDraw"), "摸完后累计归 0")
        assertNull(stateOf(room, "s2").text("pendingKind"), "待摸类型一并清空")
        assertEquals("s2", engine(room).currentTurn(), "摸完失去回合，轮到下一位")
        assertTrue(
            room.log.last().toString().contains("接不住罚牌"),
            "日志应写明是接不住罚牌：${room.log.last()}"
        )
    }

    /**
     * AC-26 ②：+4 连续叠加 3 次（累计 12），接不住者一次摸 12 张。
     *
     * 与 AC-26 ① 互补：+4 的单次面值不同（4 而不是 2），且它在叠加模式下走的是
     * 「无质疑直通累计」的分支 —— 累计值是否正确、是否一次性结清必须单独证明。
     */
    @Test
    fun `AC-26 three stacked wild fours are drawn at once with the exact count`() {
        val room = opened("甲", "乙", "丙", "丁")
        room.unoStacking = true
        engine(room).setHandForTest(
            "s1",
            listOf(card(1, PlayUno.COLOR_WILD, PlayUno.KIND_WILD4), card(2, PlayUno.COLOR_BLUE, PlayUno.KIND_NUM, 5))
        )
        engine(room).setHandForTest(
            "s2",
            listOf(card(3, PlayUno.COLOR_WILD, PlayUno.KIND_WILD4), card(4, PlayUno.COLOR_GREEN, PlayUno.KIND_NUM, 6))
        )
        engine(room).setHandForTest(
            "s3",
            listOf(card(5, PlayUno.COLOR_WILD, PlayUno.KIND_WILD4), card(6, PlayUno.COLOR_YELLOW, PlayUno.KIND_NUM, 8))
        )
        rigTop(room, redSeven())
        turnTo(room, "s1")

        // 三次叠加：s1 → s2 → s3，累计 4 + 4 + 4 = 12
        play(room, "s1", 1, PlayUno.COLOR_RED)
        play(room, "s2", 3, PlayUno.COLOR_BLUE)
        play(room, "s3", 5, PlayUno.COLOR_GREEN)

        assertEquals(12, stateOf(room, "s0").int("pendingDraw"), "三次 +4 累计 12 张")
        assertEquals(PlayUno.KIND_WILD4, stateOf(room, "s0").text("pendingKind"))
        assertEquals("s0", engine(room).currentTurn())

        val handBefore = engine(room).handOf("s0").size
        val pileBefore = engine(room).drawPileSize()
        act(room, "s0", "draw")

        assertEquals(handBefore + 12, engine(room).handOf("s0").size, "接不住者必须一次摸完累计 12 张")
        assertEquals(pileBefore - 12, engine(room).drawPileSize(), "抽牌堆恰好少 12 张")
        assertEquals(0, stateOf(room, "s1").int("pendingDraw"), "累计归 0")
        assertEquals("s1", engine(room).currentTurn(), "摸完失去回合")
    }

    /**
     * AC-26 ③：累计 4 次（+2 × 4 = 8）后再一次性摸完 —— 覆盖「三次以上」的上界方向，
     * 同时证明累计不会在第四张时被提前结清或翻倍算错。
     */
    @Test
    fun `AC-26 four stacked draw twos are drawn at once with the exact count`() {
        val room = opened("甲", "乙", "丙", "丁")
        room.unoStacking = true
        engine(room).setHandForTest(
            "s1",
            listOf(card(1, PlayUno.COLOR_RED, PlayUno.KIND_DRAW2), card(2, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 5))
        )
        engine(room).setHandForTest(
            "s2",
            listOf(card(3, PlayUno.COLOR_BLUE, PlayUno.KIND_DRAW2), card(4, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 2))
        )
        engine(room).setHandForTest(
            "s3",
            listOf(card(5, PlayUno.COLOR_GREEN, PlayUno.KIND_DRAW2), card(6, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 3))
        )
        engine(room).setHandForTest(
            "s0",
            listOf(card(7, PlayUno.COLOR_YELLOW, PlayUno.KIND_DRAW2), card(8, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 9))
        )
        rigTop(room, redSeven())
        turnTo(room, "s1")

        // s1 → s2 → s3 → s0 → 回到 s1，累计 8
        play(room, "s1", 1)
        play(room, "s2", 3)
        play(room, "s3", 5)
        play(room, "s0", 7)

        assertEquals(8, stateOf(room, "s1").int("pendingDraw"), "四次 +2 累计 8 张")
        assertEquals("s1", engine(room).currentTurn())

        val handBefore = engine(room).handOf("s1").size
        val pileBefore = engine(room).drawPileSize()
        act(room, "s1", "draw")

        assertEquals(handBefore + 8, engine(room).handOf("s1").size, "一次摸完累计 8 张")
        assertEquals(pileBefore - 8, engine(room).drawPileSize(), "抽牌堆恰好少 8 张")
        assertEquals(0, stateOf(room, "s2").int("pendingDraw"), "累计归 0")
        assertEquals("s2", engine(room).currentTurn())
    }

    /**
     * AC-26 ④：接住者不必摸牌 —— 累计到 +6 时，第四张同类 +2 仍能接（累计 8），
     * **没有任何人先摸牌**。这条守住「累计只在接不住时才结清」这一半，否则实现很容易
     * 写成「每接一张就顺便给上家摸一次」。
     */
    @Test
    fun `AC-26 nobody draws while the chain keeps growing`() {
        val room = opened("甲", "乙", "丙", "丁")
        room.unoStacking = true
        engine(room).setHandForTest(
            "s1",
            listOf(card(1, PlayUno.COLOR_RED, PlayUno.KIND_DRAW2), card(2, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 5))
        )
        engine(room).setHandForTest(
            "s2",
            listOf(card(3, PlayUno.COLOR_BLUE, PlayUno.KIND_DRAW2), card(4, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 2))
        )
        engine(room).setHandForTest(
            "s3",
            listOf(card(5, PlayUno.COLOR_GREEN, PlayUno.KIND_DRAW2), card(6, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 3))
        )
        rigTop(room, redSeven())
        turnTo(room, "s1")

        val sizes = listOf("s0", "s1", "s2", "s3").associateWith { engine(room).handOf(it).size }

        play(room, "s1", 1)
        play(room, "s2", 3)
        play(room, "s3", 5)

        assertEquals(6, stateOf(room, "s0").int("pendingDraw"), "累计 6 张，尚未结清")
        // 三个出牌者各自只少掉打出的那 1 张、没有任何人被罚摸；还没轮到的 s0 一张不多不少。
        // 「接住罚牌」若被误写成「每接一张就罚上家摸一次」，这里会立刻炸出来
        assertEquals(sizes.getValue("s1") - 1, engine(room).handOf("s1").size, "出牌者只少掉打出的那张")
        assertEquals(sizes.getValue("s2") - 1, engine(room).handOf("s2").size, "接住者不该被罚摸")
        assertEquals(sizes.getValue("s3") - 1, engine(room).handOf("s3").size, "接住者不该被罚摸")
        assertEquals(sizes.getValue("s0"), engine(room).handOf("s0").size, "未出牌者一张没多")
        assertTrue(stateOf(room, "s0").bool("canDraw"), "轮到 s0 时它可以摸（= 接不住）")
    }
}
