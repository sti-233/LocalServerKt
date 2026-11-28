package localserver.module

import localserver.game.PlayUno
import localserver.game.Room
import localserver.game.Seat
import localserver.game.UnoCard
import localserver.module.Play.playRoute

import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import io.ktor.client.plugins.websocket.WebSockets as ClientWebSockets
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.server.application.install
import io.ktor.server.auth.Authentication
import io.ktor.server.auth.form
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import io.ktor.server.websocket.WebSockets
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import kotlinx.serialization.json.*
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 「UNO」叠加开关的配置时机与 +4 质疑双时限测试（AC-43 / AC-44 / T8b）。
 *
 * 与 [PlayUnoTest] 同一套写法，但**刻意独立成文件、自带全部辅助**：
 * 验收要求「不改动既有 PlayUnoTest.kt」，自带辅助就不必为了复用去动它。
 *
 * ## 为什么这一组用例要跑两条不同的驱动路径
 *
 * 1. **AC-43 只能走真实 WS**。`config` 的时机/权限判断（进行中拒绝、仅房主）写在
 *    `Play.kt` 私有的 `doAction` 里，引擎层（`PlayUno`）根本调不到 —— 直接调引擎
 *    永远绕开这道门，用例会变成「自己测自己」。所以这里起 `testApplication`、预置
 *    房间后用 `resume` 固定座位，再发真的 `action:config` 帧，读回 `err`/`state` 帧。
 * 2. **AC-44 只能走引擎 deterministic 推进**。60 秒与 5 秒两个时限不允许真等，实现
 *    提供了 `internal` 的 `forceChallengeDeadline()` 把截止时刻拉到过去，配合
 *    `tick()` 走心跳分支 —— 这与真实心跳走的是**同一个** `tickOwn`，判据等价。
 *    「被罚者全离线」的 `allOfflineSince` 没有开 internal 门（狼人杀有
 *    `forceOfflineGraceElapsed()`，UNO 没开），本文件用反射把起点推到过去，等价于
 *    狼人杀那道门；**不改生产代码**（同批还有别的用例在动 PlayUno.kt）。
 *
 * ## 文案核对口径（逐字，不靠「大概包含」）
 *
 * - 进行中改配置：`Play.kt` 抛 `PlayError("游戏进行中不能修改设置")`，err 帧的 text 与它
 *   **完全相等**（不是 contains）。
 * - 质疑超时：`PlayUno.tickOwn` 写
 *   `"+4 罚牌超时未回应，{名} 视为接受，摸 4 张"`；
 * - 离线缓冲：写 `"{名} 离线，视为接受罚牌，摸 4 张"`。
 *   AC-44 把第一条压缩写成「文案含『超时未回应，视为接受』」，但实现（与
 *   `docs/uno-state-machine-design.md` §5.2 表 ④ 的设计文案）在两者之间插了玩家名，
 *   所以这里断言**整行原文**，既覆盖「超时未回应」又覆盖「视为接受」，比 contains
 *   更严格；两条文案的可区分性也由整行断言直接兜住。
 */
class PlayUnoConfigTest {

    private val json = Json { ignoreUnknownKeys = true }

    @BeforeTest
    fun setUp() = Play.resetForTest()

    @AfterTest
    fun tearDown() = Play.resetForTest()

    // ===== AC-43：配置时机（真实 WS） =====

    /**
     * AC-43①：房间处于 `playing`，**房主**提交 `config{stacking}` → 被拒，
     * 文案与 `Play.kt` 完全一致，且配置值一处都不许动。
     */
    @Test
    fun `AC-43 a host cannot change stacking once the game is running`() = withApp { client ->
        val room = unoRoom("UNO1")
        // 直接让引擎进 playing：`config` 的时机判断只看 phase，不看局是谁开的
        assertNull(room.engine.start(room), "两人即可开局")
        assertEquals("playing", room.engine.phase, "前置：房间必须在进行中")
        room.unoStacking = false // 默认已是非官方玩法；这里显式回到官方模式，验证被拒时状态不变
        assertFalse(room.unoStacking, "前置：已显式设为官方模式")

        client.webSocket("/play/ws") {
            sendJson(frame("resume", "room" to "UNO1", "seat" to HOST))
            readUntil("joined")
            readUntil("state")

            sendJson(configFrame(true))
            val err = readUntil("err")
            assertEquals(
                "游戏进行中不能修改设置",
                err["text"]!!.jsonPrimitive.content,
                "进行中改配置的文案必须逐字一致（AC-43①）"
            )
        }

        assertFalse(Play.rooms["UNO1"]!!.unoStacking, "被拒之后配置一处都不许动")
    }

