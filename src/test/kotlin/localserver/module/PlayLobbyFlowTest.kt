package localserver.module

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
 * 大厅 → 进房这条链上的三处回归：
 *
 * 1. 房间列表里的 `phase` 必须真实（前端靠它决定「已开局就别占座」）；
 * 2. 掉线回来（resume）只能坐回**自己**的座位，否则屋里任何人拿别人的座位 id
 *    就把人顶掉、顺带看走他的词与身份；
 * 3. 没人回来的房间要被回收 —— 早先的判据是 `seats.isEmpty()`，而断开连接
 *    从不摘座位，等于永远不回收，大厅会攒一堆点进去也开不了局的鬼房。
 */
class PlayLobbyFlowTest {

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

    // ===== 大厅列表的 phase =====

    @Test
    fun `lobby reports the real phase so the client can skip a started room`() = withApp { client ->
        val room = Play.Room("P001", Play.UNDERCOVER)
        room.seats["s1"] = Play.Seat("s1").also { it.name = "甲"; it.online = true }
        room.hostSeat = "s1"
        room.engine.phase = "playing"
        Play.rooms["P001"] = room

        client.webSocket("/play/ws") {
            sendJson(frame("lobby"))
            val rooms = readUntil("roomList")["rooms"]!!.jsonArray
            val r = rooms.first { it.jsonObject["id"]!!.jsonPrimitive.content == "P001" }.jsonObject
            // 前端 enterRoom / autoJoinPending 都按这个字段判「是不是已经开局了」
            assertEquals("playing", r["phase"]!!.jsonPrimitive.content)
        }
    }

    // ===== resume 只能坐回自己的座位 =====

    @Test
    fun `resume is refused when the seat belongs to another account`() = withApp { client ->
        val room = Play.Room("R001", Play.UNDERCOVER)
        room.seats["victim"] = Play.Seat("victim").also {
            it.name = "受害者"
            it.owner = "user:someone-else"
            it.online = false
        }
        room.hostSeat = "victim"
        Play.rooms["R001"] = room

        client.webSocket("/play/ws") {
            // 测试连接来自 localhost → 账号 tester，与座位 owner 不同
            sendJson(frame("resume", "room" to "R001", "seat" to "victim"))
            val err = readUntil("err")
            assertTrue(
                err["text"]!!.jsonPrimitive.content.contains("不是你的"),
                "别人的座位不该能 resume：$err"
            )
            // 结构化原因码：前端靠它把本地那条 seat 记录清掉，否则会一直拿同一个 id 重试
            assertEquals("SEAT_MISMATCH", err["code"]?.jsonPrimitive?.content)
        }
        // 座位没有被夺走
        assertEquals("user:someone-else", Play.rooms["R001"]!!.seats["victim"]!!.owner)
    }

    @Test
    fun `resume takes back a seat with no owner yet`() = withApp { client ->
        // 早于账号绑定的老数据 owner 为空，不能因为这条校验就让人回不了房
        val room = Play.Room("R002", Play.UNDERCOVER)
        room.seats["old"] = Play.Seat("old").also { it.name = "老座位"; it.online = false }
        room.hostSeat = "old"
        Play.rooms["R002"] = room

        client.webSocket("/play/ws") {
            sendJson(frame("resume", "room" to "R002", "seat" to "old"))
            val joined = readUntil("joined")
            assertEquals("old", joined["seat"]!!.jsonPrimitive.content)
            readUntil("state")
        }
        assertEquals("user:tester", Play.rooms["R002"]!!.seats["old"]!!.owner)
    }

    @Test
    fun `resume to a room nobody is in refreshes its idle clock`() = withApp { client ->
        // 全员离线很久的房间还留着（还没来得及 sweep）：回来的人不该在回来的下一拍
        // 就被 sweep 当成鬼房删掉，所以 resume 要把 updatedAt 推到当下
        val room = Play.Room("R003", Play.UNDERCOVER)
        room.seats["s"] = Play.Seat("s").also { it.name = "甲"; it.owner = "user:tester"; it.online = false }
        room.hostSeat = "s"
        room.updatedAt = System.currentTimeMillis() - 60L * 60 * 1000
        Play.rooms["R003"] = room

        client.webSocket("/play/ws") {
            sendJson(frame("resume", "room" to "R003", "seat" to "s"))
            readUntil("joined")
            readUntil("state")
            assertTrue(
                System.currentTimeMillis() - Play.rooms["R003"]!!.updatedAt < 10_000,
                "resume 回来应当刷新 updatedAt"
            )
        }
    }

