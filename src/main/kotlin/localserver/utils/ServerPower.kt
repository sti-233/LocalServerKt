package localserver.utils

import io.ktor.http.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 主服务（80 / 1145）的「电源开关」：`/completelyExit` 彻底停掉 Ktor 引擎，`/revive` 再拉起来。
 *
 * 为什么不直接 `exitProcess`：`/revive` 得有人接。真退了进程，只有外部守护脚本能拉回来，
 * 而本项目既可能 `gradlew run`、也可能 `java -jar`，没有这么个常驻 supervisor。
 * 所以做法是「进程留着、主引擎停掉」：
 *
 * - 主引擎 `stop()` 之后 80/1145 的监听套接字**真的关了**，浏览器拿到的是
 *   `ERR_CONNECTION_REFUSED`（不是 403、也不是超时），control 用户一样进不来；
 * - 另开一个只认 `/revive` 的小端口（[Ports.revive]，默认 11451）当旁路，
 *   它不装鉴权插件、不挂任何业务路由，停服期间是唯一还能应答的东西。
 *
 * 为什么 Ktor 引擎不能原地重启：`EmbeddedServer.stop()` 会把 Application dispose 掉，
 * `NettyApplicationEngine.stop()` 还会 shutdown 掉自己的 EventLoopGroup，同一个实例再
 * `start()` 会直接报 "EmbeddedServer was stopped" / bind 失败。所以每次复活都是
 * **重新构造**一个引擎（见 `Server.kt` 的 `startMainEngine()`），旧实例停完即丢。
 *
 * 本对象只存状态与回调，**不 import `module`**（utils 不许反向依赖）。真正的 start/stop
 * 由 `Server.kt` 在启动时注入 —— 与 `Control.isControl` 同一套路，测试里可以替换掉。
 */
object ServerPower {

    /** 主服务的三种状态。`STOPPING` 是过渡态：停引擎要几百毫秒到几秒，此时既不算"在跑"也不算"能复活" */
    enum class State { RUNNING, STOPPING, DOWN }

    /** `/revive` 的结果，路由据此选文案与状态码 */
    enum class ReviveResult {
        /** 这次真的把引擎拉起来了 */
        STARTED,

        /** 本来就在跑，什么都没做 */
        ALREADY_RUNNING,

        /** 还在停：端口可能没释放，让它过一会儿再点 */
        STILL_STOPPING,

        /** 起来了但立即失败（端口被占等），详见日志 */
        FAILED,
    }

    @Volatile
    var state: State = State.RUNNING
        private set

    /**
     * 旁路端口有没有起来。没起来就**不允许**完全停服 —— 那会变成"按一下就再也回不来"。
     *
     * 起不来的常见原因：11451 被别的进程占着，或者端口被防火墙拦了。
     */
    @Volatile
    var reviveAvailable: Boolean = false

    /** 注入：停掉主引擎，并且真的把 80/1145 的监听套接字关掉。 */
    internal var stopMain: () -> Unit = {}

    /** 注入：全新构造并启动一个主引擎，返回是否成功（端口被占就 false）。 */
    internal var startMain: () -> Boolean = { false }

    /**
     * 停引擎前等多久。
     *
     * 必须在别的线程里停：`stop()` 会等正在处理的请求收尾，在请求处理函数里直接调它
     * 等于等自己，只能等到 `shutdownTimeout` 超时才回来（还带着几秒的响应延迟）。
     * 300ms 足够把 `/completelyExit` 的响应刷出去。测试里置 0。
     */
    internal var stopDelayMs: Long = 300

    /** `revive` 等 `STOPPING` 收敛的上限；超时说明引擎卡住了，硬启也只会 bind 失败 */
    internal var reviveWaitMs: Long = 12_000

    /**
     * 旁路端口判「这个请求方是不是 control」的统一入口。
     *
     * 抽成 var 只为测试可替换（与 `Control.isControl`、`VideoGate.isControl` 同一套路）：
     * 测试宿主的 remoteAddress 固定为 `localhost`，而 `localhost` 不在前缀白名单里。
     * 这里**不能用 `Control.isControl`** —— 它是 module 里的东西，而 utils 不许反向依赖。
     */
    internal var isControl: (String) -> Boolean = { ControlIp.allowed(it) }

    private val lock = Object()

    /** 测试用：把状态与注入项全部复位到"刚启动"的样子。 */
    internal fun resetForTest() {
        synchronized(lock) {
            state = State.RUNNING
            reviveAvailable = false
            isControl = { ControlIp.allowed(it) }
            stopMain = {}
            startMain = { false }
        }
    }