    /**
     * AC-43②：房间处于 `waiting`，**非房主**提交同一 `config` → 被拒（房主权限），
     * 文案与既有 `config` 分支一致。
     */
    @Test
    fun `AC-43 a non host is refused even while the room is waiting`() = withApp { client ->
        unoRoom("UNO2")

        client.webSocket("/play/ws") {
            // resume 成客人的座位：等待期允许 resume，权限判断才是这条用例的被测点
            sendJson(frame("resume", "room" to "UNO2", "seat" to GUEST))
            readUntil("joined")
            readUntil("state")

            // 发与默认值（true）相反的值，才能验证「没被改成功」
            sendJson(configFrame(false))
            val err = readUntil("err")
            assertEquals(
                "只有房主可以修改设置",
                err["text"]!!.jsonPrimitive.content,
                "非房主改配置的文案必须逐字一致（AC-43②）"
            )
        }

        assertTrue(Play.rooms["UNO2"]!!.unoStacking, "非房主不该改成功（仍保持默认非官方模式）")
    }

    /**
     * AC-43③+④：`waiting` + 房主成功改开关；随后开一局、收局、**再开一局**，
     * `stacking` 仍是上次设置（配置存在房间上，跨局保留）。
     *
     * 顺带把①的拒绝夹在两次开局之间再验一遍：证明「进行中拒绝」不是靠房间被重建
     * 才生效，而是同一个房间从 waiting → playing 后判据真的切换了。
     */
    @Test
    fun `AC-43 the stacking switch survives a finished round`() = withApp { client ->
        unoRoom("UNO3")

        client.webSocket("/play/ws") {
            sendJson(frame("resume", "room" to "UNO3", "seat" to HOST))
            readUntil("joined")
            readUntil("state")

            // ③ waiting + 房主：成功
            sendJson(configFrame(true))
            var state = readUntil("state")["state"]!!.jsonObject
            assertTrue(state["stacking"]!!.jsonPrimitive.boolean, "开着叠加时 state.stacking 应为 true")

            // 开一局，并在进行中再试一次：必须被拒且不回落
            sendJson(actionFrame("start"))
            state = readUntil("state")["state"]!!.jsonObject
            assertEquals("playing", state["phase"]!!.jsonPrimitive.content, "第一局应已开始")
            assertTrue(state["stacking"]!!.jsonPrimitive.boolean, "开局后配置照旧生效")
            sendJson(configFrame(false))
            assertEquals(
                "游戏进行中不能修改设置",
                readUntil("err")["text"]!!.jsonPrimitive.content,
                "进行中把叠加关掉同样要被拒"
            )

            // ④ 收局 → 再开一局：值仍在
            sendJson(actionFrame("endGame"))
            readUntil("state")
            sendJson(actionFrame("start"))
            state = readUntil("state")["state"]!!.jsonObject
            assertEquals("playing", state["phase"]!!.jsonPrimitive.content, "第二局应已开始")
            assertTrue(
                state["stacking"]!!.jsonPrimitive.boolean,
                "第二局的 state.stacking 必须还是上次设置的值（AC-43④）"
            )
        }

        val room = Play.rooms["UNO3"]!!
        assertTrue(room.unoStacking, "配置存在房间上，跨局保留（AC-43④）")
        assertEquals("playing", room.engine.phase, "前置：第二局确实在进行中")
    }

    // ===== AC-44：质疑双时限 =====

