package localserver.module

import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.server.application.install
import io.ktor.server.auth.Authentication
import io.ktor.server.auth.basic
import io.ktor.server.auth.form
import io.ktor.server.http.content.staticResources
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * 前端拼地址的硬约束：**主机名只能用 SERVER_IP**，`location.host` / `location.origin` 一概不许。
 *
 * 背景：服务按 IP 直连使用（`userList.json` 就是 IP → 用户名），页面却可能从
 * `localhost`、域名或反代进来。一旦用 location 里的主机名拼地址，复制出去的链接
 * 换台设备就打不开。所以 `lib/server-url.js` 只从 `/config.js` 取 SERVER_IP，
 * 协议按 SERVER_SCHEME（或页面协议）选。
 *
 * 这个测试扫源码而不是跑浏览器：它要防的是"以后有人又顺手写回 location.host"。
 */
class ServerUrlScriptTest {

    // 会拼服务器绝对地址的页面（全用相对路径的页面不在这个名单里，比如 setting.html）
    private val pages = listOf(
        "chat.html", "terminal.html", "album.html", "ai.html", "browser.html",
        "music.html", "file.html", "knowledge.html",
        "play/index.html", "play/undercover.html", "play/werewolf.html",
        "play/doudizhu.html", "play/uno.html",
        "video/index.html", "video/watch.html", "video/search.html", "video/space.html"
    )

    private fun read(path: String): String {
        val stream = javaClass.classLoader.getResourceAsStream(path)
            ?: error("资源缺失：$path")
        return stream.use { it.readBytes().toString(Charsets.UTF_8) }
    }

    @Test
    fun `每个会连服务器的页面都引了 config js 与 server-url js`() {
        for (page in pages) {
            val html = read(page)
            assertTrue(html.contains("/resources/config.js"), "$page 没引 config.js")
            assertTrue(html.contains("/resources/lib/server-url.js"), "$page 没引 server-url.js")
        }
    }

    @Test
    fun `页面里不再用 location host 或 origin 拼服务器地址`() {
        val offenders = mutableListOf<String>()
        for (page in pages) {
            val html = read(page)
            // 注释里提到 location.host 是允许的（说明为什么不用），只查代码
            val code = html.lines()
                .filterNot { it.trimStart().startsWith("//") || it.trimStart().startsWith("*") || it.trimStart().startsWith("/*") }
                .joinToString("\n")
            for (pattern in listOf("location.origin", "location.host +", "location.host)", "'ws://' + location.host")) {
                if (code.contains(pattern)) offenders += "$page -> $pattern"
            }
        }
        assertTrue(offenders.isEmpty(), "这些地方还在用 location 拼地址：$offenders")
    }

    @Test
    fun `server-url 脚本只从 config 取主机名`() {
        val js = read("lib/server-url.js")
        assertTrue(js.contains("global.SERVER_IP"), "server-url.js 应当读 SERVER_IP")
        // 不许在实现里退回 location.host（注释里提是可以的）
        val code = js.lines()
            .filterNot { it.trimStart().startsWith("//") || it.trimStart().startsWith("*") || it.trimStart().startsWith("/*") }
            .joinToString("\n")
        assertTrue(!code.contains("location.host"), "server-url.js 不许用 location.host 拼地址")
        assertTrue(!code.contains("location.origin"), "server-url.js 不许用 location.origin 拼地址")
    }

    @Test
    fun `server-url 脚本可被静态资源路由取到`() = testApplication {
        application {
            install(Authentication) {
                form("auth") { skipWhen { true } }
                basic("control") { skipWhen { true } }
            }
            routing { staticResources("/resources", "") }
        }
        val resp = client.get("/resources/lib/server-url.js")
        assertTrue(resp.bodyAsText().contains("global.ServerUrl"), "server-url.js 没被正确提供")
    }
}
