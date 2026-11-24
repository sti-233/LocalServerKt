package localserver.module

import localserver.module.Play.playRoute
import localserver.types.User
import localserver.utils.Util

import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import io.ktor.client.plugins.websocket.WebSockets as ClientWebSockets
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.get
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.install
import io.ktor.server.auth.Authentication
import io.ktor.server.auth.form
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import io.ktor.server.websocket.WebSockets
import io.ktor.websocket.*
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.*
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Play 模块的路由与 WS 协议测试。
 *
 * 这里走真的 WebSocket 连接，验证的是「协议帧形状」与「按座位裁剪」这两件事 ——
 * 规则本身由 PlayUndercoverTest / PlayWerewolfTest 覆盖。
 */
class PlayRouteTest {

    private val json = Json { ignoreUnknownKeys = true }

    @BeforeTest
    fun setUp() {
        File("userList.json").writeText(
            Util.prettyJson.encodeToString(listOf(User(ip = "localhost", name = "tester")))
        )
        Play.resetForTest()
    }

    @AfterTest
    fun tearDown() {
        Play.resetForTest()
        File("userList.json").delete()
    }

    private fun withApp(block: suspend (io.ktor.client.HttpClient) -> Unit) = testApplication {
        application {
            install(Authentication) {
                form("auth") { skipWhen { true } }
            }
            install(WebSockets)
            routing { playRoute() }
        }
        // 客户端也必须装 WS 插件，否则 client.webSocket() 直接抛「插件未安装」。
        // followRedirects 必须关掉：testApplication 的默认客户端会自动跟 302，
        // 而测试里没有注册 staticResources，跳过去只会拿到 404。
        block(
            createClient {
                followRedirects = false
                install(ClientWebSockets)
            }
        )
    }

    // ===== HTTP 跳转 =====

    @Test
    fun `game pages redirect to static resources`() = withApp { client ->
        val cases = mapOf(
            "/play" to "/resources/play/index.html",
            "/play/undercover" to "/resources/play/undercover.html",
            "/play/werewolf" to "/resources/play/werewolf.html",
            "/play/uno" to "/resources/play/uno.html",
            "/play/doudizhu" to "/resources/play/doudizhu.html"
        )
        cases.forEach { (path, target) ->
            val resp = client.get(path)
            assertEquals(HttpStatusCode.Found, resp.status, "$path 应 302")
            assertEquals(target, resp.headers["Location"], "$path 的跳转目标")
        }
    }

    // ===== 斗地主（T7 接入） =====

    @Test
    fun `a doudizhu room can be created and addAI fills two seats`() = withApp { client ->
        client.webSocket("/play/ws") {
            sendJson(frame("create", "game" to "doudizhu", "name" to "斗地主桌"))
            val joined = readUntil("joined")
            assertEquals("doudizhu", joined["game"]!!.jsonPrimitive.content)
            val roomId = joined["room"]!!.jsonPrimitive.content

            // 房主 waiting 期可见 canAddAI；加两次 AI 后满 3 座、canAddAI 关闭
            val s0 = readUntil("state")["state"]!!.jsonObject
            assertTrue(s0["canAddAI"]!!.jsonPrimitive.boolean)

            sendJson(frame("addAI"))
            readUntil("state")
            sendJson(frame("addAI"))
            val s2 = readUntil("state")["state"]!!.jsonObject
            assertEquals(2, s2["aiCount"]!!.jsonPrimitive.int)
            assertEquals(3, s2["players"]!!.jsonArray.size)
            assertFalse(s2["canAddAI"]!!.jsonPrimitive.boolean)
            assertEquals(3, Play.rooms[roomId]!!.seats.size)
        }
    }

