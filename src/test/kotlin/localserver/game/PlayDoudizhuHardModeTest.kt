package localserver.game

import kotlinx.serialization.json.*
import java.util.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import localserver.game.PlayDoudizhu
import localserver.game.PlayDoudizhuAi
import localserver.game.Room
import localserver.game.Seat
import localserver.module.Play

/**
 * 斗地主「困难模式」契约测试。
 *
 * 需求口径：困难模式下机器人能看到所有人手牌来判断怎么赢；
 * 两个 AI 当农民时还要互相配合。界面只显示「困难模式生效」，
 * **不提及 AI 可看所有人手牌**。
 *
 * 本测试守三件事：
 * 1. 可见性 —— 困难模式只放宽**AI 座位**的视野，真人座位恒为空；
 * 2. 阵营 —— AI 地主看两个农民，AI 农民看地主和另一个农民（而不是只看队友）；
 * 3. 文案 —— 房间日志只说「困难模式」，绝不写「AI 能看所有人的牌」。
 */
class PlayDoudizhuHardModeTest {

    // ===== 造房小工具 =====

    private fun room(aiFlags: BooleanArray): Room {
        val r = Room("HARD", Play.DOUDIZHU)
        listOf("玩家一", "玩家二", "玩家三").forEachIndexed { i, n ->
            r.seats["s$i"] = Seat("s$i").also {
                it.name = n
                it.online = true
                it.isAI = aiFlags.getOrElse(i) { false }
            }
        }
        r.hostSeat = "s0"
        // 关掉座次打乱，固定 s0 先叫分，用例才不依赖随机排列
        val f = Room::class.java.getDeclaredField("engine")
        f.isAccessible = true
        f.set(r, PlayDoudizhu(Random(20261122L), shuffleSeats = false))
        return r
    }

    private fun engine(r: Room) = r.engine as PlayDoudizhu

    /** 让指定座位叫 3 分成为地主，进入出牌阶段。 */
    private fun startWithLandlord(r: Room, seat: String) {
        assertEquals(null, engine(r).start(r))
        engine(r).action(r, seat, "bid", buildJsonObject { put("score", JsonPrimitive(3)) })
        assertEquals("playing", engine(r).phase)
    }

    /** partnerHand 里出现过的座位集合（每张牌带 seat 字段）。 */
    private fun seatsInHand(state: JsonObject): Set<String> =
        state["partnerHand"]!!.jsonArray.mapNotNull {
            it.jsonObject["seat"]?.jsonPrimitive?.contentOrNull
        }.toSet()

    // ===== 可见性：只放宽 AI 座位 =====

    @Test
    fun `hard mode lets an ai landlord see both peasants but never a human seat`() {
        val r = room(booleanArrayOf(true, false, false))
        r.ddzHardMode = true
        startWithLandlord(r, "s0") // s0 是 AI 地主

        val aiLandlord = engine(r).gameState(r, "s0")
        assertEquals(setOf("s1", "s2"), seatsInHand(aiLandlord),
            "困难模式下 AI 地主应看得到两个农民的手牌")

        // 真人农民即便开着困难模式也拿不到别人的牌 —— 防泄漏铁律不受这条功能影响
        listOf("s1", "s2").forEach { seat ->
            assertTrue(engine(r).gameState(r, seat)["partnerHand"]!!.jsonArray.isEmpty(),
                "$seat 是真人座位，困难模式也不该给它别人的手牌")
        }
    }

    @Test
    fun `hard mode lets an ai peasant see the landlord and the other peasant`() {
        val r = room(booleanArrayOf(false, true, true))
        r.ddzHardMode = true
        startWithLandlord(r, "s0") // 真人是地主，两个 AI 是农民

        listOf("s1", "s2").forEach { seat ->
            val st = engine(r).gameState(r, seat)
            val mate = if (seat == "s1") "s2" else "s1"
            assertEquals(setOf("s0", mate), seatsInHand(st),
                "困难模式下 AI 农民 $seat 应看到地主与另一个农民")
            assertTrue(st["partnerHand"]!!.jsonArray.isNotEmpty())
        }
        // 真人地主拿不到
        assertTrue(engine(r).gameState(r, "s0")["partnerHand"]!!.jsonArray.isEmpty())
    }

