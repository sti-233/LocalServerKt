/**
 * 站内地址拼接：**主机名一律用 /config.js 下发的 SERVER_IP**，只让协议跟着页面走。
 *
 * 为什么不用 location.host / location.origin 拼地址：
 * 本服务按 IP 直连使用（`userList.json` 就是 IP → 用户名），而页面可能是从
 * `localhost`、域名或反代进来的 —— 拿 location 里的主机名拼出来的链接，
 * 复制到手机/另一台设备上就打不开了。所以：
 *   - 主机名：永远 SERVER_IP
 *   - 协议：页面是 https 就 https/wss，否则 http/ws（服务端同时监听 80 与 1145，
 *     协议不对会被浏览器当混合内容拦掉）
 *   - 端口：https 用 SERVER_HTTPS_PORT，http 用 SERVER_HTTP_PORT（默认端口不拼）
 *
 * file:// 直开时没有服务端，`/config.js` 拿不到，此时各函数返回空串并在控制台报错
 * （不退回 location.host —— 那会拼出"换台设备打不开"的链接，比直接坏掉更难排查）。
 * 本项目的页面本来就要连服务器，file:// 只是理论上的一种打开方式。
 *
 * 依赖 /config.js 提供的 SERVER_IP / SERVER_SCHEME / SERVER_HTTPS_PORT / SERVER_HTTP_PORT。
 */
(function (global) {
    'use strict';

    /**
     * 读 `/config.js` 里的一个配置值。
     *
     * **必须两种方式都试**：`config.js` 用 `const SERVER_IP = ...` 声明，而顶层
     * `const`/`let` 只进全局词法环境、**不会**成为 `window` 的属性 —— 只查
     * `global.SERVER_IP` 会永远拿到 undefined（真实浏览器里踩过：base() 返回空串，
     * WebSocket 于是去连"页面自己的 URL"）。用 `typeof` 直接引用标识符是安全的，
     * 未声明时不会抛 ReferenceError。
     *
     * 同时保留 `global.X` 分支：万一哪天 config.js 改成 `var`（或别处显式挂到 window），
     * 这里不用跟着改。
     */
    function cfg() {
        var ip = '';
        if (typeof SERVER_IP !== 'undefined' && SERVER_IP) ip = String(SERVER_IP);
        else if (typeof global.SERVER_IP === 'string' && global.SERVER_IP) ip = global.SERVER_IP;

        var scheme = '';
        if (typeof SERVER_SCHEME !== 'undefined' && SERVER_SCHEME) scheme = String(SERVER_SCHEME);
        else if (typeof global.SERVER_SCHEME === 'string' && global.SERVER_SCHEME) scheme = global.SERVER_SCHEME;

        var httpsPort = 0;
        if (typeof SERVER_HTTPS_PORT !== 'undefined' && SERVER_HTTPS_PORT) httpsPort = Number(SERVER_HTTPS_PORT);
        else if (global.SERVER_HTTPS_PORT) httpsPort = Number(global.SERVER_HTTPS_PORT);

        var httpPort = 0;
        if (typeof SERVER_HTTP_PORT !== 'undefined' && SERVER_HTTP_PORT) httpPort = Number(SERVER_HTTP_PORT);
        else if (global.SERVER_HTTP_PORT) httpPort = Number(global.SERVER_HTTP_PORT);

        return { ip: ip, scheme: scheme, httpsPort: httpsPort, httpPort: httpPort };
    }

    // /config.js 是 <head> 里同步加载的，正常不会缺。真缺了就明确报错并返回空串：
    // **不允许**退回 location.host —— 那会悄悄拼出"换台设备打不开"的链接，
    // 比直接坏掉更难排查。
    function hasConfig() {
        return cfg().ip !== '';
    }

    function missing() {
        if (global.console && console.error) {
            console.error('SERVER_IP 缺失：/resources/config.js 没加载成功，无法拼出服务器地址');
        }
        return '';
    }

    /** 当前是否 https（页面协议优先，其次看 config.js 里的 SERVER_SCHEME） */
    function isHttps() {
        if (location.protocol === 'https:') return true;
        if (location.protocol === 'http:') return false;
        return cfg().scheme === 'https';
    }

    /** http://SERVER_IP 或 https://SERVER_IP:1145 —— 拼绝对地址用这个 */
    function base() {
        var c = cfg();
        if (!c.ip) return missing();
        if (isHttps()) {
            return 'https://' + c.ip + (c.httpsPort && c.httpsPort !== 443 ? ':' + c.httpsPort : '');
        }
        return 'http://' + c.ip + (c.httpPort && c.httpPort !== 80 ? ':' + c.httpPort : '');
    }

    /** 站内路径 → 绝对地址；path 可以带或不带前导 /。拿不到 SERVER_IP 时返回空串 */
    function url(path) {
        var b = base();
        if (!b) return '';
        var p = String(path == null ? '' : path);
        if (p.charAt(0) !== '/') p = '/' + p;
        return b + p;
    }

    /** ws:// 或 wss:// 前缀 + SERVER_IP（+ 端口） */
    function wsBase() {
        var c = cfg();
        if (!c.ip) return missing();
        if (isHttps()) {
            return 'wss://' + c.ip + (c.httpsPort && c.httpsPort !== 443 ? ':' + c.httpsPort : '');
        }
        return 'ws://' + c.ip + (c.httpPort && c.httpPort !== 80 ? ':' + c.httpPort : '');
    }

    /** WebSocket 地址；path 要以 / 开头。拿不到 SERVER_IP 时返回空串（别拼出半个地址） */
    function ws(path) {
        var b = wsBase();
        return b ? b + path : '';
    }

    global.ServerUrl = { base: base, url: url, wsBase: wsBase, ws: ws, isHttps: isHttps };
})(window);