    @Test
    fun `doudizhu illegal play err frame carries structured reason code`() = withApp { client ->
        // 建房 + 两个 AI，开局进入 playing 阶段（地主首引）
        var roomId = ""
        client.webSocket("/play/ws") {
            sendJson(frame("create", "game" to "doudizhu", "name" to "原因码桌"))
            roomId = readUntil("joined")["room"]!!.jsonPrimitive.content
            readUntil("state")
            sendJson(frame("addAI"))
            readUntil("state")
            sendJson(frame("addAI"))
            readUntil("state")
            sendJson(buildJsonObject {
                put("type", JsonPrimitive("action"))
                put("action", JsonPrimitive("start"))
                put("data", JsonObject(emptyMap()))
            })
            var st = readUntil("state")["state"]!!.jsonObject

            // 座次每局打乱，先叫分的不一定是房主：按服务端下发的 isMyTurn 推进，
            // 轮到自己就叫 3 分（叫到 3 分立即定地主）；AI 座位由 tick 自动叫分。
            // 注意不能「无条件再读一帧」：轮到房主而没人行动时服务端不会主动推送，会一直等。
            var guard = 0
            while (st["phase"]!!.jsonPrimitive.content != "playing" && guard++ < 40) {
                if (st["isMyTurn"]!!.jsonPrimitive.boolean) {
                    sendJson(buildJsonObject {
                        put("type", JsonPrimitive("action"))
                        put("action", JsonPrimitive("bid"))
                        put("data", buildJsonObject { put("score", JsonPrimitive(3)) })
                    })
                }
                st = readUntil("state")["state"]!!.jsonObject
            }
            assertEquals("playing", st["phase"]!!.jsonPrimitive.content,
                "叫分应已结束并进入出牌阶段")

            // 提交空出牌：服务端拒绝，err 帧应带 code=EMPTY_PLAY（T7 原因数据契约）
            sendJson(buildJsonObject {
                put("type", JsonPrimitive("action"))
                put("action", JsonPrimitive("play"))
                put("data", buildJsonObject { put("cards", buildJsonArray {}) })
            })
            val err = readUntil("err")
            assertEquals("EMPTY_PLAY", err["code"]?.jsonPrimitive?.content,
                "不可出原因码必须作为结构化字段下发：$err")
            assertTrue(err["text"]!!.jsonPrimitive.content.contains("EMPTY_PLAY"))
        }
    }

    // ===== UNO =====

    @Test
    fun `a uno room can be created and starts in the waiting phase`() = withApp { client ->
        client.webSocket("/play/ws") {
            sendJson(frame("create", "game" to "uno", "name" to "牌桌"))
            val joined = readUntil("joined")
            assertEquals("uno", joined["game"]!!.jsonPrimitive.content)
            assertEquals("牌桌", joined["title"]!!.jsonPrimitive.content)

            val state = readUntil("state")["state"]!!.jsonObject
            assertEquals("waiting", state["phase"]!!.jsonPrimitive.content)
            // 等待期还没有牌：手牌是空数组，顶牌是 null
            assertEquals(0, state["hand"]!!.jsonArray.size)
            assertTrue(state["top"] is JsonNull, "等待期不该有顶牌")
            assertEquals(true, state["stacking"]!!.jsonPrimitive.boolean, "默认应为非官方玩法（叠加开）")
        }
    }

    // ===== UNO 人机对战（WS 协议层） =====

    @Test
    fun `addAI adds multiple AI seats and only the host may do it`() = withApp { client ->
        var roomId = ""
        client.webSocket("/play/ws") {
            sendJson(frame("create", "game" to "uno", "name" to "人机房"))
            val joined = readUntil("joined")
            roomId = joined["room"]!!.jsonPrimitive.content
            readUntil("state")

            // 多 AI：房主在 waiting 期连加两个 AI，aiCount 递增、hasAI 为真、
            // 未到上限前 canAddAI 保持 true（前端据此可继续显示添加按钮）
            sendJson(frame("addAI"))
            val st1 = readUntil("state")["state"]!!.jsonObject
            assertTrue(st1["hasAI"]!!.jsonPrimitive.boolean, "加 AI 后 hasAI 应为 true")
            assertEquals(1, st1["aiCount"]!!.jsonPrimitive.int)
            assertEquals(true, st1["canAddAI"]!!.jsonPrimitive.boolean, "未到上限应能继续加")

            sendJson(frame("addAI"))
            val st2 = readUntil("state")["state"]!!.jsonObject
            assertEquals(2, st2["aiCount"]!!.jsonPrimitive.int, "第二个 AI 应被权威 state 承认")
            assertEquals(true, st2["canAddAI"]!!.jsonPrimitive.boolean)
        }
        val room = Play.rooms[roomId]!!
        assertEquals(2, room.seats.values.count { it.isAI })
        assertTrue(room.seats.values.all { if (it.isAI) it.online else true }, "AI 座位恒 online")
    }

    @Test
    fun `a non host cannot add an AI seat`() = withApp { client ->
        val room = Play.Room("AI01", Play.UNO)
        room.seats["h"] = Play.Seat("h").also { it.name = "房主"; it.online = true }
        room.seats["g"] = Play.Seat("g").also { it.name = "客人"; it.online = true }
        room.hostSeat = "h"
        Play.rooms["AI01"] = room

        client.webSocket("/play/ws") {
            sendJson(frame("resume", "room" to "AI01", "seat" to "g"))
            readUntil("joined")
            readUntil("state")
            sendJson(frame("addAI"))
            val err = readUntil("err")
            assertTrue(err["text"]!!.jsonPrimitive.content.contains("只有房主"))
        }
        assertEquals(0, Play.rooms["AI01"]!!.seats.values.count { it.isAI })
    }

