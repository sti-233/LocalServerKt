/**
 * 知识页 Service Worker —— 让 `/resources/knowledge.html` 断网也能打开、也能读。
 *
 * ## 它管到哪儿
 *
 * 作用域是 `/resources/knowledge`（比脚本所在目录窄，所以注册时不必带
 * `Service-Worker-Allowed`）。浏览器按**作用域**决定控制哪些页面，而一旦控制了页面，
 * 这个页面发出的**所有**请求都会过这里 —— 包括 `/api/knowledge/*` 和 `/resources/lib/*`，
 * 它们本身不在作用域路径下也没关系。
 *
 * 反过来，从知识页发出去的非知识页请求（`/serverStatus`、`/savePicture` 之类）一律
 * 原样透传，绝不缓存：那些路径的语义这里不清楚，替它们做决定只会引入难查的 bug。
 *
 * ## 三类请求，三种策略
 *
 * - **页面壳与静态资源**（knowledge.html / lib/*.js / lib/*.css / 字体）：先给缓存，
 *   同时后台回源更新（stale-while-revalidate）。这样断网能开页，联网时改动也会在
 *   下一次加载自动生效 —— 不需要每次发版都记得改版本号。
 * - **读接口**（`GET /api/knowledge/*`）：先网络、失败才用缓存。知识内容是**别人也在改**
 *   的，能用网络就必须用网络；缓存只用来兜住"断网时还能翻上次看到的"。
 * - **写接口**：只给 `POST /api/knowledge/node`（新建）做离线排队，其余写操作断网时
 *   直接失败。理由见下面「为什么只排队新建」。
 *
 * ## 为什么只排队新建
 *
 * 服务端给新建准备了 `Idempotency-Key`（见 `module/Knowledge.kt` 的 `IDEMPOTENCY_HEADER`），
 * 同一个 key 重放只会造一条 —— 这正是离线队列需要的语义，代码里原本就写着"将来 SW 的
 * Background Sync 重放不用改协议"。而**编辑**带 `version` 乐观锁：离线期间别人可能已经改过，
 * 重放一份基于旧版本的修改只会拿到 409。与其让用户以为"存上了"、回到线上才发现整段被
 * 冲突面板顶掉，不如当场说清楚"离线只能新建"。删除、连线、标签同理：它们不幂等，
 * 排队重放的顺序和结果都难以预料。
 *
 * 队列本身存在 IndexedDB（库 `knowledge-sw`，和页面的 `localserver` 库分开，
 * 免得跟页面的版本升级互相踩）。重放走 Background Sync，浏览器不支持时由页面在
 * `online` 事件里发消息触发。
 */
'use strict';

/**
 * 缓存版本。
 *
 * 改这里会让浏览器装一个新的 SW、清掉旧缓存 —— 这是唯一需要手动碰的开关，
 * 而且只在**想强制作废旧缓存**时才需要改（日常改动靠 stale-while-revalidate 自愈）。
 */
var VERSION = 'v1';

/**
 * 静态资源与页面壳共用**一个**缓存。
 *
 * 早先把页面壳单独放一个缓存、静态资源放另一个，结果 fetch 时按后者查不到页面壳，
 * 离线打开页面直接 503 —— 页面没打开，里面的 `online` 监听也就不会跑，
 * 待同步队列跟着卡死。一个缓存就没有"存在哪儿"的问题。
 */
var CACHE = 'knowledge-v1';
var API_CACHE = 'knowledge-api-' + VERSION;
var KEEP_CACHES = [CACHE, API_CACHE];

var PAGE_URL = '/resources/knowledge.html';

/** 页面壳。装不上这个就等于没离线，所以单独判它。 */
var SHELL_URLS = [PAGE_URL];

