package localserver.module

import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * 跳转页（`browser.html`）离线能力的源码级约束。
 *
 * 行为用真实浏览器验过（关掉服务器进程 → 页面仍能打开 → 提示条出现 →
 * 只有知识页按钮可用且真能跳过去 → 重启后恢复），这里锁住结构。
 *
 * 这个页面和知识页的离线需求不一样：它**没有写操作**，所以不需要队列；
 * 它唯一的价值是断网时还能打开、并如实说明哪些链接用不了。
 */
class BrowserServiceWorkerTest {

    private fun read(name: String): String =
        javaClass.classLoader.getResourceAsStream(name)
            ?.use { it.readBytes().toString(Charsets.UTF_8) }
            ?: error("资源缺失：$name")

    @Test
    fun `service worker is shipped and handles install and fetch`() {
        val sw = read("browser-sw.js")
        for (hook in listOf("'install'", "'activate'", "'fetch'")) {
            assertTrue(sw.contains("addEventListener($hook"), "SW 缺 $hook 处理")
        }
        // 页面壳必须预缓存，否则断网连页面都打不开
        assertTrue(sw.contains("'/resources/browser.html'"), "缺页面壳预缓存")
        // browser.html 的 <head> 依赖这几个，少一个离线页面就会缺样式或没有 SERVER_IP
        for (asset in listOf("/resources/config.js", "/resources/lib/theme.css",
                             "/resources/lib/server-url.js", "/resources/lib/server-guard.js")) {
            assertTrue(sw.contains("'$asset'"), "预缓存缺 $asset")
        }
    }

    @Test
    fun `waitUntil is never called asynchronously`() {
        val sw = read("browser-sw.js")
        // **本文件最要紧的一条约束**（线上踩过）：`event.waitUntil(...)` 必须同步调用。
        // 放进 `.then()` 里时事件已派发完毕，浏览器抛 InvalidStateError，那个异常把整条
        // Promise 链变成 rejected；`respondWith` 收到 rejected 就**退回网络**，于是离线时
        // 用户看到的是浏览器自己的 ERR_TIMED_OUT（服务器关机后 SYN 无人应答，要等超时），
        // 而不是我们准备的页面 —— 用户根本不知道这页本来能离线打开。
        //
        // 判据：`event.waitUntil(` 不能出现在任何 `.then(` 之后的行里。
        val bad = sw.lines().filter { line ->
            line.contains("event.waitUntil(") &&
                !line.trimStart().startsWith("//") &&
                // 同一行里 waitUntil 出现在 .then( 之后就说明是在回调里
                line.indexOf("event.waitUntil(") > line.indexOf(".then(") &&
                line.indexOf(".then(") >= 0
        }
        assertTrue(bad.isEmpty(), "waitUntil 不能异步调用：$bad")

        // 而且确实有同步调用（不能为了过测试干脆不用 waitUntil）
        val sync = sw.lines().any { it.trimStart().startsWith("event.waitUntil(") }
        assertTrue(sync, "install/activate 里应当同步调用 event.waitUntil")
    }

    @Test
    fun `navigation requests never fall through to the network`() {
        val sw = read("browser-sw.js")
        // 导航请求必须由 SW 接管且**缓存优先**：先走网络的话，服务器关机后要等到超时，
        // 用户盯几十秒白屏才看到错误页。
        assertTrue(sw.contains("request.mode === 'navigate'"), "要识别导航请求")
        assertTrue(sw.contains("navigationFirst"), "导航要走专门的处理函数")
        // 有离线兜底页：连缓存都没有时也得给个能看懂的页面，不能是浏览器错误页
        assertTrue(sw.contains("offlinePage"), "要有离线兜底页")
        // 所有 respondWith 的参数都必须是函数调用（内部已 catch），不能是裸 fetch
        val respondLines = sw.lines().filter { it.contains("event.respondWith(") && !it.trimStart().startsWith("//") }
        assertTrue(respondLines.isNotEmpty(), "应当接管请求")
        for (line in respondLines) {
            assertTrue(
                !line.contains("respondWith(fetch("),
                "不能把裸 fetch 交给 respondWith（reject 时会退回网络）：$line"
            )
        }
    }

