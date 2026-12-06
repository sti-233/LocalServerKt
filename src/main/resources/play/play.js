/**
 * Play 游戏模块共用脚本：WebSocket 连接、重连、DOM 小工具、房间列表与玩家列表渲染。
 *
 * 三个页面（index / undercover / werewolf）都只引这一份。
 * **本文件不含任何游戏规则判定**——一切以服务端下发的 state 为准，
 * 前端只负责把 state 画出来、按用户点击发 action。
 *
 * WS 地址用 /config.js 下发的 SERVER_IP（经 lib/server-url.js 拼），
 * 只有协议跟着页面走（https → wss）：本服务同时监听 80（明文）与 1145（HTTPS），
 * 在 https 页面上拼 ws:// 会被浏览器当混合内容直接拦掉。
 * 主机名**不要**用 location.host —— 本服务按 IP 直连使用，从 localhost / 域名进来时
 * 拼出来的地址换台设备就打不开了。
 *
 * 兼容 Chrome 80：不用可选链之外的 ES2020+ 语法（?. 与 ?? 可用），DOM 用 createElement 拼。
 */
(function (global) {
    'use strict';

    var WS_PATH = '/play/ws';
    var SEAT_PREFIX = 'ls_play_seat_';
    var LAST_ROOM_KEY = 'ls_play_room';
    var BACKOFF_MAX = 15000;

    /* ================= 连接状态 ================= */
    var ws = null;
    var opts = null;
    var reconnectTimer = null;
    var backoff = 1000;
    var lastStatus = '';
    var memSeats = {};   // sessionStorage 不可用时的退化存储（隐私模式等）
    // 被别的页面接管（同一个座位被新连接顶掉）：收到 fatal 错误的连接不再重连。
    // 不设这个标记的话，两个标签页会互相把对方顶下去，永远在抢同一个座位。
    var fatalStop = false;

    /** 多标签页支持开关：存在 path=/ 的 Cookie 里，由设置页改（lib/play-prefs.js）。 */
    function multiTab() {
        try {
            return !!(global.PlayPrefs && global.PlayPrefs.get().multiTab);
        } catch (e) {
            return false;
        }
    }

    function wsUrl() {
        // 主机名用 SERVER_IP、协议跟着页面走（https → wss）。
        // ServerUrl 由 lib/server-url.js 提供（五个 play 页面都引了）；
        // 真没加载到就退回同源，至少别让页面连都连不上。
        if (global.ServerUrl) return global.ServerUrl.ws(WS_PATH);
        return (location.protocol === 'https:' ? 'wss://' : 'ws://') + location.host + WS_PATH;
    }

    function setStatus(s) {
        if (s === lastStatus) return;
        lastStatus = s;
        if (opts && opts.onStatus) {
            try { opts.onStatus(s); } catch (e) { /* 回调异常不能拖垮连接 */ }
        }
    }

    function fire(name, arg1, arg2) {
        if (!opts || typeof opts[name] !== 'function') return;
        try { opts[name](arg1, arg2); } catch (e) { reportErr(e); }
    }

    function reportErr(e) {
        if (global.console && console.error) console.error('[play]', e);
    }

    function open() {
        if (ws && (ws.readyState === 0 || ws.readyState === 1)) return; // CONNECTING / OPEN
        if (reconnectTimer) { clearTimeout(reconnectTimer); reconnectTimer = null; }

        setStatus('wait');

        var sock;
        try {
            sock = new WebSocket(wsUrl());
        } catch (e) {
            scheduleReconnect();
            return;
        }
        ws = sock;

        sock.onopen = function () {
            if (ws !== sock) return;
            backoff = 1000;
            setStatus('ok');
            fire('onOpen');
        };

        sock.onmessage = function (ev) {
            if (ws !== sock) return;
            handleFrame(ev.data);
        };

        sock.onclose = function () {
            if (ws !== sock) return;
            ws = null;
            setStatus('down');
            // 被别的页面接管了座位：这条连接本来就该结束，重连只会把对方再顶下去
            if (fatalStop) return;
            scheduleReconnect();
        };

        // onerror 之后一定会有 onclose，这里不重复排重连
        sock.onerror = function () { /* noop */ };
    }

    function scheduleReconnect() {
        if (reconnectTimer) clearTimeout(reconnectTimer);
        var delay = backoff;
        reconnectTimer = setTimeout(function () {
            reconnectTimer = null;
            open();
        }, delay);
        backoff = Math.min(backoff * 2, BACKOFF_MAX);
    }

    function handleFrame(raw) {
        var msg;
        try { msg = JSON.parse(raw); } catch (e) { return; }
        if (!msg || !msg.type) return;

        if (msg.type === 'joined') {
            fire('onJoined', msg);
        } else if (msg.type === 'state') {
            fire('onState', msg);
        } else if (msg.type === 'roomList') {
            fire('onRoomList', msg.rooms || []);
        } else if (msg.type === 'closed') {
            // 房主解散了房间：先清掉本页存的座位，再让页面决定回哪
            if (msg.room) clearSeat(msg.room);
            fire('onClosed', msg);
        } else if (msg.type === 'err') {
            if (msg.fatal) {
                // 这个座位被另一个页面接管了：本页到此为止，不再重连。
                // 页面收到 onFatal 后自己回大厅 —— 留着旧界面只会让人以为还能操作。
                fatalStop = true;
                setStatus('down');
                fire('onFatal', msg.text || '该座位已在别的页面登录');
                return;
            }
            // resume 被拒（座位不归这个账号 / 座位已失效）时，本页存的 seat 已经没用了。
            // 先把它清掉：页面的 6 秒兜底计时器随后会把本页退回大厅，
            // 而清掉之后即使再重连也不会拿同一个 id 反复撞同一堵墙。
            if (msg.code === 'SEAT_MISMATCH' && resumeRoom) clearSeat(resumeRoom);
            // join 被拒（房间不存在 / 已开局 / 已满）时同样要放弃待办：
            // 不放弃的话，之后每掉一次线、每重连一次都会再发一次同一个 join，
            // 页面就一直在「重连 → 被拒 → 再来」的循环里刷同一条 toast。
            if (pendingRoom) dropPending();
            // 已经是另一间房的房主：先问用户要不要解散旧房（详见 handleHosting）。
            // 处理完就不再往下发，免得页面再弹一条「你已经有一间房了」的 toast。
            if (msg.code === 'HOSTING' && handleHosting(msg)) return;
            // 第二个参数透传结构化原因码（T7 不可出原因契约）：
            // 只有斗地主页的 onError 会读它；其它游戏的 onError 只收一个参数，天然忽略第二个。
            fire('onError', msg.text || '出错了', msg.code);
        }
    }

    /**
     * 建立（或复用）连接。
     * opts = { game, onOpen, onState, onJoined, onRoomList, onError, onClosed, onFatal, onStatus }
     *
     * onFatal：座位被另一个页面接管（多标签页支持关闭时才会发生）。收到后本页不再重连。
     */
    function connect(o) {
        opts = o || {};
        lastStatus = '';
        fatalStop = false;
        resumeRoom = '';
        if (ws && (ws.readyState === 0 || ws.readyState === 1)) {
            // 已经连着就不重开：只把圆点拨回正确状态（CONNECTING 时还得等）
            setStatus(ws.readyState === 1 ? 'ok' : 'wait');
            return;
        }
        open();
    }

    /** 合盖唤醒 / 网络恢复时的补连：已经 OPEN 或 CONNECTING 就什么都不做 */
    function wake() {
        if (document.visibilityState && document.visibilityState !== 'visible') return;
        if (ws && (ws.readyState === 0 || ws.readyState === 1)) return;
        backoff = 1000;
        open();
    }

    // 最近一次 resume 的房号：收到「座位不是你的」时要把这条 seat 记录清掉，
    // 否则页面 6 秒兜底回大厅之前，任何一次重连都会拿同一个 id 再撞一次。
    var resumeRoom = '';

    // 最近一次 join / resume 的房号：收到「座位不是你的」时要清掉那条 seat 记录，
    // 否则页面 6 秒兜底回大厅之前，任何一次重连都会拿同一个 id 再撞一次。
    var resumeRoom = '';

    function send(obj) {
        if (!ws || ws.readyState !== 1) return false;
        // join / resume 都带上当前的多标签页开关：服务端据此决定「接管旧座位」还是「新开一个」。
        // 在这里统一注入，比让每个页面自己拼更不容易漏。
        if (obj && (obj.type === 'join' || obj.type === 'resume') && obj.multiTab === undefined) {
            obj.multiTab = multiTab();
        }
        if (obj && (obj.type === 'join' || obj.type === 'resume')) resumeRoom = normRoom(obj.room);
        try {
            ws.send(JSON.stringify(obj));
            return true;
        } catch (e) {
            return false;
        }
    }

    function action(name, data) {
        return send({ type: 'action', action: name, data: data || {} });
    }

    function chat(text, scope) {
        return send({ type: 'chat', text: text, scope: scope === 'wolves' ? 'wolves' : 'public' });
    }

    /* ================= sessionStorage（房号 → seatId） ================= */
    function normRoom(room) {
        return String(room || '').toUpperCase();
    }

    function getSeat(room) {
        var key = SEAT_PREFIX + normRoom(room);
        try {
            return sessionStorage.getItem(key) || '';
        } catch (e) {
            return memSeats[normRoom(room)] || '';
        }
    }

    function setSeat(room, seat) {
        var r = normRoom(room);
        if (!r) return;
        try {
            sessionStorage.setItem(SEAT_PREFIX + r, seat);
            sessionStorage.setItem(LAST_ROOM_KEY, r);
        } catch (e) {
            memSeats[r] = seat;
        }
    }

    function clearSeat(room) {
        var r = normRoom(room);
        try { sessionStorage.removeItem(SEAT_PREFIX + r); } catch (e) { /* noop */ }
        delete memSeats[r];
    }

    function lastRoom() {
        try {
            return sessionStorage.getItem(LAST_ROOM_KEY) || '';
        } catch (e) {
            return '';
        }
    }

    /* ================= 进房（大厅点房间 / ?room= 链接 / 输入房号，四个页面共用） ================= */

    /** 取一个查询参数。解码失败就按原文返回，别让一个坏参数把整段启动脚本抛掉。 */
    function param(name) {
        var parts = (location.search || '').replace(/^\?/, '').split('&');
        for (var i = 0; i < parts.length; i++) {
            var kv = parts[i];
            if (!kv) continue;
            var at = kv.indexOf('=');
            var k = at < 0 ? kv : kv.slice(0, at);
            var v = at < 0 ? '' : kv.slice(at + 1);
            var key;
            try { key = decodeURIComponent(k); } catch (e) { key = k; }
            if (key !== name) continue;
            try { return decodeURIComponent(v.replace(/\+/g, ' ')); } catch (e) { return v; }
        }
        return '';
    }

    /** 链接里带的房号（已归一化）；没有则返回 '' */
    function wantRoom() {
        return normRoom((param('room') || '').replace(/\s+/g, ''));
    }

    /** 在大厅列表里按房号找房间；找不到返回 null */
    function findRoom(rooms, id) {
        var want = normRoom(id);
        for (var i = 0; i < (rooms || []).length; i++) {
            if (normRoom(rooms[i] && rooms[i].id) === want) return rooms[i];
        }
        return null;
    }

    // 想进、但还没真正 join 的房号。没连上时先记在这里，
    // 等重新连上、拿到房间列表之后再进（见 autoJoinPending）。
    var pendingRoom = '';

    function setPending(roomId) {
        pendingRoom = normRoom(roomId);
    }

    /**
     * 拿到房间列表后把「记下来的房号」真正加入。
     *
     * **已开局的不自动 join**：服务端一定会拒，玩家还得自己关掉那条红字，
     * 不如停在列表里明说一句。返回 'none' | 'join' | 'started'。
     */
    function autoJoinPending(rooms) {
        if (!pendingRoom) return 'none';
        var rid = pendingRoom;
        pendingRoom = '';
        var r = findRoom(rooms, rid);
        if (r && r.phase && r.phase !== 'waiting') return 'started';
        // 列表里查不到也照发：服务端会回「房间不存在」，比一声不响强
        send({ type: 'join', room: rid });
        return 'join';
    }

    /**
     * 连接已经死了（收到 fatal 后本页不再自动重连）时补一条。
     *
     * fatal 停机是为了避免两个标签页互相顶号；但停完还不许用户点一下救回来，
     * 页面就只能靠刷新 —— 用户操作触发的重连不在此列，所以这里放行。
     */
    function ensureLink() {
        if (ws && (ws.readyState === 0 || ws.readyState === 1)) return;
        fatalStop = false;
        backoff = 1000;
        open();
    }

    /**
     * 请求进房：连着就直接 join（原因由服务端给），
     * 没连上就记下来、顺手补一条连接，连上后再进 —— 否则断线时点「加入」毫无反应。
     * 返回是否已经发出去。
     */
    function requestJoin(roomId) {
        var rid = normRoom(roomId);
        if (!rid) return false;
        if (send({ type: 'join', room: rid })) return true;
        pendingRoom = rid;
        ensureLink();
        return false;
    }

    /** 放弃「连上后再自动进」这个待办（加入被拒时要清掉，否则每次重连都再撞一次）。 */
    function dropPending() {
        pendingRoom = '';
    }

    /* ================= 建房 / 进房（一个人同时只能当一间房的房主） ================= */

    // 上一次 create 的意图：收到 HOSTING 拒绝后要拿它重发，页面不必再传一遍参数
    var lastCreate = null;
    // 正在等用户回答「要不要解散旧房」，避免连点按钮弹出好几个确认框
    var askingDisband = false;

    /**
     * 建房间。
     *
     * 一个人同时只能当一间房的房主 —— 服务端发现你已经是房主时会回一条
     * `code:"HOSTING"` 的错（带着旧房号），这里问一句；确认后带 `disband:true`
     * 重发，旧房解散、新房建起，旧房里其他人会收到 `closed` 回大厅。
     *
     * 为什么确认放在前端而不是服务端自己建：解散是一屋子人的事，
     * 不该因为房主点了「创建」就静默发生。
     */
    function createRoom(game, title) {
        lastCreate = { game: game, title: title || '' };
        if (!send({ type: 'create', game: game, name: title || '' })) {
            ensureLink();
            return false;
        }
        return true;
    }

    /**
     * 收到 HOSTING 拒绝：问一句，用户同意就退出旧房重发。返回 true 表示已处理。
     *
     * 同一个原因码覆盖两种意图 —— 服务端用 `intent` 区分：
     * - `intent:"create"`（默认）：你当着房主又要建新房 → 解散旧的再建；
     * - `intent:"join"`：你当着房主又要进别人的房 → 退出旧房再进。
     * 两种情况都必须**用户先点头**：旧房里可能还有别人，静默解散等于把人踢回大厅。
     */
    function handleHosting(msg) {
        if (askingDisband) return true;
        var joining = msg.intent === 'join';
        var old = msg.title || msg.room || '现有房间';
        // 重发时用的意图：join 时目标房号在 msg.target，create 时在 lastCreate
        var target = msg.target || '';
        if (!joining && !lastCreate) return false;

        askingDisband = true;
        var ok = false;
        try {
            ok = window.confirm(joining
                ? ('你正在当房间「' + old + '」的房主。\n' +
                    '加入别的房间会先退出它 —— 要退出「' + old + '」、加入这间吗？\n' +
                    '（退出后那间房会解散，房里的其他人会被送回大厅）')
                : ('你已经是房间「' + old + '」的房主了。\n' +
                    '一个人同时只能当一间房的房主 —— 要解散它、另开新房间吗？\n' +
                    '（解散后房里的其他人会被送回大厅）'));
        } finally {
            askingDisband = false;
        }
        if (!ok) return true;

        if (joining) {
            if (!target) return true;
            send({ type: 'join', room: target, disband: true });
            return true;
        }
        var c = lastCreate;
        send({ type: 'create', game: c.game, name: c.title || '', disband: true });
        return true;
    }

    /**
     * 点大厅里的一个房间。
     * 别的游戏就跳过去（目标页带着 ?room= 会自己进），同游戏就直接进房。
     * 已开局的房间只提示、不发 join —— 那条「游戏已经开始，无法加入」本来也拦得住，
     * 但让人白跳一次再吃一条红字没意义。
     */
    function enterRoom(r, game, join) {
        if (!r || !r.id) return;
        var id = normRoom(r.id);
        if (r.game && game && r.game !== game) {
            location.href = '/resources/play/' + r.game + '.html?room=' + encodeURIComponent(id);
            return;
        }
        if (r.phase && r.phase !== 'waiting') {
            toast('房间 ' + id + ' 已经开始，等这一局结束再进');
            return;
        }
        if (typeof join === 'function') join(id);
        else requestJoin(id);
    }

    /* ================= DOM 小工具 ================= */
    function esc(s) {
        return String(s === null || s === undefined ? '' : s)
            .replace(/&/g, '&amp;')
            .replace(/</g, '&lt;')
            .replace(/>/g, '&gt;')
            .replace(/"/g, '&quot;')
            .replace(/'/g, '&#39;');
    }

    /** el('div', 'cls', '文本')：cls 可为空，文本一律走 textContent（天然安全） */
    function el(tag, cls, text) {
        var n = document.createElement(tag);
        if (cls) n.className = cls;
        if (text !== undefined && text !== null) n.textContent = String(text);
        return n;
    }

    function clear(node) {
        if (!node) return;
        while (node.firstChild) node.removeChild(node.firstChild);
    }

    function $(id) {
        return document.getElementById(id);
    }

    /* ================= 文案 ================= */
    var GAME_NAMES = { undercover: '谁是卧底', werewolf: '狼人杀', uno: 'UNO', doudizhu: '斗地主' };

    function gameName(g) {
        return GAME_NAMES[g] || '游戏';
    }

    var PHASE_NAMES = {
        waiting: '等待中',
        playing: '讨论中',
        voting: '投票中',
        night: '夜晚',
        day: '白天讨论',
        vote: '投票中',
        finished: '已结束'
    };

    /**
     * 阶段文案。
     *
     * `playing` 在卧底局里是「讨论中」，但 UNO 的对局中也叫 `playing` —— 不区分游戏的话
     * 大厅会把一局正在打的 UNO 显示成「讨论中」，玩家会以为在等谁发言。
     * [game] 是可选参数：不传就保持原来的行为，既有页面不用改。
     */
    function phaseName(p, game) {
        if (game === 'uno' && p === 'playing') return '对局中';
        if (game === 'doudizhu') {
            if (p === 'bidding') return '叫分中';
            if (p === 'playing') return '出牌中';
        }
        return PHASE_NAMES[p] || (p || '');
    }

    var ROLE_NAMES = {
        undercover: '卧底',
        civilian: '平民',
        blank: '空白',
        wolf: '狼人',
        seer: '预言家',
        witch: '女巫',
        guard: '守卫',
        villager: '平民',
        // 预言家查验结果现在只下发 good / bad，不再是具体角色名
        good: '好人',
        bad: '坏人'
    };

    function roleName(role) {
        if (!role) return '';
        return ROLE_NAMES[role] || role;
    }

    /* ================= 发言 / 投票提示（两个页面共用，别各写一份） ================= */

    /** 我是否还活着：服务端只在 players[].me 上标自己，找不到就按活着算 */
    function iAmAlive(state) {
        var ps = (state && state.players) || [];
        for (var i = 0; i < ps.length; i++) {
            if (ps[i] && ps[i].me) return ps[i].alive !== false;
        }
        return true;
    }

    /** 我的座位 id（找不到返回 ''） */
    function myId(state) {
        var ps = (state && state.players) || [];
        for (var i = 0; i < ps.length; i++) {
            if (ps[i] && ps[i].me) return ps[i].id || '';
        }
        return '';
    }

    /**
     * 本轮讨论还差几个人发言。
     * 优先用服务端下发的 state.speakNeeded；没给就按
     * 「在线 + 存活 + 不在 state.spoken 里」自己数一遍。
     */
    function remainSpeak(state) {
        if (!state) return 0;
        var need = state.speakNeeded;
        if (need && typeof need.length === 'number') return need.length;
        var spoken = {};
        var list = state.spoken || [];
        for (var i = 0; i < list.length; i++) spoken[list[i]] = true;
        var ps = state.players || [];
        var n = 0;
        for (var j = 0; j < ps.length; j++) {
            var p = ps[j];
            if (!p || p.alive === false || p.online === false) continue;
            if (!spoken[p.id]) n++;
        }
        return n;
    }

    /** 我此刻是否还需要发言：优先 state.canSpeak，没给就按 speakNeeded 里有没有我 */
    function needSpeak(state) {
        if (!state) return false;
        if (typeof state.canSpeak === 'boolean') return state.canSpeak;
        var need = state.speakNeeded;
        if (!need || typeof need.length !== 'number') return false;
        var me = state.seat || myId(state);
        for (var i = 0; i < need.length; i++) {
            if (need[i] === me) return true;
        }
        return false;
    }

    /** 讨论阶段的发言提示（卧底 playing / 狼人杀 day）；其他阶段返回 '' */
    function speakHint(state) {
        if (!state) return '';
        if (state.phase !== 'playing' && state.phase !== 'day') return '';
        if (needSpeak(state)) return '请先在下方发言，全员发言后自动开始投票。';
        if (!iAmAlive(state)) return '你已出局，可以看全场身份，但不能再发言了。';
        var n = remainSpeak(state);
        if (n > 0) return '已发言，等待其他玩家（还差 ' + n + ' 人）。';
        return '已发言，等待其他玩家发言结束…';
    }

    /**
     * 我此刻还能不能发言。
     *
     * 对局中出了局就不许说话（服务端也会拒），否则被投出去的人还能继续带节奏，
     * 投票等于白投。等待期与结束后不限 —— 那时没有「出局」这回事。
     * 观战者（压根没进场，比如自设词组的房主）不算出局，照常能说。
     */
    function canChat(state) {
        if (!state) return false;
        var phase = state.phase;
        if (phase === 'waiting' || phase === 'finished' || !phase) return true;
        if (iAmAlive(state)) return true;
        return spectatorMe(state);
    }

    /** 我是不是观战者（没进场，与「出局」不同） */
    function spectatorMe(state) {
        var ps = (state && state.players) || [];
        for (var i = 0; i < ps.length; i++) {
            if (ps[i] && ps[i].me) return ps[i].spectating === true;
        }
        return false;
    }

    /** 已投票 / 已弃票后的等待提示；还没表态返回 '' */
    function voteWaitHint(state) {
        if (!state || !state.myVoted) return '';
        return '已提交（投票 / 弃票），等待其他玩家…';
    }

    /** 自动结算倒计时文案；秒数不是正数时返回 '' */
    function secsText(sec) {
        var n = Number(sec);
        if (!(n > 0)) return '';
        return Math.floor(n) + ' 秒后自动结算';
    }

    /**
     * 按 [canChat] 开关发言框。
     *
     * 出局后**禁用**而不是隐藏：藏掉输入栏，玩家会以为页面出了问题；
     * 灰着并写明原因，他才知道自己是被投出去了、还能看别人说。
     */
    function syncChatBar(input, btn, state) {
        var ok = canChat(state);
        if (input) {
            input.disabled = !ok;
            input.placeholder = ok ? '说点什么…' : '你已出局，只能旁观';
        }
        if (btn) btn.disabled = !ok;
    }

    /* ================= 房间列表 ================= */
    /**
     * 把 roomList 画进 node。
     * onPick(room)：点某个房间时回调（由页面决定跳转还是直接 join）。
     * 已开局的房间在标签上写清楚，点它不会白跳一次再吃一条「已经开始」的红字。
     */
    function renderRooms(node, rooms, onPick) {
        clear(node);
        if (!rooms || !rooms.length) {
            node.appendChild(el('div', 'empty', '还没有人开房'));
            return;
        }
        rooms.forEach(function (r) {
            var started = !!(r && r.phase && r.phase !== 'waiting');
            var b = el('button', 'room-item' + (started ? ' started' : ''));
            b.type = 'button';
            b.appendChild(el('span', 'ri-id', r.id || ''));
            // 房间别名（创建时填的那一栏）：没有就用游戏名，别留一个空位
            if (r.title) b.appendChild(el('span', 'ri-title', r.title));
            b.appendChild(el('span', 'ri-game', gameName(r.game)));
            var meta = (r.players || 0) + ' 人 · ' + phaseName(r.phase, r.game);
            b.appendChild(el('span', 'ri-meta', meta));
            b.onclick = function () { if (onPick) onPick(r); };
            node.appendChild(b);
        });
    }

    /* ================= 玩家列表 ================= */
    /**
     * 用 state.players 画玩家列表。role 非 null 时显示身份标签
     * （服务端只在「该我可见」与 finished 时才填 role，前端不自己猜）。
     */
    function renderPlayers(node, state) {
        clear(node);
        var players = (state && state.players) || [];
        if (!players.length) {
            node.appendChild(el('div', 'empty', '还没有玩家'));
            return;
        }
        // 只在开局前给房主「移出」按钮：对局中踢人会让存活名单与人数校验错位，
        // 服务端也拒。能移出的是**离线的人**和 **AI** —— AI 恒 online，
        // 若沿用「只踢离线的」那条判据，加错一个 AI 就再也清不掉了。
        var canKick = state && state.isHost && state.phase === 'waiting';
        players.forEach(function (p) {
            var row = el('div', 'player' + (p.me ? ' me' : '') + (p.alive === false ? ' dead' : ''));
            row.appendChild(el('span', 'p-name', p.name || '玩家'));

            if (p.me) row.appendChild(el('span', 'tag tag-me', '我'));
            if (p.role) row.appendChild(el('span', 'tag tag-role', roleName(p.role)));
            if (p.spectating) {
                // 观战者不是「出局」—— 他本来就没进场，标成出局会让人以为他被投掉了
                row.appendChild(el('span', 'tag', '观战'));
            } else {
                row.appendChild(el('span', 'tag ' + (p.alive === false ? 'tag-dead' : 'tag-alive'),
                    p.alive === false ? '出局' : '存活'));
            }
            if (p.ai) row.appendChild(el('span', 'tag tag-ai', '机器人'));
            if (p.online === false) row.appendChild(el('span', 'tag', '离线'));
            if (canKick && !p.me && (p.ai || p.online === false)) {
                var kick = el('button', 'tag kick', '移出');
                kick.type = 'button';
                kick.onclick = function () {
                    if (!window.confirm('把 ' + (p.name || '该玩家') + ' 移出房间？')) return;
                    send({
                        type: 'action',
                        action: 'kick',
                        data: { seat: p.id }
                    });
                };
                row.appendChild(kick);
            }

            node.appendChild(row);
        });
    }

    /* ================= 日志 / 聊天合并区 ================= */
    function renderLog(node, log) {
        var stick = node.scrollHeight - node.scrollTop - node.clientHeight < 40;
        clear(node);
        var list = log || [];
        if (!list.length) {
            node.appendChild(el('div', 'log-empty', '还没有消息'));
            return;
        }
        list.forEach(function (item) {
            var row = el('div', 'log-row' + (item.by ? '' : ' sys') +
                (item.scope === 'wolves' ? ' wolf-only' : ''));
            if (item.scope === 'wolves') row.appendChild(el('span', 'tag tag-wolf', '狼'));
            if (item.by) {
                row.appendChild(el('span', 'log-by', String(item.by) + '：'));
            }
            // 日志内容可能含用户输入（聊天），一律走 textContent，绝不拼 HTML
            row.appendChild(document.createTextNode(String(item.text === null || item.text === undefined ? '' : item.text)));
            node.appendChild(row);
        });
        if (stick) node.scrollTop = node.scrollHeight;
    }

    /* ================= 复制房号 ================= */
    /**
     * 优先 navigator.clipboard（需要安全上下文），
     * 退回 document.execCommand('copy')，都失败就 prompt 让用户手抄。
     */
    function copyText(text, done) {
        function fallback() {
            var ta = document.createElement('textarea');
            ta.value = text;
            ta.setAttribute('readonly', '');
            ta.style.position = 'fixed';
            ta.style.left = '-9999px';
            ta.style.top = '0';
            document.body.appendChild(ta);
            var ok = false;
            try {
                ta.select();
                ok = document.execCommand('copy');
            } catch (e) {
                ok = false;
            }
            document.body.removeChild(ta);
            if (ok) {
                if (done) done(true);
            } else {
                // 最后兜底：弹框让人自己抄（prompt 的内容仍可手动选中）
                window.prompt('复制失败，请手动复制房号：', text);
                if (done) done(false);
            }
        }

        if (navigator.clipboard && navigator.clipboard.writeText) {
            navigator.clipboard.writeText(String(text)).then(function () {
                if (done) done(true);
            }, fallback);
        } else {
            fallback();
        }
    }

    /* ================= 浮动提示 ================= */
    var toastEl = null;
    var toastTimer = null;

    function toast(msg) {
        if (!toastEl) {
            toastEl = el('div', 'toast');
            document.body.appendChild(toastEl);
        }
        toastEl.textContent = String(msg);
        toastEl.className = 'toast show';
        if (toastTimer) clearTimeout(toastTimer);
        toastTimer = setTimeout(function () {
            toastEl.className = 'toast';
        }, 1800);
    }

    /* ================= 正课时段开关（与视频模块共用同一份状态） ================= */

    var PLAY_STATUS_URL = '/playStatus';
    var PLAY_STATUS_INTERVAL = 20000;
    var leavingForClass = false;

    /**
     * 轮询 `/playStatus`，`open:false` 时整页跳去课表。
     *
     * 为什么要前端轮询：服务端只能拒绝**新**请求，已经在房间里的人不会自己走
     * （对局状态全在服务端内存里，页面这一侧毫无察觉）。视频模块的 video/common.js
     * 用的是同一套做法、同一个判据（VideoGate.availableTo），两边行为保持一致。
     *
     * control 用户拿到的恒为 true（服务端豁免），所以控制端自己不会被踢走。
     * 20 秒一次：正课开始最多晚 20 秒被请出去，对服务器负载可忽略。
     */
    function checkPlayGate() {
        // file:// 直开没有服务端，别轮询
        if (!(location.protocol === 'http:' || location.protocol === 'https:')) return;
        if (leavingForClass) return;
        fetch(PLAY_STATUS_URL, { cache: 'no-store' })
            .then(function (res) { return res.ok ? res.json() : null; })
            .then(function (o) {
                if (o && o.open === false && !leavingForClass) {
                    leavingForClass = true;
                    // replace 而不是 assign：别把"被请出去"记进历史，用户按后退不会再回来。
                    // 跳走之前断开 WS，别让服务端多留一条等心跳超时的死连接。
                    try { if (ws) ws.close(); } catch (e) { /* 已经关了就别管 */ }
                    location.replace('/resources/timetable.html');
                }
            })
            .catch(function () { /* 网络抖一下不算关闭，下次再查 */ });
    }

    if (document.readyState === 'loading') {
        document.addEventListener('DOMContentLoaded', checkPlayGate);
    } else {
        checkPlayGate();
    }
    setInterval(checkPlayGate, PLAY_STATUS_INTERVAL);

    // 切回标签页立刻查一次，别让用户盯着一个已经该关掉的页面
    document.addEventListener('visibilitychange', function () {
        if (!document.hidden) checkPlayGate();
    });

    global.Play = {
        connect: connect,
        send: send,
        action: action,
        chat: chat,
        wake: wake,
        esc: esc,
        el: el,
        clear: clear,
        $: $,
        wsUrl: wsUrl,
        getSeat: getSeat,
        setSeat: setSeat,
        clearSeat: clearSeat,
        lastRoom: lastRoom,
        multiTab: multiTab,
        param: param,
        wantRoom: wantRoom,
        findRoom: findRoom,
        requestJoin: requestJoin,
        createRoom: createRoom,
        autoJoinPending: autoJoinPending,
        setPending: setPending,
        dropPending: dropPending,
        ensureLink: ensureLink,
        enterRoom: enterRoom,
        gameName: gameName,
        phaseName: phaseName,
        roleName: roleName,
        renderRooms: renderRooms,
        renderPlayers: renderPlayers,
        remainSpeak: remainSpeak,
        speakHint: speakHint,
        canChat: canChat,
        syncChatBar: syncChatBar,
        voteWaitHint: voteWaitHint,
        secsText: secsText,
        renderLog: renderLog,
        copyText: copyText,
        toast: toast
    };

    // 回到前台 / 网络恢复时补一次连接检查（内部会先判 readyState，避免多插一条连接）
    document.addEventListener('visibilitychange', wake);
    global.addEventListener('online', wake);
})(window);