    /**
     * AC-44①：`stacking=false`，A 出 +4，B 是待表态者且**在线**。时限到 →
     * 视为接受：B 摸 4、B 失去回合，日志整行
     * `+4 罚牌超时未回应，B 视为接受，摸 4 张`。
     */
    @Test
    fun `AC-44 an unanswered wild four becomes an accept after sixty seconds`() {
        val room = startedGame("甲", "乙", "丙")
        val challenger = rigWild4(room, player = "s1")
        val before = engine(room).handOf(challenger).size

        // 未到时限：在线者不该被提前结算（这条也顺带证明窗口不是「立刻到期」）
        assertFalse(engine(room).tick(room), "时限未到不该结算")
        assertEquals(before, engine(room).handOf(challenger).size, "时限未到不该摸牌")
        // 窗口确实是 60 秒量级（secondsLeft 向上取整，刚开局就是 60）
        assertTrue(
            stateOf(room, challenger).int("challengeIn") in 50..60,
            "质疑窗口应是 60 秒量级：${stateOf(room, challenger).int("challengeIn")}"
        )

        engine(room).forceChallengeDeadline()
        assertTrue(engine(room).tick(room), "时限到由心跳结算")

        assertEquals(before + 4, engine(room).handOf(challenger).size, "超时视为接受罚牌，摸 4 张")
        assertNull(engine(room).awaitingChallenger(), "质疑窗口必须关闭")
        assertFalse(
            stateOf(room, challenger).bool("isMyTurn"),
            "接受罚牌者失去回合（AC-44①）"
        )
        val lines = logLines(room)
        val expected = "+4 罚牌超时未回应，${room.nameOf(challenger)} 视为接受，摸 4 张"
        assertTrue(lines.contains(expected), "在线超时的日志必须是这一行：$lines")
        assertTrue(lines.none { it.contains("离线") }, "在线超时不得写成离线：$lines")
    }

    /**
     * AC-44②：被罚者及其余玩家**全部离线** → 只等 5 秒缓冲即视为接受，
     * 日志写 `离线`（不是 `超时未回应`），两条文案必须可区分。
     *
     * 5 秒缓冲不允许真睡：先 tick 一次让引擎记下「全离线起点」，再把该起点用反射推到
     * 5 秒以前（等价于狼人杀的 `forceOfflineGraceElapsed()`），第二次 tick 才结算。
     * 第一次 tick 不结算本身就是「缓冲存在」的证据。
     */
    @Test
    fun `AC-44 an offline wild four challenger is settled after the grace window`() {
        val room = startedGame("甲", "乙", "丙")
        val challenger = rigWild4(room, player = "s1")
        val before = engine(room).handOf(challenger).size
        room.seats[challenger]!!.online = false

        assertFalse(engine(room).tick(room), "离线缓冲期内不该立刻代打")
        assertEquals(before, engine(room).handOf(challenger).size, "缓冲期内不该摸牌")
        assertNotNull(engine(room).awaitingChallenger(), "缓冲期内质疑窗口仍然开着")

        forceOfflineGraceElapsed(room)
        assertTrue(engine(room).tick(room), "缓冲期过后由心跳结算")

        assertEquals(before + 4, engine(room).handOf(challenger).size, "离线同样视为接受，摸 4 张")
        assertNull(engine(room).awaitingChallenger(), "质疑窗口必须关闭")
        val lines = logLines(room)
        val expected = "${room.nameOf(challenger)} 离线，视为接受罚牌，摸 4 张"
        assertTrue(lines.contains(expected), "离线结算的日志必须是这一行：$lines")
        assertTrue(
            lines.none { it.contains("超时未回应") },
            "离线分支不得写成「超时未回应」（AC-44②要求两条文案可区分）：$lines"
        )
    }

