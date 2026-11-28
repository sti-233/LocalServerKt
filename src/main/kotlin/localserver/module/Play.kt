package localserver.module

import localserver.game.GameEngine
import localserver.game.GameLimits
import localserver.game.Games
import localserver.game.PlayError
import localserver.game.Room
import localserver.game.Seat
import localserver.utils.Logger
import localserver.utils.Util

import io.ktor.server.auth.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.server.websocket.*
import io.ktor.websocket.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ClosedReceiveChannelException
import kotlinx.coroutines.channels.ClosedSendChannelException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.*
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 「Play」派对游戏模块：谁是卧底 + 狼人杀 + UNO + 斗地主。
 *
 * 房间状态全在内存里（重启即丢，这是刻意的：没有值得持久化的东西，落盘反而要处理
 * 版本演进的兼容问题）。HTTP 只负责把三个页面 URL 跳到静态资源，房间列表走 WS 的
 * `lobby` 消息 —— 一种机制打天下，不必再维护一套 REST。
 *
 * 规则与状态机在 `localserver.game`（[GameEngine] 及其子类、[Room]、[Seat]），
 * 这里只留「页面入口 + WebSocket 收发 + 广播」。
 */
object Play {

    // 游戏名与容量上限的真实定义在 game/PlayModel.kt（[Games] / [GameLimits]）：
    // 那里是「规则侧」能用的地方，这里是同一批名字的对外出口 —— 前端协议与测试里的
    // `Play.UNO` 写法一个都不用改。
    const val UNDERCOVER = Games.UNDERCOVER
    const val WEREWOLF = Games.WEREWOLF

    /** 卡牌游戏。注意它是**回合制**的，不走「发言 → 投票」链路，见 [GameEngine.usesDiscussFlow]。 */
    const val UNO = Games.UNO

    /** 斗地主：三人局（1 真人 + 最多 2 AI）回合制牌类，同样不走「发言 → 投票」链路。 */
    const val DOUDIZHU = Games.DOUDIZHU

    /** 引擎认识的全部游戏名。新增游戏必须同时加进 [Games.ALL] 与 [Room.engine] 的 when。 */
    val GAMES = Games.ALL

    private const val LOG_LIMIT = 100
    private const val IDLE_ROOM_MS = 10L * 60 * 1000

    /** 与 [GameLimits.MAX_SEATS] 是同一个值，见那边的说明。 */
    internal const val MAX_SEATS = GameLimits.MAX_SEATS

    /** 与 [GameLimits.MAX_AI_PER_ROOM] 是同一个值，见那边的说明。 */
    internal const val MAX_AI_PER_ROOM = GameLimits.MAX_AI_PER_ROOM

    /** UNO 的人数上限是 10（官方口径），房间座位上限仍按 [MAX_SEATS] —— 引擎自己会校验。 */

    /** 房号字母表：去掉 0/O/1/I，念出来不会混。 */
    private const val CODE_CHARS = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"

    private val random = SecureRandom()

    /** 房间表。`internal` 是为了测试能直接清空/检查。 */
    internal val rooms = ConcurrentHashMap<String, Room>()

    /** 座位 -> 出站队列。键是 `房号|座位号`，一个座位同时只有一条连接。 */
    private val conns = ConcurrentHashMap<String, Channel<String>>()

    // ===== 秒级心跳：讨论/投票的自动推进 =====

    private val tickerScope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    private val tickerStarted = AtomicBoolean(false)

    /**
     * 起一次心跳就够了。
     *
     * 为什么需要心跳：投票/讨论的推进条件里有「时间」（全员表态后 5 秒、兜底超时），
     * 而这两个都不由任何一条客户端消息触发 —— 没有定时器的话，最后一个玩家投完票
     * 就再也没人叫醒服务端，整局停在投票阶段。
     */
    private fun ensureTicker() {
        if (!tickerStarted.compareAndSet(false, true)) return
        tickerScope.launch {
            while (true) {
                delay(1_000)
                try {
                    tickAll()
                } catch (e: Exception) {
                    Logger.error("Play tick failed: ${e.message}")
                }
            }
        }
    }

    private fun tickAll() {
        rooms.values.forEach { room ->
            synchronized(room) {
                // 一间人都走光的房子不该继续吃心跳：只剩 AI 的对局没有任何真人看得到，
                // 计时器每拍都会替离线者推进一整个回合，等 sweep 把它回收时房间已经
                // 莫名其妙打完好几步了。停下来只是「暂停」，谁 resume 回来就继续走。
                if (room.seats.values.none { it.online && !it.isAI }) return@synchronized
                val changed = room.engine.tick(room)
                // 有倒计时就每秒推一次，否则前端的数字会停在拿到 state 的那一刻
                if (changed || room.engine.countdownActive) broadcast(room)
            }
        }
    }