    @Test
    fun `page does not advertise its service worker internals to users`() {
        val html = read("browser.html")
        // 用户明确要求把「离线缓存：ok（作用域 …）」那行删掉：那是排查用的内部状态，
        // 对普通用户没有意义（而且会被当成"页面出问题了"的提示）。
        // 排查需要时看控制台或 DevTools 的 Application → Service Workers。
        assertTrue(!html.contains("id=\"swState\""), "不要在页面上显示 SW 状态")
        assertTrue(!html.contains("sw-state"), "样式也一起删掉")
        // 但注册与接管逻辑本身要留着 —— 删的只是展示
        assertTrue(html.contains("controllerchange"), "首次访问时本页未被接管，要监听接管事件")
    }

    @Test
    fun `server status probe is deliberately not cached`() {
        val sw = read("browser-sw.js")
        // /serverStatus 是"服务器还活着吗"的探针。缓存旧值等于骗 server-guard 说服务正常，
        // 正好和它的用途相反 —— 页面靠它失败来判断"服务器连不上"
        assertTrue(
            !sw.contains("'/serverStatus'"),
            "/serverStatus 不能被拦进缓存"
        )
        assertTrue(
            sw.contains("serverStatus"),
            "应当在注释里说明为什么不拦它"
        )
    }

    @Test
    fun `page probes the server instead of trusting navigator dot onLine`() {
        val html = read("browser.html")
        // 踩过：只判 navigator.onLine。局域网里最常见的故障是"服务器关了"，
        // 此时网卡好得很、onLine 仍是 true，页面却什么都打不开，
        // 而这一页又能从缓存打开，看起来一切正常。
        assertTrue(html.contains("probeServer"), "必须有服务器可达性探针")
        assertTrue(html.contains("serverDown"), "要记录探测结果")
        assertTrue(
            html.contains("!navigator.onLine || serverDown"),
            "判定条件要同时看网卡状态与探测结果"
        )
        // 探测必须有超时：服务器慢/刚开机时不能无限等
        assertTrue(html.contains("AbortController"), "探测要能超时")
    }

    @Test
    fun `offline button points at the static page not the redirect route`() {
        val html = read("browser.html")
        // `/knowledge` 是服务端的重定向路由，离线时请求根本到不了服务器；
        // 必须直接指向 `/resources/knowledge.html`，那条路径才在 knowledge-sw 作用域内
        assertTrue(
            html.contains("'/knowledge': '/resources/knowledge.html'"),
            "离线兜底地址必须是静态页"
        )
        assertTrue(
            !html.contains("'/knowledge': '/knowledge'"),
            "不能把重定向路由当离线地址"
        )
    }

    @Test
    fun `offline availability also checks whether the knowledge SW is installed`() {
        val html = read("browser.html")
        // browser-sw 的作用域是 /resources/browser，管不到 /resources/knowledge.html。
        // 用户从没打开过知识页时那边就没装 SW，离线点过去只会拿到错误页。
        assertTrue(html.contains("knowledgeReady"), "要判断知识页 SW 是否已装")
        assertTrue(
            html.contains("getRegistrations"),
            "用 getRegistrations 逐个比 scope（getRegistration 要精确匹配，结尾斜杠差一个就查不到）"
        )
    }

    @Test
    fun `retry handler waits for the dom`() {
        val html = read("browser.html")
        // 踩过：脚本在 <head> 里，此时 #offlineRetry 还不存在，
        // 直接 getElementById(...).onclick 抛异常并中断后面整段初始化，
        // 表现为"页面能开但离线提示从不出现"，且只有离线时才看得出来。
        assertTrue(html.contains("function bindRetry"), "重试按钮的绑定要包一层")
        assertTrue(
            html.contains("document.readyState === 'loading'"),
            "要区分 DOM 是否就绪"
        )
    }

    @Test
    fun `two service workers do not fight over the same scope`() {
        val browserSw = read("browser-sw.js")
        val knowledgeSw = read("knowledge-sw.js")
        // 两个 SW 作用域必须互不覆盖，否则一个会顶掉另一个
        assertTrue(
            browserSw.contains("var CACHE = 'browser-v1'"),
            "browser 用自己的缓存名"
        )
        assertTrue(
            knowledgeSw.contains("var CACHE = 'knowledge-v1'"),
            "knowledge 用自己的缓存名"
        )
        // 清理旧缓存时只清自己这套，别把对方的删了
        assertTrue(
            browserSw.contains("name.indexOf('browser-') !== 0"),
            "activate 时只清 browser-* 前缀"
        )
        assertTrue(
            knowledgeSw.contains("name.indexOf('knowledge-') !== 0"),
            "activate 时只清 knowledge-* 前缀"
        )
    }
}