    /**
     * AC-44③：B 在 60 秒内表态（质疑），按质疑路径正常结算，**不产生任何超时日志**。
     *
     * 摆成「出牌者手上还有同色牌」的违例局，质疑必成立：出牌者改摸 4、质疑者不摸牌。
     */
    @Test
    fun `AC-44 a challenge inside the window settles normally and logs no timeout`() {
        val room = startedGame("甲", "乙", "丙")
        val challenger = rigWild4(room, player = "s1")
        val playerBefore = engine(room).handOf("s1").size
        val challengerBefore = engine(room).handOf(challenger).size

        // 时限内表态：心跳什么都没做过
        assertFalse(engine(room).tick(room), "时限未到，心跳不该动手")
        val lines = act(room, challenger, "challenge")

        assertTrue(lines.any { it.contains("质疑成立") }, "这是违例局，质疑应成立：$lines")
        assertEquals(playerBefore + 4, engine(room).handOf("s1").size, "违例者自己摸 4 张")
        assertEquals(challengerBefore, engine(room).handOf(challenger).size, "质疑成立时质疑者不摸牌")
        assertNull(engine(room).awaitingChallenger(), "质疑窗口关闭")
        val all = logLines(room)
        assertTrue(all.none { it.contains("超时未回应") }, "时限内表态不得产生超时日志：$all")
        assertTrue(
            all.none { it.contains("离线，视为接受罚牌") },
            "时限内表态不得产生离线日志：$all"
        )
    }

    // ===== 辅助：真实 WS 路径 =====

    private fun withApp(block: suspend (io.ktor.client.HttpClient) -> Unit) = testApplication {
        application {
            install(Authentication) {
                form("auth") { skipWhen { true } }
            }
            install(WebSockets)
            routing { playRoute() }
        }
        // 客户端也要装 WS 插件，否则 client.webSocket() 直接抛「插件未安装」；
        // followRedirects 必须关掉：默认客户端会跟 302，而测试里没有注册 staticResources。
        block(
            createClient {
                followRedirects = false
                install(ClientWebSockets)
            }
        )
    }

    /**
     * 预置一个正式的 UNO 房间并挂进 [Play.rooms]。
     *
     * 房主座位 `h` 预先置为**在线**：`resume` 时「已在别处登录」的接管提示只会在
     * 真的存在旧连接时才发出（见 `Play.bind`），所以这里既不会收到多余的 err 帧，
     * 又满足了 `engine.start` 的「开局要求全员在线」。
     */
    private fun unoRoom(roomId: String): Room {
        val room = Room(roomId, Play.UNO)
        room.title = "牌桌"
        room.seats[HOST] = Seat(HOST).also { it.name = "房主"; it.online = true }
        room.seats[GUEST] = Seat(GUEST).also { it.name = "客人"; it.online = true }
        room.hostSeat = HOST
        room.engine.voteSettleDelayMs = 0
        Play.rooms[roomId] = room
        return room
    }

    private fun configFrame(stacking: Boolean): JsonObject = buildJsonObject {
        put("type", JsonPrimitive("action"))
        put("action", JsonPrimitive("config"))
        put("data", buildJsonObject { put("stacking", JsonPrimitive(stacking)) })
    }

    private fun actionFrame(action: String): JsonObject = buildJsonObject {
        put("type", JsonPrimitive("action"))
        put("action", JsonPrimitive(action))
    }

    private suspend fun DefaultClientWebSocketSession.sendJson(obj: JsonObject) =
        send(Frame.Text(obj.toString()))

    /** 读到第一条指定 type 的帧（跳过中间其它帧，心跳会持续推 state）。 */
    private suspend fun DefaultClientWebSocketSession.readUntil(type: String): JsonObject {
        repeat(40) {
            val frame = incoming.receive()
            if (frame !is Frame.Text) return@repeat
            val obj = json.parseToJsonElement(frame.readText()).jsonObject
            if (obj["type"]?.jsonPrimitive?.contentOrNull == type) return obj
        }
        throw AssertionError("没有收到 type=$type 的帧")
    }

    private fun frame(type: String, vararg pairs: Pair<String, String>): JsonObject = buildJsonObject {
        put("type", JsonPrimitive(type))
        pairs.forEach { (k, v) -> put(k, JsonPrimitive(v)) }
    }