    internal fun resetForTest() {
        rooms.clear()
        conns.clear()
    }

    // ===== 路由 =====

    fun Route.playRoute() {
        authenticate("auth") {
            get("/play") { call.respondRedirect("/resources/play/index.html") }
            get("/play/undercover") { call.respondRedirect("/resources/play/undercover.html") }
            get("/play/werewolf") { call.respondRedirect("/resources/play/werewolf.html") }
            get("/play/uno") { call.respondRedirect("/resources/play/uno.html") }
            get("/play/doudizhu") { call.respondRedirect("/resources/play/doudizhu.html") }
        }
        playWs()
    }

    private fun Route.playWs() = authenticate("auth") {
        webSocket("/play/ws") {
            val ip = call.request.local.remoteAddress
            // 账号标识：房间里的显示名就取 userList.json 里登记的名字，
            // 未登记的 IP 才退化成按座位顺序的「玩家N」。
            // ownerKey 仍然带上前缀（user:/ip:），只用于认「同一个人掉线回来该坐哪」，
            // 不发给前端。
            val userName = runCatching { Util.getUserName(ip) }
                .getOrNull()
                ?.takeIf { it.isNotBlank() }
            val ownerKey = userName?.let { "user:$it" } ?: "ip:$ip"
            val displayName = userName ?: ""

            val session = this
            val outbox = Channel<String>(capacity = 64)
            val writer = launch {
                try {
                    for (f in outbox) session.send(Frame.Text(f))
                } catch (e: CancellationException) {
                    // 每条连接收尾时都会 cancel 这个协程（见 finally），对端断开时外形也会被取消。
                    // 这是正常终止，记成 "writer stopped" 只会把日志刷成一片红。
                    throw e
                } catch (e: ClosedSendChannelException) {
                    // 对端已经关了（浏览器刷新/关标签页时常见），同样不需要记日志
                } catch (e: Exception) {
                    Logger.debug("Play writer stopped: ${e.message}")
                }
            }

            var boundRoom: String? = null
            var boundSeat: String? = null

            fun frame(o: JsonObject) {
                outbox.trySend(o.toString())
            }

            /**
             * 向客户端发一条错误帧。[code] 非空时附带结构化原因码（T7 不可出原因数据契约），
             * 为空时帧结构保持原样 `{type,text}`，兼容所有既有调用。
             */
            fun err(text: String, code: String? = null) {
                frame(buildJsonObject {
                    put("type", JsonPrimitive("err"))
                    put("text", JsonPrimitive(text))
                    if (code != null) put("code", JsonPrimitive(code))
                })
            }

            /**
             * 绑上（房号, 座位）。
             *
             * @param takeover 非 null 表示这是「同一个账号又开了一页」的接管：
             *   旧连接会收到一条 `fatal` 的错误帧并断开。前端看到 `fatal` 就不再重连 ——
             *   不标记的话两个标签页会互相把对方顶下去，永远在抢同一个座位。
             */
            fun bind(roomId: String, seatId: String, takeover: String? = null) {
                val key = "$roomId|$seatId"
                val existing = conns[key]
                // 同一座位在别处登录：先告诉旧页面一声，再掐掉它的出站队列。
                // **同一个 outbox 就跳过** —— 本页在自己那间房里再点一次「加入」时，
                // 这里拿到的就是自己的队列：当成「被别人顶号」处理的话，
                // 会先给自己发一条 fatal、再把队列关掉，页面直接被打回大厅且再也发不出帧。
                if (existing != null && existing !== outbox) {
                    existing.trySend(buildJsonObject {
                        put("type", JsonPrimitive("err"))
                        put("text", JsonPrimitive(takeover ?: "该座位已在别的页面登录"))
                        if (takeover != null) put("fatal", JsonPrimitive(true))
                    }.toString())
                    existing.close()
                }
                conns[key] = outbox
                boundRoom = roomId
                boundSeat = seatId
            }

            fun sendJoined(room: Room, seatId: String) {
                frame(buildJsonObject {
                    put("type", JsonPrimitive("joined"))
                    put("room", JsonPrimitive(room.id))
                    put("seat", JsonPrimitive(seatId))
                    put("name", JsonPrimitive(room.nameOf(seatId)))
                    put("title", JsonPrimitive(room.title))
                    put("game", JsonPrimitive(room.game))
                    put("isHost", JsonPrimitive(room.hostSeat == seatId))
                })
            }

            try {
                for (f in incoming) {
                    if (f !is Frame.Text) continue
                    // 单帧坏掉只丢这一帧：整块 try 会把一个坏帧升级成断连接（照 Chat 的做法）
                    val obj = try {
                        Json.parseToJsonElement(f.readText()).jsonObject
                    } catch (e: Exception) {
                        Logger.debug("Play bad frame: ${e.message}")
                        continue
                    }
                    val type = obj["type"]?.jsonPrimitive?.contentOrNull ?: continue
                    try {
                        when (type) {
                            "create" -> {
                                val game = obj["game"]?.jsonPrimitive?.contentOrNull ?: ""
                                if (game !in GAMES) throw PlayError("未知的游戏")
                                // 这一栏现在填的是**房间别名**，不是玩家昵称
                                val title = cleanName(obj["name"]?.jsonPrimitive?.contentOrNull, "")
                                // 一个人同时只能当一间房的房主：已经当着房主时，
                                // 默认拒绝并带上旧房号，由前端问一句「要不要解散旧的再建」；
                                // 用户确认后带 disband=1 再来一次，才真的把旧房拆掉。
                                // 服务端不自己弹确认，也不默认替用户做这个决定 ——
                                // 静默解散会让还在房里的人莫名其妙被踢回大厅。
                                val oldAsHost = roomHostedBy(ownerKey)
                                if (oldAsHost != null) {
                                    val force = obj["disband"]?.jsonPrimitive?.booleanOrNull ?: false
                                    if (!force) {
                                        frame(buildJsonObject {
                                            put("type", JsonPrimitive("err"))
                                            put("text", JsonPrimitive("你已经有一间房了，要解散「${oldAsHost.title.ifEmpty { oldAsHost.id }}」再建新的吗"))
                                            put("code", JsonPrimitive("HOSTING"))
                                            put("room", JsonPrimitive(oldAsHost.id))
                                            put("title", JsonPrimitive(oldAsHost.title))
                                            put("game", JsonPrimitive(oldAsHost.game))
                                        })
                                        continue
                                    }
                                    // 解散旧房时**不要关自己这条连接**：它是本页唯一的出站队列，
                                    // 关掉之后新房间的 joined/state 一封都发不出来。
                                    closeRoom(oldAsHost, "房主建了新房间，旧房间已解散", except = outbox)
                                }
                                sweep()
                                ensureTicker()
                                val roomId = newRoomId()
                                val seatId = newSeatId()
                                val room = Room(roomId, game)
                                synchronized(room) {
                                    room.title = title
                                    room.seats[seatId] = Seat(seatId).also {
                                        it.name = room.nextSeatName(displayName)
                                        it.owner = ownerKey
                                        it.online = true
                                    }
                                    room.hostSeat = seatId
                                    room.addLog("${room.nameOf(seatId)} 创建了房间" +
                                        if (title.isNotEmpty()) "「$title」" else "")
                                }
                                rooms[roomId] = room
                                bind(roomId, seatId)
                                sendJoined(room, seatId)
                                synchronized(room) { broadcast(room) }
                            }

                            "join" -> {
                                val roomId = (obj["room"]?.jsonPrimitive?.contentOrNull ?: "").uppercase()
                                val room = rooms[roomId] ?: throw PlayError("房间不存在")
                                // 多标签页支持：默认关闭。关掉时同一个账号在一个房间里只保留
                                // 一个座位 —— 后来加入的页面接管那个座位，旧页面收到 fatal 并断开，
                                // 否则一个人开两个标签页就等于在投票里投两票。
                                // 打开后**不接管**：同一个人开几个标签页就坐几个座位，
                                // 单人测狼人杀全靠它。开关存在 path=/ 的 Cookie 里（lib/play-prefs.js）。
                                // 刷新页面走的是 resume（带 sessionStorage 里的 seat），不受这里影响。
                                val multiTab = obj["multiTab"]?.jsonPrimitive?.booleanOrNull ?: false
                                ensureTicker()
                                // 一个人同时只能当一间房的房主，反过来也成立：
                                // **以客人身份进别人的房间时，自己不该还是别处的房主**。
                                // 否则他会同时挂着「某房房主」与「这房的客人」两个身份，
                                // 大厅里那间房谁也管不了（房主人在别的屋里）。
                                // 与建房的规矩一样：先拒一次、带上旧房号让前端问，
                                // 用户确认后带 disband=1 再来，才真的退出旧房。
                                val hosted = roomHostedBy(ownerKey)
                                val joiningOwnRoom = hosted != null && hosted.id == roomId
                                val force = obj["disband"]?.jsonPrimitive?.booleanOrNull ?: false
                                if (hosted != null && !joiningOwnRoom && !force) {
                                    frame(buildJsonObject {
                                        put("type", JsonPrimitive("err"))
                                        put(
                                            "text",
                                            JsonPrimitive(
                                                "你正在当房间「${hosted.title.ifEmpty { hosted.id }}」的房主，" +
                                                    "要退出它再加入这间吗"
                                            )
                                        )
                                        put("code", JsonPrimitive("HOSTING"))
                                        put("intent", JsonPrimitive("join"))
                                        // room/title 是**自己那间旧房**，target 才是想进的房
                                        put("room", JsonPrimitive(hosted.id))
                                        put("title", JsonPrimitive(hosted.title))
                                        put("game", JsonPrimitive(hosted.game))
                                        put("target", JsonPrimitive(roomId))
                                    })
                                    continue
                                }
                                if (hosted != null && !joiningOwnRoom) {
                                    // 先**只读**确认目标房还能进，再拆自己的旧房：
                                    // 目标房已经开局/满了的时候，不能让人白白丢掉一整间房。
                                    // 两次校验共用 [checkJoinable]，免得两处判据写漂。
                                    synchronized(room) { checkJoinable(room, ownerKey, multiTab) }
                                    // 拆旧房时不能关自己这条连接（本页唯一的出站队列）
                                    closeRoom(hosted, "房主去了别的房间，旧房间已解散", except = outbox)
                                }
                                synchronized(room) {
                                    checkJoinable(room, ownerKey, multiTab)
                                    val mine = if (multiTab) null else room.seatByOwner(ownerKey)
                                    if (mine != null) {
                                        val wasOnline = mine.online
                                        mine.online = true
                                        room.syncSeatName(mine, displayName)
                                        bind(
                                            roomId, mine.id,
                                            if (!multiTab && wasOnline)
                                                "这个账号已经在另一个页面加入房间，本页已断开"
                                            else null
                                        )
                                        sendJoined(room, mine.id)
                                        room.addLog("${mine.name} 回到了房间")
                                        broadcast(room)
                                        return@synchronized
                                    }
                                    if (room.engine.phase != "waiting") throw PlayError("游戏已经开始，无法加入")
                                    if (room.seats.size >= MAX_SEATS) throw PlayError("房间已满")
                                    val seatId = newSeatId()
                                    room.seats[seatId] = Seat(seatId).also {
                                        it.name = room.nextSeatName(displayName)
                                        it.owner = ownerKey
                                        it.online = true
                                    }
                                    room.addLog("${room.nameOf(seatId)} 加入了房间")
                                    bind(roomId, seatId)
                                    sendJoined(room, seatId)
                                    broadcast(room)
                                }
                            }

                            "resume" -> {
                                val roomId = (obj["room"]?.jsonPrimitive?.contentOrNull ?: "").uppercase()
                                val seatId = obj["seat"]?.jsonPrimitive?.contentOrNull ?: ""
                                val room = rooms[roomId] ?: throw PlayError("房间不存在")
                                val multiTab = obj["multiTab"]?.jsonPrimitive?.booleanOrNull ?: false
                                ensureTicker()
                                synchronized(room) {
                                    val seat = room.seats[seatId] ?: throw PlayError("座位已失效，请重新加入")
                                    // 座位归账号所有：知道座位 id 不等于能坐上去。
                                    // room 只有在房内时才算公开信息（房主列表里人人都看得到别人的座位 id），
                                    // 不校验的话屋里任何一个人都能拿别人的 id 把人家顶掉、看走他的词与身份。
                                    // owner 为空的老数据照常认领 —— 早于账号绑定，不能因此让人回不了房。
                                    if (seat.owner.isNotEmpty() && seat.owner != ownerKey) {
                                        throw PlayError("这个座位不是你的，请重新加入房间", "SEAT_MISMATCH")
                                    }
                                    val wasOnline = seat.online
                                    seat.owner = ownerKey
                                    room.syncSeatName(seat, displayName)
                                    seat.online = true
                                    // 关掉多标签页时，同一个座位在第二个页面 resume 也算接管：
                                    // 旧页面必须收到 fatal 才会停手，否则两边会一直抢这个座位
                                    bind(
                                        roomId, seatId,
                                        if (!multiTab && wasOnline)
                                            "这个座位已经在另一个页面登录，本页已断开"
                                        else null
                                    )
                                    // resume 到一间「所有人都走了」的房子时，房间已经静置很久，
                                    // 这里顺手把时间戳推一下，免得下一轮 sweep 把人刚回来的房间回收掉
                                    room.updatedAt = System.currentTimeMillis()
                                    sendJoined(room, seatId)
                                    broadcast(room)
                                }
                            }

                            // 房主解散房间：所有人被踢回大厅，房间立刻从列表里消失。
                            // 不做事后恢复 —— 房间本来就是内存里的临时物，散了就散了。
                            "disband" -> {
                                val room = boundRoom?.let { rooms[it] } ?: throw PlayError("尚未加入房间")
                                val seatId = boundSeat ?: throw PlayError("尚未加入房间")
                                if (room.hostSeat != seatId) throw PlayError("只有房主可以解散房间")
                                // 用公共的 closeRoom：建房时「解散旧房」走的是同一条路，
                                // 两处各写一遍必然会有一边忘了摘连接或忘了 endGame
                                closeRoom(room, "房主解散了房间")
                                boundRoom = null
                                boundSeat = null
                            }

                            "lobby" -> {
                                val filter = obj["game"]?.jsonPrimitive?.contentOrNull
                                    ?.takeIf { it in GAMES }
                                sweep()
                                frame(buildJsonObject {
                                    put("type", JsonPrimitive("roomList"))
                                    put("rooms", roomListJson(filter))
                                })
                            }

                            // 添加 AI 座位。这是 WS 消息类而非 game action —— 它创建的是
                            // 座位，不是对局内的出牌动作，所以走独立的 type 而不是 action。
                            // 约束：仅房主、仅 waiting、AI 数不超过 [MAX_AI_PER_ROOM]。
                            "addAI" -> {
                                val room = boundRoom?.let { rooms[it] } ?: throw PlayError("尚未加入房间")
                                val seatId = boundSeat ?: throw PlayError("尚未加入房间")
                                synchronized(room) {
                                    if (room.hostSeat != seatId) throw PlayError("只有房主可以添加 AI")
                                    if (room.game != UNO && room.game != DOUDIZHU) {
                                        throw PlayError("只有 UNO 和斗地主支持人机对战")
                                    }
                                    if (room.engine.phase != "waiting") throw PlayError("游戏进行中不能添加 AI")
                                    // 每个游戏的人数上限不同：UNO 引擎最多 10 人（房主 + 9 AI），
                                    // 斗地主固定 3 人（房主 + 最多 2 AI）。按游戏取上限，不写死一个数字。
                                    val maxAi = if (room.game == DOUDIZHU) 2 else MAX_AI_PER_ROOM
                                    if (room.seats.values.count { it.isAI } >= maxAi) {
                                        throw PlayError("本模式最多 $maxAi 个 AI")
                                    }
                                    if (room.seats.size >= MAX_SEATS) throw PlayError("房间已满")
                                    val aiId = newSeatId()
                                    val ai = Seat(aiId).also {
                                        it.name = room.nextSeatName("AI")
                                        it.owner = "ai:$aiId"
                                        // AI 没有 WS 连接，但语义上它一直在场：恒 online=true，
                                        // 既天然通过 start() 的全员在线校验，也不会被当成离线代打
                                        it.online = true
                                        it.isAI = true
                                    }
                                    room.seats[aiId] = ai
                                    room.addLog("${room.nameOf(seatId)} 添加了 AI 对手 ${ai.name}")
                                    broadcast(room)
                                }
                            }

                            "action" -> {
                                val room = boundRoom?.let { rooms[it] } ?: throw PlayError("尚未加入房间")
                                val seatId = boundSeat ?: throw PlayError("尚未加入房间")
                                val action = obj["action"]?.jsonPrimitive?.contentOrNull
                                    ?: throw PlayError("缺少 action")
                                val data = obj["data"] as? JsonObject ?: JsonObject(emptyMap())
                                synchronized(room) {
                                    doAction(room, seatId, action, data)
                                    broadcast(room)
                                }
                            }

                            "chat" -> {
                                val room = boundRoom?.let { rooms[it] } ?: throw PlayError("尚未加入房间")
                                val seatId = boundSeat ?: throw PlayError("尚未加入房间")
                                val text = obj["text"]?.jsonPrimitive?.contentOrNull
                                    ?.trim()?.take(500).orEmpty()
                                if (text.isEmpty()) continue
                                val scope = obj["scope"]?.jsonPrimitive?.contentOrNull
                                    ?.takeIf { it == "wolves" } ?: "public"
                                synchronized(room) {
                                    if (!room.engine.canChat(room, seatId)) {
                                        throw PlayError("你已出局，不能发言")
                                    }
                                    if (!room.engine.canSeeScope(room, seatId, scope)) {
                                        throw PlayError("你不能发送该频道")
                                    }
                                    room.addLog(text, room.nameOf(seatId), scope)
                                    // 只有公共发言才算「发过言」：狼人频道里嘀咕两句不能顶替场上发言
                                    if (scope == "public") {
                                        room.engine.noteSpoken(room, seatId).forEach { room.addLog(it) }
                                    }
                                    broadcast(room)
                                }
                            }

                            else -> throw PlayError("未知消息类型：$type")
                        }
                    } catch (e: PlayError) {
                        err(e.message ?: "操作失败", e.code)
                    } catch (e: Exception) {
                        Logger.error("Play handle '$type' failed: ${e.message}")
                        err("服务端处理失败")
                    }
                }
            } catch (e: ClosedReceiveChannelException) {
                Logger.debug("Play client disconnected")
            } catch (e: Exception) {
                Logger.error("Play connection error: ${e.message}")
            } finally {
                val roomId = boundRoom
                val seatId = boundSeat
                if (roomId != null && seatId != null) {
                    val key = "$roomId|$seatId"
                    // 只摘自己这一条：被新连接顶掉的旧连接不能把新连接从表里删掉，
                    // 也不能顺手把这个座位置成离线 —— 新页面刚坐上去，座位是活的。
                    if (conns[key] === outbox) {
                        conns.remove(key)
                        rooms[roomId]?.let { room ->
                            synchronized(room) {
                                room.seats[seatId]?.online = false
                                broadcast(room)
                            }
                        }
                    }
                }
                outbox.close()
                writer.cancel()
            }
        }
    }

