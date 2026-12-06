package localserver.module

import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * 知识页离线能力的**源码级**约束。
 *
 * 为什么不在 Kotlin 测试里跑真浏览器：Service Worker 只在真实浏览器里存在，
 * 这里能守住的是"那些容易改坏的约定"——作用域别放太宽、离线只排队新建、
 * 页面别再退回「拿 location 拼地址」。
 *
 * 行为本身用 Node 加载 `knowledge-sw.js` 验过（install 预缓存、断网读走缓存、
 * 新建入队、编辑不排队、重放按序），见提交说明；这里只锁住结构。
 */
class KnowledgeServiceWorkerTest {

    private fun read(name: String): String =
        javaClass.classLoader.getResourceAsStream(name)
            ?.use { it.readBytes().toString(Charsets.UTF_8) }
            ?: error("资源缺失：$name")

    @Test
    fun `service worker is shipped next to the page`() {
        val sw = read("knowledge-sw.js")
        for (hook in listOf("'install'", "'activate'", "'fetch'", "'message'", "'sync'")) {
            assertTrue(sw.contains("addEventListener($hook"), "SW 缺 $hook 处理")
        }
        // 页面壳不预缓存的话，断网连页面都打不开，整个离线功能等于没做
        assertTrue(sw.contains("/resources/knowledge.html"), "缺页面壳预缓存")
    }

    @Test
    fun `offline write queue only covers creation`() {
        val sw = read("knowledge-sw.js")
        // 新建是唯一幂等的写操作（Idempotency-Key），只有它可以排队
        assertTrue(sw.contains("CREATE_URL = '/api/knowledge/node'"), "缺新建接口常量")
        // 编辑/删除/连线/标签都不能进队列：它们带 version 乐观锁或不幂等，
        // 重放一个过期请求只会得到 409，让用户以为存上了更糟
        for (path in listOf("node/update", "node/delete", "edge", "tag/rename", "tag/remove")) {
            assertTrue(
                !sw.contains("'$path'") && !sw.contains("\"$path\""),
                "写队列不该包含 $path"
            )
        }
    }

    @Test
    fun `the queue never blocks on a permanently rejected entry`() {
        val sw = read("knowledge-sw.js")
        // 4xx/5xx 是"请求本身有问题"，重试多少次都一样。留在队里会堵死后面所有条目
        assertTrue(
            sw.contains("resp.ok") && sw.contains("outboxDelete"),
            "重放必须在服务端拒绝时删掉条目"
        )
        // 网络失败则相反：保留，下次再试
        assertTrue(sw.contains("return true;"), "网络失败时要停下并保留条目")
    }

    @Test
    fun `page registers with a narrow scope`() {
        val html = read("knowledge.html")
        // 脚本在 /resources/ 下，不传 scope 就是整个 /resources/，会把聊天/相册/视频页一起接管
        assertTrue(
            Regex("""serviceWorker\.register\([^)]*scope""").containsMatchIn(html),
            "register 必须显式传 scope"
        )
        assertTrue(
            html.contains("SW_SCOPE = '/resources/knowledge'"),
            "作用域应当是 /resources/knowledge"
        )
        // 安全上下文判断不能漏：http://192.168.x.x 下 navigator.serviceWorker 是 undefined
        assertTrue(html.contains("isSecureContext"), "注册前要判安全上下文")
    }

    @Test
    fun `queued creation is not faked as an existing node`() {
        val html = read("knowledge.html")
        // 入队 ≠ 已创建。把它塞进 S.nodes 会得到一个刷新就消失的假节点
        assertTrue(html.contains("data.queued"), "页面要识别入队响应")
        assertTrue(
            html.contains("已存入待同步队列"),
            "入队后要明确告诉用户还没真正提交"
        )
    }

    @Test
    fun `offline bar explains what still works`() {
        val html = read("knowledge.html")
        // 离线时编辑/删除是直接失败的，不提前说清楚用户会当成 bug
        assertTrue(html.contains("离线只能新建"), "离线提示要说明只能新建")
        assertTrue(html.contains("navigator.onLine"), "要监听在线状态")
        assertTrue(html.contains("addEventListener('offline'"), "要响应断网事件")
    }

    @Test
    fun `page shell and assets live in one cache`() {
        val sw = read("knowledge-sw.js")
        // 踩过：页面壳装进 SHELL_CACHE、fetch 却按 ASSET_CACHE 查，离线开页直接 503；
        // 页面没打开，里面的 online 监听也不跑，待同步队列跟着卡死。
        // 现在只有一个 CACHE，注册 install 与 fetch 用的都是它。
        assertTrue(
            Regex("""var CACHE = 'knowledge-""").containsMatchIn(sw),
            "应当只有一个静态资源缓存"
        )
        assertTrue(!sw.contains("SHELL_CACHE"), "不该再有独立的 SHELL_CACHE")
        assertTrue(!sw.contains("ASSET_CACHE"), "不该再有独立的 ASSET_CACHE")
        // fetch 与 install 必须用同一个常量
        val uses = Regex("""caches\.open\(CACHE\)""").findAll(sw).count() +
            Regex("""staleWhileRevalidate\(event, CACHE\)""").findAll(sw).count()
        assertTrue(uses >= 2, "install 与 fetch 应当共用 CACHE，实际引用 $uses 次")
    }

    @Test
    fun `config js is precached so offline pages can build urls`() {
        val sw = read("knowledge-sw.js")
        // 踩过：config.js 不预缓存，离线时 SERVER_IP 缺失 → ServerUrl.ws() 返回空串
        // → WebSocket 去连"页面自己的 URL"（wss://…/knowledge.html）。
        assertTrue(
            sw.contains("'/resources/config.js'"),
            "config.js 必须进预缓存，否则离线时所有地址都拼不出来"
        )
    }

    @Test
    fun `indexeddb results are read from the request`() {
        val sw = read("knowledge-sw.js")
        // 踩过：把 IDBRequest 本身当结果 resolve，getAll 拿到的是 request 对象，
        // items.length 是 undefined → 重放函数判定"队列空"直接返回 0，队列永远清不掉。
        assertTrue(
            sw.contains("req.onsuccess"),
            "必须监听 IDBRequest.onsuccess 才能拿到 result"
        )
        assertTrue(
            sw.contains("req.result"),
            "必须读 request.result，不能把 request 本身当数据"
        )
    }

    @Test
    fun `server url reads config even when declared with const`() {
        val js = read("lib/server-url.js")
        // 踩过：config.js 用 `const SERVER_IP` 声明，顶层 const **不会**成为 window 的属性，
        // 只查 window.SERVER_IP 永远拿到 undefined → base() 返回空串 → WebSocket 连页面自己。
        // 必须用 typeof 直接引用标识符（未声明时安全）。
        assertTrue(
            js.contains("typeof SERVER_IP !== 'undefined'"),
            "必须用 typeof 读标识符，不能只查 window 属性"
        )
        assertTrue(
            js.contains("typeof SERVER_SCHEME !== 'undefined'"),
            "协议同理"
        )
    }
}
