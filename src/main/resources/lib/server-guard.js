/**
 * 全站服务器开关守卫。
 *
 * 背景：control 在面板点 /exit 会把 Control.state 置 false，此后普通用户的请求会被
 * 鉴权层挡掉。但**已经打开的页面**不会自己跳走 —— 用户还停在聊天/游戏页，以为服务
 * 还在，直到下一次操作才突然被踢。视频模块有同样的机制（video/common.js 轮询
 * /videoStatus 后跳课表），这里照搬到全站：每个页面都引入本脚本，看到 up:false 就
 * 整页跳到 /block。
 *
 * /serverStatus 免鉴权、永远可达（见 Control.serverStatusRoute），所以关服后仍能读到；
 * control 用户恒拿到 up:true —— 否则按了 /exit 的人会把自己从控制面板踢出去，没法点
 * /start 恢复。
 *
 * 20 秒一次：点 /exit 后最多晚 20 秒跳走，对服务器负载可以忽略。
 * 只在 http(s) 下轮询（file:// 打开时没有服务端，会一直失败刷日志）。
 */
(function () {
    'use strict';

    var STATUS_URL = '/serverStatus';
    var BLOCK_URL = '/block';
    var INTERVAL = 20000;
    var leaving = false;

    function check() {
        // file:// 直开没有服务端，别轮询
        if (!(location.protocol === 'http:' || location.protocol === 'https:')) return;
        fetch(STATUS_URL, { cache: 'no-store' })
            .then(function (res) { return res.ok ? res.json() : null; })
            .then(function (o) {
                if (o && o.up === false && !leaving) {
                    leaving = true;
                    // replace 而不是 assign：别把"被踢出去"记进历史，用户按后退不会再回来
                    location.replace(BLOCK_URL);
                }
            })
            .catch(function () { /* 网络抖一下不算关服，下次再查 */ });
    }

    if (document.readyState === 'loading') {
        document.addEventListener('DOMContentLoaded', check);
    } else {
        check();
    }
    setInterval(check, INTERVAL);

    // 切回标签页立刻查一次，别让用户盯着一个已经该关掉的页面
    document.addEventListener('visibilitychange', function () {
        if (!document.hidden) check();
    });
})();