    // ===== 动作分发 =====

    private fun doAction(room: Room, seatId: String, action: String, data: JsonObject) {
        val engine = room.engine
        engine.ensureHost(room)
        val isHost = room.hostSeat == seatId

        when (action) {
            "start" -> {
                if (!isHost) throw PlayError("只有房主可以开始游戏")
                if (engine.phase != "waiting") throw PlayError("游戏已经开始了")
                val problem = engine.start(room)
                if (problem != null) throw PlayError(problem)
                val playing = room.seats.size - room.spectators.size
                room.addLog("游戏开始，共 $playing 名玩家参与" +
                    if (room.spectators.isEmpty()) "" else "（${room.spectators.size} 人观战）")
            }

            "config" -> {
                if (!isHost) throw PlayError("只有房主可以修改设置")
                if (engine.phase != "waiting") throw PlayError("游戏进行中不能修改设置")
                // 按游戏分派：卧底有词组/的人数，UNO 有叠加开关，狼人杀没有可配置项。
                // 早先这里是 `if (room.game != UNDERCOVER) throw`，等于以后每加一个
                // 带配置的游戏都得回来改这一处 —— 分派写清楚，新游戏各管各的。
                when (room.game) {
                    UNDERCOVER -> configUndercover(room, data)
                    UNO -> configUno(room, data)
                    DOUDIZHU -> configDoudizhu(room, data)
                    else -> throw PlayError("这个游戏没有可配置项")
                }
            }

            // 房主在开局前把离线的人清出去：座位一直挂着，人数校验（尤其是
            // 「开局要求全员在线」）就永远过不去，等一个不会再回来的人没有意义。
            // AI 座位也可以移出 —— 它恒 online，按「只踢离线的」永远清不掉一个加错的 AI。
            "kick" -> {
                if (!isHost) throw PlayError("只有房主可以移出玩家")
                if (engine.phase != "waiting") throw PlayError("游戏开始后不能移出玩家")
                val target = data["seat"]?.jsonPrimitive?.contentOrNull ?: throw PlayError("缺少 seat")
                if (target == seatId) throw PlayError("不能把自己移出房间")
                val seat = room.seats[target] ?: throw PlayError("该玩家不在房间里")
                // 只踢离线的与 AI：在线的真人让人家自己走，房主随手一点就把活人赶出去太危险
                if (seat.online && !seat.isAI) throw PlayError("只能移出已经离线的玩家或 AI")
                room.seats.remove(target)
                room.spectators.remove(target)
                conns.remove("${room.id}|$target")
                room.addLog("${seat.name} 被房主移出了房间")
            }

            "endGame" -> {
                if (!isHost) throw PlayError("只有房主可以结束本局")
                engine.endGame(room)
                room.addLog("本局结束，回到准备状态")
            }

            else -> engine.action(room, seatId, action, data).forEach { room.addLog(it) }
        }
    }

