package localserver.utils

import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * [ServerPower]：`/completelyExit` 真的停引擎，`/revive` 从旁路端口把它拉回来。
 *
 * 这里只测「状态机 + 旁路路由 + control 判定」，不测真实端口关闭 ——
 * 那是 `testApplication` 做不到的（它没有真的监听套接字）。真机验证见手工步骤。
 */
class ServerPowerTest {

    private var stopped = 0
    private var started = 0
    private var startSucceeds = true

    @BeforeTest
    fun setUp() {
        stopped = 0
        started = 0
        startSucceeds = true
        ServerPower.resetForTest()
        ServerPower.reviveAvailable = true
        ServerPower.reviveWaitMs = 200
        ServerPower.stopDelayMs = 0
        ServerPower.stopMain = {
            stopped++
        }
        ServerPower.startMain = {
            started++
            startSucceeds
        }
    }

    @AfterTest
    fun tearDown() {
        ServerPower.resetForTest()
        ServerPower.stopDelayMs = 300
        ServerPower.reviveWaitMs = 12_000
        ServerPower.reviveAvailable = false
    }

    /** 停服在后台线程里做，测试要等它落地 */
    private fun awaitState(target: ServerPower.State) {
        val deadline = System.currentTimeMillis() + 3000
        while (ServerPower.state != target && System.currentTimeMillis() < deadline) Thread.sleep(10)
        assertEquals(target, ServerPower.state)
    }

    @Test
    fun `shutdown stops the engine and lands in DOWN`() {
        assertTrue(ServerPower.shutdown())
        awaitState(ServerPower.State.DOWN)
        assertEquals(1, stopped)
    }

    @Test
    fun `shutdown is idempotent`() {
        assertTrue(ServerPower.shutdown())
        assertFalse(ServerPower.shutdown(), "第二次调用应当被忽略")
        awaitState(ServerPower.State.DOWN)
        assertEquals(1, stopped)
    }

    @Test
    fun `shutdown is refused while the revive port is unavailable`() {
        // 旁路端口没起来时停了就再也回不来，宁可拒绝
        ServerPower.reviveAvailable = false
        assertFalse(ServerPower.shutdown())
        assertEquals(ServerPower.State.RUNNING, ServerPower.state)
        Thread.sleep(50)
        assertEquals(0, stopped)
    }

    @Test
    fun `revive restarts a stopped engine exactly once`() {
        ServerPower.shutdown()
        awaitState(ServerPower.State.DOWN)

        assertEquals(ServerPower.ReviveResult.STARTED, ServerPower.revive())
        assertEquals(ServerPower.State.RUNNING, ServerPower.state)
        assertEquals(1, started)

        // 已经在跑了，再点一次不该重复起引擎
        assertEquals(ServerPower.ReviveResult.ALREADY_RUNNING, ServerPower.revive())
        assertEquals(1, started)
    }

    @Test
    fun `revive reports failure and stays DOWN when binding fails`() {
        ServerPower.shutdown()
        awaitState(ServerPower.State.DOWN)
        startSucceeds = false

        assertEquals(ServerPower.ReviveResult.FAILED, ServerPower.revive())
        assertEquals(ServerPower.State.DOWN, ServerPower.state, "起不来就不能假装在跑")
    }

    @Test
    fun `revive waits for a stop in progress instead of binding too early`() {
        // 停引擎要时间；此时端口还没释放，直接 bind 只会失败
        ServerPower.stopDelayMs = 200
        ServerPower.shutdown()
        Thread.sleep(50)
        assertEquals(ServerPower.State.STOPPING, ServerPower.state)

        assertEquals(ServerPower.ReviveResult.STARTED, ServerPower.revive())
        assertEquals(1, started)
    }

    // ===== 旁路端口的路由 =====

    private fun withApp(block: suspend (io.ktor.client.HttpClient) -> Unit) = testApplication {
        application {
            routing { with(ServerPower) { reviveRoute() } }
        }
        block(client)
    }

    @Test
    fun `revive route refuses a non-control address`() = withApp { client ->
        // 测试宿主 remoteAddress 恒为 localhost，而 localhost 不在白名单前缀里 ——
        // 正好当"外人"。注意不能传 ?p=，否则口令会放行。
        val resp = client.get("/revive")

        assertEquals(HttpStatusCode.Forbidden, resp.status)
        assertEquals(0, started, "被拒的请求不能真去起引擎")
    }

    @Test
    fun `revive route accepts the password even outside the allowlist`() = withApp { client ->
        ServerPower.shutdown()
        awaitState(ServerPower.State.DOWN)

        val resp = client.get("/revive?p=${ControlIp.PASSWORD}")

        assertEquals(HttpStatusCode.OK, resp.status)
        assertTrue(resp.bodyAsText().contains("已恢复"))
        assertEquals(1, started)
    }    @Test
    fun `status reports the power state`() = withApp { client ->
        assertEquals("running", client.get("/status").bodyAsText())

        ServerPower.shutdown()
        awaitState(ServerPower.State.DOWN)

        assertEquals("down", client.get("/status").bodyAsText())
    }

    @Test
    fun `a control address needs no password`() = withApp { client ->
        // 测试宿主的 remoteAddress 是 localhost，正常会被拒；这里把判据换成 control，
        // 证明白名单地址确实能直接复活（口令是另一条并行通路）
        ServerPower.isControl = { true }
        ServerPower.shutdown()
        awaitState(ServerPower.State.DOWN)

        assertEquals(HttpStatusCode.OK, client.get("/revive").status)
        assertEquals(1, started)
    }
}