/**
 * 随页面一起预装的静态资源。
 *
 * **`config.js` 必须预装**：它是服务端动态生成的（内容只有 SERVER_IP 与几个端口），
 * 但页面里所有地址拼接都靠它 —— 离线时拿不到，`ServerUrl.ws()` 会返回空串，
 * WebSocket 就会去连"页面自己的 URL"（实测报 `wss://…/knowledge.html` 握手失败）。
 * 它虽然每次请求都现生成，但装进缓存后 `staleWhileRevalidate` 会在联网时自动刷新，
 * 所以预装一份过期副本只影响"离线时看到的是上次的 IP"，比拿不到强得多。
 *
 * **TikZJax 相关的资源分两批**（见 [install] 里的 `TIKZ_*`）：
 * - 第一批（编译核心 + 字体）必须装成功才能离线画图：`run-tex.js` 是 worker 源码、
 *   `tex.wasm.dat` + `core.dump.dat` 是 TeX 引擎本体，缺一个都起不来；
 *   而 `fonts.css` + `fonts/*.woff2` 决定**图里的字能不能显示** ——
 *   少一个字形，SVG 里那段 `<text>` 就落不到字形上，画出来是豆腐块。
 * - 第二批（`tex_files/*.dat`，249 个宏包数据）只在用到对应宏包时才读，
 *   但离线时现拉是不可能成功的，所以也得预装；它最多、最慢，放在最后装，
 *   装了 90% 也比"一个都没有"强得多。
 */
var PRECACHE = [
    '/resources/config.js',
    '/resources/lib/theme.css',
    '/resources/lib/theme.js',
    '/resources/lib/server-guard.js',
    '/resources/lib/server-url.js',
    '/resources/lib/idb-store.js',
    '/resources/lib/cytoscape/cytoscape.min.js',
    '/resources/lib/katex/katex.min.css',
    '/resources/lib/katex/katex.min.js',
    '/resources/lib/katex/mhchem.min.js',
    '/resources/lib/katex/auto-render.min.js',
    '/resources/lib/lightbox.css',
    '/resources/lib/lightbox.js',
    // 公式字体的 20 个 woff2 合计约 250KB：不预装的话断网时公式会退化成系统字体，
    // 分式、根号的排版全乱，看着像内容坏了
    '/resources/lib/katex/fonts/KaTeX_AMS-Regular.woff2',
    '/resources/lib/katex/fonts/KaTeX_Caligraphic-Bold.woff2',
    '/resources/lib/katex/fonts/KaTeX_Caligraphic-Regular.woff2',
    '/resources/lib/katex/fonts/KaTeX_Fraktur-Bold.woff2',
    '/resources/lib/katex/fonts/KaTeX_Fraktur-Regular.woff2',
    '/resources/lib/katex/fonts/KaTeX_Main-Bold.woff2',
    '/resources/lib/katex/fonts/KaTeX_Main-BoldItalic.woff2',
    '/resources/lib/katex/fonts/KaTeX_Main-Italic.woff2',
    '/resources/lib/katex/fonts/KaTeX_Main-Regular.woff2',
    '/resources/lib/katex/fonts/KaTeX_Math-BoldItalic.woff2',
    '/resources/lib/katex/fonts/KaTeX_Math-Italic.woff2',
    '/resources/lib/katex/fonts/KaTeX_SansSerif-Bold.woff2',
    '/resources/lib/katex/fonts/KaTeX_SansSerif-Italic.woff2',
    '/resources/lib/katex/fonts/KaTeX_SansSerif-Regular.woff2',
    '/resources/lib/katex/fonts/KaTeX_Script-Regular.woff2',
    '/resources/lib/katex/fonts/KaTeX_Size1-Regular.woff2',
    '/resources/lib/katex/fonts/KaTeX_Size2-Regular.woff2',
    '/resources/lib/katex/fonts/KaTeX_Size3-Regular.woff2',
    '/resources/lib/katex/fonts/KaTeX_Size4-Regular.woff2',
    '/resources/lib/katex/fonts/KaTeX_Typewriter-Regular.woff2'
];

/**
 * TikZ 离线渲染的**核心**资源 —— 少一个就画不出图，必须装成功。
 *
 * `run-tex.js` 尤其容易被忽略：TikZJax 把它 fetch 成文本再 `URL.createObjectURL`
 * 变成 worker。SW 不接管这个请求的话，离线时 worker 都起不来，
 * 表现就是"图一直在转圈"或"编译失败"，而控制台只报一句 worker 加载失败。
 */