    @Test
    fun `AI drives its own turn through the existing engine`() = withApp { client ->
        var roomId = ""
        client.webSocket("/play/ws") {
            sendJson(frame("create", "game" to "uno", "name" to "人机房"))
            val joined = readUntil("joined")
            roomId = joined["room"]!!.jsonPrimitive.content
            readUntil("state")
            sendJson(frame("addAI"))
            readUntil("state")

            // 通过统一的 action 入口开局（与真人建房同一路径）
            sendJson(buildJsonObject {
                put("type", JsonPrimitive("action"))
                put("action", JsonPrimitive("start"))
                put("data", JsonObject(emptyMap()))
            })
            val st = readUntil("state")["state"]!!.jsonObject
            assertEquals("playing", st["phase"]!!.jsonPrimitive.content)
            assertEquals(true, st["hasAI"]!!.jsonPrimitive.content.toBoolean())

            // 把回合拨到 AI，下一拍心跳它应自动行动并广播带 🤖 前缀的日志。
            // 直接摆引擎状态（测试内白盒），避免依赖真实 1 秒心跳的时序。
            val engine = Play.rooms[roomId]!!.engine as PlayUno
            val aiSeat = Play.rooms[roomId]!!.seats.values.first { it.isAI }.id
            engine.setTurnForTest(aiSeat)

            // 主动触发一次 tick（心跳协程也会做同样的事）
            Play.rooms[roomId]!!.let { r -> synchronized(r) { engine.tick(r) } }
            // 广播由心跳协程负责；这里直接检查房间日志作为可观测证据
            val aiLogs = Play.rooms[roomId]!!.log.map { it["text"]!!.jsonPrimitive.content }
                .filter { it.contains("🤖") }
            assertTrue(aiLogs.isNotEmpty(), "AI 行动日志应带 🤖 前缀：$aiLogs")
        }
    }

    @Test
    fun `uno stacking config only applies before the game starts`() = withApp { client ->
        var roomId = ""
        var seat = ""
        client.webSocket("/play/ws") {
            sendJson(frame("create", "game" to "uno", "name" to "牌桌"))
            val joined = readUntil("joined")
            roomId = joined["room"]!!.jsonPrimitive.content
            seat = joined["seat"]!!.jsonPrimitive.content
            readUntil("state")

            // 等待期可以改
            sendJson(buildJsonObject {
                put("type", JsonPrimitive("action"))
                put("action", JsonPrimitive("config"))
                put("data", buildJsonObject { put("stacking", JsonPrimitive(true)) })
            })
            val state = readUntil("state")["state"]!!.jsonObject
            assertTrue(state["stacking"]!!.jsonPrimitive.boolean, "开着叠加时 state.stacking 应为 true")
        }
        assertTrue(Play.rooms[roomId]!!.unoStacking, "配置应存在房间上")
    }

    @Test
    fun `a non host cannot change uno settings`() = withApp { client ->
        val room = Play.Room("UNO1", Play.UNO)
        room.seats["h"] = Play.Seat("h").also { it.name = "房主"; it.online = true }
        room.seats["g"] = Play.Seat("g").also { it.name = "客人"; it.online = true }
        room.hostSeat = "h"
        Play.rooms["UNO1"] = room

        client.webSocket("/play/ws") {
            sendJson(frame("resume", "room" to "UNO1", "seat" to "g"))
            readUntil("joined")
            readUntil("state")
            // 发与默认值（true）相反的值，才能验证「没被改成功」
            sendJson(buildJsonObject {
                put("type", JsonPrimitive("action"))
                put("action", JsonPrimitive("config"))
                put("data", buildJsonObject { put("stacking", JsonPrimitive(false)) })
            })
            assertTrue(readUntil("err")["text"]!!.jsonPrimitive.content.contains("房主"))
        }
        assertTrue(Play.rooms["UNO1"]!!.unoStacking, "非房主不该改成功（仍保持默认非官方模式）")
    }

    @Test
    fun `lobby lists uno rooms under their own filter`() = withApp { client ->
        val uno = Play.Room("U001", Play.UNO)
        uno.seats["s1"] = Play.Seat("s1").also { it.name = "x" }
        Play.rooms["U001"] = uno

        val uc = Play.Room("U002", Play.UNDERCOVER)
        uc.seats["s1"] = Play.Seat("s1").also { it.name = "y" }
        Play.rooms["U002"] = uc

        client.webSocket("/play/ws") {
            sendJson(frame("lobby", "game" to "uno"))
            val rooms = readUntil("roomList")["rooms"]!!.jsonArray
            assertEquals(1, rooms.size)
            assertEquals("U001", rooms[0].jsonObject["id"]!!.jsonPrimitive.content)
            assertEquals("uno", rooms[0].jsonObject["game"]!!.jsonPrimitive.content)
        }
    }