    /** 卧底房间的配置：卧底人数、自定义词组、空白人数。 */
    private fun configUndercover(room: Room, data: JsonObject) {
        data["undercover"]?.jsonPrimitive?.intOrNull?.let { k ->
            if (k !in 1..2) throw PlayError("卧底人数只能是 1 或 2")
            room.undercoverCount = k
            room.addLog("卧底人数设为 $k")
        }
        data["group"]?.jsonPrimitive?.contentOrNull?.let { raw ->
            if (raw.isBlank()) {
                room.customGroup = null
                room.addLog("已恢复使用内置随机词组，房主回到游戏")
            } else {
                val words = raw.split(Regex("[,，、\\s]+"))
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
                    .distinct()
                // 自定义词组就是「平民词,卧底词」这一对，不再从中随机挑：
                // 房主设了三个词也不知道这局到底用哪两个，而且房主会下场观战
                if (words.size != 2) throw PlayError("自定义词组必须恰好两个：平民词,卧底词")
                if (words.any { it.length > 16 }) throw PlayError("每个词最长 16 个字符")
                room.customGroup = words
                // 词组本身就是这一局的答案，绝不能写进房间日志 ——
                // 日志是广播给全场每一帧的，写进去等于开局就摊牌
                room.addLog("房主设置了自定义词组，接下来的对局由房主观战")
            }
        }
        data["blank"]?.jsonPrimitive?.intOrNull?.let { n ->
            if (n < 0) throw PlayError("空白人数不能为负")
            if (n > 4) throw PlayError("空白人数最多 4 个")
            room.blankCount = n
            room.addLog(if (n == 0) "不设空白玩家" else "空白玩家设为 $n 个")
        }
    }

