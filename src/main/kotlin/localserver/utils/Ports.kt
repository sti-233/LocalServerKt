package localserver.utils

/**
 * 两个监听端口的来源，集中一处免得各模块各写一份解析逻辑。
 *
 * 默认 80（明文）/ 1145（HTTPS）。都可以用系统属性或环境变量覆盖，
 * 端到端测试、以及 80 被别的服务占着时用得上。
 */
object Ports {
    const val DEFAULT_HTTP = 80
    const val DEFAULT_HTTPS = 1145

    /**
     * 旁路端口：主服务被 `/completelyExit` 完全停掉后，唯一还活着的东西，
     * 只认 `/revive`（见 [ServerPower]）。
     *
     * 它必须与 80/1145 **分开且永远在听**：停服时那两处真的不再 accept，
     * 拿它们当复活入口等于复活不了自己。
     */
    const val DEFAULT_REVIVE = 11451

    fun http(): Int = resolve("localserver.httpPort", "LOCALSERVER_HTTP_PORT", DEFAULT_HTTP)

    fun https(): Int = resolve("localserver.httpsPort", "LOCALSERVER_HTTPS_PORT", DEFAULT_HTTPS)

    fun revive(): Int = resolve("localserver.revivePort", "LOCALSERVER_REVIVE_PORT", DEFAULT_REVIVE)

    /** 先看系统属性，再看环境变量；解析不出或越界就回默认值 */
    private fun resolve(prop: String, env: String, fallback: Int): Int {
        val raw = System.getProperty(prop)?.trim().orEmpty()
            .ifEmpty { System.getenv(env)?.trim().orEmpty() }
        return raw.toIntOrNull()?.takeIf { it in 1..65535 } ?: fallback
    }
}