    /**
     * 请求完全停服。已经在停/已停时返回 false（幂等，不重复起线程）。
     *
     * 只改状态、起线程，**不阻塞**：调用方（路由）要先把自己的响应发出去。
     */
    fun shutdown(): Boolean {
        // 旁路端口没起来就绝对不能停：那之后就没人能把这个引擎再拉回来了
        if (!reviveAvailable) {
            Logger.error("ServerPower: 旁路端口不可用，拒绝完全停服（否则无法复活）")
            return false
        }
        synchronized(lock) {
            if (state != State.RUNNING) return false
            state = State.STOPPING
        }
        val thread = Thread {
            try {
                val delay = stopDelayMs
                if (delay > 0) Thread.sleep(delay)
            } catch (_: InterruptedException) {
                // 被中断也照常往下停：别留在半停状态
            }
            try {
                stopMain()
            } catch (e: Throwable) {
                Logger.error("ServerPower: 停止主服务失败：$e")
            } finally {
                synchronized(lock) {
                    state = State.DOWN
                    lock.notifyAll()
                }
                Logger.debug("ServerPower: 主服务已完全停止（端口 ${Ports.http()}/${Ports.https()} 已关闭），" +
                    "可用 /revive 恢复")
            }
        }
        thread.isDaemon = true
        thread.name = "server-power-stop"
        thread.start()
        return true
    }

    /**
     * 重新拉起主服务。
     *
     * 还在 `STOPPING` 时会等它停干净（最多 [reviveWaitMs]）——点完 `/completelyExit` 立刻点
     * `/revive` 是常见操作，那时端口可能还没释放，直接 bind 只会失败。
     */
    fun revive(): ReviveResult {
        synchronized(lock) {
            val deadline = System.currentTimeMillis() + reviveWaitMs
            while (state == State.STOPPING && System.currentTimeMillis() < deadline) {
                lock.wait(100)
            }
            return when (state) {
                // 已经在跑：不用动，也不算失败
                State.RUNNING -> ReviveResult.ALREADY_RUNNING
                // 等超时还没停干净：端口可能还占着，让用户过一会儿重试
                State.STOPPING -> ReviveResult.STILL_STOPPING
                State.DOWN -> {
                    val ok = try {
                        startMain()
                    } catch (e: Throwable) {
                        Logger.error("ServerPower: 启动主服务失败：$e")
                        false
                    }
                    if (ok) {
                        state = State.RUNNING
                        Logger.debug("ServerPower: 主服务已恢复（端口 ${Ports.http()}/${Ports.https()}）")
                        ReviveResult.STARTED
                    } else {
                        ReviveResult.FAILED
                    }
                }
            }
        }
    }

    /**
     * 旁路端口上的路由：`/`（说明）、`/revive`（复活）、`/status`（状态）。
     *
     * 它**不能装 `authenticate("control")`**：停服期间主应用已 dispose，鉴权插件也没了；
     * 这里只按来源地址（[ControlIp]，`?p=` 口令同样可用）判是不是 control，够用且不依赖主应用。
     */
    fun Route.reviveRoute() {
        get("/") {
            call.respondText(revivePortHelp(call.request.local.remoteAddress))
        }
        get("/status") {
            call.respondText(state.name.lowercase())
        }
        get("/revive") {
            val remote = call.request.local.remoteAddress
            // 口令与白名单是两套并行放行方式（与 Server.kt 的两个 realm 一致）：
            // 换设备时 IP 匹配不上，就靠 ?p= 进来
            if (call.parameters["p"] != ControlIp.PASSWORD && !isControl(remote)) {
                Logger.debug("$remote 试图复活服务器，但不在 control 白名单里，已拒绝")
                return@get call.respondText(
                    text = "403：只有 control 白名单里的地址（或带 ?p= 口令）能复活服务。\n",
                    status = HttpStatusCode.Forbidden
                )
            }
            // 起引擎要 bind 端口，属于阻塞调用，别占着 Netty 的事件循环线程
            val result = withContext(Dispatchers.IO) { revive() }
            call.respondText(reviveReply(result))
        }
    }

    private fun revivePortHelp(remote: String): String {
        val ip = runCatching { LocalIp.current() }.getOrDefault("127.0.0.1")
        return buildString {
            appendLine("LocalServerKt 旁路端口（只用于完全停服后复活）")
            appendLine()
            appendLine("主服务状态：${state.name.lowercase()}")
            appendLine("复活：http://$ip:${Ports.revive()}/revive")
            appendLine("状态：http://$ip:${Ports.revive()}/status")
            appendLine()
            appendLine("你的地址：$remote（${if (ControlIp.allowed(remote)) "control" else "非 control"}）")
        }
    }

    private fun reviveReply(result: ReviveResult): String = when (result) {
        ReviveResult.STARTED ->
            "服务器已恢复。http://${runCatching { LocalIp.current() }.getOrDefault("127.0.0.1")}/ 可以正常访问了。\n"
        ReviveResult.ALREADY_RUNNING -> "服务器本来就在运行，什么都没做。\n"
        ReviveResult.STILL_STOPPING -> "服务器还在停止过程中，端口可能没释放，请过几秒再点一次。\n"
        ReviveResult.FAILED -> "启动失败（端口被占用？），详见 logs.txt。\n"
    }
}
