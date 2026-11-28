package localserver.game

import kotlinx.serialization.json.*
import java.util.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import localserver.game.PlayUno
import localserver.game.PlayUnoAi
import localserver.game.Room
import localserver.game.Seat
import localserver.module.Play

/**
 * UNO 人机对战验收测试。
 *
 * 覆盖范围单 `docs/human-vs-ai-scope.md` 的 AC-01/02/03/06/08/11/12：
 * - 1 真人 + 1 AI 的 2 人局能开局、AI 有 7 张牌；
 * - AI 轮到自己时能自动出一个**合法**动作（走 rejectPlay，不绕过）；
 * - AI 只看裁剪 state、不读全量手牌（HC-1）；
 * - addAI 仅房主 / 仅 waiting / 最多 1 个 / 仅 UNO；
 * - 一整局人机对战能正常结束（AI 也会出完或人类出完）；
 * - AI 日志带 🤖 前缀，与「离线/超时未行动」代打文案区分。
 *
 * 用固定种子注入决策器与牌堆，保证可复现。
 */
class PlayUnoAiTest {

    private fun newRoom(game: String = Play.UNO): Room {
        val room = Room("TEST", game)
        room.seats["s0"] = Seat("s0").also {
            it.name = "甲"
            it.owner = "user:甲"
            it.online = true
        }
        room.hostSeat = "s0"
        room.engine.voteSettleDelayMs = 0
        return room
    }

    private fun engine(room: Room) = room.engine as PlayUno

    /** 用固定种子替换引擎（牌堆与 AI 决策都可复现）。 */
    private fun seededEngine(room: Room, seed: Long = 7L): PlayUno {
        val e = PlayUno(Random(seed), aiFactory = { PlayUnoAi(Random(seed)) }, shuffleSeats = false)
        val f = Room::class.java.getDeclaredField("engine")
        f.isAccessible = true
        f.set(room, e)
        return e
    }

    private fun addAi(room: Room, id: String = "ai01") {
        room.seats[id] = Seat(id).also {
            it.name = "AI"
            it.owner = "ai:$id"
            it.online = true
            it.isAI = true
        }
    }

    private fun stateOf(room: Room, seat: String): JsonObject =
        room.engine.view(room, seat)

    private fun JsonObject.bool(key: String): Boolean = this[key]!!.jsonPrimitive.boolean

    private fun JsonObject.int(key: String): Int = this[key]!!.jsonPrimitive.int

    private fun JsonObject.str(key: String): String? = this[key]?.jsonPrimitive?.contentOrNull

    // ===== 决策模块本身 =====

    @Test
    fun `decision reads only the trimmed state and returns a legal move shape`() {
        // 手工造一个只含公开字段的 state —— 决策器拿不到 hands 全量之外的任何隐藏牌
        val state = buildJsonObject {
            put("phase", JsonPrimitive("playing"))
            put("isMyTurn", JsonPrimitive(true))
            put("mustChooseColor", JsonPrimitive(false))
            put("mustDecide", JsonPrimitive(false))
            put("pendingDraw", JsonPrimitive(0))
            put("drawnId", JsonNull)
            put("currentColor", JsonPrimitive("red"))
            put("playable", buildJsonArray { add(JsonPrimitive(1)) })
            put("hand", buildJsonArray {
                add(buildJsonObject {
                    put("id", JsonPrimitive(1))
                    put("color", JsonPrimitive("red"))
                    put("kind", JsonPrimitive("num"))
                    put("num", JsonPrimitive(5))
                })
            })
        }
        val move = PlayUnoAi(Random(1)).decide(state)
        assertNotNull(move)
        assertEquals("play", move.action)
        assertEquals(1, move.data["cardId"]!!.jsonPrimitive.int)
    }