var TIKZ_CORE = [
    '/resources/lib/tikzjax/tikzjax.min.js',
    '/resources/lib/tikzjax/run-tex.js',
    '/resources/lib/tikzjax/tex.wasm.dat',
    '/resources/lib/tikzjax/core.dump.dat',
    '/resources/lib/tikzjax/fonts.css',
    '/resources/lib/tikzjax/assets/broken-image.svg',
    // 宏包清单本身也必须进缓存：下面 [texFileUrls] 是从缓存里读它的，
    // 没装进缓存就拿不到清单，249 个宏包一个都不会被预下载
    '/resources/lib/tikzjax/tex_files/index.json'
];

/**
 * TikZ 的字形（152 个，约 1.5MB）。
 *
 * **必须预装**：编译成功的 SVG 里，每个字符是一个 `<text>`，字形来自 fonts.css
 * 的 @font-face。离线时字体没缓存，字就退化显示 —— 这正是"图编译成功了但里面的字
 * 全是占位符/豆腐块"的原因。它跟编译是两个独立环节：编译只需要宏包数据，
 * 显示才需要字形。
 */
var TIKZ_FONTS_PREFIX = '/resources/lib/tikzjax/fonts/';

/**
 * TeX 宏包数据（249 个，约 1.4MB）。
 *
 * 这些只在用到对应宏包时按需读（`tex_files/${sty}.dat`），所以在线时只有真用过
 * 的那几个会进缓存。离线想画一张没用过的图就会失败 —— 所以全量预装。
 */
var TIKZ_TEX_PREFIX = '/resources/lib/tikzjax/tex_files/';

/** 新建接口：唯一做离线排队的写操作 */
var CREATE_URL = '/api/knowledge/node';

/** 读接口的缓存上限（条），防止长期使用把缓存撑爆 */
var API_CACHE_MAX = 200;

// ===== 生命周期 =====

/**
 * 逐个往缓存里塞，**并发有上限**。
 *
 * 408 个 tikzjax 文件一次性 `Promise.all` 会把浏览器发出几百个并发请求，
 * 局域网那台机器上直接把连接数打满（`max-conns` 之外的排队也会拖慢正常页面加载）。
 * 分成几路慢慢装，装不完也不影响安装完成 —— 下一个版本再补齐。
 */
function addAllLimited(cache, urls, concurrency) {
    var limit = concurrency || 6;
    var i = 0;
    var ok = 0, failed = 0;

    function worker() {
        if (i >= urls.length) return Promise.resolve();
        var url = urls[i++];
        return cache.add(new Request(url, { cache: 'reload' })).then(function () {
            ok++;
        }, function () {
            // 单个文件缺失（某次改动删了字体/宏包）不该把整次安装带崩，
            // 但要记下来 —— 排查"离线时某张图坏了"能直接定位到缺哪个
            failed++;
            console.warn('[knowledge-sw] 预缓存失败，已跳过：', url);
        }).then(worker);
    }

    var starters = [];
    for (var k = 0; k < limit; k++) starters.push(worker());
    return Promise.all(starters).then(function () {
        return { ok: ok, failed: failed };
    });
}

/**
 * 从已预装的 `fonts.css` 里解析出全部 @font-face 地址。
 *
 * 不把 152 个字体文件名写死在 SW 里：字体集是打包进来的，改版本时文件名会变，
 * 写死一份就得手工同步，漏一个就有一个字形显示不出来。CSS 本来就是唯一权威来源。
 */
function fontUrlsFromCss(cache) {
    return cache.match('/resources/lib/tikzjax/fonts.css').then(function (resp) {
        if (!resp) return [];
        return resp.text();
    }).then(function (css) {
        if (!css) return [];
        var urls = [];
        var re = /url\(\s*['"]?([^'")]+)['"]?\s*\)/g;
        var m;
        while ((m = re.exec(css)) !== null) {
            var u = m[1];
            // CSS 里写的是相对路径（fonts/cmr10.woff2），换成站内绝对路径
            if (u.indexOf('data:') === 0) continue;
            if (u.charAt(0) !== '/') u = '/resources/lib/tikzjax/' + u;
            if (urls.indexOf(u) < 0) urls.push(u);
        }
        return urls;
    }).catch(function () { return []; });
}