    /**
     * UNO 房间的配置：只有叠加开关。
     *
     * 官方口径里 +2/+4 **都不可叠加**，叠加是房规。默认关着，房主想开就开 ——
     * 这也是为什么它是个开关而不是唯一实现：两种玩法在国内都常见。
     */
    private fun configUno(room: Room, data: JsonObject) {
        data["stacking"]?.jsonPrimitive?.let { el ->
            val flag = el.booleanOrNull ?: throw PlayError("stacking 必须是 true 或 false")
            room.unoStacking = flag
            room.addLog(
                if (flag) "已开启叠加模式：+2 接 +2、+4 接 +4 可累加（跨类型一律拒绝）"
                else "已关闭叠加模式：按官方口径，+2 与 +4 均不可叠加"
            )
        }
    }

    /**
     * 斗地主房间的配置：困难模式开关。
     *
     * 困难模式让机器人能看到全场手牌。**日志里不写「AI 能看所有人手牌」** ——
     * 那是给玩家看的公开日志，写出来等于把「AI 作弊」摊在桌面上，破坏体验。
     * 公开文案只说「困难模式」，具体实现留在引擎侧（见 [PlayDoudizhu.gameState]）。
     * 这条约束同样适用于前端：页面只显示「困难模式已开启」，不解释它意味着什么。
     */
    private fun configDoudizhu(room: Room, data: JsonObject) {
        data["hard"]?.jsonPrimitive?.let { el ->
            val flag = el.booleanOrNull ?: throw PlayError("hard 必须是 true 或 false")
            room.ddzHardMode = flag
            room.addLog(if (flag) "困难模式已开启" else "困难模式已关闭")
        }
    }