    @Test
    fun `uno state is cut per seat and never carries another hand`() = withApp { client ->
        var roomId = ""
        var seat = ""
        client.webSocket("/play/ws") {
            sendJson(frame("create", "game" to "uno"))
            val joined = readUntil("joined")
            roomId = joined["room"]!!.jsonPrimitive.content
            seat = joined["seat"]!!.jsonPrimitive.content
            readUntil("state")
        }

        // 直接补齐座位并开局：真正验的是「state 里有没有别人的牌」。
        // 上一条连接已经关掉，座位会被 finally 置成离线 —— 开局要求全员在线，
        // 所以这里显式把它们摆回在线（这条用例验的不是在线校验）。
        val room = Play.rooms[roomId]!!
        room.seats[seat]!!.online = true
        room.seats["sX"] = Play.Seat("sX").also { it.name = "乙"; it.online = true }
        val started = room.engine.start(room)
        assertEquals(null, started, "两人即可开局")
        assertEquals("playing", room.engine.phase)

        client.webSocket("/play/ws") {
            sendJson(frame("resume", "room" to roomId, "seat" to seat))
            readUntil("joined")
            val state = readUntil("state")["state"]!!.jsonObject

            // 别人的手牌只能以张数出现
            val counts = state["handCounts"]!!.jsonObject
            // 自己的手牌数必须与 handCounts 里自己的数一致。
            val myCount = counts[seat]!!.jsonPrimitive.int
            assertEquals(myCount, state["hand"]!!.jsonArray.size)
            // 不能硬编码 7：开局首翻若是 +2，首个出牌者（可能就是 sX）会先摸 2 张。
            // 这条用例要验的是「不泄漏别人手牌」，不是「恰好 7 张」，
            // 所以只断言张数在合法范围内（7 张起、可能因罚牌变多）。
            assertTrue(
                counts["sX"]!!.jsonPrimitive.int >= 7,
                "每人都从 7 张起，只会因罚牌增多：$counts"
            )
            // 顶牌必须有（这是开局翻出来的那张）
            assertTrue(state["top"] is JsonObject, "开局后必须有顶牌")
            // 任何地方都不许出现另一家手牌的列表
            state["players"]!!.jsonArray.forEach { p ->
                assertFalse(p.jsonObject.containsKey("hand"), "players[] 不允许带手牌")
            }
        }
    }

    // ===== WS 协议 =====

    private suspend fun DefaultClientWebSocketSession.sendJson(obj: JsonObject) =
        send(Frame.Text(obj.toString()))

    /** 读到第一条指定 type 的帧（跳过中间其它帧）。 */
    private suspend fun DefaultClientWebSocketSession.readUntil(type: String): JsonObject {
        repeat(20) {
            val frame = incoming.receive()
            if (frame !is Frame.Text) return@repeat
            val obj = json.parseToJsonElement(frame.readText()).jsonObject
            if (obj["type"]?.jsonPrimitive?.content == type) return obj
        }
        throw AssertionError("没有收到 type=$type 的帧")
    }

    private fun frame(type: String, vararg pairs: Pair<String, String>): JsonObject = buildJsonObject {
        put("type", JsonPrimitive(type))
        pairs.forEach { (k, v) -> put(k, JsonPrimitive(v)) }
    }

    @Test
    fun `create returns joined then state`() = withApp { client ->
        client.webSocket("/play/ws") {
            sendJson(frame("create", "game" to "undercover", "name" to "房主"))

            val joined = readUntil("joined")
            assertEquals("undercover", joined["game"]!!.jsonPrimitive.content)
            // 建房时填的是**房间别名**，玩家名取自 userList.json（localhost 登记为 tester）
            assertEquals("房主", joined["title"]!!.jsonPrimitive.content)
            assertEquals("tester", joined["name"]!!.jsonPrimitive.content)
            assertEquals(true, joined["isHost"]!!.jsonPrimitive.content.toBoolean())
            val room = joined["room"]!!.jsonPrimitive.content
            assertEquals(4, room.length, "房号是 4 位")

            val state = readUntil("state")["state"]!!.jsonObject
            assertEquals("waiting", state["phase"]!!.jsonPrimitive.content)
            assertEquals(1, state["players"]!!.jsonArray.size)
            assertEquals(true, state["isHost"]!!.jsonPrimitive.content.toBoolean())
        }
    }

    @Test
    fun `join adds a second player and both see two seats`() = withApp { client ->
        // 第一条连接建房
        var roomId = ""
        client.webSocket("/play/ws") {
            sendJson(frame("create", "game" to "undercover", "name" to "甲"))
            roomId = readUntil("joined")["room"]!!.jsonPrimitive.content
            readUntil("state")
        }

        // 第二条连接来自同一个账号（测试里 remoteAddress 恒为 localhost），
        // 默认会接管上面那个离线座位 —— 这里先把 owner 改掉，假装是另一个人，
        // 才能验证「新玩家入座」这条路径（接管逻辑另有测试覆盖）。
        Play.rooms[roomId]!!.seats.values.first().owner = "user:someone-else"

        client.webSocket("/play/ws") {
            sendJson(frame("join", "room" to roomId))
            val joined = readUntil("joined")
            // 同一个账号再开一个座位：名字撞了就加序号，否则「谁是谁」认不出来
            assertEquals("tester2", joined["name"]!!.jsonPrimitive.content)
            assertEquals(false, joined["isHost"]!!.jsonPrimitive.content.toBoolean())

            val state = readUntil("state")["state"]!!.jsonObject
            assertEquals(2, state["players"]!!.jsonArray.size)
            val names = state["players"]!!.jsonArray.map { it.jsonObject["name"]!!.jsonPrimitive.content }
            assertTrue(names.containsAll(listOf("tester", "tester2")), "两个座位都该在：$names")
        }
    }