/**
 * tex_files 的清单。
 *
 * 不写死 249 个名字：这份清单会随宏包集变化。构建期由 Gradle 任务把它生成为
 * `tex_files/index.json`（资源都打进 jar，运行时无法枚举目录）。
 *
 * **先查缓存、再回源**：清单本身也在 TIKZ_CORE 里，正常情况缓存就有；
 * 但万一那次 `cache.add` 失败（比如服务端正好在重启），至少还能现拉一次，
 * 不能因为一个 7844 字节的清单把 249 个宏包全丢掉。
 */
function texFileUrls(cache) {
    return cache.match('/resources/lib/tikzjax/tex_files/index.json').then(function (resp) {
        if (resp) return resp.json().catch(function () { return null; });
        return fetch('/resources/lib/tikzjax/tex_files/index.json', { cache: 'reload' })
            .then(function (r) { return r.ok ? r.json() : null; })
            .catch(function () { return null; });
    }).then(function (list) {
        if (!Array.isArray(list)) {
            console.warn('[knowledge-sw] 宏包清单缺失，本次不预装 tex_files');
            return [];
        }
        return list.map(function (name) {
            return '/resources/lib/tikzjax/tex_files/' + name;
        });
    }).catch(function () { return []; });
}

self.addEventListener('install', function (event) {
    event.waitUntil(
        // 页面壳与静态资源装进同一个缓存。壳装失败就是安装失败 ——
        // 一个装不上首页的离线 SW 没有意义；其余资源逐个装，某个 404 不该把整次安装带崩。
        caches.open(CACHE).then(function (cache) {
            return cache.addAll(SHELL_URLS).then(function () {
                return addAllLimited(cache, PRECACHE, 8);
            }).then(function () {
                // TikZ 三组资源：核心 → 字体 → 宏包数据。
                // 顺序有意义：核心缺了后面都没用；字体决定图里的字能不能显示。
                return addAllLimited(cache, TIKZ_CORE, 4);
            }).then(function () {
                return fontUrlsFromCss(cache).then(function (fonts) {
                    return addAllLimited(cache, fonts, 6);
                });
            }).then(function () {
                return texFileUrls(cache).then(function (pkgs) {
                    return addAllLimited(cache, pkgs, 6);
                });
            });
        }).then(function () {
            // 不等旧页面关掉就接管：这是个局域网小工具，用户不会同时开一堆标签页
            return self.skipWaiting();
        })
    );
});

self.addEventListener('activate', function (event) {
    event.waitUntil(
        caches.keys().then(function (names) {
            return Promise.all(names.map(function (name) {
                // 只清自己这套；同源下别的 SW（如果有）的缓存别碰
                if (KEEP_CACHES.indexOf(name) >= 0) return null;
                if (name.indexOf('knowledge-') !== 0) return null;
                return caches.delete(name);
            }));
        }).then(function () {
            return self.clients.claim();
        }).then(function () {
            // 装好就试着把上次没发出去的补上
            return flush();
        })
    );
});

// ===== 工具 =====

function isSameOrigin(url) {
    return url.origin === self.location.origin;
}

/** 知识页相关的读接口 */
function isKnowledgeApi(url) {
    return url.pathname.indexOf('/api/knowledge/') === 0;
}

/** 静态资源：lib 下的文件、config.js，以及页面本身 */
function isAsset(url) {
    var p = url.pathname;
    return p.indexOf('/resources/lib/') === 0 ||
        p === '/resources/config.js' ||
        p === PAGE_URL;
}

/** 只缓存 2xx 的完整响应（206 是 Range 片段，塞进去会把整份内容顶掉） */
function cacheable(resp) {
    return resp && resp.status === 200 && resp.type !== 'opaque';
}

/** 缓存里找一条；找不到给 undefined（`caches.match` 已经处理了跨缓存查找） */
function fromCache(cacheName, request) {
    return caches.open(cacheName).then(function (cache) {
        return cache.match(request);
    });
}