    // ===== 广播 =====
    /**
     * 给房间里**每个座位分别**生成状态再发。这是本模块唯一的防泄漏出口，
     * 不要改成「生成一份全量对象，循环发出去」。
     */
    private fun broadcast(room: Room) {
        room.updatedAt = System.currentTimeMillis()
        val engine = room.engine
        room.seats.values.forEach { seat ->
            val state = engine.view(room, seat.id)
            val json = buildJsonObject {
                put("type", JsonPrimitive("state"))
                put("room", JsonPrimitive(room.id))
                put("game", JsonPrimitive(room.game))
                put("seat", JsonPrimitive(seat.id))
                put("state", state)
            }.toString()
            conns["${room.id}|${seat.id}"]?.trySend(json)
        }
    }

    private fun roomListJson(gameFilter: String?): JsonArray = buildJsonArray {
        rooms.values
            .filter { gameFilter == null || it.game == gameFilter }
            .filter { it.seats.isNotEmpty() }
            .sortedByDescending { it.updatedAt }
            .forEach { r ->
                add(buildJsonObject {
                    put("id", JsonPrimitive(r.id))
                    put("title", JsonPrimitive(r.title))
                    put("game", JsonPrimitive(r.game))
                    put("players", JsonPrimitive(r.seats.size))
                    put("phase", JsonPrimitive(r.engine.phase))
                })
            }
    }

