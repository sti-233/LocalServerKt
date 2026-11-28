package localserver.utils

/**
 * control realm 的 IP 前缀白名单，`/canControl`、鉴权、视频豁免与取流限速共用的**唯一一份**。
 *
 * 为什么单独成文件而不是留在 `module/Control.kt`：`utils/` 里的 [VideoGate] 与
 * [StreamThrottle] 都要判「这个请求方是不是 control」，而 `utils -> module` 是禁止的
 * 反向依赖（见 DIRECTORY_LAYOUT.md）。白名单本身不含任何业务状态，只是几个前缀，
 * 下沉到这里之后两边都能用，`Control.allowed()` 继续作为对外入口转调。
 */
object ControlIp {

    /** 这个地址是不是 control 白名单里的（按前缀匹配，不做网段换算）。 */
    fun allowed(remoteAddress: String): Boolean =
        remoteAddress.startsWith("192.168.20.1") ||
        remoteAddress.startsWith("192.168.100") ||
        remoteAddress.startsWith("192.168.3.") ||
        remoteAddress.startsWith("127.0.0.1")
}