    // ===== 鬼房回收 =====

    @Test
    fun `a room whose humans all left is reclaimed by the lobby sweep`() = withApp { client ->
        val room = Play.Room("D001", Play.UNDERCOVER)
        room.seats["gone"] = Play.Seat("gone").also {
            it.name = "走了的人"
            it.owner = "user:gone"
            it.online = false          // 关掉页面后就是这个状态：座位还在、人不在
        }
        room.hostSeat = "gone"
        room.updatedAt = System.currentTimeMillis() - 11L * 60 * 1000
        Play.rooms["D001"] = room

        client.webSocket("/play/ws") {
            sendJson(frame("lobby"))
            val rooms = readUntil("roomList")["rooms"]!!.jsonArray
            assertTrue(
                rooms.none { it.jsonObject["id"]!!.jsonPrimitive.content == "D001" },
                "没人回来的房间不该继续挂在大厅里：$rooms"
            )
        }
        assertNull(Play.rooms["D001"])
    }

    @Test
    fun `a room with an online player is never swept`() = withApp { client ->
        val room = Play.Room("D002", Play.UNDERCOVER)
        room.seats["here"] = Play.Seat("here").also { it.name = "在的人"; it.online = true }
        room.hostSeat = "here"
        room.updatedAt = System.currentTimeMillis() - 11L * 60 * 1000
        Play.rooms["D002"] = room

        client.webSocket("/play/ws") {
            sendJson(frame("lobby"))
            val rooms = readUntil("roomList")["rooms"]!!.jsonArray
            assertTrue(
                rooms.any { it.jsonObject["id"]!!.jsonPrimitive.content == "D002" },
                "还有人在的房间不能被回收：$rooms"
            )
        }
        assertNotNull(Play.rooms["D002"])
    }

    @Test
    fun `an ai only room is swept too because ai seats are always online`() = withApp { client ->
        // AI 座位恒 online —— 只看 online 的话，房主关掉页面后人机房永远回收不掉
        val room = Play.Room("D003", Play.DOUDIZHU)
        room.seats["host"] = Play.Seat("host").also {
            it.name = "房主"
            it.owner = "user:host"
            it.online = false
        }
        room.seats["ai1"] = Play.Seat("ai1").also {
            it.name = "AI1"
            it.owner = "ai:ai1"
            it.online = true
            it.isAI = true
        }
        room.hostSeat = "host"
        room.updatedAt = System.currentTimeMillis() - 11L * 60 * 1000
        Play.rooms["D003"] = room

        client.webSocket("/play/ws") {
            sendJson(frame("lobby"))
            val rooms = readUntil("roomList")["rooms"]!!.jsonArray
            assertTrue(
                rooms.none { it.jsonObject["id"]!!.jsonPrimitive.content == "D003" },
                "只剩 AI 的房间也该回收：$rooms"
            )
        }
        assertNull(Play.rooms["D003"])
    }

    @Test
    fun `a fresh room is kept even if nobody is online`() = withApp { client ->
        // 刚建的房间（10 分钟内）要留着，给人留刷新/重连的窗口
        val room = Play.Room("D004", Play.UNDERCOVER)
        room.seats["fresh"] = Play.Seat("fresh").also { it.name = "刚走"; it.online = false }
        room.hostSeat = "fresh"
        Play.rooms["D004"] = room

        client.webSocket("/play/ws") {
            sendJson(frame("lobby"))
            val rooms = readUntil("roomList")["rooms"]!!.jsonArray
            assertTrue(rooms.any { it.jsonObject["id"]!!.jsonPrimitive.content == "D004" })
        }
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
}
