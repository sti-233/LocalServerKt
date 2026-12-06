package localserver.utils

import io.ktor.server.application.ApplicationCall
import io.ktor.server.plugins.origin

/**
 * 当前请求是不是走的 HTTPS。
 *
 * Netty 侧由 `NettyConnectionPoint` 判 pipeline 里有没有 `ssl`，所以同一份路由
 * 在两个连接器上能区分开。
 */
fun ApplicationCall.isHttps(): Boolean = request.origin.scheme.equals("https", ignoreCase = true)

/**
 * 当前请求的「协议 + 服务器地址」，主机名**一律取探测到的网卡 IP**。
 *
 * 为什么不直接用 Host 头里的主机名：本项目按 IP 直连使用（`userList.json` 就是
 * IP → 用户名），拼出去的链接必须指向同一个可达地址，不能因为这次是从
 * `localhost` / 域名 / 反代进来就换个 host —— 那样发出去的链接换台设备就打不开。
 * 所以只有**协议**跟着请求走，主机名永远是 `LocalIp.current()`（与 `serverIp` 同源）。
 *
 * 端口取 [Ports]：https 走 `Ports.https()`（默认 1145），http 走 `Ports.http()`
 * （默认 80，被改过才拼出来）。
 */
fun ApplicationCall.serverBaseUrl(): String {
    val ip = LocalIp.current()
    return if (isHttps()) {
        "https://" + ip + ":" + Ports.https()
    } else {
        "http://" + ip + if (Ports.http() != Ports.DEFAULT_HTTP) ":" + Ports.http() else ""
    }
}
