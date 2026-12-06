/**
 * 跳转页（`/resources/browser.html`）的 Service Worker。
 *
 * ## 为什么单独一份，不并进 knowledge-sw.js
 *
 * 两个 SW 的**作用域不重叠**：知识页是 `/resources/knowledge`，跳转页是
 * `/resources/browser`，谁也覆盖不到谁 —— 浏览器按"作用域最长匹配"决定用哪个，
 * 所以 `knowledge.html` 仍归 knowledge-sw 管，这里只吞 `browser.html`。
 * （反过来把脚本放根目录注册 `scope: '/'` 也能一次管全站，但那会让一个 SW 拦下
 * 聊天/相册/视频/游戏所有请求，任何一个 bug 都升级成整站故障，不值得。）
 *
 * ## 这个页面离线时要做什么
 *
 * 它本身只是个按钮墙，离线时唯一的价值是**还能打开**，并如实告诉用户
 * 哪些页面此刻打不开。所以这里只做两件事：
 *
 * 1. 页面壳与它依赖的 5 个资源预缓存，断网也能打开；
 * 2. `/canControl` 网络优先、失败回退缓存 —— 那个接口决定 control 按钮显不显示，
 *    离线时按上次的结果画，比全部隐藏好（否则管理员会以为权限没了）。
 *
 * `/serverStatus` **刻意不缓存**：它是"服务器还活着吗"的探针，离线时回一份旧数据
 * 等于骗 server-guard 说服务正常，那正好和它的用途相反。让它照常失败即可。
 *
 * ## 导航请求绝不能落到网络上
 *
 * 这是本文件最要紧的一条约束，也是踩过的坑：**`respondWith` 拿到的 Promise 一旦
 * reject，浏览器就退回网络**，于是离线时用户看到的是 `ERR_TIMED_OUT`
 * （服务器关机后 SYN 没人应答，要等到超时）或 `ERR_CONNECTION_REFUSED`，
 * 而不是我们准备的页面 —— 用户根本不知道这页本来能离线打开。
 *
 * 所以：
 * - 所有 `event.waitUntil` 都**同步**调用，不放进 `.then()` 里（异步调用会因
 *   事件已派发完而抛 InvalidStateError，那个异常会把整条链变成 rejected）；
 * - 导航请求（`request.mode === 'navigate'`）**缓存优先**，有缓存立刻给，
 *   绝不先等网络；
 * - 整段 `fetch` 处理器包 try/catch，出任何意外都退回缓存或一张说明页，
 *   绝不让 Promise reject。
 */
'use strict';

var CACHE = 'browser-v1';

/** 页面壳。装不上它就等于没离线 */
var PAGE_URL = '/resources/browser.html';

/** 页面依赖的全部资源（看 browser.html 的 <head>，一共就这几个） */
var PRECACHE = [
    PAGE_URL,
    '/resources/config.js',
    '/resources/lib/theme.css',
    '/resources/lib/theme.js',
    '/resources/lib/server-guard.js',
    '/resources/lib/server-url.js'
];

/** 这个接口的响应决定 control 按钮显不显示，离线时按上次的来 */
var CAN_CONTROL_URL = '/canControl';

self.addEventListener('install', function (event) {
    event.waitUntil(
        caches.open(CACHE).then(function (cache) {
            // 页面壳装失败就是安装失败（装不上首页的离线 SW 没有意义）；
            // 其余资源逐个装，缺一个不该把整次安装带崩
            return cache.addAll([PAGE_URL]).then(function () {
                return Promise.all(PRECACHE.map(function (url) {
                    return cache.add(new Request(url, { cache: 'reload' })).catch(function () {
                        /* 单个资源缺失不算致命 */
                    });
                }));
            });
        }).then(function () {
            return self.skipWaiting();
        })
    );
});

self.addEventListener('activate', function (event) {
    event.waitUntil(
        caches.keys().then(function (names) {
            return Promise.all(names.map(function (name) {
                // 只清自己这套；knowledge-* 那些是另一个 SW 的，别碰
                if (name === CACHE) return null;
                if (name.indexOf('browser-') !== 0) return null;
                return caches.delete(name);
            }));
        }).then(function () {
            return self.clients.claim();
        })
    );
});

/** 只缓存 2xx 的完整响应（206 是 Range 片段，塞进去会把整份内容顶掉） */
function cacheable(resp) {
    return resp && resp.status === 200 && resp.type !== 'opaque';
}

function fromCache(request) {
    return caches.open(CACHE).then(function (cache) {
        return cache.match(request);
    });
}

/** 只写缓存，不抛错（配额满了不该影响响应本身） */
function putCache(request, resp) {
    if (!cacheable(resp)) return Promise.resolve();
    return caches.open(CACHE).then(function (cache) {
        return cache.put(request, resp.clone()).catch(function () { });
    });
}

