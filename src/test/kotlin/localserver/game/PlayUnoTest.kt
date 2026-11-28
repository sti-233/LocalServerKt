package localserver.game

import kotlinx.serialization.json.*
import java.util.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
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
 * 「UNO」引擎测试。
 *
 * 与既有两个引擎测试同一套写法：直接驱动 [PlayUno] + [Room]，不走 WS
 * （房间与协议由 PlayRouteTest 覆盖）。差别只有一点：卡牌游戏必须能**精确摆牌**，
 * 否则发牌是随机的，断言「这张出得去、那张出不去」只能靠碰运气。所以引擎上开了
 * 一组 `setXxxForTest` 小门，用例先把牌桌摆成想要的样子再验一步规则。
 *
 * 规则出处：`docs/uno-rules-checklist.md`（T1b）、`docs/uno-support-scope.md`（T3b）。
 */
class PlayUnoTest {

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
     * 建一个已开局的房间。
     *
     * 引擎用固定种子：牌堆与发牌可复现，「同种子两次结果一致」这类断言才立得住。
     */
    private fun startedRoom(vararg names: String, seed: Long = 20261121L): Room {
        val room = Room("TEST", Play.UNO)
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

    private fun JsonObject.str(key: String): String? =
        this[key]?.jsonPrimitive?.contentOrNull

    private fun JsonObject.int(key: String): Int = this[key]!!.jsonPrimitive.int

    private fun JsonObject.bool(key: String): Boolean = this[key]!!.jsonPrimitive.boolean

    private fun stateOf(room: Room, seat: String): JsonObject =
        engine(room).gameState(room, seat)

    // ===== 牌堆构成 =====

    @Test
    fun `deck has 108 cards in the official composition`() {
        val deck = engine(startedRoom("甲", "乙")).buildDeck()
        assertEquals(PlayUno.DECK_SIZE, deck.size, "经典牌堆必须是 108 张")
        assertEquals(108, deck.map { it.id }.distinct().size, "每张牌的 id 必须唯一")

        PlayUno.COLOR_SUITS.forEach { color ->
            val byColor = deck.filter { it.color == color }
            assertEquals(25, byColor.size, "$color 应有 25 张")
            assertEquals(19, byColor.count { it.kind == PlayUno.KIND_NUM }, "$color 数字牌 19 张")
            // 每种数字 1~9 各两张，0 只有一张
            assertEquals(1, byColor.count { it.kind == PlayUno.KIND_NUM && it.num == 0 }, "$color 的 0 只有一张")
            (1..9).forEach { n ->
                assertEquals(
                    2, byColor.count { it.kind == PlayUno.KIND_NUM && it.num == n },
                    "$color 的 $n 应有两张"
                )
            }
            listOf(PlayUno.KIND_SKIP, PlayUno.KIND_REVERSE, PlayUno.KIND_DRAW2).forEach { k ->
                assertEquals(2, byColor.count { it.kind == k }, "$color 的 $k 应有两张")
            }
        }
        assertEquals(4, deck.count { it.kind == PlayUno.KIND_WILD }, "万能 4 张")
        assertEquals(4, deck.count { it.kind == PlayUno.KIND_WILD4 }, "万能+4 4 张")

        // 76 数字 + 24 功能 + 8 万能 = 108
        assertEquals(76, deck.count { it.kind == PlayUno.KIND_NUM })
        assertEquals(24, deck.count { it.kind in setOf(PlayUno.KIND_SKIP, PlayUno.KIND_REVERSE, PlayUno.KIND_DRAW2) })
        assertEquals(8, deck.count { it.kind in setOf(PlayUno.KIND_WILD, PlayUno.KIND_WILD4) })
    }

    @Test
    fun `same seed deals the same hands`() {
        val a = startedRoom("甲", "乙", "丙", seed = 42L)
        val b = startedRoom("甲", "乙", "丙", seed = 42L)
        assertNull(engine(a).start(a))
        assertNull(engine(b).start(b))

        listOf("s0", "s1", "s2").forEach { seat ->
            assertEquals(
                engine(a).handOf(seat).map { it.id },
                engine(b).handOf(seat).map { it.id },
                "同种子下 $seat 的发牌必须一致"
            )
        }
        // 不只是手牌一致：抽牌堆与弃牌堆也要逐张一致，否则「同种子可复现」只兑现了一半
        assertEquals(engine(a).drawPileIds(), engine(b).drawPileIds(), "同种子下抽牌堆必须一致")
        assertEquals(engine(a).discardIds(), engine(b).discardIds(), "同种子下弃牌堆必须一致")
        assertEquals(engine(a).currentTurn(), engine(b).currentTurn(), "同种子下首位出牌者必须一致")
    }

    @Test
    fun `different seeds deal different hands`() {
        val a = startedRoom("甲", "乙", "丙", seed = 42L)
        val b = startedRoom("甲", "乙", "丙", seed = 7L)
        assertNull(engine(a).start(a))
        assertNull(engine(b).start(b))

        // 反向可验证性：若洗牌没有真的用到注入的种子，这条会失败
        val handsA = listOf("s0", "s1", "s2").flatMap { engine(a).handOf(it).map { c -> c.id } }
        val handsB = listOf("s0", "s1", "s2").flatMap { engine(b).handOf(it).map { c -> c.id } }
        assertTrue(handsA != handsB, "不同种子必须发出不同的牌（否则种子没有真正参与洗牌）")
    }

    // ===== 开局 =====

    @Test
    fun `needs at least two players`() {
        val room = newRoom("甲")
        val problem = engine(room).start(room)
        assertNotNull(problem)
        assertTrue(problem.contains("至少"), "应说明人数不够：$problem")
        assertEquals("waiting", room.engine.phase)
    }

    @Test
    fun `rejects more than ten players`() {
        val room = newRoom(*(1..11).map { "p$it" }.toTypedArray())
        val problem = engine(room).start(room)
        assertNotNull(problem)
        assertTrue(problem.contains("最多"), "应说明人数超出：$problem")
    }

    @Test
    fun `starting requires every player online`() {
        val room = startedRoom("甲", "乙", "丙")
        room.seats["s2"]!!.online = false
        val problem = engine(room).start(room)
        assertNotNull(problem)
        assertTrue(problem.contains("不在线"), "应列出离线的人：$problem")
    }

    @Test
    fun `start deals seven cards each and keeps the deck consistent`() {
        val room = startedRoom("甲", "乙", "丙")
        room.unoStacking = false // 官方模式：108 张经典牌堆
        assertNull(engine(room).start(room))
        assertEquals("playing", room.engine.phase)

        listOf("s0", "s1", "s2").forEach {
            assertEquals(7, engine(room).handOf(it).size, "$it 应拿 7 张")
        }
        // 108 = 三家手牌 21 + 抽牌堆 + 弃牌堆（含首张顶牌，首翻 +4 会被收回重翻）
        val total = 21 + engine(room).drawPileSize() + engine(room).discardSize()
        assertEquals(108, total, "总牌数必须守恒")
        assertEquals(1, engine(room).discardSize(), "开局弃牌堆只有翻出的首张")
    }

    @Test
    fun `first player is the seat after the dealer and play goes forward`() {
        val room = startedRoom("甲", "乙", "丙")
        assertNull(engine(room).start(room))
        // 房主 s0 是发牌者，首个出牌者是他的下家 s1 —— 除非首翻是跳过/反转，
        // 那两种开局会让首位出牌者变化，所以这里只断言「不是发牌者自己，除非反转」
        val top = stateOf(room, "s1")["top"]!!.jsonObject.str("kind")
        val turn = engine(room).currentTurn()
        when (top) {
            PlayUno.KIND_SKIP -> assertEquals("s2", turn, "首翻跳过时由再下一位开始")
            PlayUno.KIND_REVERSE -> {
                assertEquals("s0", turn, "首翻反转由庄家先出")
                assertEquals(-1, engine(room).currentDir())
            }

            else -> assertEquals("s1", turn)
        }
    }

    // ===== 首翻（T1 §3.1 口径 A）=====

    /**
     * 把「第一张翻出的牌」钉成 [chosen]，其余牌仍取自**真实牌堆**。
     *
     * 用真实的 108 张牌堆而不是另造一副，是为了让「首翻 +4 收回重洗」这类断言仍然
     * 落在守恒口径上：牌序被排过，但张数没变。
     *
     * 排法：先发 21 张手牌（牌堆末位 21 张），所以目标牌必须放在「倒数第 22 张」，
     * 才能在 flipFirstCard 时被摸出来。
     */
    private fun rigFirstFlip(room: Room, chosen: UnoCard) {
        val others = engine(room).buildDeck().filter { it.id != chosen.id }.toMutableList()
        engine(room).drawPileOverrideForTest = { pile ->
            pile.clear()
            pile.addAll(others)
            pile.add(others.size - 21, chosen)
        }
    }

    /** 从真实牌堆里取第一张满足条件的牌当首翻牌，保证「张数口径」不被测试臆造。 */
    private fun pickFromDeck(room: Room, kind: String): UnoCard =
        engine(room).buildDeck().first { it.kind == kind }

    @Test
    fun `first flip draw two makes the first player draw two and lose the turn`() {
        val room = startedRoom("甲", "乙", "丙")
        rigFirstFlip(room, pickFromDeck(room, PlayUno.KIND_DRAW2))
        assertNull(engine(room).start(room))

        assertEquals(
            PlayUno.KIND_DRAW2, stateOf(room, "s1")["top"]!!.jsonObject.str("kind"),
            "顶牌就是翻出的 +2 本身，不得被忽略"
        )
        assertEquals(9, engine(room).handOf("s1").size, "首个出牌者应摸 2 张")
        assertEquals("s2", engine(room).currentTurn(), "+2 后首个出牌者失去回合，由再下一位开始")
        assertEquals(21 + 2 + engine(room).drawPileSize() + engine(room).discardSize(), 108)
    }

    @Test
    fun `first flip skip passes the turn to the seat after the first player`() {
        val room = startedRoom("甲", "乙", "丙")
        rigFirstFlip(room, pickFromDeck(room, PlayUno.KIND_SKIP))
        assertNull(engine(room).start(room))

        assertEquals(
            PlayUno.KIND_SKIP, stateOf(room, "s2")["top"]!!.jsonObject.str("kind"),
            "顶牌就是翻出的 Skip 本身"
        )
        assertEquals("s2", engine(room).currentTurn(), "庄家下家被跳过，由再下一位开始")
        assertEquals(1, engine(room).currentDir(), "Skip 不改变方向")
    }

    @Test
    fun `first flip reverse lets the dealer play first and reverses direction`() {
        val room = startedRoom("甲", "乙", "丙")
        rigFirstFlip(room, pickFromDeck(room, PlayUno.KIND_REVERSE))
        assertNull(engine(room).start(room))

        assertEquals("s0", engine(room).currentTurn(), "首翻反转由庄家先出")
        assertEquals(-1, engine(room).currentDir(), "方向置为反向")
    }

    @Test
    fun `first flip wild waits for the first player to call a color`() {
        val room = startedRoom("甲", "乙", "丙")
        rigFirstFlip(room, pickFromDeck(room, PlayUno.KIND_WILD))
        assertNull(engine(room).start(room))

        val turn = engine(room).currentTurn()
        assertEquals("s1", turn, "首翻万能由庄家左手位定色")
        assertTrue(stateOf(room, turn).bool("mustChooseColor"), "选色之前必须禁止出牌")
        // 选色之前出牌一律被拒
        assertFailsWith<PlayError> { play(room, turn, 1) }

        act(room, turn, "chooseColor", buildJsonObject { put("color", JsonPrimitive(PlayUno.COLOR_GREEN)) })
        assertEquals(PlayUno.COLOR_GREEN, stateOf(room, turn).str("currentColor"), "选的颜色应成为当前颜色")
        assertEquals(false, stateOf(room, turn).bool("mustChooseColor"))
    }

    @Test
    fun `first flip wild draw four is returned to the deck and another card is picked`() {
        val room = startedRoom("甲", "乙", "丙")
        rigFirstFlip(room, pickFromDeck(room, PlayUno.KIND_WILD4))
        assertNull(engine(room).start(room), "首翻 +4 必须能重翻出一张可用的牌")

        val topKind = stateOf(room, "s1")["top"]!!.jsonObject.str("kind")
        assertTrue(topKind != PlayUno.KIND_WILD4, "首翻 +4 不得留在弃牌堆，实际=$topKind")
        assertEquals(1, engine(room).discardSize(), "重翻后弃牌堆仍只有 1 张")
        // +4 只是收回牌堆、没有销毁：张数必须依旧守恒
        assertEquals(
            108, 21 + engine(room).drawPileSize() + engine(room).discardSize(),
            "首翻 +4 收回牌堆，总张数守恒"
        )
    }

    @Test
    fun `first flip number keeps the color and gives the first turn to the dealer's left`() {
        val room = startedRoom("甲", "乙", "丙")
        rigFirstFlip(room, pickFromDeck(room, PlayUno.KIND_NUM))
        assertNull(engine(room).start(room))

        val top = stateOf(room, "s1")["top"]!!.jsonObject
        assertEquals("s1", engine(room).currentTurn(), "数字首翻无特殊处理")
        assertEquals(top.str("color"), stateOf(room, "s1").str("currentColor"), "当前颜色取首牌颜色")
    }

    // ===== 出牌合法性 =====

    /** 把牌桌摆成固定前提：顶牌是 [top]，轮到 [seat]。 */
    private fun rigTop(room: Room, top: UnoCard, color: String = top.color) {
        engine(room).setTopForTest(top, color)
    }

    @Test
    fun `matches by color number or symbol`() {
        val room = startedRoom("甲", "乙")
        engine(room).start(room)
        // 顶牌用「红色反转」：这样同色（任意红）、同符号（任意反转）两组都能凑出来，
        // 再加一张颜色数字符号都不沾的作为反例
        rigTop(room, card(900, PlayUno.COLOR_RED, PlayUno.KIND_REVERSE))

        engine(room).setHandForTest(
            "s1",
            listOf(
                card(1, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 3),
                card(2, PlayUno.COLOR_BLUE, PlayUno.KIND_REVERSE),
                card(3, PlayUno.COLOR_GREEN, PlayUno.KIND_NUM, 9),
                card(4, PlayUno.COLOR_BLUE, PlayUno.KIND_NUM, 5)
            )
        )
        val playable = stateOf(room, "s1")["playable"]!!.jsonArray.map { it.jsonPrimitive.int }
        assertTrue(playable.contains(1), "同色可出")
        assertTrue(playable.contains(2), "同符号可出")
        assertTrue(!playable.contains(3), "颜色符号都不匹配，不能出")
        assertTrue(!playable.contains(4), "颜色数字符号都不匹配，不能出")

        // 出非法牌必须被拒，并给出原因
        val e = assertFailsWith<PlayError> { play(room, "s1", 3) }
        assertTrue(e.message!!.contains("不匹配"), "应说明不匹配：${e.message}")
    }

    @Test
    fun `number matching ignores colour but compares against the top card`() {
        val room = startedRoom("甲", "乙")
        engine(room).start(room)
        rigTop(room, card(900, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 7))

        engine(room).setHandForTest(
            "s1",
            listOf(
                card(1, PlayUno.COLOR_BLUE, PlayUno.KIND_NUM, 7),
                card(2, PlayUno.COLOR_BLUE, PlayUno.KIND_NUM, 8)
            )
        )
        val playable = stateOf(room, "s1")["playable"]!!.jsonArray.map { it.jsonPrimitive.int }
        assertTrue(playable.contains(1), "不同颜色的同数字可出")
        assertTrue(!playable.contains(2), "数字不同颜色也不同，不能出")
    }

    @Test
    fun `wild is legal at any time`() {
        val room = startedRoom("甲", "乙")
        engine(room).start(room)
        rigTop(room, card(900, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 7))

        engine(room).setHandForTest(
            "s1",
            listOf(card(1, PlayUno.COLOR_WILD, PlayUno.KIND_WILD), card(2, PlayUno.COLOR_BLUE, PlayUno.KIND_NUM, 2))
        )
        val playable = stateOf(room, "s1")["playable"]!!.jsonArray.map { it.jsonPrimitive.int }
        assertTrue(playable.contains(1), "万能在任何时候都能出")

        // 出万能必须指定颜色，且颜色立刻生效
        val e = assertFailsWith<PlayError> { play(room, "s1", 1) }
        assertTrue(e.message!!.contains("颜色"), "万能不能缺颜色：${e.message}")

        play(room, "s1", 1, PlayUno.COLOR_GREEN)
        assertEquals(PlayUno.COLOR_GREEN, stateOf(room, "s1").str("currentColor"))
    }

    @Test
    fun `a card played out of turn is rejected`() {
        val room = startedRoom("甲", "乙", "丙")
        engine(room).start(room)
        val turn = engine(room).currentTurn()
        val other = listOf("s0", "s1", "s2").first { it != turn }
        val e = assertFailsWith<PlayError> { act(room, other, "draw") }
        assertTrue(e.message!!.contains("轮到你") || e.message!!.contains("回合"), "应拒非本人回合：${e.message}")
    }

    // ===== 回合推进与方向 =====

    @Test
    fun `reverse flips direction in a three player game`() {
        val room = startedRoom("甲", "乙", "丙")
        engine(room).start(room)
        // 摆成「轮到 s1、顶牌红色、手上正好一张红色反转」的确定场面
        engine(room).setHandForTest(
            "s1",
            listOf(card(1, PlayUno.COLOR_RED, PlayUno.KIND_REVERSE), card(2, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 5))
        )
        rigTop(room, card(900, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 7))
        turnTo(room, "s1")

        assertEquals(1, engine(room).currentDir())
        play(room, "s1", 1)
        assertEquals(-1, engine(room).currentDir(), "反转后方向应为 -1")
        assertEquals("s0", engine(room).currentTurn(), "逆序的下一位是 s0")
    }

    /**
     * AC-P1：两人局反转等同跳过，但**方向字段仍必须翻转**。
     *
     * 四件事逐条断言：①`dir` 由 +1 变 -1；②`currentTurn`/`isMyTurn` 仍是出牌者本人；
     * ③同一玩家可立即再出第二张牌；④对手全程没有获得回合。
     */
    @Test
    fun `reverse acts like skip in a two player game`() {
        val room = startedRoom("甲", "乙")
        engine(room).start(room)
        engine(room).setHandForTest(
            "s1",
            listOf(
                card(1, PlayUno.COLOR_RED, PlayUno.KIND_REVERSE),
                card(2, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 5),
                card(3, PlayUno.COLOR_BLUE, PlayUno.KIND_NUM, 6)
            )
        )
        rigTop(room, card(900, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 7))
        turnTo(room, "s1")
        assertEquals(1, engine(room).currentDir(), "出牌前方向应为 +1")

        play(room, "s1", 1)

        // ① 方向字段必须翻转（这条此前缺失：两人局只 moveTo 不翻转 dir）
        assertEquals(-1, engine(room).currentDir(), "两人局反转后 dir 必须由 +1 变 -1")
        assertEquals(-1, stateOf(room, "s1")["dir"]!!.jsonPrimitive.int, "下发状态里的 dir 同步翻转")
        // ② 出牌权仍归本人
        assertEquals("s1", engine(room).currentTurn(), "两人局反转后仍是同一个人出牌")
        assertTrue(stateOf(room, "s1").bool("isMyTurn"), "isMyTurn 也应为真")
        assertTrue(!stateOf(room, "s0").bool("isMyTurn"), "对手不得获得回合")

        // ③ 本人可立即再出第二张牌，④ 对手全程未获得回合
        play(room, "s1", 2)
        assertEquals("s0", engine(room).currentTurn(), "第二张普通牌出完才轮到对手")
        assertTrue(stateOf(room, "s0").bool("isMyTurn"), "此时才轮到对手")
    }

    /** A2：连续反转后方向取值可断言（两人局 +1 → -1 → +1）。 */
    @Test
    fun `two player direction flips back after two reverses`() {
        val room = startedRoom("甲", "乙")
        engine(room).start(room)
        engine(room).setHandForTest(
            "s1",
            listOf(
                card(1, PlayUno.COLOR_RED, PlayUno.KIND_REVERSE),
                card(2, PlayUno.COLOR_RED, PlayUno.KIND_REVERSE),
                card(3, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 5)
            )
        )
        rigTop(room, card(900, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 7))
        turnTo(room, "s1")
        assertEquals(1, engine(room).currentDir())

        play(room, "s1", 1)
        assertEquals(-1, engine(room).currentDir(), "第一次反转后为 -1")
        assertEquals("s1", engine(room).currentTurn(), "两人局两次反转之间仍是本人")

        // 第二次反转：本人再来一回合，方向翻回 +1
        play(room, "s1", 2)
        assertEquals(1, engine(room).currentDir(), "连续两次反转后方向回到 +1")
        assertEquals("s1", engine(room).currentTurn(), "第二次反转同样把出牌权留给本人")
        assertEquals(1, engine(room).handOf("s1").size, "只剩最后一张数字牌")
    }

    /** A1 顺时针分支：方向已是逆序（-1）时出 Reverse，翻回 +1 并按 order 正序交给下一位。 */
    @Test
    fun `reverse turns counter clockwise back to clockwise`() {
        val room = startedRoom("甲", "乙", "丙")
        engine(room).start(room)
        engine(room).setHandForTest(
            "s1",
            listOf(card(1, PlayUno.COLOR_RED, PlayUno.KIND_REVERSE), card(2, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 5))
        )
        rigTop(room, card(900, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 7))
        turnTo(room, "s1")
        engine(room).setDirForTest(-1)
        assertEquals(-1, engine(room).currentDir(), "前置：方向为逆序")

        play(room, "s1", 1)
        assertEquals(1, engine(room).currentDir(), "逆序下出反转应翻回顺时针 +1")
        assertEquals("s2", engine(room).currentTurn(), "顺时针的下一位是 s2")
    }

    /** AC-19：4 人局 B 出 Reverse，方向翻转后轮到 A（B 的反向邻位）。 */
    @Test
    fun `reverse in a four player game hands the turn to the opposite neighbour`() {
        val room = startedRoom("A", "B", "C", "D")
        engine(room).start(room)
        // order = [s0=A, s1=B, s2=C, s3=D]；朝 A 方向（-1）走一步即 B 的邻位 A
        engine(room).setHandForTest(
            "s1",
            listOf(card(1, PlayUno.COLOR_RED, PlayUno.KIND_REVERSE), card(2, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 5))
        )
        rigTop(room, card(900, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 7))
        turnTo(room, "s1")
        assertEquals(1, engine(room).currentDir(), "前置：方向顺时针")

        play(room, "s1", 1)
        assertEquals(-1, engine(room).currentDir(), "4 人局反转后方向转为逆序")
        assertEquals("s0", engine(room).currentTurn(), "B 的反向邻位是 A")
        assertTrue(!stateOf(room, "s1").bool("isMyTurn"), "4 人局反转**不**给本人额外回合")
    }

    @Test
    fun `skip makes the next player lose the turn`() {
        val room = startedRoom("甲", "乙", "丙")
        engine(room).start(room)
        engine(room).setHandForTest(
            "s1",
            listOf(card(1, PlayUno.COLOR_RED, PlayUno.KIND_SKIP), card(2, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 5))
        )
        rigTop(room, card(900, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 7))
        turnTo(room, "s1")

        play(room, "s1", 1)
        // s1 的出牌算第 1 步；然后越过下一位（s2 被跳过），落到 s0
        assertEquals("s0", engine(room).currentTurn(), "s2 被跳过，轮到再下一位 s0")
    }

    /** 测试用：把回合拨到 [seat]（构造成指定玩家行动的确定场面）。 */
    private fun turnTo(room: Room, seat: String) {
        engine(room).setTurnForTest(seat)
    }

    // ===== +2 与叠加 =====

    @Test
    fun `draw two makes the next player draw two and lose the turn in official mode`() {
        val room = startedRoom("甲", "乙", "丙")
        engine(room).start(room)
        room.unoStacking = false
        engine(room).setHandForTest(
            "s1",
            listOf(card(1, PlayUno.COLOR_RED, PlayUno.KIND_DRAW2), card(2, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 5))
        )
        rigTop(room, card(900, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 7))
        turnTo(room, "s1")

        val before = engine(room).handOf("s2").size
        play(room, "s1", 1)
        assertEquals(before + 2, engine(room).handOf("s2").size, "s2 应摸 2 张")
        assertEquals("s0", engine(room).currentTurn(), "被罚者失去回合，轮到再下一位")
    }

    @Test
    fun `official mode forbids stacking a draw two on a draw two`() {
        val room = startedRoom("甲", "乙", "丙")
        engine(room).start(room)
        room.unoStacking = false
        engine(room).setHandForTest(
            "s1",
            listOf(card(1, PlayUno.COLOR_RED, PlayUno.KIND_DRAW2), card(2, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 5))
        )
        engine(room).setHandForTest(
            "s2",
            listOf(card(3, PlayUno.COLOR_BLUE, PlayUno.KIND_DRAW2), card(4, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 2))
        )
        rigTop(room, card(900, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 7))
        turnTo(room, "s1")

        play(room, "s1", 1)
        // 官方模式：+2 当场结清，不存在「待摸」，所以 s2 手上那张 +2 只是在等自己的回合
        assertEquals(0, stateOf(room, "s2").int("pendingDraw"))
        assertEquals("s0", engine(room).currentTurn())
    }

    @Test
    fun `stacking mode accumulates same kind draw two`() {
        val room = startedRoom("甲", "乙", "丙")
        engine(room).start(room)
        room.unoStacking = true
        engine(room).setHandForTest(
            "s1",
            listOf(card(1, PlayUno.COLOR_RED, PlayUno.KIND_DRAW2), card(2, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 5))
        )
        engine(room).setHandForTest(
            "s2",
            listOf(card(3, PlayUno.COLOR_BLUE, PlayUno.KIND_DRAW2), card(4, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 2))
        )
        rigTop(room, card(900, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 7))
        turnTo(room, "s1")

        play(room, "s1", 1)
        assertEquals(2, stateOf(room, "s2").int("pendingDraw"), "待摸累计 2 张")
        assertEquals("s2", engine(room).currentTurn())

        // s2 用同类型的 +2 接上：累计变 4
        play(room, "s2", 3)
        assertEquals(4, stateOf(room, "s0").int("pendingDraw"), "再接一张应累计到 4")
        assertEquals("s0", engine(room).currentTurn())
    }

    @Test
    fun `stacking mode rejects cross type stacking`() {
        val room = startedRoom("甲", "乙", "丙")
        engine(room).start(room)
        room.unoStacking = true
        engine(room).setHandForTest(
            "s1",
            listOf(card(1, PlayUno.COLOR_RED, PlayUno.KIND_DRAW2), card(2, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 5))
        )
        // s2 手上只有 +4，接到 +2 上必须被拒（跨类型一律拒绝，范围单 S-23）
        engine(room).setHandForTest(
            "s2",
            listOf(card(3, PlayUno.COLOR_WILD, PlayUno.KIND_WILD4), card(4, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 2))
        )
        rigTop(room, card(900, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 7))
        turnTo(room, "s1")

        play(room, "s1", 1)
        val e = assertFailsWith<PlayError> { play(room, "s2", 3, PlayUno.COLOR_BLUE) }
        assertTrue(e.message!!.contains("同类") || e.message!!.contains("同类型"), "应说明只能接同类：${e.message}")
    }

    @Test
    fun `the player who cannot stack draws the whole pile`() {
        val room = startedRoom("甲", "乙", "丙")
        engine(room).start(room)
        room.unoStacking = true
        engine(room).setHandForTest(
            "s1",
            listOf(card(1, PlayUno.COLOR_RED, PlayUno.KIND_DRAW2), card(2, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 5))
        )
        engine(room).setHandForTest(
            "s2",
            listOf(card(3, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 2), card(4, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 3))
        )
        rigTop(room, card(900, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 7))
        turnTo(room, "s1")

        play(room, "s1", 1)
        val before = engine(room).handOf("s2").size
        // s2 接不住，按摸牌 → 一次摸完累计值并失去回合
        act(room, "s2", "draw")
        assertEquals(before + 2, engine(room).handOf("s2").size, "接不住者应一次摸完累计值")
        assertEquals(0, stateOf(room, "s0").int("pendingDraw"), "累计应清零")
        assertEquals("s0", engine(room).currentTurn(), "摸完后失去回合")
    }

    // ===== 万能 +4 与质疑 =====

    @Test
    fun `wild four asks the next player to accept or challenge`() {
        val room = startedRoom("甲", "乙", "丙")
        engine(room).start(room)
        room.unoStacking = false
        engine(room).setHandForTest(
            "s1",
            listOf(card(1, PlayUno.COLOR_WILD, PlayUno.KIND_WILD4), card(2, PlayUno.COLOR_BLUE, PlayUno.KIND_NUM, 5))
        )
        rigTop(room, card(900, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 7))
        turnTo(room, "s1")

        play(room, "s1", 1, PlayUno.COLOR_GREEN)
        assertEquals("s2", engine(room).awaitingChallenger(), "应由下家表态")
        assertTrue(stateOf(room, "s2").bool("mustDecide"), "s2 应看到表态提示")
        assertTrue(!stateOf(room, "s0").bool("mustDecide"), "其他人不该看到")
    }

    @Test
    fun `accepting the wild four draws four and loses the turn`() {
        val room = startedRoom("甲", "乙", "丙")
        engine(room).start(room)
        room.unoStacking = false
        engine(room).setHandForTest(
            "s1",
            listOf(card(1, PlayUno.COLOR_WILD, PlayUno.KIND_WILD4), card(2, PlayUno.COLOR_BLUE, PlayUno.KIND_NUM, 5))
        )
        rigTop(room, card(900, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 7))
        turnTo(room, "s1")
        play(room, "s1", 1, PlayUno.COLOR_GREEN)

        val before = engine(room).handOf("s2").size
        act(room, "s2", "acceptDraw")
        assertEquals(before + 4, engine(room).handOf("s2").size, "接受者摸 4 张")
        assertEquals("s0", engine(room).currentTurn(), "并失去回合")
        assertNull(engine(room).awaitingChallenger())
    }

    @Test
    fun `a successful challenge makes the wild four player draw instead`() {
        val room = startedRoom("甲", "乙", "丙")
        engine(room).start(room)
        room.unoStacking = false
        // s1 手上还有当前颜色（红）的牌 → 打 +4 属违例，质疑应当成立
        engine(room).setHandForTest(
            "s1",
            listOf(
                card(1, PlayUno.COLOR_WILD, PlayUno.KIND_WILD4),
                card(2, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 5)
            )
        )
        rigTop(room, card(900, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 7))
        turnTo(room, "s1")
        play(room, "s1", 1, PlayUno.COLOR_GREEN)

        val s1Before = engine(room).handOf("s1").size
        val s2Before = engine(room).handOf("s2").size
        act(room, "s2", "challenge")

        assertEquals(s1Before + 4, engine(room).handOf("s1").size, "违例者改为自己摸 4 张")
        assertEquals(s2Before, engine(room).handOf("s2").size, "质疑者不摸牌")
        assertEquals("s2", engine(room).currentTurn(), "质疑者继续出牌")
        // 颜色照常生效（范围单 S-29）
        assertEquals(PlayUno.COLOR_GREEN, stateOf(room, "s2").str("currentColor"))
    }

    @Test
    fun `a failed challenge costs the challenger six cards`() {
        val room = startedRoom("甲", "乙", "丙")
        engine(room).start(room)
        room.unoStacking = false
        // s1 手上没有当前颜色（红）的牌 → +4 合规，质疑应当失败
        engine(room).setHandForTest(
            "s1",
            listOf(
                card(1, PlayUno.COLOR_WILD, PlayUno.KIND_WILD4),
                card(2, PlayUno.COLOR_BLUE, PlayUno.KIND_NUM, 5),
                card(3, PlayUno.COLOR_BLUE, PlayUno.KIND_NUM, 9)
            )
        )
        rigTop(room, card(900, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 7))
        turnTo(room, "s1")
        play(room, "s1", 1, PlayUno.COLOR_GREEN)

        val s2Before = engine(room).handOf("s2").size
        act(room, "s2", "challenge")
        assertEquals(s2Before + 6, engine(room).handOf("s2").size, "质疑失败罚 6 张")
        assertEquals("s0", engine(room).currentTurn(), "并失去回合")
    }

    @Test
    fun `a match on number does not make the wild four illegal`() {
        val room = startedRoom("甲", "乙", "丙")
        engine(room).start(room)
        room.unoStacking = false
        // 手上有「同数字但不同颜色」的牌 —— 不算违例，只有同色才算
        engine(room).setHandForTest(
            "s1",
            listOf(
                card(1, PlayUno.COLOR_WILD, PlayUno.KIND_WILD4),
                card(2, PlayUno.COLOR_BLUE, PlayUno.KIND_NUM, 7)
            )
        )
        rigTop(room, card(900, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 7))
        turnTo(room, "s1")
        play(room, "s1", 1, PlayUno.COLOR_GREEN)

        val s2Before = engine(room).handOf("s2").size
        act(room, "s2", "challenge")
        assertEquals(s2Before + 6, engine(room).handOf("s2").size, "同数字不同色不构成违例，质疑失败")
    }

    @Test
    fun `stacking mode offers no challenge at all`() {
        val room = startedRoom("甲", "乙", "丙")
        engine(room).start(room)
        room.unoStacking = true
        engine(room).setHandForTest(
            "s1",
            listOf(card(1, PlayUno.COLOR_WILD, PlayUno.KIND_WILD4), card(2, PlayUno.COLOR_BLUE, PlayUno.KIND_NUM, 5))
        )
        rigTop(room, card(900, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 7))
        turnTo(room, "s1")

        play(room, "s1", 1, PlayUno.COLOR_GREEN)
        // 叠加模式下 +4 无颜色限制，违例无从判定 → 不提供质疑（范围单 S-25 / HC-1）
        assertNull(engine(room).awaitingChallenger(), "叠加模式下不该有质疑窗口")
        assertTrue(!stateOf(room, "s2").bool("mustDecide"))
        assertEquals(4, stateOf(room, "s2").int("pendingDraw"), "而是直接进入待摸累计")
    }

    // ===== 摸牌三分支 =====

    @Test
    fun `drawing because nothing is playable is distinguished from a voluntary draw`() {
        val room = startedRoom("甲", "乙", "丙")
        engine(room).start(room)
        rigTop(room, card(900, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 7))

        // 场景一：手上全是蓝牌（什么都出不了），摸进一张红色 6（能出）。
        // 这条用例专门抓一个实现坑：若「来由」在摸牌之后才判定，摸到能出的牌会让
        // 可出集合变非空，于是「没牌可出才摸」被误算成「主动摸牌」。
        engine(room).setHandForTest(
            "s1",
            listOf(card(1, PlayUno.COLOR_BLUE, PlayUno.KIND_NUM, 2), card(2, PlayUno.COLOR_BLUE, PlayUno.KIND_NUM, 3))
        )
        engine(room).setDrawPileForTest(listOf(card(60, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 6)))
        turnTo(room, "s1")
        act(room, "s1", "draw")
        // 摸到能出的牌后，回合不该被结束（可以出这一张）
        assertEquals("s1", engine(room).currentTurn(), "摸到能出的牌时应由本人继续出")

        // 场景二：手上本来就有能出的红 5，属于主动摸牌
        val room2 = startedRoom("甲", "乙", "丙")
        engine(room2).start(room2)
        rigTop(room2, card(900, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 7))
        engine(room2).setHandForTest(
            "s1",
            listOf(card(1, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 5), card(2, PlayUno.COLOR_BLUE, PlayUno.KIND_NUM, 3))
        )
        engine(room2).setDrawPileForTest(listOf(card(60, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 6)))
        turnTo(room2, "s1")
        act(room2, "s1", "draw")
        // 主动摸牌后只能出刚摸到的那张：原有的红 5 不许出
        val e = assertFailsWith<PlayError> { play(room2, "s1", 1) }
        assertTrue(e.message!!.contains("主动摸牌"), "应识别为主动摸牌：${e.message}")
    }

    @Test
    fun `drawing when unable to play ends the turn if the new card cannot be played`() {
        val room = startedRoom("甲", "乙", "丙")
        engine(room).start(room)
        rigTop(room, card(900, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 7))
        // 手上全是蓝牌：什么都出不了
        engine(room).setHandForTest(
            "s1",
            listOf(card(1, PlayUno.COLOR_BLUE, PlayUno.KIND_NUM, 2), card(2, PlayUno.COLOR_BLUE, PlayUno.KIND_NUM, 3))
        )
        engine(room).setDrawPileForTest(listOf(card(50, PlayUno.COLOR_GREEN, PlayUno.KIND_NUM, 9)))
        turnTo(room, "s1")

        val before = engine(room).handOf("s1").size
        act(room, "s1", "draw")
        assertEquals(before + 1, engine(room).handOf("s1").size, "摸到 1 张")
        // 摸到的绿 9 出不了 → 回合结束
        assertEquals("s2", engine(room).currentTurn())
    }

    @Test
    fun `after a voluntary draw only the drawn card may be played`() {
        val room = startedRoom("甲", "乙", "丙")
        engine(room).start(room)
        rigTop(room, card(900, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 7))
        // 手上本来就有可出的红 5，但选择主动摸牌
        engine(room).setHandForTest(
            "s1",
            listOf(card(1, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 5), card(2, PlayUno.COLOR_BLUE, PlayUno.KIND_NUM, 3))
        )
        engine(room).setDrawPileForTest(listOf(card(50, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 6)))
        turnTo(room, "s1")

        act(room, "s1", "draw")
        // 摸到红 6 可以出；但手上原有的红 5 本回合不能再出
        val playable = stateOf(room, "s1")["playable"]!!.jsonArray.map { it.jsonPrimitive.int }
        assertTrue(playable.contains(50), "刚摸到的牌可以出")
        assertTrue(!playable.contains(1), "主动摸牌后不得再出手上原有的牌")

        val e = assertFailsWith<PlayError> { play(room, "s1", 1) }
        assertTrue(e.message!!.contains("刚摸到") || e.message!!.contains("摸牌"), "应拒绝出原有牌：${e.message}")
    }

    @Test
    fun `a player may only pass after drawing`() {
        val room = startedRoom("甲", "乙", "丙")
        engine(room).start(room)
        rigTop(room, card(900, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 7))
        engine(room).setHandForTest(
            "s1",
            listOf(card(1, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 5), card(2, PlayUno.COLOR_BLUE, PlayUno.KIND_NUM, 3))
        )
        engine(room).setDrawPileForTest(listOf(card(50, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 6)))
        turnTo(room, "s1")

        val e = assertFailsWith<PlayError> { act(room, "s1", "pass") }
        assertTrue(e.message!!.contains("摸过"), "没摸牌不能过牌：${e.message}")

        act(room, "s1", "draw")
        act(room, "s1", "pass")
        assertEquals("s2", engine(room).currentTurn(), "过牌后轮到下家")
    }

    // ===== 牌堆耗尽重洗 =====

    @Test
    fun `an empty draw pile is refilled from the discard pile keeping the top card`() {
        val room = startedRoom("甲", "乙", "丙")
        engine(room).start(room)
        rigTop(room, card(900, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 7))
        engine(room).setHandForTest(
            "s1",
            listOf(card(1, PlayUno.COLOR_BLUE, PlayUno.KIND_NUM, 2), card(2, PlayUno.COLOR_BLUE, PlayUno.KIND_NUM, 3))
        )
        // 抽牌堆空，弃牌堆里除了顶牌还有 4 张可以重洗回抽牌堆
        engine(room).setDrawPileForTest(emptyList())
        engine(room).setDiscardForTest(
            listOf(
                card(910, PlayUno.COLOR_GREEN, PlayUno.KIND_NUM, 1),
                card(911, PlayUno.COLOR_GREEN, PlayUno.KIND_NUM, 2),
                card(912, PlayUno.COLOR_GREEN, PlayUno.KIND_NUM, 3),
                card(913, PlayUno.COLOR_GREEN, PlayUno.KIND_NUM, 4),
                card(900, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 7)
            ),
            PlayUno.COLOR_RED
        )
        turnTo(room, "s1")

        act(room, "s1", "draw")
        // 摸牌成功、顶牌仍在、其余 4 张进了抽牌堆
        assertEquals(1, engine(room).discardSize(), "顶牌必须留在桌上")
        assertEquals(3, engine(room).drawPileSize(), "其余 4 张重洗后再摸走 1 张，应剩 3 张")
        assertEquals(PlayUno.COLOR_RED, stateOf(room, "s1").str("currentColor"), "颜色前提不应被重洗改掉")
    }

    // ===== 结算 =====

    @Test
    fun `emptying the hand finishes the round and scores the remaining hands`() {
        val room = startedRoom("甲", "乙")
        engine(room).start(room)
        rigTop(room, card(900, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 7))
        // s1 手上只剩一张红 5：打出去就清空
        engine(room).setHandForTest("s1", listOf(card(1, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 5)))
        // s0 手上：数字 9（9 分）+ 跳过（20 分）+ 万能（50 分）= 79 分
        engine(room).setHandForTest(
            "s0",
            listOf(
                card(2, PlayUno.COLOR_BLUE, PlayUno.KIND_NUM, 9),
                card(3, PlayUno.COLOR_BLUE, PlayUno.KIND_SKIP),
                card(4, PlayUno.COLOR_WILD, PlayUno.KIND_WILD)
            )
        )
        turnTo(room, "s1")

        play(room, "s1", 1)
        assertEquals("finished", room.engine.phase)
        val state = stateOf(room, "s1")
        assertEquals("s1", state.str("winnerSeat"))
        assertEquals(PlayUno.RESULT_WIN, state.str("result"))
        assertEquals(79, state["scores"]!!.jsonObject["s0"]!!.jsonPrimitive.int, "手牌分：9+20+50")
        assertEquals(0, state["scores"]!!.jsonObject["s1"]!!.jsonPrimitive.int, "赢家 0 分")
    }

    @Test
    fun `a draw two can only be played after an unlock draw when it is the last card`() {
        val room = startedRoom("甲", "乙")
        room.unoStacking = false // 官方模式：+2 罚牌当场结清
        engine(room).start(room)
        rigTop(room, card(900, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 7))
        engine(room).setHandForTest("s1", listOf(card(1, PlayUno.COLOR_RED, PlayUno.KIND_DRAW2)))
        engine(room).setHandForTest(
            "s0",
            listOf(card(2, PlayUno.COLOR_BLUE, PlayUno.KIND_NUM, 9))
        )
        turnTo(room, "s1")

        // 新规则：最后一张功能牌（+2）不能直接打出，必须先摸牌
        assertFailsWith<PlayError> { play(room, "s1", 1) }
        assertEquals("playing", room.engine.phase)
        // 解锁摸牌：末尾是下一张要摸的，放蓝 5（可出）。前面多塞几张保证 +2 罚摸够用
        engine(room).setDrawPileForTest(listOf(
            card(8, PlayUno.COLOR_GREEN, PlayUno.KIND_NUM, 2),
            card(9, PlayUno.COLOR_YELLOW, PlayUno.KIND_NUM, 3),
            card(7, PlayUno.COLOR_BLUE, PlayUno.KIND_NUM, 5)
        ))
        act(room, "s1", "draw")
        assertEquals(2, engine(room).handOf("s1").size)

        val before = engine(room).handOf("s0").size
        play(room, "s1", 1)
        // 打出 +2 后 s1 手里还有摸到的那张，不算胡牌，但 +2 的罚牌照常结算
        assertEquals("playing", room.engine.phase)
        assertEquals(before + 2, engine(room).handOf("s0").size, "+2 的罚摸照常生效")
    }

    // ===== 状态裁剪 =====

    @Test
    fun `state never leaks other players hands`() {
        val room = startedRoom("甲", "乙", "丙")
        engine(room).start(room)

        val state = stateOf(room, "s1")
        val hand = state["hand"]!!.jsonArray
        assertEquals(7, hand.size, "只发自己的 7 张")

        // players[] 与 handCounts 里都不许出现牌面：别人只有张数
        state["handCounts"]!!.jsonObject.forEach { (_, v) ->
            assertTrue(v.jsonPrimitive.isString.not(), "handCounts 只应是数字")
        }
        val playersKeyPresent = state.containsKey("players")
        if (playersKeyPresent) {
            state["players"]!!.jsonArray.forEach { p ->
                val obj = p.jsonObject
                assertTrue(!obj.containsKey("hand"), "players[] 不允许带手牌")
            }
        }
        // 自己的手牌里也不能出现别人的 id
        val mine = engine(room).handOf("s1").map { it.id }.toSet()
        hand.forEach { assertTrue(it.jsonObject["id"]!!.jsonPrimitive.int in mine) }
    }

    // ===== 心跳：超时与离线代打 =====

    @Test
    fun `no auto action happens before the turn deadline`() {
        val room = startedRoom("甲", "乙", "丙")
        engine(room).start(room)
        val turn = engine(room).currentTurn()
        val before = engine(room).handOf(turn).size

        // 还没到时限：心跳不该替人摸牌，也不该换人
        repeat(3) { engine(room).tick(room) }
        assertEquals(turn, engine(room).currentTurn(), "未到时限不该换人")
        assertEquals(before, engine(room).handOf(turn).size, "未到时限不该替人摸牌")
        assertEquals("playing", room.engine.phase)
    }

    @Test
    fun `a timed out turn draws one card and passes`() {
        val room = startedRoom("甲", "乙", "丙")
        engine(room).start(room)
        val turn = engine(room).currentTurn()
        val before = engine(room).handOf(turn).size

        engine(room).forceTurnDeadline()
        engine(room).tick(room)

        assertEquals(before + 1, engine(room).handOf(turn).size, "超时应替该玩家摸 1 张")
        assertTrue(engine(room).currentTurn() != turn, "并过牌给下一位")
        val logText = room.log.joinToString("\n") { it["text"]!!.jsonPrimitive.content }
        assertTrue(logText.contains("超时未行动"), "日志应写明超时：$logText")
    }

    @Test
    fun `an offline player is taken over by the server`() {
        val room = startedRoom("甲", "乙", "丙")
        engine(room).start(room)
        val turn = engine(room).currentTurn()
        room.seats[turn]!!.online = false

        // 刚离线时先给刷新页面的缓冲，不立刻代打
        engine(room).tick(room)
        assertEquals(turn, engine(room).currentTurn(), "缓冲期内不该立刻代打")
    }

    @Test
    fun `an unanswered wild four becomes an accept after the deadline`() {
        val room = startedRoom("甲", "乙", "丙")
        engine(room).start(room)
        room.unoStacking = false
        engine(room).setHandForTest(
            "s1",
            listOf(card(1, PlayUno.COLOR_WILD, PlayUno.KIND_WILD4), card(2, PlayUno.COLOR_BLUE, PlayUno.KIND_NUM, 5))
        )
        rigTop(room, card(900, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 7))
        turnTo(room, "s1")
        play(room, "s1", 1, PlayUno.COLOR_GREEN)

        val before = engine(room).handOf("s2").size
        engine(room).forceChallengeDeadline()
        engine(room).tick(room)

        assertEquals(before + 4, engine(room).handOf("s2").size, "超时视为接受罚牌")
        assertNull(engine(room).awaitingChallenger())
        val logText = room.log.joinToString("\n") { it["text"]!!.jsonPrimitive.content }
        assertTrue(logText.contains("超时") || logText.contains("视为接受"), "日志应写明超时视为接受：$logText")
    }

    // ===== 配置 =====

    @Test
    fun `unofficial mode is the default and is reflected in state`() {
        val room = startedRoom("甲", "乙")
        engine(room).start(room)
        assertEquals(true, room.unoStacking, "默认应为非官方玩法")
        assertEquals(true, stateOf(room, "s0").bool("stacking"))
        assertEquals(true, stateOf(room, "s0").bool("unofficial"))
    }

    // ===== 出牌合法性：唯一入口 rejectPlay =====

    /**
     * 把牌桌摆成「顶牌 red 7、轮到 s1、s1 手上是 [cards]」，返回 s1 的手牌对象。
     * 这一组用例全部直接打 [PlayUno.rejectPlay]，不经过 action —— 交付物本身是
     * 「可独立调用的判定」，那就得真的被单独调用过。
     */
    private fun rigJudge(room: Room, vararg cards: UnoCard) {
        engine(room).start(room)
        engine(room).setHandForTest("s1", cards.toList())
        rigTop(room, card(900, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 7))
        turnTo(room, "s1")
    }

    private fun judge(room: Room, c: UnoCard, seat: String = "s1"): PlayRejection? =
        engine(room).rejectPlay(room, seat, c)

    /**
     * 把 [c] 先放进该座位的手里再判 —— 判定的前置条件之一是「牌确实在你手上」，
     * 光拿一个构造出来的卡片对象去问会被 CARD_NOT_IN_HAND 挡掉，测不到匹配规则本身。
     */
    private fun judgeInHand(room: Room, c: UnoCard, seat: String = "s1"): PlayRejection? {
        val hand = engine(room).handOf(seat).toMutableList()
        if (hand.none { it.id == c.id }) hand.add(c)
        engine(room).setHandForTest(seat, hand)
        return engine(room).rejectPlay(room, seat, c)
    }

    @Test
    fun `rejectPlay allows colour number and symbol matches`() {
        val room = startedRoom("甲", "乙", "丙")
        rigJudge(room)

        assertEquals(
            null,
            judgeInHand(room, card(1, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 2)),
            "同色（红 2，数字不同）必须放行"
        )
        assertEquals(
            null,
            judgeInHand(room, card(2, PlayUno.COLOR_BLUE, PlayUno.KIND_NUM, 7)),
            "同数字（蓝 7，颜色不同）必须放行"
        )

        // 同符号：顶牌换成红色 Skip，蓝 Skip 必须放行
        rigTop(room, card(901, PlayUno.COLOR_RED, PlayUno.KIND_SKIP))
        assertEquals(
            null,
            judgeInHand(room, card(3, PlayUno.COLOR_BLUE, PlayUno.KIND_SKIP)),
            "同符号（蓝 Skip）必须放行"
        )
        assertEquals(
            null,
            judgeInHand(room, card(4, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 3)),
            "同色（红 3，符号不同）必须放行"
        )
    }

    @Test
    fun `rejectPlay rejects a card that matches nothing and names the reason`() {
        val room = startedRoom("甲", "乙", "丙")
        rigJudge(room)

        val rej = judgeInHand(room, card(9, PlayUno.COLOR_BLUE, PlayUno.KIND_NUM, 5))
        assertNotNull(rej, "蓝 5 与红 7 无任何匹配，必须被拒")
        assertEquals(RejectCode.MISMATCH, rej.code, "原因标识必须是 MISMATCH 而不是布尔")
        assertTrue(rej.message.contains("不匹配"), "文案应说明不匹配：${rej.message}")

        // 功能牌对数字顶牌同样不匹配（符号不同、颜色不同、数字不适用）
        val rej2 = judgeInHand(room, card(10, PlayUno.COLOR_GREEN, PlayUno.KIND_SKIP))
        assertNotNull(rej2)
        assertEquals(RejectCode.MISMATCH, rej2.code)
    }

    @Test
    fun `rejectPlay allows wild whenever it is your turn`() {
        val room = startedRoom("甲", "乙", "丙")
        // 手上有能出的红 5，仍然可以出万能（官方：Wild 无匹配限制）
        rigJudge(room, card(1, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 5))

        assertEquals(
            null,
            judgeInHand(room, card(2, PlayUno.COLOR_WILD, PlayUno.KIND_WILD)),
            "手上有可出牌时万能依然合法"
        )
        assertEquals(
            null,
            judgeInHand(room, card(3, PlayUno.COLOR_WILD, PlayUno.KIND_WILD4)),
            "万能+4 的打出本身不拦（违例留待质疑裁决）"
        )
    }

    @Test
    fun `wild four legality counts only same colour not same number or symbol`() {
        val room = startedRoom("甲", "乙", "丙")
        engine(room).start(room)
        rigTop(room, card(900, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 7))
        turnTo(room, "s1")

        // 手上有同色（红）牌 → 不合法
        engine(room).setHandForTest(
            "s1",
            listOf(card(1, PlayUno.COLOR_WILD, PlayUno.KIND_WILD4), card(2, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 3))
        )
        assertTrue(!engine(room).wild4LegalFor("s1"), "手上有同色牌，+4 属违例")
        assertEquals(
            null,
            judge(room, card(1, PlayUno.COLOR_WILD, PlayUno.KIND_WILD4)),
            "违例的 +4 仍允许打出（否则质疑机制无从触发）"
        )

        // 手上有同数字但不同色 → 不算违例（范围单 S-13 硬口径）
        engine(room).setHandForTest(
            "s1",
            listOf(card(1, PlayUno.COLOR_WILD, PlayUno.KIND_WILD4), card(3, PlayUno.COLOR_BLUE, PlayUno.KIND_NUM, 7))
        )
        assertTrue(engine(room).wild4LegalFor("s1"), "只有同数字不同色时 +4 不算违例")

        // 手上有同符号但不同色 → 同样不算违例
        rigTop(room, card(901, PlayUno.COLOR_RED, PlayUno.KIND_SKIP))
        engine(room).setHandForTest(
            "s1",
            listOf(card(1, PlayUno.COLOR_WILD, PlayUno.KIND_WILD4), card(4, PlayUno.COLOR_GREEN, PlayUno.KIND_SKIP))
        )
        assertTrue(engine(room).wild4LegalFor("s1"), "只有同符号不同色时 +4 不算违例")

        // 手上什么都没有 → 合规
        engine(room).setHandForTest("s1", listOf(card(1, PlayUno.COLOR_WILD, PlayUno.KIND_WILD4)))
        assertTrue(engine(room).wild4LegalFor("s1"), "手上无同色牌时 +4 合规")
    }

    @Test
    fun `rejectPlay distinguishes every rejection cause by code`() {
        val room = startedRoom("甲", "乙", "丙")
        rigJudge(
            room,
            card(1, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 5),
            card(2, PlayUno.COLOR_BLUE, PlayUno.KIND_NUM, 5)
        )

        // 不是本人回合
        val notMine = judge(room, card(1, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 5), seat = "s2")
        assertEquals(RejectCode.NOT_YOUR_TURN, notMine?.code, "非本人回合的原因必须可区分")

        // 手上没有这张牌（拿别人的牌 id 来出）
        val notInHand = judge(room, card(77, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 5))
        assertEquals(RejectCode.CARD_NOT_IN_HAND, notInHand?.code, "不在手上的牌原因必须可区分")

        // 本身就不匹配
        val mismatch = judge(room, card(2, PlayUno.COLOR_BLUE, PlayUno.KIND_NUM, 5))
        assertEquals(RejectCode.MISMATCH, mismatch?.code)

        // 四种原因互不相同：这正是「返回原因而非布尔」的意义
        assertEquals(3, setOf(notMine?.code, notInHand?.code, mismatch?.code).size, "原因标识必须互不相同")
    }

    @Test
    fun `rejectPlay reports the two draw locks separately`() {
        val room = startedRoom("甲", "乙", "丙")
        engine(room).start(room)
        rigTop(room, card(900, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 7))
        // 手上本来就有能出的红 5 → 这次摸牌属于「主动摸牌」
        engine(room).setHandForTest(
            "s1",
            listOf(card(1, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 5), card(2, PlayUno.COLOR_BLUE, PlayUno.KIND_NUM, 3))
        )
        engine(room).setDrawPileForTest(listOf(card(50, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 6)))
        turnTo(room, "s1")
        act(room, "s1", "draw")

        val voluntary = judge(room, card(1, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 5))
        assertEquals(RejectCode.VOLUNTARY_DRAW_LOCKED, voluntary?.code, "主动摸牌后出原有牌必须单独标识")
        assertEquals(null, judge(room, card(50, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 6)), "刚摸到的牌必须放行")

        // 另一个房间：手上全出不了 → 来由是「无牌可出」
        val room2 = startedRoom("甲", "乙", "丙")
        engine(room2).start(room2)
        rigTop(room2, card(900, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 7))
        engine(room2).setHandForTest(
            "s1",
            listOf(card(1, PlayUno.COLOR_BLUE, PlayUno.KIND_NUM, 2), card(2, PlayUno.COLOR_BLUE, PlayUno.KIND_NUM, 3))
        )
        // 摸到一张能出的牌，回合才不会被结算掉 —— 「无牌可出而摸」的锁才算得出来
        engine(room2).setDrawPileForTest(listOf(card(50, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 6)))
        turnTo(room2, "s1")
        act(room2, "s1", "draw")

        val locked = judge(room2, card(1, PlayUno.COLOR_BLUE, PlayUno.KIND_NUM, 2))
        assertEquals(RejectCode.MUST_PLAY_DRAWN, locked?.code, "无牌可出而摸牌后出原有牌必须是另一个标识")
    }

    @Test
    fun `rejectPlay switches to stacking rule when a penalty is pending`() {
        val room = startedRoom("甲", "乙", "丙")
        engine(room).start(room)
        room.unoStacking = true
        engine(room).setHandForTest(
            "s1",
            listOf(card(1, PlayUno.COLOR_RED, PlayUno.KIND_DRAW2), card(2, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 5))
        )
        rigTop(room, card(900, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 7))
        turnTo(room, "s1")
        play(room, "s1", 1) // 掷出 +2，待摸累计 2，轮到 s2

        engine(room).setHandForTest(
            "s2",
            listOf(
                card(3, PlayUno.COLOR_BLUE, PlayUno.KIND_DRAW2), // 同类，可接（颜色无关）
                card(4, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 2), // 同色数字牌，普通规则本可出，但此刻不许
                card(5, PlayUno.COLOR_WILD, PlayUno.KIND_WILD4) // 跨类型
            )
        )

        assertEquals(null, judge(room, card(3, PlayUno.COLOR_BLUE, PlayUno.KIND_DRAW2), "s2"), "同类型罚牌可接")
        val crossKind = judge(room, card(5, PlayUno.COLOR_WILD, PlayUno.KIND_WILD4), "s2")
        assertEquals(RejectCode.STACKING_KIND_MISMATCH, crossKind?.code, "跨类型必须是独立原因标识")
        // 关键回归：叠加待摸期间，同色数字牌**不得**被普通匹配规则放行
        val normalMatch = judge(room, card(4, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 2), "s2")
        assertEquals(RejectCode.STACKING_KIND_MISMATCH, normalMatch?.code, "有待摸累计时普通匹配必须整体让位")
    }

    @Test
    fun `rejectPlay blocks the pre-turn windows`() {
        val room = startedRoom("甲", "乙", "丙")
        // 首翻万能 → 等首个出牌者选色，选完之前谁都不能出
        rigFirstFlip(room, pickFromDeck(room, PlayUno.KIND_WILD))
        assertNull(engine(room).start(room))
        val wild = card(9, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 5)
        engine(room).setHandForTest(engine(room).currentTurn(), listOf(wild))
        val rej = engine(room).rejectPlay(room, engine(room).currentTurn(), wild)
        assertEquals(RejectCode.AWAITING_COLOR, rej?.code, "选色窗口未关时必须单独标识")
        assertTrue(
            engine(room).playableCards(room, engine(room).currentTurn()).isEmpty(),
            "选色窗口未关时可出牌集合必须为空"
        )

        // 质疑窗口未关
        val room2 = startedRoom("甲", "乙", "丙")
        engine(room2).start(room2)
        room2.unoStacking = false
        engine(room2).setHandForTest(
            "s1",
            listOf(card(1, PlayUno.COLOR_WILD, PlayUno.KIND_WILD4), card(2, PlayUno.COLOR_BLUE, PlayUno.KIND_NUM, 5))
        )
        rigTop(room2, card(900, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 7))
        turnTo(room2, "s1")
        play(room2, "s1", 1, PlayUno.COLOR_GREEN)
        val any = card(3, PlayUno.COLOR_GREEN, PlayUno.KIND_NUM, 9)
        engine(room2).setHandForTest("s2", listOf(any))
        val rej2 = judge(room2, any, "s2")
        assertEquals(RejectCode.PENDING_CHALLENGE, rej2?.code, "质疑窗口未关时必须单独标识")
    }

    @Test
    fun `an illegal play leaves hand top and turn untouched`() {
        val room = startedRoom("甲", "乙", "丙")
        rigJudge(
            room,
            card(1, PlayUno.COLOR_BLUE, PlayUno.KIND_NUM, 5),
            card(2, PlayUno.COLOR_GREEN, PlayUno.KIND_NUM, 6)
        )

        val handBefore = engine(room).handOf("s1").map { it.id }
        val topBefore = engine(room).discardIds().last()
        val turnBefore = engine(room).currentTurn()

        // 先只做判定：判定本身绝不允许有副作用（这是 AC-11 的结构性保证）
        assertNotNull(judge(room, card(1, PlayUno.COLOR_BLUE, PlayUno.KIND_NUM, 5)))
        assertEquals(handBefore, engine(room).handOf("s1").map { it.id }, "判定不得改动手牌")
        assertEquals(topBefore, engine(room).discardIds().last(), "判定不得改动顶牌")
        assertEquals(turnBefore, engine(room).currentTurn(), "判定不得改动回合")

        // 再走出牌动作：仍然三者不变
        val e = assertFailsWith<PlayError> { play(room, "s1", 1) }
        assertTrue(e.message!!.contains("不匹配"), "应说明不匹配：${e.message}")
        assertEquals(handBefore, engine(room).handOf("s1").map { it.id }, "非法出牌后手牌不变")
        assertEquals(topBefore, engine(room).discardIds().last(), "非法出牌后顶牌不变")
        assertEquals(turnBefore, engine(room).currentTurn(), "非法出牌后回合不变")
    }

    @Test
    fun `playableCards agrees with rejectPlay on every card in hand`() {
        val room = startedRoom("甲", "乙", "丙")
        rigJudge(
            room,
            card(1, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 3), // 同色
            card(2, PlayUno.COLOR_BLUE, PlayUno.KIND_NUM, 7), // 同数字
            card(3, PlayUno.COLOR_GREEN, PlayUno.KIND_SKIP), // 全不匹配
            card(4, PlayUno.COLOR_WILD, PlayUno.KIND_WILD), // 万能
            card(5, PlayUno.COLOR_WILD, PlayUno.KIND_WILD4) // 万能+4
        )
        val hand = engine(room).handOf("s1")
        val byReject = hand.filter { engine(room).rejectPlay(room, "s1", it) == null }.map { it.id }.toSet()
        val byPlayable = engine(room).playableCards(room, "s1").map { it.id }.toSet()
        assertEquals(byReject, byPlayable, "可出牌集合必须与唯一判据完全一致（防两处判据漂移）")
        assertEquals(setOf(1, 2, 4, 5), byPlayable, "四条合法、绿 Skip 一条非法")

        // 非本人回合：两个口径同样必须一致为空
        assertEquals(emptySet<Int>(), engine(room).playableCards(room, "s0").map { it.id }.toSet())
        assertEquals(
            emptySet<Int>(),
            engine(room).handOf("s0").filter { engine(room).rejectPlay(room, "s0", it) == null }
                .map { it.id }.toSet(),
            "非本人回合时 rejectPlay 对本人手牌也应全部拒绝"
        )
    }
}
