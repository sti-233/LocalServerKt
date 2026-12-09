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
        assertTrue(html.contains("编辑/删除要等联网"), "离线提示要说明哪些不能做")
        // 反过来也要说清楚能做什么：光说"离线"会让人以为只能看
        assertTrue(html.contains("看图谱"), "要说明离线仍能看图谱")
        assertTrue(html.contains("本地搜索"), "要说明离线仍能本地搜索")
        assertTrue(html.contains("navigator.onLine"), "要监听在线状态")
        assertTrue(html.contains("addEventListener('offline'"), "要响应断网事件")
    }

    @Test
    fun `body text is cached locally so every node is readable offline`() {
        val html = read("knowledge.html")
        // SW 缓存的是 URL，而正文 URL 带 id —— 只有点开过的才进缓存。
        // 离线时翻一个没打开过的条目就只剩"加载失败"，而这页的离线价值恰恰是随时翻看。
        assertTrue(html.contains("knowledge_body_"), "正文要按 id 存本机")
        assertTrue(html.contains("readBodyLocal"), "要能从本机读回正文")
        assertTrue(html.contains("writeBodyLocal"), "拉到的正文要落盘")
        assertTrue(html.contains("prefetchBodies"), "联网时要预取正文")
        // 版本对不上就不给旧内容：别人改过的正文显示出来比"没有"更糟
        assertTrue(
            html.contains("v.version !== n.version"),
            "本机副本要按 version 校验"
        )
    }

    @Test
    fun `offline body load falls back to the local copy on 503 too`() {
        val html = read("knowledge.html")
        // SW 离线无缓存时回 503 + offline:true，那是"成功响应"而不是异常，
        // 只在 catch 里兜本机会漏掉这条路径 —— 表现就是明明存过却说加载失败
        assertTrue(
            html.contains("data.__offline || isOffline()"),
            "要识别 SW 的离线响应"
        )
        val idx = html.indexOf("function loadBody")
        val seg = html.substring(idx, minOf(idx + 2500, html.length))
        assertTrue(seg.contains("readBodyLocal"), "loadBody 失败分支要读本机副本")
        // 503 那条路径也要兜本机，不能只在 catch 里兜
        assertTrue(
            seg.contains("data.__offline") || seg.contains("!data.__ok"),
            "503 分支要落到本机副本"
        )
    }

    @Test
    fun `tikz rendering assets are precached for offline use`() {
        val sw = read("knowledge-sw.js")
        // 踩过：早期注释写着"不含 tikzjax/（408 个文件 6.2MB），第一次用到时按需进缓存就够"。
        // 那在离线时是**错的** —— 按需缓存只有联网时成立，断网想画一张没用过的图必然失败。
        // 三组资源各管一件事，缺哪组坏哪样：
        //   核心 + tex_files → 能不能编译；fonts → 图里的字能不能显示
        assertTrue(sw.contains("TIKZ_CORE"), "要有 TikZ 核心资源清单")
        assertTrue(sw.contains("'run-tex.js'") || sw.contains("/run-tex.js"),
            "run-tex.js 是 worker 源码，必须预装（否则离线连 worker 都起不来）")
        assertTrue(sw.contains("tex.wasm.dat"), "缺 wasm 引擎")
        assertTrue(sw.contains("core.dump.dat"), "缺 TeX 格式转储")
        assertTrue(sw.contains("fonts.css"), "缺字体 CSS")
        assertTrue(sw.contains("TIKZ_FONTS_PREFIX") || sw.contains("fontUrlsFromCss"),
            "字体要从 fonts.css 解析后全量预装")
        assertTrue(sw.contains("TIKZ_TEX_PREFIX") || sw.contains("texFileUrls"),
            "宏包数据要按清单预装")
        // 清单文件自己必须进缓存 —— 否则 texFileUrls 从缓存里读不到它，249 个宏包全丢
        assertTrue(
            sw.contains("tex_files/index.json"),
            "index.json 必须在 TIKZ_CORE 里"
        )
    }

    @Test
    fun `precache is throttled instead of firing hundreds of requests`() {
        val sw = read("knowledge-sw.js")
        // 400 多个文件一次性 Promise.all 会把局域网那台机器的连接数打满
        assertTrue(sw.contains("addAllLimited"), "预缓存要限并发")
        assertTrue(
            Regex("""addAllLimited\(cache, [^,]+, \d+\)""").containsMatchIn(sw),
            "调用时要给出并发数"
        )
    }

    @Test
    fun `tikz index json is generated at build time`() {
        // 资源都打进 jar，运行时枚举不了目录，所以清单必须在构建期定下来
        val gradle = run {
            val f = java.io.File("build.gradle.kts")
            if (f.exists()) f.readText(Charsets.UTF_8) else ""
        }
        if (gradle.isNotEmpty()) {
            assertTrue(gradle.contains("generateTikzIndex"), "要有一个生成清单的任务")
            assertTrue(gradle.contains("tex_files/index.json"), "任务要写这个文件")
            assertTrue(gradle.contains("processResources"), "清单要混进 resources")
        }
    }

    @Test
    fun `tikz sweep does not wait forever for a quiet DOM`() {
        val html = read("knowledge.html")
        // 踩过：要求 DOM 安静 300ms 才还原占位符，但这一页有持续性 DOM 变化
        // （连接状态圆点、队列计数），安静条件永不成立 → 90 秒后放弃 →
        // 图编译成功了，里面的字永远是占位符。
        val idx = html.indexOf("function scheduleTikzSweep")
        val seg = html.substring(idx, minOf(idx + 1600, html.length))
        assertTrue(seg.contains("wait"), "等待要有上限")
        assertTrue(
            Regex("""waited < \d+""").containsMatchIn(seg),
            "安静条件必须带一个总时长上限，不能无限等"
        )
    }

    @Test
    fun `placeholder detection joins text nodes before searching`() {
        val html = read("knowledge.html")
        // dvisvgm 会把一串字拆成多个 <text>，占位符也常被劈开。
        // 逐节点 indexOf 找不全，跨节点匹配失效 —— 表现就是"字还是占位符"。
        assertTrue(html.contains("tikzJoinedText"), "要把所有 text 拼起来再找")
        val idx = html.indexOf("function tikzPlaceholderLeft")
        val seg = html.substring(idx, minOf(idx + 500, html.length))
        assertTrue(seg.contains("tikzJoinedText"), "判定要用拼接后的整串")
    }

    @Test
    fun `offline detection does not trust navigator dot onLine alone`() {
        val html = read("knowledge.html")
        // 踩过：服务器进程被杀后 navigator.onLine 仍是 true（它只反映网卡），
        // 于是既不启动离线路径、又拿不到数据 —— 整页空白。
        assertTrue(html.contains("function isOffline()"), "要有统一的离线判定")
        assertTrue(
            html.contains("!navigator.onLine || S.serverDown === true"),
            "判定要同时看网卡与探测结果"
        )
        assertTrue(html.contains("probeServer"), "要有服务器可达性探针")
        // 探针必须有超时，否则服务器不可达时页面要白等十几秒
        assertTrue(html.contains("AbortController"), "探针要能超时")
        // 内容来自 SW 缓存时响应是 200，看不出服务器已挂 —— 必须靠探针
        assertTrue(
            html.contains("/serverStatus"),
            "探针要打 /serverStatus（SW 刻意不缓存它）"
        )
    }

    @Test
    fun `boot does not let whoami block content rendering`() {
        val html = read("knowledge.html")
        // 踩过：`Promise.all([whoami, layout]).then(pull)` —— 服务器关机时
        // whoami 要等到浏览器超时才 reject，那十几秒里列表和图谱全是空的。
        assertTrue(
            !html.contains("api('GET', '/api/knowledge/whoami'),"),
            "whoami 不能进 Promise.all 挡住内容"
        )
        val idx = html.indexOf("function boot()")
        val seg = html.substring(idx, minOf(idx + 3000, html.length))
        assertTrue(
            seg.contains("api('GET', '/api/knowledge/whoami').then"),
            "whoami 应当独立跑、失败按匿名处理"
        )
        // 即使内容拉取失败也要把提示条画出来
        assertTrue(seg.contains("refreshConnectivity"), "失败分支也要更新连接状态")
    }

    @Test
    fun `graph requests fall back to the full snapshot offline`() {
        val sw = read("knowledge-sw.js")
        // 增量参数 since=<rev> 每变一次就是一条新缓存键，离线时请求的是
        // 联网那一刻的 rev，必然没缓存过 → 整页空白。离线一律退回 since=0。
        assertTrue(sw.contains("fromFallbackKey"), "要有缓存键回退")
        assertTrue(sw.contains("url.search = '?since=0'"), "回退到全量快照")
        assertTrue(sw.contains("'/api/knowledge/graph'"), "只对图谱做回退")
    }

    @Test
    fun `offline search degrades to filtering the local graph`() {
        val html = read("knowledge.html")
        assertTrue(html.contains("renderLocalSearch"), "要有本地搜索")
        // 层级顺序要跟服务端 /search 一致，否则同一次搜索在线离线排序会跳
        val idx = html.indexOf("function renderLocalSearch")
        val seg = html.substring(idx, minOf(idx + 1800, html.length))
        assertTrue(seg.contains("tagHit") && seg.contains("title") && seg.contains("excerpt"),
            "本地搜索要按 标签 > 标题 > 摘要 分层")
        assertTrue(
            html.contains("离线只能搜本机缓存过的摘要"),
            "要说明本地搜索的范围有限"
        )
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
    fun `graph snapshot is stored locally so no-SW pages survive a dead server`() {
        val html = read("knowledge.html")
        // 用户说的"离线"重点是**用不了 SW 的场景**（从 http://192.168.x.x 进来时
        // navigator.serviceWorker 是 undefined）。那种情况下 SW 一点忙都帮不上，
        // 全靠 IndexedDB —— 早先只存了正文，图谱快照没存，服务器一断列表和图谱全空。
        assertTrue(html.contains("saveSnapshotLocal"), "要有把快照存本机的函数")
        assertTrue(html.contains("readSnapshotLocal"), "要有把快照读回来的函数")
        assertTrue(html.contains("'knowledge_graph_snapshot'"), "快照的键")
        // 写要在 pull 成功之后
        val pullIdx = html.indexOf("function pull(since)")
        val seg = html.substring(pullIdx, minOf(pullIdx + 2600, html.length))
        assertTrue(seg.contains("saveSnapshotLocal()"), "pull 成功后要存本机")
        assertTrue(seg.contains("readSnapshotLocal()"), "失败时要读本机顶上去")
        // 读回来时必须当全量用：它是上次合并后的整表，再叠一次增量会重复
        assertTrue(seg.contains("snap.full = true"), "本机快照必须当全量用")
    }

    @Test
    fun `pull falls back to the local snapshot on both failure shapes`() {
        val html = read("knowledge.html")
        val idx = html.indexOf("function pull(since)")
        val seg = html.substring(idx, minOf(idx + 2600, html.length))
        // 两种"连不上"都要兜：① SW 回 503 + offline:true；② fetch 直接抛（没有 SW）
        assertTrue(seg.contains("data.__offline"), "SW 的 503 offline 要兜")
        assertTrue(seg.contains(".catch("), "fetch 直接抛也要兜")
        // 但服务端自己报的错不能被快照盖住 —— 那会让人以为数据好好的
        assertTrue(
            seg.contains("throw e"),
            "非连接类错误要原样抛，不能拿旧快照顶"
        )
    }

    @Test
    fun `server reachability is polled so a dead server is noticed without user action`() {
        val html = read("knowledge.html")
        // 踩过：markDown(true) 只在这一页真的发请求时才被调用。用户把页面打开着
        // 不动（看图谱、翻正文），服务器在背后关了，数据全在内存里照样能看 ——
        // 看起来一切正常，提示条永远不出现，等于没起到提示作用。
        assertTrue(html.contains("startProbeLoop"), "要有定期探测")
        assertTrue(html.contains("PROBE_INTERVAL"), "探测间隔要是常量")
        assertTrue(
            Regex("""PROBE_INTERVAL\s*=\s*\d+""").containsMatchIn(html),
            "间隔要有具体值"
        )
        // 探测要打 /serverStatus（SW 刻意不缓存它，所以失败就是真的连不上）
        val idx = html.indexOf("function probeServer")
        val seg = html.substring(idx, minOf(idx + 700, html.length))
        assertTrue(seg.contains("/serverStatus"), "探针要打 /serverStatus")
        assertTrue(seg.contains("AbortController"), "探针要能超时")
    }

    @Test
    fun `offline bar tells the truth about a page without a service worker`() {
        val html = read("knowledge.html")
        val idx = html.indexOf("function refreshOfflineBar")
        val seg = html.substring(idx, minOf(idx + 1600, html.length))
        // 有 SW 时断网还能**新开**这一页；没有 SW 时只有已经开着的标签页能用。
        // 两种情况的措辞必须分开，否则等于承诺了一个做不到的能力。
        assertTrue(seg.contains("S.sw"), "要区分有没有 SW")
        assertTrue(
            seg.contains("没用上 Service Worker") || seg.contains("Service Worker"),
            "没有 SW 时要有对应文案"
        )
        assertTrue(
            Regex("刷新|新开").containsMatchIn(seg),
            "要写明没有 SW 时刷新就打不开了"
        )
    }

    @Test
    fun `body prefetch still runs when the browser has no service worker`() {
        val html = read("knowledge.html")
        val idx = html.indexOf("function prefetchBodies")
        val seg = html.substring(idx, minOf(idx + 700, html.length))
        // 早先写 `if (prefetching || isOffline()) return;` —— 这块的价值恰恰在
        // 没有 SW 的场合（全靠 IndexedDB），不能因为环境没 SW 就整体跳过。
        assertTrue(
            !seg.contains("S.sw") && !seg.contains("swSupported"),
            "预取不能以有没有 SW 为条件"
        )
        assertTrue(seg.contains("S.serverDown"), "只挡真实连不上")
    }

    @Test
    fun `tikz runtime is prefetched into the http cache when there is no service worker`() {
        val html = read("knowledge.html")
        // 用户问"有原文的图片代码为什么不能编译"。答案是：TikZ 是在浏览器里跑整个
        // TeX 引擎（wasm + core.dump 约 3MB + 宏包 1.4MB + 字形 1.5MB），
        // 正文那几行 \draw 只是输入。没有 SW 时这些资源只能靠 HTTP 缓存，
        // 而 Server.kt 已给 .dat/.woff2 设了 7 天 max-age —— 只要在线时拉过一次就够。
        // 不主动拉的话，用户只编译过 A 图，离线想编译一张用 circuitikz 的 B 图就失败。
        assertTrue(html.contains("prefetchTikzRuntime"), "要有 TikZ 运行时预取")
        assertTrue(html.contains("knowledge_tikz_cached"), "要用标记避免重复拉 6MB")
        // 有 SW 时必须跳过：install 已经全装了，再拉一遍等于下载两遍
        assertTrue(html.contains("doPrefetchTikz"), "要有真正的拉取函数")
    }

    @Test
    fun `tikz prefetch waits for the service worker verdict instead of racing it`() {
        val html = read("knowledge.html")
        val idx = html.indexOf("function prefetchTikzRuntime")
        val seg = html.substring(idx, minOf(idx + 1400, html.length))
        // 踩过：registerSW 是异步的，boot 里调到这里时 S.sw 往往还是 null，
        // 只看 S.sw 会被误判成"没有 SW"、白拉 6.2MB。要先看环境支持不支持，
        // 支持的话等注册结果落地再决定。
        assertTrue(seg.contains("swSupported"), "要先判浏览器支不支持 SW")
        assertTrue(seg.contains("setInterval"), "支持时要等注册结果，不能立刻判定")
        // 没有 SW 的环境要直接拉，不能等
        assertTrue(
            Regex("""if \(!swSupported\(\)\) return doPrefetchTikz""").containsMatchIn(seg),
            "不支持 SW 时必须直接拉"
        )
    }

    @Test
    fun `tikz prefetch uses force-cache so a second visit is free`() {
        val html = read("knowledge.html")
        val idx = html.indexOf("function fetchAllLimited")
        val seg = html.substring(idx, minOf(idx + 700, html.length))
        // force-cache = "有缓存就用缓存"：已下过的不重下，第一次没有才回源。
        // 没有它每次进页面都会按 no-cache 重新回源验证 400 个文件。
        assertTrue(seg.contains("force-cache"), "要用 force-cache")
        assertTrue(seg.contains("catch"), "单个失败不能中断整批")
    }

    @Test
    fun `tikz prefetch runs after sync so it does not fight the first paint`() {
        val html = read("knowledge.html")
        val idx = html.indexOf("prefetchBodies();")
        val seg = html.substring(idx, minOf(idx + 700, html.length))
        // 6.2MB 排在图谱和正文之后：先让画面出来，别为了离线能力把首屏拖住
        assertTrue(seg.contains("prefetchTikzRuntime()"), "boot 里要在正文预取之后调用")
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