/**
 * 离线兜底页。
 *
 * 只在"连缓存都没有"时出现 —— 比如用户从没联网打开过这一页，或者缓存被清过。
 * 比起浏览器的 `ERR_TIMED_OUT`，至少能说清楚发生了什么、该怎么办。
 */
function offlinePage() {
    var html = '<!doctype html><html lang="zh-CN"><head><meta charset="utf-8">'
        + '<meta name="viewport" content="width=device-width,initial-scale=1">'
        + '<title>离线</title><style>'
        + 'body{margin:0;min-height:100vh;display:flex;align-items:center;justify-content:center;'
        + 'font-family:"Segoe UI",system-ui,-apple-system,"Microsoft YaHei",sans-serif;'
        + 'background:#f7f8fa;color:#1f2430;padding:24px}'
        + '@media(prefers-color-scheme:dark){body{background:#15171c;color:#e6e8ee}}'
        + '.c{max-width:420px}h1{margin:0 0 12px;font-size:17px}'
        + 'p{margin:0 0 10px;font-size:13.5px;line-height:1.7;opacity:.85}'
        + 'code{background:rgba(127,127,127,.15);padding:1px 5px;border-radius:4px;font-size:12.5px}'
        + '</style></head><body><div class="c">'
        + '<h1>这个页面还没有离线副本</h1>'
        + '<p>服务器连不上，而且本机没有缓存过这个页面，所以打不开。</p>'
        + '<p>等服务器恢复后联网打开一次 <code>/resources/browser.html</code>，'
        + '之后断网也能进来。</p>'
        + '</div></body></html>';
    return new Response(html, {
        status: 200,
        headers: { 'Content-Type': 'text/html; charset=utf-8' }
    });
}

/**
 * 导航请求：缓存优先。
 *
 * **不能先走网络**：服务器关机后连接会一直重试到超时，用户盯着白屏几十秒
 * 才看到错误页。有缓存就直接给，网络那次更新放到后台。
 */
function navigationFirst(request) {
    return fromCache(request).then(function (cached) {
        if (cached) return cached;
        // 没有缓存才去网络；失败了给说明页，绝不让 Promise reject
        return fetch(request).then(function (resp) {
            if (cacheable(resp)) return putCache(request, resp.clone()).then(function () { return resp; });
            return resp;
        }).catch(offlinePage);
    }).catch(offlinePage);
}

/**
 * 静态资源：先给缓存，同时后台回源刷新。
 *
 * 缓存和网络都没有时**不能**让 Promise reject —— 那会让浏览器甩自己的错误页。
 */
function staleWhileRevalidate(request) {
    return fromCache(request).then(function (cached) {
        var network = fetch(request, { cache: 'no-cache' }).then(function (resp) {
            if (cacheable(resp)) return putCache(request, resp.clone()).then(function () { return resp; });
            return resp;
        });
        if (cached) return cached;
        return network.catch(function () {
            return new Response('离线，且这个资源没有本地缓存：' + request.url, {
                status: 503,
                headers: { 'Content-Type': 'text/plain; charset=utf-8' }
            });
        });
    }).catch(function () {
        return new Response('离线，读取缓存失败：' + request.url, {
            status: 503,
            headers: { 'Content-Type': 'text/plain; charset=utf-8' }
        });
    });
}

/** 网络优先，失败回退缓存 */
function networkFirst(request) {
    return fetch(request).then(function (resp) {
        if (cacheable(resp)) return putCache(request, resp.clone()).then(function () { return resp; });
        return resp;
    }).catch(function () {
        return fromCache(request).then(function (cached) {
            // 没缓存就照常失败：这个接口只有两个取值，编一个出来更糟
            if (cached) return cached;
            return new Response('false', {
                status: 503,
                headers: { 'Content-Type': 'text/plain; charset=utf-8' }
            });
        });
    });
}

self.addEventListener('fetch', function (event) {
    var request = event.request;
    var url;
    try {
        url = new URL(request.url);
    } catch (e) {
        return;
    }
    if (url.origin !== self.location.origin) return;   // 跨域（外站链接）一律不管
    if (request.method !== 'GET') return;              // 这个页面没有写操作

    var isNav = request.mode === 'navigate';

    if (url.pathname === CAN_CONTROL_URL) {
        event.respondWith(networkFirst(request));
        return;
    }
    // /serverStatus 故意不拦：它是"服务器还活着吗"的探针，缓存旧值会误导 server-guard

    if (isNav) {
        // 导航一律由我们接管：作用域内只有 browser.html，不会误伤别的页面
        event.respondWith(navigationFirst(request));
        return;
    }

    var isLib = url.pathname.indexOf('/resources/lib/') === 0;
    var isConfig = url.pathname === '/resources/config.js';
    if (url.pathname === PAGE_URL || isLib || isConfig) {
        event.respondWith(staleWhileRevalidate(request));
        return;
    }
    // 其余透传
});