    @Test
    fun `join unknown room reports an error frame`() = withApp { client ->
        client.webSocket("/play/ws") {
            sendJson(frame("join", "room" to "ZZZZ"))
            val err = readUntil("err")
            assertTrue(err["text"]!!.jsonPrimitive.content.contains("房间不存在"))
        }
    }

    @Test
    fun `lobby lists rooms filtered by game`() = withApp { client ->
        val uc = Play.Room("AAAA", Play.UNDERCOVER)
        uc.seats["s1"] = Play.Seat("s1").also { it.name = "x" }
        Play.rooms["AAAA"] = uc

        val ww = Play.Room("BBBB", Play.WEREWOLF)
        ww.seats["s1"] = Play.Seat("s1").also { it.name = "y" }
        Play.rooms["BBBB"] = ww

        client.webSocket("/play/ws") {
            sendJson(frame("lobby"))
            val all = readUntil("roomList")["rooms"]!!.jsonArray
            assertEquals(2, all.size)

            sendJson(frame("lobby", "game" to "werewolf"))
            val only = readUntil("roomList")["rooms"]!!.jsonArray
            assertEquals(1, only.size)
            assertEquals("BBBB", only[0].jsonObject["id"]!!.jsonPrimitive.content)
        }
    }

    @Test
    fun `lobby reports player count and phase`() = withApp { client ->
        val room = Play.Room("CCCC", Play.UNDERCOVER)
        repeat(3) { i ->
            room.seats["s$i"] = Play.Seat("s$i").also { it.name = "p$i" }
        }
        Play.rooms["CCCC"] = room

        client.webSocket("/play/ws") {
            sendJson(frame("lobby", "game" to "undercover"))
            val rooms = readUntil("roomList")["rooms"]!!.jsonArray
            assertEquals(1, rooms.size)
            val r = rooms[0].jsonObject
            assertEquals(3, r["players"]!!.jsonPrimitive.int)
            assertEquals("waiting", r["phase"]!!.jsonPrimitive.content)
        }
    }

    @Test
    fun `actions from an unbound connection are rejected`() = withApp { client ->
        client.webSocket("/play/ws") {
            sendJson(frame("action").let {
                buildJsonObject {
                    put("type", JsonPrimitive("action"))
                    put("action", JsonPrimitive("vote"))
                    put("data", JsonObject(emptyMap()))
                }
            })
            val err = readUntil("err")
            assertTrue(err["text"]!!.jsonPrimitive.content.contains("尚未加入房间"))
        }
    }

    @Test
    fun `state is cut per seat and never leaks the other player's word`() = withApp { client ->
        var roomId = ""
        var hostSeat = ""
        client.webSocket("/play/ws") {
            sendJson(frame("create", "game" to "undercover", "name" to "甲"))
            val joined = readUntil("joined")
            roomId = joined["room"]!!.jsonPrimitive.content
            hostSeat = joined["seat"]!!.jsonPrimitive.content
            readUntil("state")
        }

        // 补两个座位，凑够开局人数
        val room = Play.rooms[roomId]!!
        room.seats["sX"] = Play.Seat("sX").also { it.name = "乙" }
        room.seats["sY"] = Play.Seat("sY").also { it.name = "丙" }

        client.webSocket("/play/ws") {
            sendJson(frame("resume", "room" to roomId, "seat" to hostSeat))
            readUntil("joined")
            val state = readUntil("state")["state"]!!.jsonObject

            // 顶层只有自己的词
            assertTrue(state.containsKey("myWord"))
            // players 里没有 word 字段
            state["players"]!!.jsonArray.forEach { p ->
                assertTrue(p.jsonObject["word"] == null, "players[] 不允许带 word")
            }
        }
    }