    // ===== 工具 =====

    /**
     * 这个账号此刻当着房主的房间（没有则 null）。
     *
     * 判据是「座位还在、且 owner 对得上」——房主出局后 [GameEngine.ensureHost] 会把
     * `hostSeat` 转给下一个人，那时他就不再是房主，也不该被这条规则拦住。
     * AI 座位永远不是房主，不必排除：它们的 owner 是 `ai:<随机 id>`，与真人不可能相同。
     */
    private fun roomHostedBy(ownerKey: String): Room? {
        if (ownerKey.isEmpty()) return null
        return rooms.values.firstOrNull { r ->
            val host = r.seats[r.hostSeat] ?: return@firstOrNull false
            host.owner == ownerKey && !host.isAI
        }
    }

    /**
     * 这一条 join 能不能成（不能则抛 [PlayError]）。
     *
     * 抽出来是因为「房主退出旧房再进新房间」要先**只读**验一遍目标房：
     * 目标房已开局/已满时直接拒掉，不能让用户白丢一间房。
     * 真正入座前还会再验一次（中间隔着 closeRoom，状态可能被并发改掉），
     * 两处共用这一份判据，不会写漂。
     */
    private fun checkJoinable(room: Room, ownerKey: String, multiTab: Boolean) {
        // 多标签页开着时不接管旧座位，等于新开一个，所以只按「能不能加新座」判
        if (!multiTab && room.seatByOwner(ownerKey) != null) return
        if (room.engine.phase != "waiting") throw PlayError("游戏已经开始，无法加入")
        if (room.seats.size >= MAX_SEATS) throw PlayError("房间已满")
    }