function putCache(cacheName, request, resp) {
    if (!cacheable(resp)) return Promise.resolve();
    return caches.open(cacheName).then(function (cache) {
        return cache.put(request, resp.clone()).catch(function () {
            /* 配额满了就放弃这条，不影响响应本身 */
        });
    });
}

/** 读接口缓存按时间裁剪，避免几百个搜索关键词把配额吃光 */
function trimApiCache() {
    return caches.open(API_CACHE).then(function (cache) {
        return cache.keys().then(function (keys) {
            if (keys.length <= API_CACHE_MAX) return null;
            // 先删最老的（cache.keys 按写入顺序）
            var drop = keys.slice(0, keys.length - API_CACHE_MAX);
            return Promise.all(drop.map(function (k) { return cache.delete(k); }));
        });
    }).catch(function () { return null; });
}

// ===== 策略 =====

/**
 * stale-while-revalidate：先给缓存（快、离线也能给），同时后台回源刷新。
 *
 * 用 `cache: 'no-cache'` 回源而不是普通请求：这样拿到的一定是最新的，
 * 不会被 HTTP 缓存里那份 7 天的副本糊弄过去（`config.js` 还带着 no-store）。
 *
 * 缓存和网络都没有时**不能**让 Promise 直接 reject —— `respondWith` 收到 rejected
 * 的 Promise，浏览器会甩一个自己的网络错误页，用户看到的是"这个网页无法访问"，
 * 完全不知道是知识页的某个资源没缓存。所以这里给一条可读的 503。
 */
function staleWhileRevalidate(event, cacheName) {
    var request = event.request;
    return fromCache(cacheName, request).then(function (cached) {
        var network = fetch(request, { cache: 'no-cache' }).then(function (resp) {
            if (cacheable(resp)) {
                event.waitUntil(putCache(cacheName, request, resp.clone()));
            }
            return resp;
        });
        if (cached) {
            // 后台那次失败无所谓，别让它变成 unhandled rejection
            event.waitUntil(network.catch(function () { return null; }));
            return cached;
        }
        return network.catch(function () {
            return new Response('离线，且这个资源没有本地缓存：' + request.url, {
                status: 503,
                headers: { 'Content-Type': 'text/plain; charset=utf-8' }
            });
        });
    });
}

/** 网络优先，失败退回缓存；离线且没缓存时给一条能看懂的 JSON */
function networkFirstApi(event) {
    var request = event.request;
    return fetch(request).then(function (resp) {
        if (cacheable(resp)) {
            event.waitUntil(
                putCache(API_CACHE, request, resp.clone()).then(trimApiCache)
            );
        }
        return resp;
    }).catch(function () {
        return fromCache(API_CACHE, request).then(function (cached) {
            if (cached) return cached;
            return fromFallbackKey(request);
        });
    });
}

/**
 * 缓存键对不上时，退一步找个等价的那份。
 *
 * 具体的坑是图谱快照：页面每次同步都带增量参数（`graph?since=<rev>`），
 * 每个 rev 都会写成一条独立的缓存条目 —— 离线重开页面时 `S.rev` 归零、请求的是
 * `since=0`，命中；可一旦页面在联网期间同步过（`S.rev` 变成别的值）再断网，
 * 请求的就是 `since=<那个 rev>`，没缓存过，于是整页空白。
 *
 * 而增量快照是**叠在上一份之上的**，光有它自己也画不出完整图谱。所以离线时
 * 一律退回全量那份（`since=0`）：内容可能旧一点，但至少能读能看。
 * 这也正是本 SW 的定位 —— 离线看的是"上次看到的样子"。
 */
function fromFallbackKey(request) {
    var url;
    try { url = new URL(request.url); } catch (e) { return offlineJson('当前离线，这条内容没有本地缓存'); }
    if (url.pathname !== '/api/knowledge/graph') {
        return offlineJson('当前离线，这条内容没有本地缓存');
    }
    url.search = '?since=0';
    return fromCache(API_CACHE, url.href).then(function (cached) {
        if (cached) return cached;
        return offlineJson('当前离线，本地还没有内容缓存；联网打开一次即可离线阅读');
    });
}

