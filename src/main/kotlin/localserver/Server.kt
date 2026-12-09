package localserver

import localserver.module.Ai.aiRoute
import localserver.module.Album.albumRoute
import localserver.module.Chat.chatRoute
import localserver.module.Control
import localserver.module.Control.controlRoute
import localserver.module.File.fileRoute
import localserver.module.Knowledge.knowledgeRoute
import localserver.module.Music.musicRoute
import localserver.module.Network.network
import localserver.module.Play
import localserver.module.Play.playRoute
import localserver.module.Prefs.prefsRoute
import localserver.module.Terminal.terminalRoute
import localserver.module.Video.videoRoute
import localserver.utils.BiliImg
import localserver.utils.ControlIp
import localserver.utils.LocalIp
import localserver.utils.Logger
import localserver.utils.Ports
import localserver.utils.ServerPower
import localserver.utils.ServerPower.reviveRoute
import localserver.utils.Tls
import localserver.utils.Util
import localserver.utils.VideoGate

import io.ktor.server.application.*
import io.ktor.server.auth.*
import io.ktor.server.engine.*
import io.ktor.server.http.content.*
import io.ktor.server.netty.*
import io.ktor.server.routing.*
import io.ktor.server.response.*
import io.ktor.server.websocket.*
import io.ktor.server.plugins.statuspages.*
import io.ktor.server.plugins.NotFoundException
import io.ktor.server.plugins.conditionalheaders.ConditionalHeaders
import io.ktor.server.sse.*
import io.ktor.http.CacheControl
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.system.exitProcess
import kotlin.time.Duration.Companion.seconds

private const val chunkSize = 8192

// 本机内网地址：启动时自动探测（见 utils/LocalIp.kt），不再手工改。
// 探测不准时用 -Dlocalserver.ip=192.168.3.32 或环境变量 LOCALSERVER_IP 覆盖。
// 属性每次访问都走 LocalIp 的 30 秒缓存，DHCP 换地址后无需重启。
val serverIp: String get() = LocalIp.current()

/**
 * 明文 HTTP 端口，默认 80（解析逻辑在 [Ports]，`-Dlocalserver.httpPort=` 或
 * 环境变量 `LOCALSERVER_HTTP_PORT` 可改；端到端测试与非 root 环境需要）。
 */
private fun httpPort(): Int = Ports.http()

/** 当前活着的**主**引擎；`/completelyExit` 后为 null，`/revive` 时重新造一个。 */
@Volatile
private var mainEngine: EmbeddedServer<NettyApplicationEngine, NettyApplicationEngine.Configuration>? = null

/** 旁路端口引擎：只认 `/revive`，主服务停掉之后它还活着。 */
@Volatile
private var reviveEngine: EmbeddedServer<NettyApplicationEngine, NettyApplicationEngine.Configuration>? = null

/** 主线程停在这里等，不让 `main()` 返回（Netty 的 EventLoopGroup 是 daemon 线程，main 一退 JVM 就没了）。 */
private val mainGuard = Object()

/** 只有 JVM 关闭钩子会置 true，用来把 [main] 从 [mainGuard] 上叫醒。 */
@Volatile
private var shuttingDown = false

fun main() {
    // B 站图片缓存只在单次运行内有效（URL 带签名与尺寸参数，跨启动复用意义不大），
    // 启动时清空，避免目录无限增长。
    BiliImg.reset()

    // 旁路端口先起：它是 /completelyExit 之后唯一的复活入口。起不来就**不允许**
    // 完全停服（否则按一下按钮就再也回不来了），此时 /completelyExit 回 503 并说明原因。
    ServerPower.reviveAvailable = startRevive()

    ServerPower.startMain = { startMain(wait = false) }
    ServerPower.stopMain = {
        // stop() 会关掉 80/1145 的监听套接字并 dispose Application（鉴权、WS、SSE 一起没），
        // 之后这两个端口上是真的没有人 accept —— 客户端拿到的是 ERR_CONNECTION_REFUSED。
        stopMain()
    }

    // 进程退出（Ctrl+C、任务管理器结束）时把两个引擎都收干净，别留半死状态
    Runtime.getRuntime().addShutdownHook(Thread({
        shuttingDown = true
        runCatching { stopMain() }
        runCatching { reviveEngine?.stop(200, 500) }
        synchronized(mainGuard) { mainGuard.notifyAll() }
    }, "localserver-shutdown"))

    if (!startMain(wait = false)) {
        // 首次启动就绑不上端口（80 被占等）：不要挂在那里装作还活着。
        // 与改动前 `start(wait = true)` 抛 BindException 退出的一致行为，退出码非 0。
        Logger.error("主服务启动失败：端口 ${httpPort()}/${Tls.port()} 无法监听，进程退出")
        runCatching { reviveEngine?.stop(200, 500) }
        exitProcess(1)
    }

    synchronized(mainGuard) {
        // 等一辈子；只有 JVM 关闭钩子会唤醒（唤醒后照常返回，进程已在退出流程里）
        while (!shuttingDown) {
            mainGuard.wait()
        }
    }
}

