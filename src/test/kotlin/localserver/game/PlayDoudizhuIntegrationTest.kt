package localserver.game

import kotlinx.serialization.json.*
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import localserver.game.PlayDoudizhu
import localserver.game.PlayDoudizhuAi
import localserver.game.Room
import localserver.game.Seat
import localserver.module.Play

/**
 * 斗地主接入 play 模块的集成测试（T7）。
 *
 * 与 T5 引擎单测的区别：这里从**真实 Room 工厂**（[Room] 的 `when(game)`）出发，
 * 验证路由/工厂/addAI 容量/gameState 派生字段/AI 自驱一整局到结算——即 A1、A2
 * 与三条质量要求的可复核证据，而不是规则引擎本身。
 */
class PlayDoudizhuIntegrationTest {

    /** 真实工厂造 3 人房：1 真人房主 + 2 AI，与 T4 交互说明的首版构成一致。 */
    private fun newGameRoom(): Room {
        val room = Room("T7", Play.DOUDIZHU)
        listOf("s0", "s1", "s2").forEachIndexed { i, id ->
            room.seats[id] = Seat(id).also {
                it.name = listOf("真人", "AI1", "AI2")[i]
                it.online = true
                it.isAI = i > 0
            }
        }
        room.hostSeat = "s0"
        return room
    }

    @Test
    fun `real factory builds doudizhu engine and registers game name`() {
        assertTrue(Play.DOUDIZHU in Play.GAMES)
        val room = Room("F", Play.DOUDIZHU)
        assertTrue(room.engine is PlayDoudizhu)
    }

    @Test
    fun `gameState exposes derived AI fields without leaking isAI identity`() {
        val room = newGameRoom()
        val engine = room.engine
        val host = engine.view(room, "s0")
        val guest = engine.view(room, "s1")
        // aiCount 权威、hasAI 兼容、房主 waiting 期可见 canAddAI；但满 3 座后不可再加
        assertEquals(2, host["aiCount"]!!.jsonPrimitive.int)
        assertTrue(host["hasAI"]!!.jsonPrimitive.boolean)
        assertTrue(!host["canAddAI"]!!.jsonPrimitive.boolean) // 已满 2 AI
        assertTrue(!guest["isHost"]!!.jsonPrimitive.boolean)
        // 前端拿不到 isAI 身份字段，只能看派生布尔
        val p = host["players"]!!.jsonArray[1].jsonObject
        assertTrue(p.jsonObject.keys.none { it == "isAI" })
    }

    @Test
    fun `canAddAI true for host before AI seats filled`() {
        val room = Room("C", Play.DOUDIZHU)
        room.seats["s0"] = Seat("s0").also { it.name = "真人"; it.online = true }
        room.hostSeat = "s0"
        val v = room.engine.view(room, "s0")
        assertTrue(v["canAddAI"]!!.jsonPrimitive.boolean)
        assertEquals(1, v["players"]!!.jsonArray.size)
    }

    @Test
    fun `AI drives a full game from bidding to settlement via tick`() {
        val room = newGameRoom()
        val engine = room.engine as PlayDoudizhu
        assertEquals(null, engine.start(room))
        assertEquals("bidding", engine.phase)

        // 真人是叫分/出牌的“手动方”：只在轮到 s0 时用决策器模拟出牌（同 AI 入口）。
        // AI 座位由 tickOwn 自动驱动；真人回合由测试显式提交（等价于真人 WS action）。
        val humanAi = PlayDoudizhuAi(java.util.Random(77))
        var guard = 0
        while (engine.phase != "finished" && guard++ < 2000) {
            // 走真实心跳路径：Play.tickAll 每秒调 engine.tick，后者在内部调 tickOwn 驱动 AI
            if (engine.tick(room)) continue // AI 座位已走一步
            // 轮到真人：用决策器产生与真人同形状的动作，经 engine.action 提交
            if (engine.phase in setOf("bidding", "playing")) {
                val st = engine.view(room, "s0")
                val move = humanAi.decide(st) ?: error("真人回合无决策: phase=${engine.phase} turn=${st["turnSeat"]}")
                engine.action(room, "s0", move.action, move.data)
            }
        }
        assertEquals("finished", engine.phase, "未能在 2000 步内推进到结算")
        val st = engine.view(room, "s0")
        val result = st["result"]!!.jsonPrimitive.content
        assertTrue(result == "地主胜" || result == "农民胜")
        // 结算三人得分对称、和为 0（玩家操作与机器人动作同局可见且可观察结算）
        val scores = st["scores"]!!.jsonObject
        assertEquals(3, scores.size)
        assertEquals(0, scores.values.sumOf { it.jsonPrimitive.int })
        assertNotNull(st["landlordSeat"]!!.jsonPrimitive.content)
    }
}