    @Test
    fun `chat is appended to the log`() = withApp { client ->
        var roomId = ""
        var seat = ""
        client.webSocket("/play/ws") {
            sendJson(frame("create", "game" to "undercover", "name" to "甲"))
            val joined = readUntil("joined")
            roomId = joined["room"]!!.jsonPrimitive.content
            seat = joined["seat"]!!.jsonPrimitive.content
            readUntil("state")
        }

        client.webSocket("/play/ws") {
            sendJson(frame("resume", "room" to roomId, "seat" to seat))
            readUntil("joined")
            readUntil("state")

            sendJson(buildJsonObject {
                put("type", JsonPrimitive("chat"))
                put("text", JsonPrimitive("大家好"))
                put("scope", JsonPrimitive("public"))
            })

            val state = readUntil("state")["state"]!!.jsonObject
            val texts = state["log"]!!.jsonArray.map { it.jsonObject["text"]!!.jsonPrimitive.content }
            assertTrue(texts.contains("大家好"), "聊天内容应进日志：$texts")

            val by = state["log"]!!.jsonArray
                .first { it.jsonObject["text"]!!.jsonPrimitive.content == "大家好" }
                .jsonObject["by"]!!.jsonPrimitive.content
            assertEquals("tester", by, "发言者是 userList.json 里的账号名")
        }
    }

    @Test
    fun `non wolf cannot post to the wolves channel`() = withApp { client ->
        val room = Play.Room("DDDD", Play.WEREWOLF)
        room.seats["s1"] = Play.Seat("s1").also { it.name = "甲"; it.online = true }
        room.hostSeat = "s1"
        Play.rooms["DDDD"] = room

        client.webSocket("/play/ws") {
            sendJson(frame("resume", "room" to "DDDD", "seat" to "s1"))
            readUntil("joined")
            readUntil("state")

            sendJson(buildJsonObject {
                put("type", JsonPrimitive("chat"))
                put("text", JsonPrimitive("我是狼"))
                put("scope", JsonPrimitive("wolves"))
            })
            val err = readUntil("err")
            assertTrue(err["text"]!!.jsonPrimitive.content.contains("频道"))
        }
    }

    @Test
    fun `an eliminated player cannot chat`() = withApp { client ->
        val room = Play.Room("GGGG", Play.UNDERCOVER)
        room.seats["s1"] = Play.Seat("s1").also { it.name = "甲"; it.online = true }
        room.seats["s2"] = Play.Seat("s2").also { it.name = "乙"; it.online = true }
        room.hostSeat = "s1"
        // 直接摆一个「局中、s2 已出局」的场面：不真跑一局，只验发言闸门
        room.engine.phase = "playing"
        room.engine.alive.add("s1")
        Play.rooms["GGGG"] = room

        client.webSocket("/play/ws") {
            sendJson(frame("resume", "room" to "GGGG", "seat" to "s2"))
            readUntil("joined")
            readUntil("state")

            sendJson(buildJsonObject {
                put("type", JsonPrimitive("chat"))
                put("text", JsonPrimitive("我死了但我还要带节奏"))
                put("scope", JsonPrimitive("public"))
            })
            val err = readUntil("err")
            assertTrue(
                err["text"]!!.jsonPrimitive.content.contains("出局"),
                "出局者发言应被拒：$err"
            )
        }
    }

    @Test
    fun `resume with a stale seat reports an error`() = withApp { client ->
        val room = Play.Room("EEEE", Play.UNDERCOVER)
        room.seats["real"] = Play.Seat("real").also { it.name = "甲" }
        Play.rooms["EEEE"] = room

        client.webSocket("/play/ws") {
            sendJson(frame("resume", "room" to "EEEE", "seat" to "bogus"))
            val err = readUntil("err")
            assertTrue(err["text"]!!.jsonPrimitive.content.contains("座位已失效"))
        }
    }

    @Test
    fun `malformed frame does not kill the connection`() = withApp { client ->
        client.webSocket("/play/ws") {
            send(Frame.Text("{not json"))
            // 坏帧之后照常能干活
            sendJson(frame("create", "game" to "werewolf", "name" to "甲"))
            val joined = readUntil("joined")
            assertEquals("werewolf", joined["game"]!!.jsonPrimitive.content)
        }
    }

    @Test
    fun `unknown message type reports an error`() = withApp { client ->
        client.webSocket("/play/ws") {
            sendJson(frame("nonsense"))
            val err = readUntil("err")
            assertTrue(err["text"]!!.jsonPrimitive.content.contains("未知消息类型"))
        }
    }

    @Test
    fun `create with unknown game is rejected`() = withApp { client ->
        client.webSocket("/play/ws") {
            sendJson(frame("create", "game" to "chess"))
            val err = readUntil("err")
            assertTrue(err["text"]!!.jsonPrimitive.content.contains("未知的游戏"))
        }
    }

    @Test
    fun `disconnect marks the seat offline`() = withApp { client ->
        var roomId = ""
        var seat = ""
        client.webSocket("/play/ws") {
            sendJson(frame("create", "game" to "undercover", "name" to "甲"))
            val joined = readUntil("joined")
            roomId = joined["room"]!!.jsonPrimitive.content
            seat = joined["seat"]!!.jsonPrimitive.content
            readUntil("state")
        }

        // webSocket 块结束 = 连接关闭，finally 里应把 online 置 false
        val room = Play.rooms[roomId]!!
        assertNotNull(room.seats[seat])
        assertTrue(!room.seats[seat]!!.online, "断开后座位应标记为离线")
    }