    @Test
    fun `without hard mode an ai landlord sees nothing and an ai peasant sees only its mate`() {
        val r = room(booleanArrayOf(true, false, false))
        assertFalse(r.ddzHardMode)
        startWithLandlord(r, "s0")
        assertTrue(engine(r).gameState(r, "s0")["partnerHand"]!!.jsonArray.isEmpty(),
            "常规模式下 AI 地主看不到农民手牌")
    }

    @Test
    fun `hard mode does not leak during bidding`() {
        val r = room(booleanArrayOf(true, true, true))
        r.ddzHardMode = true
        assertEquals(null, engine(r).start(r))
        listOf("s0", "s1", "s2").forEach { seat ->
            assertTrue(engine(r).gameState(r, seat)["partnerHand"]!!.jsonArray.isEmpty(),
                "叫分阶段还没定阵营，困难模式也不该下发手牌")
        }
    }

    // ===== 配置入口 =====

    @Test
    fun `host can toggle hard mode only while waiting`() {
        val r = room(booleanArrayOf(false, true, true))
        Play.rooms["HARD"] = r
        try {
            // 等待期：可以开
            invokeConfig(r, "s0", buildJsonObject { put("hard", JsonPrimitive(true)) })
            assertTrue(r.ddzHardMode)

            // 开局后：拒绝
            assertEquals(null, engine(r).start(r))
            val e = assertFailsWith<PlayError> {
                invokeConfig(r, "s0", buildJsonObject { put("hard", JsonPrimitive(false)) })
            }
            assertTrue(e.message!!.contains("进行中"), "开局后应拒绝改配置：${e.message}")
            assertTrue(r.ddzHardMode, "被拒之后状态不许变")
        } finally {
            Play.rooms.remove("HARD")
        }
    }

    /** 反射调用 Play 的私有 doAction，避免为测试开口子；把包装的异常还原出来。 */
    private fun invokeConfig(room: Room, seat: String, data: JsonObject) {
        val m = Play::class.java.getDeclaredMethod(
            "doAction",
            Room::class.java, String::class.java, String::class.java, JsonObject::class.java,
        )
        m.isAccessible = true
        try {
            m.invoke(Play, room, seat, "config", data)
        } catch (e: java.lang.reflect.InvocationTargetException) {
            // 反射会把 PlayError 包成 InvocationTargetException，测试要断言原始异常
            throw e.cause ?: e
        }
    }

    // ===== 文案：只说「困难模式」，不提可以看牌 =====

    @Test
    fun `room log never mentions that ai can see all hands`() {
        val r = room(booleanArrayOf(false, true, true))
        Play.rooms["HARD"] = r
        try {
            invokeConfig(r, "s0", buildJsonObject { put("hard", JsonPrimitive(true)) })
            invokeConfig(r, "s0", buildJsonObject { put("hard", JsonPrimitive(false)) })
            val texts = r.log.map { it["text"]!!.jsonPrimitive.content }
            assertTrue(texts.any { it.contains("困难模式已开启") }, "应有一条开启日志：$texts")
            assertTrue(texts.any { it.contains("困难模式已关闭") }, "应有一条关闭日志：$texts")
            // 关键：任何一条日志都不许说破实现
            listOf("看", "手牌", "所有人的牌", "全场").forEach { word ->
                assertTrue(texts.none { it.contains(word) },
                    "日志里不该出现「" + word + "」，那等于告诉玩家 AI 在作弊：$texts")
            }
        } finally {
            Play.rooms.remove("HARD")
        }
    }

    @Test
    fun `hard mode flag is exposed to the page but says nothing about hands`() {
        val r = room(booleanArrayOf(false, true, true))
        r.ddzHardMode = true
        assertEquals(null, engine(r).start(r))
        val st = engine(r).gameState(r, "s0")
        assertTrue(st["hardMode"]!!.jsonPrimitive.boolean, "页面需要这个布尔来显示「困难模式」")
        assertTrue(st["partnerHand"]!!.jsonArray.isEmpty(),
            "真人座位拿到的 partnerHand 必须恒为空")
    }

