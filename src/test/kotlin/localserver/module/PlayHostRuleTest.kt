package localserver.module

import localserver.game.Room
import localserver.game.Seat
import localserver.module.Play.playRoute
import localserver.types.User
import localserver.utils.Util

import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import io.ktor.client.plugins.websocket.WebSockets as ClientWebSockets
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.server.application.install
import io.ktor.server.auth.Authentication
import io.ktor.server.auth.form
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import io.ktor.server.websocket.WebSockets
import io.ktor.websocket.*
import kotlinx.serialization.json.*
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 两条房主相关的规则：
 *
 * 1. **房主可以移出 AI**。AI 座位恒 `online=true`（它得天然通过「开局全员在线」
 *    的校验），所以「只能移出离线玩家」那条判据会把 AI 永远挡在外面 ——
 *    加错一个 AI 就只能解散整间房重来。
 * 2. **一个人同时只能当一间房的房主**。已经在当房主时再建房间，服务端先回一条
 *    `code:"HOSTING"` 的拒绝（带上旧房号），前端问过用户之后才带 `disband:true`
 *    再来一次。服务端不自己替用户拆房 —— 那会把一屋子人静默踢回大厅。
 */
class PlayHostRuleTest {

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
        block(
            createClient {
                followRedirects = false
                install(ClientWebSockets)
            }
        )
    }

    // ===== 移出 AI =====

    @Test
    fun `the host can kick an ai seat`() = withApp { client ->
        var roomId = ""
        client.webSocket("/play/ws") {
            sendJson(frame("create", "game" to "uno", "name" to "人机房"))
            roomId = readUntil("joined")["room"]!!.jsonPrimitive.content
            readUntil("state")

            sendJson(frame("addAI"))
            val withAi = readUntil("state")["state"]!!.jsonObject
            assertEquals(1, withAi["aiCount"]!!.jsonPrimitive.int)
            // players[] 带上 ai 标记：前端靠它显示「机器人」并给房主一个移出按钮
            val aiSeat = withAi["players"]!!.jsonArray
                .map { it.jsonObject }
                .first { it["ai"]!!.jsonPrimitive.boolean }
            val aiId = aiSeat["id"]!!.jsonPrimitive.content
            assertTrue(aiSeat["online"]!!.jsonPrimitive.boolean, "AI 座位恒在线")

            sendJson(action("kick", buildJsonObject { put("seat", JsonPrimitive(aiId)) }))
            val after = readUntil("state")["state"]!!.jsonObject
            assertEquals(0, after["aiCount"]!!.jsonPrimitive.int, "AI 应被移出")
            assertEquals(1, after["players"]!!.jsonArray.size)
        }
        assertEquals(0, Play.rooms[roomId]!!.seats.values.count { it.isAI })
    }

    @Test
    fun `kicking an online human is still refused`() = withApp { client ->
        var roomId = ""
        client.webSocket("/play/ws") {
            sendJson(frame("create", "game" to "undercover", "name" to "甲"))
            roomId = readUntil("joined")["room"]!!.jsonPrimitive.content
            readUntil("state")

            // 一个在线的真人座位：放开 AI 之后不能连活人也一起放开
            Play.rooms[roomId]!!.seats["human"] = Seat("human").also {
                it.name = "活人"
                it.owner = "user:human"
                it.online = true
            }
            sendJson(action("kick", buildJsonObject { put("seat", JsonPrimitive("human")) }))
            val err = readUntil("err")
            assertTrue(err["text"]!!.jsonPrimitive.content.contains("离线"), "在线真人仍不许踢：$err")
        }
        assertNotNull(Play.rooms[roomId]!!.seats["human"])
    }

    @Test
    fun `kicking an ai is still refused after the game starts`() = withApp { client ->
        var roomId = ""
        client.webSocket("/play/ws") {
            sendJson(frame("create", "game" to "doudizhu", "name" to "斗地主桌"))
            roomId = readUntil("joined")["room"]!!.jsonPrimitive.content
            readUntil("state")
            sendJson(frame("addAI"))
            readUntil("state")
            sendJson(frame("addAI"))
            readUntil("state")
            sendJson(action("start", JsonObject(emptyMap())))
            readUntil("state")

            val aiId = Play.rooms[roomId]!!.seats.values.first { it.isAI }.id
            sendJson(action("kick", buildJsonObject { put("seat", JsonPrimitive(aiId)) }))
            val err = readUntil("err")
            assertTrue(err["text"]!!.jsonPrimitive.content.contains("开始"), "对局中不许踢：$err")
        }
        assertEquals(2, Play.rooms[roomId]!!.seats.values.count { it.isAI })
    }

    // ===== 一个人只能当一间房的房主 =====

    @Test
    fun `creating a second room is refused while still hosting one`() = withApp { client ->
        var firstRoom = ""
        client.webSocket("/play/ws") {
            sendJson(frame("create", "game" to "undercover", "name" to "旧房"))
            firstRoom = readUntil("joined")["room"]!!.jsonPrimitive.content
            readUntil("state")

            sendJson(frame("create", "game" to "uno", "name" to "新房"))
            val err = readUntil("err")
            assertEquals("HOSTING", err["code"]?.jsonPrimitive?.content, "应当给出结构化原因码：$err")
            // 带上旧房号与别名，前端才能把确认框写清楚
            assertEquals(firstRoom, err["room"]!!.jsonPrimitive.content)
            assertEquals("旧房", err["title"]!!.jsonPrimitive.content)
        }
        // 旧房还在，也没多出第二间房
        assertNotNull(Play.rooms[firstRoom])
        assertEquals(1, Play.rooms.size)
    }

    @Test
    fun `confirming the prompt disbands the old room and creates the new one`() =
        withApp { client ->
            var firstRoom = ""
            var lastRoom = ""
            client.webSocket("/play/ws") {
                sendJson(frame("create", "game" to "undercover", "name" to "旧房"))
                firstRoom = readUntil("joined")["room"]!!.jsonPrimitive.content
                readUntil("state")

                sendJson(frame("create", "game" to "uno", "name" to "新房"))
                readUntil("err")   // 先被 HOSTING 拦一次

                // 用户点了「确定」：带 disband=true 重发
                sendJson(buildJsonObject {
                    put("type", JsonPrimitive("create"))
                    put("game", JsonPrimitive("uno"))
                    put("name", JsonPrimitive("新房"))
                    put("disband", JsonPrimitive(true))
                })
                val joined = readUntil("joined")
                assertEquals("uno", joined["game"]!!.jsonPrimitive.content)
                assertEquals("新房", joined["title"]!!.jsonPrimitive.content)
                lastRoom = joined["room"]!!.jsonPrimitive.content
                readUntil("state")
            }
            assertNull(Play.rooms[firstRoom], "确认后旧房应当被解散")
            assertNotNull(Play.rooms[lastRoom])
            assertEquals(1, Play.rooms.size)
        }

    @Test
    fun `restarting keeps the host connection alive and clears the old room`() = withApp { client ->
        var firstRoom = ""
        client.webSocket("/play/ws") {
            sendJson(frame("create", "game" to "undercover", "name" to "旧房"))
            firstRoom = readUntil("joined")["room"]!!.jsonPrimitive.content
            readUntil("state")
        }
        // 上一条连接已关闭（座位转离线）。补一位在线的真人，模拟"房里还有人"
        Play.rooms[firstRoom]!!.seats["guest"] = Seat("guest").also {
            it.name = "客人"
            it.owner = "user:guest"
            it.online = true
        }

        client.webSocket("/play/ws") {
            sendJson(frame("resume", "room" to firstRoom, "seat" to Play.rooms[firstRoom]!!.hostSeat))
            readUntil("joined")
            readUntil("state")

            sendJson(buildJsonObject {
                put("type", JsonPrimitive("create"))
                put("game", JsonPrimitive("uno"))
                put("name", JsonPrimitive("新房"))
                put("disband", JsonPrimitive(true))
            })
            // 旧房被拆掉，新房建起来 —— 而且这台连接本身还能收到新房的帧。
            // 这是回归重点：closeRoom 若把房主自己的出站队列也关掉，
            // joined/state 一封都发不出来，房主会停在一个什么都不动的页面上。
            val joined = readUntil("joined")
            assertEquals("uno", joined["game"]!!.jsonPrimitive.content)
            val newRoom = joined["room"]!!.jsonPrimitive.content
            val state = readUntil("state")["state"]!!.jsonObject
            assertEquals(newRoom, state["room"]!!.jsonPrimitive.content)
            assertEquals("waiting", state["phase"]!!.jsonPrimitive.content)
        }
        assertNull(Play.rooms[firstRoom], "旧房应当被解散")
        assertEquals(1, Play.rooms.size)
    }

    @Test
    fun `a plain join does not trip the hosting rule`() = withApp { client ->
        // 这条规则只管「建房间」：当着房主去加入别人的房间是正常行为 ——
        // 但**要问过用户**，且不能把旧房白白拆掉。旧房还在时这里应当被拦一次。
        // （真正放行的那条见下面的 confirming 用例。）
        val other = Room("G001", Play.UNO)
        other.seats["g"] = Seat("g").also {
            it.name = "别人"
            it.owner = "user:other"
            it.online = true
        }
        other.hostSeat = "g"
        Play.rooms["G001"] = other

        var firstRoom = ""
        client.webSocket("/play/ws") {
            sendJson(frame("create", "game" to "undercover", "name" to "旧房"))
            firstRoom = readUntil("joined")["room"]!!.jsonPrimitive.content
            readUntil("state")

            sendJson(frame("join", "room" to "G001"))
            val err = readUntil("err")
            assertEquals("HOSTING", err["code"]?.jsonPrimitive?.content, "当着房主去别处要先问：$err")
            assertEquals("join", err["intent"]?.jsonPrimitive?.content, "要能区分「建房」与「进别人的房」")
            assertEquals("G001", err["target"]!!.jsonPrimitive.content, "要带上想进的那间房")
            assertEquals(firstRoom, err["room"]!!.jsonPrimitive.content, "也要带上自己那间旧房")
        }
        // 用户还没点头，旧房不能动
        assertNotNull(Play.rooms[firstRoom])
        assertEquals(2, Play.rooms.size)
    }

    @Test
    fun `confirming leaves the old room and joins the other one`() = withApp { client ->
        val other = Room("G002", Play.UNO)
        other.seats["g"] = Seat("g").also {
            it.name = "别人"
            it.owner = "user:other"
            it.online = true
        }
        other.hostSeat = "g"
        Play.rooms["G002"] = other

        var firstRoom = ""
        client.webSocket("/play/ws") {
            sendJson(frame("create", "game" to "undercover", "name" to "旧房"))
            firstRoom = readUntil("joined")["room"]!!.jsonPrimitive.content
            readUntil("state")

            // 第一次被 HOSTING 拦住
            sendJson(frame("join", "room" to "G002"))
            readUntil("err")

            // 用户点了「确定」：带 disband=true 重发
            sendJson(buildJsonObject {
                put("type", JsonPrimitive("join"))
                put("room", JsonPrimitive("G002"))
                put("disband", JsonPrimitive(true))
            })
            val joined = readUntil("joined")
            assertEquals("G002", joined["room"]!!.jsonPrimitive.content)
            assertEquals(false, joined["isHost"]!!.jsonPrimitive.boolean, "过去是客人")
            readUntil("state")
        }
        assertNull(Play.rooms[firstRoom], "确认后旧房应当解散")
        assertEquals(1, Play.rooms.size)
        assertEquals(2, Play.rooms["G002"]!!.seats.size, "自己作为客人坐进去")
    }

    @Test
    fun `a started target room does not cost the host his own room`() = withApp { client ->
        // 目标房已经开局 → 一定进不去。这时**不能**先把旧房拆掉，
        // 否则用户点一下「加入」就白丢一整间房。
        val other = Room("G003", Play.UNDERCOVER)
        other.seats["g"] = Seat("g").also {
            it.name = "别人"
            it.owner = "user:other"
            it.online = true
        }
        other.hostSeat = "g"
        other.engine.phase = "playing"
        Play.rooms["G003"] = other

        var firstRoom = ""
        client.webSocket("/play/ws") {
            sendJson(frame("create", "game" to "undercover", "name" to "旧房"))
            firstRoom = readUntil("joined")["room"]!!.jsonPrimitive.content
            readUntil("state")

            sendJson(buildJsonObject {
                put("type", JsonPrimitive("join"))
                put("room", JsonPrimitive("G003"))
                put("disband", JsonPrimitive(true))
            })
            val err = readUntil("err")
            assertTrue(err["text"]!!.jsonPrimitive.content.contains("已经开始"), "应说明进不去：$err")
        }
        assertNotNull(Play.rooms[firstRoom], "进不去目标房时旧房必须留着")
    }

    @Test
    fun `rejoining your own room does not trip the hosting rule`() = withApp { client ->
        // 房主在自己那间房里再点一次加入（比如从别的页面点列表里的自己那间）不该被拦，
        // 也不该弹「要不要解散旧房」的确认框。
        var firstRoom = ""
        client.webSocket("/play/ws") {
            sendJson(frame("create", "game" to "undercover", "name" to "旧房"))
            firstRoom = readUntil("joined")["room"]!!.jsonPrimitive.content
            readUntil("state")

            sendJson(frame("join", "room" to firstRoom))
            // 顺序是 joined → state（sendJoined 先于 broadcast）。
            // 注意 readUntil 会**吃掉**不匹配的帧，所以必须按服务端实际顺序读，
            // 反着读会先把 joined 丢掉再永远等它。
            val joined = readUntil("joined")
            assertEquals(firstRoom, joined["room"]!!.jsonPrimitive.content)
            assertEquals(true, joined["isHost"]!!.jsonPrimitive.boolean, "还是房主")
            val state = readUntil("state")["state"]!!.jsonObject
            assertEquals(firstRoom, state["room"]!!.jsonPrimitive.content)
            assertEquals(true, state["isHost"]!!.jsonPrimitive.boolean, "state 里也该是房主")
        }
        assertNotNull(Play.rooms[firstRoom])
        assertEquals(1, Play.rooms.size)
    }

    // ===== 协议小工具 =====

    private suspend fun DefaultClientWebSocketSession.sendJson(obj: JsonObject) =
        send(Frame.Text(obj.toString()))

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

    private fun action(name: String, data: JsonObject): JsonObject = buildJsonObject {
        put("type", JsonPrimitive("action"))
        put("action", JsonPrimitive(name))
        put("data", data)
    }
}