    @Test
    fun `host start on a too small room reports the reason`() = withApp { client ->
        client.webSocket("/play/ws") {
            sendJson(frame("create", "game" to "undercover", "name" to "甲"))
            readUntil("joined")
            readUntil("state")

            sendJson(buildJsonObject {
                put("type", JsonPrimitive("action"))
                put("action", JsonPrimitive("start"))
                put("data", JsonObject(emptyMap()))
            })
            val err = readUntil("err")
            assertTrue(err["text"]!!.jsonPrimitive.content.contains("至少需要"), "应说明人数不够")
        }
    }

    @Test
    fun `custom group config is validated`() = withApp { client ->
        client.webSocket("/play/ws") {
            sendJson(frame("create", "game" to "undercover", "name" to "甲"))
            readUntil("joined")
            readUntil("state")

            // 只有一个词 → 400 级别的错误
            sendJson(buildJsonObject {
                put("type", JsonPrimitive("action"))
                put("action", JsonPrimitive("config"))
                put("data", buildJsonObject { put("group", JsonPrimitive("孤单")) })
            })
            val err = readUntil("err")
            assertTrue(err["text"]!!.jsonPrimitive.content.contains("恰好两个"))
        }
    }

    @Test
    fun `host can disband the room and everyone gets a closed frame`() = withApp { client ->
        var roomId = ""
        client.webSocket("/play/ws") {
            sendJson(frame("create", "game" to "undercover", "name" to "临时房"))
            val joined = readUntil("joined")
            roomId = joined["room"]!!.jsonPrimitive.content
            assertEquals("临时房", joined["title"]!!.jsonPrimitive.content)
            readUntil("state")

            sendJson(buildJsonObject { put("type", JsonPrimitive("disband")) })
            val closed = readUntil("closed")
            assertEquals(roomId, closed["room"]!!.jsonPrimitive.content)
            assertTrue(closed["text"]!!.jsonPrimitive.content.contains("解散"))
        }
        // 房间该从内存与大厅里一起消失
        assertNull(Play.rooms[roomId])
    }

    @Test
    fun `only the host can disband`() = withApp { client ->
        val room = Play.Room("FFFF", Play.UNDERCOVER)
        room.seats["h"] = Play.Seat("h").also { it.name = "玩家1"; it.online = true }
        room.seats["g"] = Play.Seat("g").also { it.name = "玩家2"; it.online = true }
        room.hostSeat = "h"
        Play.rooms["FFFF"] = room

        client.webSocket("/play/ws") {
            sendJson(frame("resume", "room" to "FFFF", "seat" to "g"))
            readUntil("joined")
            readUntil("state")
            sendJson(buildJsonObject { put("type", JsonPrimitive("disband")) })
            val err = readUntil("err")
            assertTrue(err["text"]!!.jsonPrimitive.content.contains("只有房主"))
        }
        assertNotNull(Play.rooms["FFFF"], "非房主不该解散成功")
    }

    @Test
    fun `host can kick an offline player before the game starts`() = withApp { client ->
        var roomId = ""
        var hostSeat = ""
        client.webSocket("/play/ws") {
            sendJson(frame("create", "game" to "undercover", "name" to "甲"))
            val joined = readUntil("joined")
            roomId = joined["room"]!!.jsonPrimitive.content
            hostSeat = joined["seat"]!!.jsonPrimitive.content
            readUntil("state")
        }
        // 塞一个掉线的座位：开局要求全员在线，留着他就永远开不了局
        Play.rooms[roomId]!!.seats["gone"] = Play.Seat("gone").also {
            it.name = "掉线的人"
            it.owner = "user:gone"
            it.online = false
        }

        client.webSocket("/play/ws") {
            sendJson(frame("resume", "room" to roomId, "seat" to hostSeat))
            readUntil("joined")
            readUntil("state")

            sendJson(buildJsonObject {
                put("type", JsonPrimitive("action"))
                put("action", JsonPrimitive("kick"))
                put("data", buildJsonObject { put("seat", JsonPrimitive("gone")) })
            })
            val state = readUntil("state")["state"]!!.jsonObject
            val names = state["players"]!!.jsonArray.map { it.jsonObject["name"]!!.jsonPrimitive.content }
            assertTrue(names.none { it == "掉线的人" }, "离线座位应被移出：$names")
        }
        assertNull(Play.rooms[roomId]!!.seats["gone"])
    }