    /**
     * 关闭一间房：通知房内每条连接（`closed` 帧）后清空它。
     *
     * 房主主动解散、以及「建新房时解散旧房」共用这一条路径 —— 少写一遍，
     * 就不会出现某一条分支忘了摘 `conns` 或忘了 `endGame` 的情况。
     *
     * @param except 这条连接**不关**（只从 `conns` 里摘掉），留给调用方重新 bind。
     *   「建新房时解散旧房」必须传自己的出站队列：把自己的 Channel 关掉之后，
     *   新房间的所有帧都发不出去，房主会停在一个什么都不动的页面上。
     */
    private fun closeRoom(room: Room, text: String, except: Channel<String>? = null) {
        val id = room.id
        val notice = buildJsonObject {
            put("type", JsonPrimitive("closed"))
            put("room", JsonPrimitive(id))
            put("text", JsonPrimitive(text))
        }.toString()
        synchronized(room) {
            room.seats.keys.forEach { sid ->
                val conn = conns["$id|$sid"]
                if (conn != null && conn !== except) {
                    conn.trySend(notice)
                    conn.close()
                }
                conns.remove("$id|$sid")
            }
            room.seats.values.forEach { it.online = false }
            room.engine.endGame(room)
        }
        rooms.remove(id)
    }

    private fun newRoomId(): String {
        repeat(20) {
            val sb = StringBuilder(4)
            repeat(4) { sb.append(CODE_CHARS[random.nextInt(CODE_CHARS.length)]) }
            val id = sb.toString()
            if (!rooms.containsKey(id)) return id
        }
        // 20 次都撞上（几乎不可能），退化成时间戳后缀：宁可不好念也别死循环
        return "R" + (System.nanoTime() % 1000).toString().padStart(3, '0')
    }

    private fun newSeatId(): String = UUID.randomUUID().toString().take(8)

    /** 昵称：去掉控制字符、截断到 12 字，空则用默认名。 */
    private fun cleanName(raw: String?, fallback: String): String {
        val t = (raw ?: "").replace(Regex("[\\\\p{Cntrl}]"), "").trim()
        return if (t.isEmpty()) fallback else t.take(12)
    }

    /**
     * 懒清理：没有人再回来的房间过一会儿就回收，避免大厅里堆满点进去也开不了局的鬼房。
     *
     * 判据是**没有在线的真人**，不是「座位表为空」：断开连接只把座位标成离线、从不摘座位
     * （要留给刷新页面的人 resume），所以按 `seats.isEmpty()` 判等于永远不回收 ——
     * 早先就是这么写的，结果是只有房主解散才能让房间消失。
     *
     * 也不能只看 `online`：[Seat.isAI] 恒为 true，人机房里房主关掉页面之后
     * 两个 AI 还是「在线」，房间会永远挂在大厅里。
     *
     * [Room.updatedAt] 只在广播时刷新，所以「全员离线 → 10 分钟」这个窗口从最后一条
     * 广播开始算；还在跑的对局（心跳每秒广播）不会被误清，等它打完停在终局后才开始计时。
     */
    private fun sweep() {
        val now = System.currentTimeMillis()
        rooms.entries.removeIf { (id, r) ->
            val idle = now - r.updatedAt > IDLE_ROOM_MS
            if (!idle) return@removeIf false
            if (r.seats.values.any { it.online && !it.isAI }) return@removeIf false
            // 正常情况下真人全不在线就不会有连接，这里清一遍只是防止极端时序下留下悬空键
            r.seats.keys.forEach { conns.remove("$id|$it") }
            true
        }
    }
}