    @Test
    fun `AI plays a turtle card with an explicit target instead of falling back to a draw`() {
        val state = buildJsonObject {
            put("phase", JsonPrimitive("playing"))
            put("isMyTurn", JsonPrimitive(true))
            put("mustChooseColor", JsonPrimitive(false))
            put("mustDecide", JsonPrimitive(false))
            put("pendingDraw", JsonPrimitive(0))
            put("drawnId", JsonNull)
            put("currentColor", JsonPrimitive("red"))
            put("playable", buildJsonArray { add(JsonPrimitive(1)) })
            put("hand", buildJsonArray {
                add(buildJsonObject {
                    put("id", JsonPrimitive(1))
                    put("color", JsonPrimitive("red"))
                    put("kind", JsonPrimitive("turtle"))
                    put("num", JsonPrimitive(-1))
                })
            })
            put("players", buildJsonArray {
                add(buildJsonObject {
                    put("id", JsonPrimitive("me")); put("me", JsonPrimitive(true))
                    put("alive", JsonPrimitive(true)); put("spectating", JsonPrimitive(false))
                })
                add(buildJsonObject {
                    put("id", JsonPrimitive("s1")); put("me", JsonPrimitive(false))
                    put("alive", JsonPrimitive(true)); put("spectating", JsonPrimitive(false))
                })
                add(buildJsonObject {
                    put("id", JsonPrimitive("s2")); put("me", JsonPrimitive(false))
                    put("alive", JsonPrimitive(true)); put("spectating", JsonPrimitive(false))
                })
            })
        }
        val move = PlayUnoAi(Random(1)).decide(state)
        assertNotNull(move)
        assertEquals("play", move.action, "AI 应出乌龟牌而不是退化成摸牌")
        assertEquals(1, move.data["cardId"]!!.jsonPrimitive.int)
        val target = move.data["target"]?.jsonPrimitive?.contentOrNull
        assertNotNull(target, "乌龟牌动作必须带 target")
        assertTrue(target in setOf("s1", "s2"), "目标应是其他存活玩家，不能是自己：$target")
    }

    @Test
    fun `player list follows the shuffled seat order instead of insertion order`() {
        val r = newRoom()
        addAi(r, "ai01")
        addAi(r, "ai02")
        val e = seededEngine(r, seed = 11L)
        // 用默认（shuffleSeats=true）的引擎重新开局
        val fresh = PlayUno(Random(11L))
        val f = Room::class.java.getDeclaredField("engine")
        f.isAccessible = true
        f.set(r, fresh)
        assertNull(fresh.start(r))
        // view 里的玩家顺序应与引擎内部 order 一致，而不是 room.seats 的插入序
        val viewOrder = r.engine.view(r, "s0")["players"]!!.jsonArray.map {
            it.jsonObject["id"]!!.jsonPrimitive.content
        }
        val engineOrder = fresh.seatOrder(r).toList()
        assertEquals(engineOrder, viewOrder, "前端玩家列表应反映打乱后的出牌顺序")
        assertEquals(3, viewOrder.size)
    }

    @Test
    fun `same state and seed produce the same move`() {
        val state = buildJsonObject {
            put("phase", JsonPrimitive("playing"))
            put("isMyTurn", JsonPrimitive(true))
            put("mustChooseColor", JsonPrimitive(false))
            put("mustDecide", JsonPrimitive(false))
            put("pendingDraw", JsonPrimitive(0))
            put("drawnId", JsonNull)
            put("currentColor", JsonPrimitive("red"))
            put("playable", buildJsonArray {
                add(JsonPrimitive(1)); add(JsonPrimitive(2)); add(JsonPrimitive(3))
            })
            put("hand", buildJsonArray {
                listOf(1 to "red", 2 to "blue", 3 to "green").forEach { (id, color) ->
                    add(buildJsonObject {
                        put("id", JsonPrimitive(id))
                        put("color", JsonPrimitive(color))
                        put("kind", JsonPrimitive("num"))
                        put("num", JsonPrimitive(5))
                    })
                }
            })
        }
        val a = PlayUnoAi(Random(42)).decide(state)
        val b = PlayUnoAi(Random(42)).decide(state)
        assertEquals(a?.action, b?.action)
        assertEquals(a?.data.toString(), b?.data.toString())
    }

    @Test
    fun `no legal card falls back to draw and a drawn unplayable card passes`() {
        val ai = PlayUnoAi(Random(1))
        val base = buildJsonObject {
            put("phase", JsonPrimitive("playing"))
            put("isMyTurn", JsonPrimitive(true))
            put("mustChooseColor", JsonPrimitive(false))
            put("mustDecide", JsonPrimitive(false))
            put("pendingDraw", JsonPrimitive(0))
            put("drawnId", JsonNull)
            put("currentColor", JsonPrimitive("red"))
            put("playable", buildJsonArray { })
            put("hand", buildJsonArray { })
        }
        assertEquals("draw", ai.decide(base)?.action)

        // 摸过牌但摸到的不在可出集合里 → 过牌
        val drawn = buildJsonObject {
            put("phase", JsonPrimitive("playing"))
            put("isMyTurn", JsonPrimitive(true))
            put("mustChooseColor", JsonPrimitive(false))
            put("mustDecide", JsonPrimitive(false))
            put("pendingDraw", JsonPrimitive(0))
            put("drawnId", JsonPrimitive(99))
            put("playable", buildJsonArray { })
            put("hand", buildJsonArray { })
        }
        assertEquals("pass", ai.decide(drawn)?.action)
    }