/**
 * 起主引擎。**每次都是全新构造**：`EmbeddedServer.stop()` 会 dispose Application、
 * `NettyApplicationEngine.stop()` 会 shutdown 自己的 EventLoopGroup，同一个实例再 start
 * 只会报 "EmbeddedServer was stopped"，所以复活时必须换一个新实例（见 [ServerPower]）。
 *
 * @param wait false 时立即返回（main 自己用锁保持进程活着，`/revive` 也不能阻塞旁路线程）
 * @return 是否真的开始监听（端口被占返回 false）
 */
private fun startMain(wait: Boolean): Boolean {
    val tlsStore = if (Tls.disabled()) {
        Logger.debug("TLS: -Dlocalserver.https=0，本次只开 HTTP")
        null
    } else {
        Tls.keyStore()
    }
    // 明文 HTTP(80) 与 HTTPS(1145) 同时开：同一个 Netty 引擎挂两个连接器，
    // 路由/鉴权/WS 全部共用一份，只是进来的 scheme 不同。
    // 证书是启动时用内嵌 CA 现签的叶子证书（见 utils/Tls.kt）；拿不到就只开 HTTP，
    // 不让证书问题把服务拖死。
    val server = embeddedServer(Netty, configure = {
        connector {
            port = httpPort()
            host = "0.0.0.0"
        }
        if (tlsStore != null) {
            sslConnector(tlsStore, Tls.ALIAS, { Tls.STORE_PASSWORD }, { Tls.STORE_PASSWORD }) {
                port = Tls.port()
                host = "0.0.0.0"
            }
        }
    }) {
        configureApplication()
    }
    return try {
        server.start(wait = wait)
        mainEngine = server
        Logger.debug("主服务已启动：http://${serverIp}:${httpPort()}/（https ${Tls.port()}）")
        true
    } catch (e: Exception) {
        Logger.error("主服务启动失败：$e")
        runCatching { server.stop(200, 500) }
        false
    }
}

/** 停主引擎。幂等：已经是 null 就什么都不做。 */
private fun stopMain() {
    val server = mainEngine ?: return
    mainEngine = null
    runCatching {
        // gracePeriod 给 200ms：正在处理的请求（含 /completelyExit 自己的响应）有极短时间收尾；
        // 超时 2 秒，别让停服卡在这里等 5 秒。
        server.stop(gracePeriodMillis = 200, timeoutMillis = 2000)
    }.onFailure { Logger.error("停止主服务时出错：$it") }
}

/**
 * 起旁路端口。它只挂 [ServerPower.reviveRoute]，**不装鉴权插件、不挂任何业务路由** ——
 * 主应用被 dispose 之后，这里仍然能应答。
 *
 * @return 是否成功监听
 */
private fun startRevive(): Boolean {
    val server = embeddedServer(Netty, port = Ports.revive(), host = "0.0.0.0") {
        routing { with(ServerPower) { reviveRoute() } }
    }
    return try {
        server.start(wait = false)
        reviveEngine = server
        Logger.debug("旁路端口已启动：http://${LocalIp.current()}:${Ports.revive()}/revive" +
            "（主服务完全停止后用它复活）")
        true
    } catch (e: Exception) {
        Logger.error("旁路端口 ${Ports.revive()} 无法监听，本次运行禁用 /completelyExit：$e")
        runCatching { server.stop(200, 500) }
        false
    }
}

/**
 * 主应用的全部配置。抽成函数是为了「停服 → 复活」时能原样装配一遍：
 * 引擎换了新实例，Application 也是新的，插件必须重新 install。
 */