function offlineJson(message) {
    return new Response(JSON.stringify({
        ok: false,
        offline: true,
        error: message
    }), {
        status: 503,
        headers: { 'Content-Type': 'application/json; charset=utf-8' }
    });
}

// ===== fetch =====

self.addEventListener('fetch', function (event) {
    var request = event.request;
    var url;
    try {
        url = new URL(request.url);
    } catch (e) {
        return;
    }
    if (!isSameOrigin(url)) return;              // 跨域（比如 B 站图床）一律不管
    if (request.method !== 'GET' && request.method !== 'POST') return;

    // --- 写：只排队新建 ---
    if (request.method === 'POST') {
        if (url.pathname === CREATE_URL) {
            event.respondWith(postOrQueue(event));
        }
        // 其它写操作原样透传：断网时由页面统一提示，不在这里假装成功
        return;
    }

    // --- 读接口 ---
    if (isKnowledgeApi(url)) {
        event.respondWith(networkFirstApi(event));
        return;
    }

    // --- 静态资源与页面壳 ---
    if (isAsset(url)) {
        event.respondWith(staleWhileRevalidate(event, CACHE));
        return;
    }

    // 其余（/serverStatus、/savePicture、图片……）透传
});

/**
 * 新建：先试网络；**只有网络层失败**才进队列。
 *
 * 服务端返回 4xx/5xx 一律原样交给页面 —— 那是"请求不合法"或"服务端拒绝"，
 * 排进队列永远也不会成功，只会变成一个删不掉的幽灵条目。
 */
function postOrQueue(event) {
    var request = event.request;
    // 请求体只能读一次，先读成文本：网络失败时要用它入队
    var bodyText = null;
    return request.clone().text().then(function (text) {
        bodyText = text;
        return fetch(request);
    }).then(function (resp) {
        return resp;
    }).catch(function () {
        return enqueueCreate(request, bodyText).then(function (item) {
            broadcastOutbox();
            return new Response(JSON.stringify({
                ok: true,
                queued: true,
                queueId: item.id,
                message: '当前离线，已存入待同步队列，联网后会自动提交'
            }), {
                status: 202,
                headers: { 'Content-Type': 'application/json; charset=utf-8' }
            });
        });
    });
}

// ===== 待同步队列（IndexedDB）=====

var DB_NAME = 'knowledge-sw';
var DB_VERSION = 1;
var STORE = 'outbox';

function openDb() {
    return new Promise(function (resolve, reject) {
        var req = indexedDB.open(DB_NAME, DB_VERSION);
        req.onupgradeneeded = function () {
            var db = req.result;
            if (!db.objectStoreNames.contains(STORE)) {
                // autoIncrement 的 id 就是重放顺序：先建的先发
                db.createObjectStore(STORE, { keyPath: 'id', autoIncrement: true });
            }
        };
        req.onsuccess = function () { resolve(req.result); };
        req.onerror = function () { reject(req.error); };
    });
}

/**
 * 在一个事务里跑 `fn(store)`，把它返回的请求结果交出来。
 *
 * **必须读 `request.result`**：IndexedDB 的 `getAll`/`add`/`delete` 返回的是
 * IDBRequest 而不是数据，结果要等它的 `onsuccess` 才有。早先直接把 `fn` 的返回值
 * 当结果 resolve，于是 `outboxAll()` 拿到一个 IDBRequest，`items.length` 是
 * undefined —— 重放函数当场判"队列是空的"返回 0，队列永远清不掉。
 * （这个 bug 在 Node 模拟器里看不出来：那边的 getAll 直接返回数组。）
 */