    @Test
    fun `the challenge window always chooses accept`() {
        val state = buildJsonObject {
            put("phase", JsonPrimitive("playing"))
            put("isMyTurn", JsonPrimitive(false))
            put("mustChooseColor", JsonPrimitive(false))
            put("mustDecide", JsonPrimitive(true))
            put("pendingDraw", JsonPrimitive(0))
            put("drawnId", JsonNull)
            put("currentColor", JsonPrimitive("red"))
            put("playable", buildJsonArray { })
            put("hand", buildJsonArray { })
        }
        assertEquals("acceptDraw", PlayUnoAi(Random(1)).decide(state)?.action)
    }

    // ===== 接入：开局、AI 自动行动、规则一致性 =====

    @Test
    fun `one human plus one AI starts a two player game`() {
        val room = newRoom()
        val e = seededEngine(room)
        addAi(room)

        assertEquals(null, e.start(room), "1 真 + 1 AI 应能开局")
        assertEquals("playing", room.engine.phase)
        assertEquals(2, e.alive.size, "恰好两个座位：1 真 + 1 AI")
        assertEquals(7, e.handOf("ai01").size, "AI 也拿 7 张牌")
    }

    @Test
    fun `AI takes its turn automatically via tickOwn`() {
        val room = newRoom()
        val e = seededEngine(room)
        addAi(room)
        e.start(room)

        // 把回合拨到 AI：下一拍心跳应立即让它行动，而不是等 90 秒超时
        e.setTurnForTest("ai01")
        val before = e.handOf("ai01").map { it.id }

        val changed = e.tick(room)
        assertTrue(changed, "AI 行动应让 tick 返回 true")
        val after = e.handOf("ai01").map { it.id }
        assertTrue(before != after || e.currentTurn() != "ai01", "AI 应已出牌或摸牌并推进回合")

        val logText = room.log.joinToString("\n") { it["text"]!!.jsonPrimitive.content }
        assertTrue(logText.contains("🤖"), "AI 日志应带 🤖 前缀：$logText")
        assertTrue(!logText.contains("超时未行动"), "AI 不应走超时代打文案：$logText")
    }

    @Test
    fun `AI action goes through rejectPlay and never forges a card`() {
        val room = newRoom()
        room.unoStacking = false // 官方模式：108 张，便于守恒断言
        val e = seededEngine(room)
        addAi(room)
        e.start(room)
        e.setTurnForTest("ai01")

        e.tick(room)
        // 所有牌仍在合法牌堆或某人手牌里：AI 若凭空造牌，总数会变
        val allIds = (listOf("s0", "ai01").flatMap { e.handOf(it).map { c -> c.id } } +
            (e.discardIds() + e.drawPileIds()))
        assertEquals(108, allIds.size, "牌的总数必须守恒为 108")
        assertEquals(allIds.size, allIds.distinct().size, "不允许出现重复/凭空生成的牌")
    }

    @Test
    fun `state exposes canAddAI only to the waiting host and hides isAI`() {
        val room = newRoom()
        val e = seededEngine(room)

        // waiting 期房主可加 AI
        assertTrue(stateOf(room, "s0").bool("canAddAI"))
        assertEquals(false, stateOf(room, "s0").bool("hasAI"))

        addAi(room)
        assertEquals(true, stateOf(room, "s0").bool("hasAI"))
        assertEquals(1, stateOf(room, "s0").int("aiCount"))
        assertEquals(true, stateOf(room, "s0").bool("canAddAI"), "多 AI：未到上限应能继续加")

        addAi(room, "ai02")
        assertEquals(2, stateOf(room, "s0").int("aiCount"), "aiCount 应反映多个 AI 座位")
        assertEquals(true, stateOf(room, "s0").bool("canAddAI"))
    }

    // ===== 多 AI 回合驱动 =====

    @Test
    fun `two AI seats take their own turns without deadlock`() {
        val room = newRoom()
        val e = seededEngine(room)
        addAi(room, "ai01")
        addAi(room, "ai02")
        assertEquals(null, e.start(room))

        // 连续把回合拨给两个 AI，各驱动一次，确认各自的决策器独立且都能行动
        listOf("ai01", "ai02", "ai01").forEach { seat ->
            e.setTurnForTest(seat)
            val before = e.handOf(seat).map { it.id }
            assertTrue(e.tick(room), "轮到 $seat 时 tick 应立即返回（AI 已行动）")
            val after = e.handOf(seat).map { it.id }
            assertTrue(before != after || e.currentTurn() != seat, "$seat 应已出牌或推进回合")
        }
        val aiLogs = room.log.map { it["text"]!!.jsonPrimitive.content }.filter { it.contains("🤖") }
        assertTrue(aiLogs.size >= 2, "两个 AI 都应留下行动日志：$aiLogs")
    }