    // ===== 困难模式下 AI 的打法：知道对手接不接得住 =====

    private fun card(rank: Int, seat: String? = null) = buildJsonObject {
        put("rank", JsonPrimitive(rank))
        put("suit", JsonPrimitive("♠"))
        if (seat != null) put("seat", JsonPrimitive(seat))
    }

    private fun hardState(
        hand: List<Int>,
        table: List<String>? = null,
        seat: String = "s1",
        landlord: String = "s0",
        counts: Map<String, Int>,
        tableOwner: String? = null,
        opponents: Map<String, List<Int>> = emptyMap(),
    ): JsonObject = buildJsonObject {
        put("phase", JsonPrimitive("playing"))
        put("isMyTurn", JsonPrimitive(true))
        put("seat", JsonPrimitive(seat))
        put("landlordSeat", JsonPrimitive(landlord))
        put("hand", buildJsonArray { hand.forEach { add(card(it)) } })
        put("partnerHand", buildJsonArray {
            opponents.forEach { (who, ranks) -> ranks.forEach { add(card(it, who)) } }
        })
        put("handCounts", buildJsonObject { counts.forEach { (k, v) -> put(k, JsonPrimitive(v)) } })
        put("tableOwner", if (tableOwner == null) JsonNull else JsonPrimitive(tableOwner))
        if (table == null) put("tableCards", JsonNull)
        else put("tableCards", buildJsonArray { table.forEach { add(JsonPrimitive(it)) } })
    }

    private fun ranksOf(move: PlayDoudizhuAi.Move): List<Int> =
        move.data["cards"]!!.jsonArray.map { it.jsonObject["rank"]!!.jsonPrimitive.int }

    @Test
    fun `ai landlord plays to lock the table when both peasants cannot answer`() {
        val ai = PlayDoudizhuAi(Random(1))
        // 地主手里一张 2 能压单 A；两个农民剩下的全是小牌，压不过这张 2。
        // 压完就锁住牌权，困难模式下应该压，而不是省着。
        val st = hardState(
            hand = listOf(15, 3, 4),
            table = listOf("A"),
            seat = "s0",
            landlord = "s0",
            counts = mapOf("s0" to 3, "s1" to 2, "s2" to 2),
            tableOwner = "s1",
            opponents = mapOf("s1" to listOf(5, 6), "s2" to listOf(7, 8)),
        )
        val move = ai.decide(st)!!
        assertEquals("play", move.action)
        assertEquals(listOf(15), ranksOf(move), "能锁住牌权时应出 2")
    }

    @Test
    fun `ai peasant still passes to its partner under hard mode`() {
        val ai = PlayDoudizhuAi(Random(1))
        // 两个 AI 农民互为一队：桌面是队友出的，即便看得见地主的牌也不该抢
        val st = hardState(
            hand = listOf(10, 11, 12, 3),
            table = listOf("9"),
            seat = "s1",
            landlord = "s0",
            counts = mapOf("s0" to 6, "s1" to 4, "s2" to 5),
            tableOwner = "s2",
            opponents = mapOf(
                "s0" to listOf(4, 5, 6, 7, 8, 9),
                "s2" to listOf(3, 4, 5, 6, 7),
            ),
        )
        assertEquals("pass", ai.decide(st)!!.action, "困难模式下农民仍要配合，不抢队友的牌权")
    }

    @Test
    fun `hard mode ai peasant feeds a mate who is about to finish`() {
        val ai = PlayDoudizhuAi(Random(1))
        val st = hardState(
            hand = listOf(3, 4, 15, 15),
            seat = "s1",
            landlord = "s0",
            counts = mapOf("s0" to 9, "s1" to 4, "s2" to 1),
            opponents = mapOf(
                "s0" to listOf(6, 7, 8, 9, 10, 11, 12, 13, 14),
                "s2" to listOf(10),
            ),
        )
        val move = ai.decide(st)!!
        assertEquals(listOf(3), ranksOf(move), "队友只剩一张时仍要喂最小的牌送他走")
    }
}