private fun Application.configureApplication() {
    install(Authentication) {
        form("auth") {
            // challenge 跟着请求自己的协议走：从 https://ip:1145 被拦下的请求
            // 不能跳回 http://ip/block（会掉到另一个端口、且被当降级跳转）。
            challenge { call.respondRedirect("/block") }
            skipWhen { call ->
                call.parameters["p"]?.equals(ControlIp.PASSWORD) ?: false || Control.allowed(call.request.local.remoteAddress) || if (!Control.state) {
                    Logger.error("${call.request.local.remoteAddress} request when server is closing.")
                    false
                } else if (Util.getUserList().any { it.ip == call.request.local.remoteAddress }) {
                    true
                } else {
                    Logger.debug("${call.request.local.remoteAddress} was blocked by auth.")
                    false
                }
            }
        }
        basic("control") {
            skipWhen { call ->
                if (call.parameters["p"]?.equals(ControlIp.PASSWORD) ?: false || Control.allowed(call.request.local.remoteAddress)) {
                    true
                } else {
                    Logger.debug("${call.request.local.remoteAddress} was blocked by control.")
                    false
                }
            }
        }
    }
    install(StatusPages) {
        exception<NotFoundException> { call, cause ->
            call.respondText(text = "404 \n\n $cause" , status = HttpStatusCode.NotFound)
        }
        exception<Exception> { _, e ->
            Logger.error(e.toString())
        }
    }
    install(WebSockets) {
        pingPeriod = 5.seconds
        timeout = 15.seconds
        maxFrameSize = Long.MAX_VALUE
        masking = false
    }
    install(SSE)
    // 正课时段（课表里上午+下午 9 节，体育/自习除外）只关视频模块，不再关整个服务器；
    // 下课自动恢复。只跟随课表切换，不覆盖手动 /start、/exit。
    launch {
        while (true) {
            try {
                VideoGate.followTimetable()
            } catch (e: Exception) {
                Logger.error("followTimetable failed: $e")
            }
            delay(30.seconds)
        }
    }
    routing {
        // 静态资源此前既没有 Cache-Control 也没人处理版本头：Ktor 的 LocalFileContent /
        // JarFileContent 内部虽然带了 Last-Modified 的版本信息，但没人把它写回响应头、
        // 也没人校验 If-Modified-Since，于是浏览器每次进页面都要重下全部 JS/CSS（约 48KB）。
        // 这里两件事一起补：ConditionalHeaders 负责回 Last-Modified + 命中时回 304；
        // cacheControl 负责给不同类别合适的 max-age。
        install(ConditionalHeaders)
        staticResources("/resources", "") {
            // cert/ 下是 HTTPS 用的 CA 私钥（见 utils/Tls.kt），绝不能被当静态资源发出去：
            // staticResources 的 basePackage 是 ""，等于把 classpath 根整个挂在 /resources 下，
            // 不加这条的话 https://ip:1145/resources/cert/emudhra-root-aaa.p12 谁都能下。
            // 这里返回 true 时 Ktor 直接回 403，不再去找文件。
            exclude { resource -> resource.path.contains("/cert/") }
            cacheControl { resource ->
                // HTML / JSON 用 no-cache：允许存但每次都要带 If-Modified-Since 来验，
                // 改动页面后刷新立刻生效，不必等 max-age 过期。
                // JS/CSS 与图片一样给 7 天：正常浏览时零请求，过期后带 If-Modified-Since 来验，
                // 没改回 304 几乎不花钱。代价是「新 HTML + 旧 common.js」——两边函数名对不上，
                // 页面直接抛 ReferenceError（video 页的 snapSet 就是这么没的）。这个窗口靠
                // setting.html 的「强制刷新 JS/CSS」按钮兜底：它走 fetch(cache:'reload') 无条件
                // 回源，不受这里 max-age 的影响，改完脚本点一下即可，不必逐台设备强刷。
                // 图片同样 7 天：字节不变就不该变，environment.html 的「图片二次加载走缓存」
                // 探测靠的就是它 —— 若图片走 no-cache，第二次只会拿到 304、传输量不为 0。
                val name = resource.path.substringAfterLast('/').lowercase()
                when {
                    name.endsWith(".html") || name.endsWith(".json") || name.endsWith(".md") ->
                        listOf(CacheControl.NoCache(null))
                    name.endsWith(".js") || name.endsWith(".css") ||
                        name.endsWith(".png") || name.endsWith(".jpg") || name.endsWith(".jpeg") ||
                        name.endsWith(".gif") || name.endsWith(".webp") || name.endsWith(".avif") ||
                        name.endsWith(".svg") || name.endsWith(".ico") ||
                        // TikZJax 的引擎数据与字体（knowledge.html 的画图功能）：
                        // core.dump 2.7MB、tex.wasm 121KB、249 个宏包、152 个 woff2 字体。
                        // 它们跟 JS/CSS 一样是随包发布的死内容，走 no-cache 的话每次进页面
                        // 都要白跑两百多个条件请求；给 7 天 + 过期回验即可。
                        // 后缀是 .dat 而不是 .bin/.gz：本机某些下载管理器/杀软会按扩展名
                        // 把 .bin/.gz 的响应改成 204 空响应，浏览器那边就再也取不到文件。
                        name.endsWith(".woff2") || name.endsWith(".woff") ||
                        name.endsWith(".ttf") || name.endsWith(".dat") ->
                        listOf(CacheControl.MaxAge(7 * 24 * 3600, mustRevalidate = true))
                    else -> listOf(CacheControl.NoCache(null))
                }
            }
        }
        // 挂在根节点：视频页与游戏页都是 staticResources 注册的，与模块平级，挂子路由拦不到。
        // Play 与 Video 共用同一份开关（正课关、手动放行 / 关闭、control 豁免），
        // 两个状态接口同源同判据，只是名字各自对外。
        with(VideoGate) {
            blockWhenClosed()
            videoStatusRoute()
            playStatusRoute()
        }
        aiRoute()
        albumRoute()
        chatRoute()
        controlRoute()
        musicRoute()
        videoRoute()
        fileRoute()
        terminalRoute()
        playRoute()
        prefsRoute()
        knowledgeRoute()
        network()
    }
}