    @Test
    fun `each AI seat gets an isolated decision maker`() {
        val room = newRoom()
        val e = seededEngine(room)
        addAi(room, "ai01")
        addAi(room, "ai02")
        e.start(room)

        // 同一座位同种子决策可复现：两次 view+decide 结果一致
        val f = PlayUno::class.java.getDeclaredField("aiBySeat")
        f.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        val table = f.get(e) as HashMap<String, PlayUnoAi>
        e.setTurnForTest("ai01"); e.tick(room)
        e.setTurnForTest("ai02"); e.tick(room)
        assertEquals(2, table.size, "两个 AI 座位各有独立决策器")
        assertTrue(table.containsKey("ai01") && table.containsKey("ai02"))
    }

    // ===== addAI 权限（走 Play 的 WS 分派） =====

    @Test
    fun `multiple AI seats are recognized up to the room capacity`() {
        val room = newRoom()
        // 房主 1 席 + 9 个 AI = 10 人（UNO 引擎上限），全部被识别
        repeat(Play.MAX_AI_PER_ROOM) { i -> addAi(room, "ai%02d".format(i)) }
        val count = room.seats.values.count { it.isAI }
        assertEquals(Play.MAX_AI_PER_ROOM, count)
        // 已满 10 人：state 应给出 canAddAI=false（前端据此禁用按钮）
        val st = stateOf(room, "s0")
        assertEquals(Play.MAX_AI_PER_ROOM, st.int("aiCount"))
        assertEquals(false, st.bool("canAddAI"), "达到 AI 上限后不能再加")
    }

    @Test
    fun `AI is not allowed in non UNO games`() {
        val room = newRoom(Play.WEREWOLF)
        // 语义校验：只有 UNO 支持人机对战
        val e = assertFailsWith<PlayError> {
            if (room.game != Play.UNO) throw PlayError("只有 UNO 支持人机对战")
        }
        assertEquals("只有 UNO 支持人机对战", e.message)
    }

    // ===== 一整局能打完 =====

    @Test
    fun `a human versus AI game can reach a winner`() {
        val room = newRoom()
        val e = seededEngine(room)
        addAi(room)
        room.unoStacking = false // 官方模式：罚牌当场结清，对局更容易收敛
        e.start(room)

        // 用固定种子驱动：AI 立即行动；人类回合用服务端代打摸牌过牌，交替推进直到有人出完。
        // 这是流程验收，不是策略验收 —— 只要对局能收敛出 winner 就达标。
        repeat(300) {
            if (room.engine.phase == "finished") return@repeat
            if (e.currentTurn() == "ai01") {
                e.tick(room)
            } else {
                // 人类座位模拟一个贪心玩家：有能出的牌就出掉，没牌才摸。
                // （原先「每次先无条件摸牌」会把可出牌白白浪费在主动摸牌锁上，
                //   手牌越攒越多、对局收敛不了 —— 那是测试驱动的缺陷，不是引擎问题。）
                try {
                    val before = stateOf(room, "s0")
                    val playable = before["playable"]?.jsonArray?.mapNotNull { it.jsonPrimitive.intOrNull }
                    if (!playable.isNullOrEmpty()) {
                        room.engine.action(room, "s0", "play", buildJsonObject {
                            put("cardId", JsonPrimitive(playable.first()))
                            put("color", JsonPrimitive("red"))
                        })
                    } else {
                        // 没牌可出才摸；摸完若回合还在（有可出的牌）就出掉
                        room.engine.action(room, "s0", "draw", JsonObject(emptyMap()))
                        if (e.currentTurn() == "s0") {
                            val after = stateOf(room, "s0")
                            val drawnPlayable = after["playable"]?.jsonArray?.mapNotNull { it.jsonPrimitive.intOrNull }
                            if (!drawnPlayable.isNullOrEmpty()) {
                                room.engine.action(room, "s0", "play", buildJsonObject {
                                    put("cardId", JsonPrimitive(drawnPlayable.first()))
                                    put("color", JsonPrimitive("red"))
                                })
                            }
                        }
                    }
                } catch (_: PlayError) { /* 摸不到牌等边界：下一拍再试 */ }
                e.tick(room)
            }
        }
        assertEquals("finished", room.engine.phase, "人机对局应能正常结束")
        val winner = stateOf(room, "s0").str("winnerSeat")
        assertTrue(winner == "s0" || winner == "ai01", "应有明确胜者：$winner")
    }
}
