package localserver.game

import kotlinx.serialization.json.*
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import localserver.game.GameEngine
import localserver.game.PlayUno
import localserver.game.Room
import localserver.game.Seat
import localserver.module.Play

/**
 * [GameEngine] 的「非讨论类游戏」钩子测试。
 *
 * 为什么要单独测这一层：发言推进流程挂在 [Play] 的 chat 分支上 —— 任何一条公共发言都会
 * 进 [GameEngine.noteSpoken]，而它一旦发现全员发完就 [GameEngine.beginVote] 把 `phase`
 * 改成投票阶段。社交推理游戏（卧底、狼人杀）需要这条链，但**卡牌游戏**（UNO）玩家在
 * 牌桌上聊两句就会被推成「投票」，整局错乱。所以基类加了一个 `usesDiscussFlow` 开关。
 *
 * 这一组用例锁两件事：
 * 1. 默认值让两个既有游戏照旧（回归护栏，改坏立刻红）；
 * 2. 开关关掉后，发言既不进名单、也绝不推进阶段（UNO 的正确性前提）。
 *
 * 刻意不依赖 PlayUno：这里验的是**基类契约**，UNO 以后调整状态机不该牵动这些用例。
 */
class PlayEngineHookTest {

    /**
     * 卡牌类游戏的桩子：只有回合制，没有发言→投票链。
     *
     * 把基类两个 protected 的投票结算方法开成 public 小门，供用例直接验默认行为 ——
     * 比起用反射，这样写改起来不容易碎。
     */
    private class CardStub : GameEngine(Play.UNDERCOVER) {
        override val discussPhase: String = "playing"
        override val votePhase: String = "vote"
        override val usesDiscussFlow: Boolean = false

        override fun start(room: Room): String? {
            alive.clear()
            alive.addAll(room.seats.keys)
            phase = "playing"
            return null
        }

        override fun action(
            room: Room,
            seatId: String,
            action: String,
            data: JsonObject
        ): List<String> = emptyList()

        override fun visibleRole(room: Room, viewer: String, target: String): String? = null

        override fun gameState(room: Room, seatId: String): JsonObject = buildJsonObject {}

        /** 只给用例开的小门：调基类的默认 [eliminate]。 */
        fun eliminateByDefault(room: Room, target: String): List<String> = eliminate(room, target)

        /** 只给用例开的小门：调基类的默认 [skipVote]。 */
        fun skipVoteByDefault(room: Room, reason: String): List<String> = skipVote(room, reason)
    }

    private fun newRoom(vararg names: String): Room {
        val room = Room("TEST", Play.UNDERCOVER)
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
     * 桩子房间。
     *
     * `Room` 在构造时就按游戏名造好了引擎（且 `engine` 是 `val`），所以这里
     * 不走 Room，而是**直接拿引擎 + 一个手工搭的 Room** 来测基类契约：反正
     * [GameEngine] 的发言/投票逻辑只读写 Room 的 seats 与日志。
     */
    private fun stubScenario(vararg names: String): Pair<CardStub, Room> {
        val room = newRoom(*names)
        val stub = CardStub()
        stub.start(room)
        return stub to room
    }

    // ===== 回归护栏：两个既有游戏照旧 =====

    @Test
    fun `discuss flow is on by default for the social deduction games`() {
        // 两个既有游戏都不覆写这个开关，默认值就必须是「走发言链路」。
        // 这条是护栏：哪天有人把默认值改成 false，卧底和狼人杀的自动投票会一起失效。
        val room = newRoom("甲", "乙", "丙")
        room.engine.start(room)
        assertEquals("playing", room.engine.phase)
        assertEquals(3, room.engine.speakNeeded(room).size)
    }

    @Test
    fun `noteSpoken still advances the undercover game`() {
        val room = newRoom("甲", "乙", "丙")
        room.engine.start(room)

        room.engine.alive.forEach { room.engine.noteSpoken(room, it) }
        // 全员发完 → 自动进投票。这条必须在默认开关下仍然成立
        assertEquals("voting", room.engine.phase)
    }

    // ===== 开关关掉之后的契约 =====

    @Test
    fun `a card game never reports pending speakers`() {
        val (stub, room) = stubScenario("甲", "乙", "丙")
        // 阶段名恰好和卧底的讨论期同名（playing），若基类只看 phase 就会误报「还差 3 人发言」
        assertEquals("playing", stub.phase)
        assertEquals(emptyList<String>(), stub.speakNeeded(room))
    }

    @Test
    fun `public chat cannot push a card game into the voting phase`() {
        val (stub, room) = stubScenario("甲", "乙", "丙")

        // 模拟 [Play] 的 chat 分支：每个人都在公共频道说话
        stub.alive.forEach { stub.noteSpoken(room, it) }

        // 核心断言：说话绝不能把卡牌游戏推进投票阶段
        assertEquals("playing", stub.phase)
        assertEquals(emptyList<String>(), stub.speakNeeded(room))
    }

    @Test
    fun `view never offers speaking turns to a card game`() {
        val (stub, room) = stubScenario("甲", "乙", "丙")

        val state = stub.view(room, "s0")
        // 前端的发言提示全靠这几个字段，卡牌游戏必须一律为空 / false
        assertEquals(0, state["speakNeeded"]!!.jsonArray.size)
        assertEquals(0, state["spoken"]!!.jsonArray.size)
        assertEquals(false, state["canSpeak"]!!.jsonPrimitive.boolean)
        assertEquals(0, state["voteTotal"]!!.jsonPrimitive.int)
    }

    // ===== 投票方法的默认实现 =====

    @Test
    fun `eliminate throws instead of silently doing nothing`() {
        val (stub, room) = stubScenario("甲", "乙", "丙")
        // 默认实现必须抛错：静默返回空列表会让「淘汰了但什么都没发生」变成最难查的 bug
        val e = assertFailsWith<PlayError> { stub.eliminateByDefault(room, "s1") }
        assertTrue(e.message!!.contains("没有投票环节"), "错误文案要指明本游戏没有投票环节：${e.message}")
    }

    @Test
    fun `skipVote throws with the same wording`() {
        val (stub, room) = stubScenario("甲", "乙", "丙")
        val e = assertFailsWith<PlayError> { stub.skipVoteByDefault(room, "平票") }
        assertTrue(e.message!!.contains("没有投票环节"), "错误文案要和 eliminate 一致：${e.message}")
    }
}
