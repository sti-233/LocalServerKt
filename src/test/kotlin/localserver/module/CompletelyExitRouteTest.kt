package localserver.module

import localserver.module.Control.controlRoute
import localserver.utils.ServerPower

import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.install
import io.ktor.server.auth.Authentication
import io.ktor.server.auth.basic
import io.ktor.server.auth.form
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * `/completelyExit`：真的停引擎（不是把 `Control.state` 置 false）。
 *
 * 这里验的是路由这一层：什么时候拒绝、回什么文案、有没有真的去调停服回调。
 * 「80/1145 端口关上、客户端拿到 ERR_CONNECTION_REFUSED」是 `testApplication`
 * 测不到的（它没有真的监听套接字），靠真机验证。
 */
class CompletelyExitRouteTest {

    private var stopped = 0

    @BeforeTest
    fun setUp() {
        stopped = 0
        ServerPower.resetForTest()
        Control.state = true
        Control.isControl = { true }
        ServerPower.stopDelayMs = 0
        ServerPower.stopMain = { stopped++ }
    }

    @AfterTest
    fun tearDown() {
        ServerPower.resetForTest()
        ServerPower.stopDelayMs = 300
        Control.state = true
        Control.isControl = { Control.allowed(it) }
    }

    private fun withApp(block: suspend (io.ktor.client.HttpClient) -> Unit) = testApplication {
        application {
            install(Authentication) {
                form("auth") { skipWhen { true } }
                basic("control") { skipWhen { true } }
            }
            routing { controlRoute() }
        }
        block(client)
    }

    @Test
    fun `refuses to stop while the revive port is unavailable`() = withApp { client ->
        // 停了就再也回不来，这种状态下必须拒绝而不是"照做"
        ServerPower.reviveAvailable = false

        val resp = client.get("/completelyExit")

        assertEquals(HttpStatusCode.ServiceUnavailable, resp.status)
        assertTrue(resp.bodyAsText().contains("拒绝完全停服"))
        assertEquals(0, stopped)
        assertEquals(ServerPower.State.RUNNING, ServerPower.state)
    }

    @Test
    fun `stops the engine and tells the operator where to revive it`() = withApp { client ->
        ServerPower.reviveAvailable = true

        val resp = client.get("/completelyExit")

        assertEquals(HttpStatusCode.OK, resp.status)
        val body = resp.bodyAsText()
        // 文案里必须出现复活入口：停服后这个页面自己就打不开了，用户只有这一次机会记住地址
        assertTrue(body.contains("/revive"), "missing revive hint: $body")

        val deadline = System.currentTimeMillis() + 3000
        while (ServerPower.state != ServerPower.State.DOWN && System.currentTimeMillis() < deadline) {
            Thread.sleep(10)
        }
        assertEquals(ServerPower.State.DOWN, ServerPower.state)
        assertEquals(1, stopped)
    }

    @Test
    fun `a second call does not stop again`() = withApp { client ->
        ServerPower.reviveAvailable = true
        client.get("/completelyExit")
        val deadline = System.currentTimeMillis() + 3000
        while (ServerPower.state != ServerPower.State.DOWN && System.currentTimeMillis() < deadline) {
            Thread.sleep(10)
        }

        val second = client.get("/completelyExit")

        assertEquals(HttpStatusCode.OK, second.status)
        assertTrue(second.bodyAsText().contains("已经在停止"))
        assertEquals(1, stopped, "重复点击不该再停一次")
    }

    @Test
    fun `plain exit still only flips the state flag`() = withApp { client ->
        // /exit 与 /completelyExit 是两件事：前者只挡普通用户，后者连 control 一起停
        ServerPower.reviveAvailable = true

        assertEquals(HttpStatusCode.OK, client.get("/exit").status)

        assertFalse(Control.state)
        assertEquals(ServerPower.State.RUNNING, ServerPower.state)
        assertEquals(0, stopped)
    }

    @Test
    fun `main port revive only points at the side port`() = withApp { client ->
        // 主端口上的 /revive 只是指路牌：它不重启任何东西（停服后这个端口根本不存在）
        val resp = client.get("/revive")

        assertEquals(HttpStatusCode.OK, resp.status)
        assertTrue(resp.bodyAsText().contains("旁路端口"))
        assertEquals(ServerPower.State.RUNNING, ServerPower.state)
        assertEquals(0, stopped)
    }

    @Test
    fun `control page builds the revive link from SERVER_IP not from location`() {
        // 与 lib/server-url.js 同一条硬规矩：主机名只能取 config.js 的 SERVER_IP。
        // 用 location.hostname 拼出来的复活地址，从 localhost/域名进来时换台设备就打不开 ——
        // 而这条链接偏偏是停服后唯一的救命稻草，拼错等于服务再也回不来。
        val html = javaClass.classLoader.getResourceAsStream("control.html")!!.use {
            it.readBytes().toString(Charsets.UTF_8)
        }
        val code = html.lines()
            .filterNot { l -> l.trimStart().startsWith("//") || l.trimStart().startsWith("*") || l.trimStart().startsWith("/*") }
            .joinToString("\n")

        assertTrue(code.contains("SERVER_REVIVE_PORT"), "复活链接应当用 config.js 下发的 SERVER_REVIVE_PORT")
        assertTrue(code.contains("/revive"), "复活链接应当指向 /revive")
        assertTrue(!code.contains("location.hostname"), "不许用 location.hostname 拼复活地址")
        assertTrue(!code.contains("location.origin"), "不许用 location.origin 拼复活地址")
    }
}
