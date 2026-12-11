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
        // 只有 control.html 会展示它：跳转页的按钮停完就把页面一起停掉了，不挂链接。
        val page = "control.html"
        val html = javaClass.classLoader.getResourceAsStream(page)!!.use {
            it.readBytes().toString(Charsets.UTF_8)
        }
        val code = html.lines()
            .filterNot { l -> l.trimStart().startsWith("//") || l.trimStart().startsWith("*") || l.trimStart().startsWith("/*") }
            .joinToString("\n")

        assertTrue(code.contains("SERVER_REVIVE_PORT"), "$page 的复活链接应当用 SERVER_REVIVE_PORT")
        assertTrue(code.contains("/revive"), "$page 的复活链接应当指向 /revive")
        assertTrue(!code.contains("location.hostname"), "$page 不许用 location.hostname 拼复活地址")
        assertTrue(!code.contains("location.origin"), "$page 不许用 location.origin 拼复活地址")
    }

    @Test
    fun `completely exit needs no authentication`() = testApplication {
        // 跳转页上这个按钮对所有用户开放（用户明确要求），所以这个端点**不能**挂在
        // authenticate("control") 里 —— 否则普通用户点一下只会撞上用户名密码弹窗。
        // 与其它用例不同，这里刻意不装 skipWhen：挑战保持默认，证明它确实不要鉴权。
        application {
            install(Authentication) {
                form("auth") { }
                basic("control") { }
            }
            routing { controlRoute() }
        }
        ServerPower.reviveAvailable = true

        // 走 client（不是 createClient）才能拿到 401 之类的非 2xx 而不是抛异常
        val resp = client.get("/completelyExit")

        assertEquals(HttpStatusCode.OK, resp.status, "/completelyExit 不该要求登录")
    }

    @Test
    fun `browser page stops the server without asking for confirmation`() {
        // 用户明确要求：跳转页的「完全停止」**点了就停**、不弹确认框、不挂复活链接，
        // 而且**所有用户都能用**（不再带 data-control）。
        val html = javaClass.classLoader.getResourceAsStream("browser.html")!!.use {
            it.readBytes().toString(Charsets.UTF_8)
        }
        val code = html.lines()
            .filterNot { l -> l.trimStart().startsWith("//") || l.trimStart().startsWith("*") || l.trimStart().startsWith("/*") }
            .joinToString("\n")

        val button = Regex("""<button[^>]*id="exitBtn"[^>]*>""").find(code)?.value
            ?: error("跳转页缺少「完全停止」按钮")
        assertTrue(!button.contains("data-control"), "按钮应当所有用户可见，不能再带 data-control")
        assertTrue(button.contains("onclick=\"exitServer()\""), "按钮应当调用 exitServer()")
        assertTrue(code.contains("fetch('/completelyExit'"), "按钮应当直接打 /completelyExit")

        // 只看自己写的那段：页面里 prompt() 还用于其它地方，全文件搜关键词会误判。
        val body = code.substringAfter("function exitServer()")
        assertTrue(!body.contains("confirm("), "点了就该停，不该弹确认框")
        assertTrue(!body.contains("prompt("), "点了就该停，不该弹输入框")
        // 停完页面自己也就打不开了，再往页面挂复活链接没有意义
        assertTrue(!body.contains("revive"), "停完不该往页面上挂复活链接")
    }

    @Test
    fun `browser page puts the stop button in its own row right under the ap row`() {
        // 用户明确要求：按钮要另起一行，放在 ap 那一行的下面，而不是跟 ap 挤在同一排。
        val html = javaClass.classLoader.getResourceAsStream("browser.html")!!.use {
            it.readBytes().toString(Charsets.UTF_8)
        }
        val rows = Regex("""(?s)<div class="links">(.*?)</div>""").findAll(html).map { it.groupValues[1] }.toList()

        val apRow = rows.indexOfFirst { it.contains("192.168.125.1") }
        assertTrue(apRow >= 0, "找不到 ap 那一行")
        assertTrue(!rows[apRow].contains("exitBtn"), "「完全停止」不该和 ap 挤在同一行")

        val stopRow = rows.indexOfFirst { it.contains("id=\"exitBtn\"") }
        assertEquals(apRow + 1, stopRow, "「完全停止」应当紧接在 ap 那一行的下一行，且独占一行")
    }
}