    // ===== 辅助：引擎路径 =====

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
     * 开局并顺手关掉「首翻万能」的选色窗口。
     *
     * 首翻是万能牌时 `awaitingColor` 为真，**任何**出牌都会被 AWAITING_COLOR 挡住；
     * 首翻是随机的，把断言建立在「恰好不翻出万能」上太脆，所以这里显式兜住。
     */
    private fun startedGame(vararg names: String): Room {
        val room = newRoom(*names)
        assertNull(room.engine.start(room), "开局不该失败")
        val e = engine(room)
        val turn = e.currentTurn()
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

    private fun JsonObject.int(key: String): Int = this[key]!!.jsonPrimitive.int

    private fun JsonObject.bool(key: String): Boolean = this[key]!!.jsonPrimitive.boolean

    private fun logLines(room: Room): List<String> =
        room.log.mapNotNull { it["text"]?.jsonPrimitive?.contentOrNull }

    /**
     * 摆好牌桌并由 [player] 打出 +4（指定 green），返回**被罚者座位**。
     *
     * 前置一律钉死、不靠牌堆碰运气：
     * - 顶牌换成**红色 7**、`currentColor` = 红 —— 只有「手上还有红牌」才构成违例；
     * - 出牌者手牌整体替换为「万能+4 + 红 5」，此时 `wild4LegalFor` 为 false；
     * - 回合拨给 [player]，以 green 打出 +4。
     *
     * 被罚者的座位**从 `awaitingChallenger()` 取**，不硬编码：首翻是「反转」时方向变 -1，
     * 下家会变成另一侧，硬编码座位号会让用例随种子一起闪断。
     */
    private fun rigWild4(room: Room, player: String): String {
        val e = engine(room)
        room.unoStacking = false
        e.setHandForTest(
            player,
            listOf(
                card(WILD4_ID, PlayUno.COLOR_WILD, PlayUno.KIND_WILD4),
                card(RED_HOLD_ID, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 5)
            )
        )
        e.setTopForTest(
            card(TOP_ID, PlayUno.COLOR_RED, PlayUno.KIND_NUM, 7),
            PlayUno.COLOR_RED
        )
        e.setTurnForTest(player)
        val lines = play(room, player, WILD4_ID, PlayUno.COLOR_GREEN)
        assertTrue(lines.any { it.contains("指定") }, "出牌日志应写明指定颜色：$lines")
        return assertNotNull(e.awaitingChallenger(), "+4 之后应有被罚者待表态")
    }

    /**
     * 把 `allOfflineSince` 推到 5 秒缓冲以前，逼心跳走「离线视为接受」分支。
     *
     * `PlayUno` 没为这个私有状态开 internal 门（狼人杀有 `forceOfflineGraceElapsed()`），
     * 而本批任务不允许顺手改生产代码 —— 反射是等价手段，与真实心跳共用同一个 `tickOwn`。
     * 缓冲时长优先从 `OFFLINE_GRACE_MS` 反射读取，读不到才退化成 AC-44 写死的 5000ms。
     */
    private fun forceOfflineGraceElapsed(room: Room) {
        val field = PlayUno::class.java.getDeclaredField("allOfflineSince")
        field.isAccessible = true
        field.setLong(engine(room), System.currentTimeMillis() - offlineGraceMs - 1)
    }

    private companion object {
        const val HOST = "h"
        const val GUEST = "g"

        /** 摆牌用的牌 id：不占用真实牌堆（0..107），免得与别人的手牌撞号。 */
        const val WILD4_ID = 800
        const val RED_HOLD_ID = 801
        const val TOP_ID = 900

        /** 离线缓冲时长；优先反射读取生产常量，读不到按 AC-44 的 5000ms 兜底。 */
        val offlineGraceMs: Long = runCatching {
            PlayUno::class.java.getDeclaredField("OFFLINE_GRACE_MS")
                .apply { isAccessible = true }
                .getLong(null)
        }.getOrDefault(5_000L)
    }
}