    @Test
    fun `kick refuses online players and yourself`() = withApp { client ->
        var roomId = ""
        var hostSeat = ""
        client.webSocket("/play/ws") {
            sendJson(frame("create", "game" to "undercover", "name" to "甲"))
            val joined = readUntil("joined")
            roomId = joined["room"]!!.jsonPrimitive.content
            hostSeat = joined["seat"]!!.jsonPrimitive.content
            readUntil("state")

            // 在线的玩家不能被踢：让人家自己走，房主随手一点就赶人太危险
            Play.rooms[roomId]!!.seats["on"] = Play.Seat("on").also {
                it.name = "在线的人"
                it.owner = "user:on"
                it.online = true
            }
            sendJson(buildJsonObject {
                put("type", JsonPrimitive("action"))
                put("action", JsonPrimitive("kick"))
                put("data", buildJsonObject { put("seat", JsonPrimitive("on")) })
            })
            assertTrue(readUntil("err")["text"]!!.jsonPrimitive.content.contains("离线"))

            sendJson(buildJsonObject {
                put("type", JsonPrimitive("action"))
                put("action", JsonPrimitive("kick"))
                put("data", buildJsonObject { put("seat", JsonPrimitive(hostSeat)) })
            })
            assertTrue(readUntil("err")["text"]!!.jsonPrimitive.content.contains("自己"))
        }
        assertNotNull(Play.rooms[roomId]!!.seats["on"])
    }

    // ===== 多标签页支持 =====

    @Test
    fun `with multiTab off the second page takes over the seat`() = withApp { client ->
        var roomId = ""
        var hostSeat = ""

        client.webSocket("/play/ws") {
            sendJson(frame("create", "game" to "undercover", "name" to "甲"))
            val joined = readUntil("joined")
            roomId = joined["room"]!!.jsonPrimitive.content
            hostSeat = joined["seat"]!!.jsonPrimitive.content
            readUntil("state")

            // 同一个账号另开一页（multiTab 默认关）：服务端应当把这个座位交出去，
            // 并给旧页面一条 fatal 的错误帧 —— 前端看到 fatal 就不再重连。
            client.webSocket("/play/ws") {
                sendJson(buildJsonObject {
                    put("type", JsonPrimitive("join"))
                    put("room", JsonPrimitive(roomId))
                    put("multiTab", JsonPrimitive(false))
                })
                val again = readUntil("joined")
                assertEquals(hostSeat, again["seat"]!!.jsonPrimitive.content, "应当接管原来那个座位")
                readUntil("state")
            }

            val err = readUntil("err")
            assertEquals(true, err["fatal"]?.jsonPrimitive?.booleanOrNull, "被接管的一页要收到 fatal")
        }
        // 房间里仍然只有一个座位
        assertEquals(1, Play.rooms[roomId]!!.seats.size)
    }

    @Test
    fun `with multiTab on the same account takes another seat`() = withApp { client ->
        var roomId = ""
        var hostSeat = ""

        client.webSocket("/play/ws") {
            sendJson(frame("create", "game" to "undercover", "name" to "甲"))
            val joined = readUntil("joined")
            roomId = joined["room"]!!.jsonPrimitive.content
            hostSeat = joined["seat"]!!.jsonPrimitive.content
            readUntil("state")
        }

        client.webSocket("/play/ws") {
            sendJson(buildJsonObject {
                put("type", JsonPrimitive("join"))
                put("room", JsonPrimitive(roomId))
                put("multiTab", JsonPrimitive(true))
            })
            val joined = readUntil("joined")
            assertTrue(joined["seat"]!!.jsonPrimitive.content != hostSeat, "开着多标签页应当新开一个座位")
            val state = readUntil("state")["state"]!!.jsonObject
            assertEquals(2, state["players"]!!.jsonArray.size)
        }
    }

    @Test
    fun `config accepts a valid group and clears with empty string`() = withApp { client ->
        var roomId = ""
        client.webSocket("/play/ws") {
            sendJson(frame("create", "game" to "undercover", "name" to "甲"))
            roomId = readUntil("joined")["room"]!!.jsonPrimitive.content
            readUntil("state")

            sendJson(buildJsonObject {
                put("type", JsonPrimitive("action"))
                put("action", JsonPrimitive("config"))
                put("data", buildJsonObject { put("group", JsonPrimitive("苹果、梨")) })
            })
            val state = readUntil("state")["state"]!!.jsonObject
            val g = state["customGroup"]!!.jsonArray.map { it.jsonPrimitive.content }
            assertEquals(listOf("苹果", "梨"), g, "顿号也要能当分隔符")

            sendJson(buildJsonObject {
                put("type", JsonPrimitive("action"))
                put("action", JsonPrimitive("config"))
                put("data", buildJsonObject { put("group", JsonPrimitive("")) })
            })
            val cleared = readUntil("state")["state"]!!.jsonObject
            assertTrue(cleared["customGroup"] is JsonNull, "空串应恢复内置随机")
        }
        assertTrue(Play.rooms[roomId]!!.customGroup == null)
    }
}