function withStore(mode, fn) {
    return openDb().then(function (db) {
        return new Promise(function (resolve, reject) {
            var tx = db.transaction(STORE, mode);
            var store = tx.objectStore(STORE);
            var result;
            var req;
            try {
                req = fn(store);
            } catch (e) {
                reject(e);
                return;
            }
            if (req && typeof req === 'object' && 'onsuccess' in req) {
                req.onsuccess = function () { result = req.result; };
                req.onerror = function () { reject(req.error); };
            } else if (req !== undefined) {
                result = req;
            }
            tx.oncomplete = function () { resolve(result); };
            tx.onerror = function () { reject(tx.error); };
            tx.onabort = function () { reject(tx.error); };
        });
    });
}

function enqueueCreate(request, bodyText) {
    var headers = {};
    request.headers.forEach(function (value, key) {
        // Host/Content-Length 之类的由 fetch 自己算；带过去反而可能冲突
        var k = key.toLowerCase();
        if (k === 'host' || k === 'content-length' || k === 'connection') return;
        headers[key] = value;
    });
    return withStore('readwrite', function (store) {
        return store.add({
            url: request.url,
            headers: headers,
            body: bodyText,
            at: Date.now()
        });
    }).then(function (id) {
        // add 的 request.result 就是自增主键
        return { id: id };
    });
}

function outboxAll() {
    return withStore('readonly', function (store) {
        return store.getAll();
    });
}

function outboxDelete(id) {
    return withStore('readwrite', function (store) {
        return store.delete(id);
    });
}

var flushing = null;

/**
 * 按入队顺序重放。
 *
 * 一条失败就**停下**、把它留在队里：后面的操作可能依赖它（虽然新建之间没有依赖，
 * 但乱序发送会让用户看到的内容顺序跟自己写的不一致）。停下比跳过更安全 ——
 * 跳过的那些会在用户以为"都同步好了"之后才冒出来。
 */
function flush() {
    if (flushing) return flushing;
    flushing = outboxAll().then(function (items) {
        if (!items || !items.length) return 0;
        items.sort(function (a, b) { return a.id - b.id; });
        var done = 0;
        // 串行：用 reduce 串成一条链，保证顺序
        return items.reduce(function (chain, item) {
            return chain.then(function (stop) {
                if (stop) return stop;
                return fetch(item.url, {
                    method: 'POST',
                    headers: item.headers,
                    body: item.body,
                    // 重放必须绕过 HTTP 缓存，否则可能命中一条旧的 5xx
                    cache: 'no-store',
                    credentials: 'same-origin'
                }).then(function (resp) {
                    if (!resp.ok) {
                        // 4xx/5xx：请求本身有问题，重试多少次都一样。丢掉它，避免堵死队列，
                        // 但要记日志，方便事后在控制台看到丢了什么
                        console.warn('[knowledge-sw] 队列条目被服务端拒绝，已丢弃', resp.status, item.url);
                        return outboxDelete(item.id).then(function () { return false; });
                    }
                    done++;
                    return outboxDelete(item.id).then(function () { return false; });
                }).catch(function () {
                    // 网络仍然不通：停下，保留这一条
                    return true;
                });
            });
        }, Promise.resolve(false)).then(function () {
            return done;
        });
    }).then(function (done) {
        flushing = null;
        broadcastOutbox();
        return done;
    }).catch(function (e) {
        flushing = null;
        console.warn('[knowledge-sw] 重放失败', e);
        return 0;
    });
    return flushing;
}

// ===== 与页面的消息 =====

/** 把队列长度推给所有受控页面，页面据此显示「N 条待同步」 */
function broadcastOutbox() {
    return outboxAll().then(function (items) {
        var count = (items || []).length;
        return self.clients.matchAll({ includeUncontrolled: false, type: 'window' })
            .then(function (list) {
                list.forEach(function (client) {
                    client.postMessage({ type: 'outbox', count: count });
                });
            });
    }).catch(function () { return null; });
}

self.addEventListener('message', function (event) {
    var data = event.data || {};
    if (data.type === 'flush') {
        event.waitUntil(flush());
        return;
    }
    if (data.type === 'outbox-count') {
        event.waitUntil(broadcastOutbox());
    }
});

// Background Sync：浏览器不支持时页面会在 online 事件里发 flush 消息
self.addEventListener('sync', function (event) {
    if (event.tag === 'knowledge-outbox') {
        event.waitUntil(flush());
    }
});
