package localserver.game

import kotlinx.serialization.json.*

/**
 * 游戏名常量。放在 `game/` 而不是 `module/Play.kt`，因为 [Room.engine] 要按它选引擎，
 * 而 `game -> module` 是禁止的反向依赖。`object Play` 会把这些名字原样再导出一次，
 * 前端协议与测试里的 `Games.UNO` 写法因此不受影响。
 */
object Games {
    const val UNDERCOVER = "undercover"
    const val WEREWOLF = "werewolf"
    const val UNO = "uno"
    const val DOUDIZHU = "doudizhu"

    /** 引擎认识的全部游戏名。新增游戏必须同时加进这里与 [Room.engine] 的 when。 */
    val ALL = setOf(UNDERCOVER, WEREWOLF, UNO, DOUDIZHU)
}

/**
 * 房间容量上限。同样因为 [PlayUno] 要读它们（判断还能不能加 AI）而下放在这里，
 * 避免 `game -> module`。`object Play` 里有同名别名。
 */
object GameLimits {
    internal const val MAX_SEATS = 16

    /**
     * 一间房最多放几个 AI。
     *
     * UNO 引擎上限 10 人（[PlayUno.MAX_PLAYERS]），房主这个真人固定占 1 席，
     * 剩下 9 席都可以坐 AI。不另立新数字，直接沿用既有 10 人口径。
     */
    internal const val MAX_AI_PER_ROOM = 9
}

class PlayError(message: String, val code: String? = null) : Exception(message)

/**
 * 两个游戏共用的状态机骨架。
 *
 * 为什么把「存活名单 / 投票 / 胜负」放在基类：谁是卧底与狼人杀都有一模一样的
 * 「讨论 → 投票放逐」流程，写两遍必然走样。差异只有三点 —— 怎么判身份可见、
 * 夜里谁能动手、出局之后往哪走 —— 都交给子类。
 *
 * **流程是全自动的，不由房主推动**：
 * 讨论阶段每个人都必须发一次言，全员发完立刻进投票；投票阶段可以弃票，
 * 所有人表态完再等 5 秒自动结算。两个阶段各有一个兜底超时，防止有人挂机把
 * 整局吊死。推进靠 [tick]，由 [localserver.module.Play] 的秒级心跳协程驱动。
 *
 * **防泄漏铁律**：[view] 是按**单个座位**生成的，子类只允许通过 [visibleRole] 表态
 * 「这个人对那个座位看不看得见」。绝不允许先拼一个全房间的大对象再广播 —— 那样一旦漏裁剪，
 * 卧底的词或狼人身份就会直接送到平民的手机上。
 */
abstract class GameEngine(val game: String) {

    var round: Int = 1

    /** waiting | playing(讨论) | voting | night | day(讨论) | vote | finished */
    var phase: String = "waiting"

    /** 存活座位号。`waiting` 期为空，[view] 里按「全员存活」处理。 */
    val alive = LinkedHashSet<String>()

    /** 本次投票的真实票：投票人 -> 目标。**弃票不在这里**，见 [abstained]。 */
    val votes = LinkedHashMap<String, String>()

    /** 本次投票弃票的人。弃票同样是表态，照样让流程往前走。 */
    val abstained = HashSet<String>()

    /** 本轮讨论里已经发过言的人。没发言的人不该被别人的节奏带着投票。 */
    val spoken = HashSet<String>()

    /** 上一次结算的票型与票数快照，用于结算后回显。 */
    private var lastVotesMap: Map<String, String> = emptyMap()
    private var lastTallyMap: Map<String, Int> = emptyMap()

    /** 投票截止时刻（epoch ms），0 表示当前没有倒计时。 */
    private var voteDeadlineAt: Long = 0L

    /** 讨论截止时刻（epoch ms），0 表示当前不在讨论。 */
    private var discussDeadlineAt: Long = 0L

    var result: String? = null

    /** 两个游戏对「讨论」「投票」阶段的叫法不同（卧底是 playing/voting，狼人杀是 day/vote）。 */
    protected abstract val discussPhase: String
    protected abstract val votePhase: String

    /**
     * 本游戏是否走「发言 → 投票放逐」这条链（卧底、狼人杀为 true）。
     *
     * 为什么需要这个开关：发言推进流程挂在 [localserver.module.Play] 的 chat 分支上 —— 任何一条公共发言
     * 都会调 [noteSpoken]，而它一旦发现全员发完就调 [beginVote] 把 `phase` 改成投票阶段。
     * 这对社交推理游戏是对的，但对**卡牌游戏**（UNO）是致命的：玩家在牌桌上聊两句，
     * 阶段就被推成「投票」，整局直接错乱。
     *
     * 默认 true，两个既有游戏一行都不用改；卡牌类游戏覆盖成 false 即可把整条链摘掉。
     */
    protected open val usesDiscussFlow: Boolean get() = true

    /** 开局。返回 null 表示成功，否则是要回给房主的错误文案。 */
    abstract fun start(room: Room): String?

    /** 游戏内动作。返回要写进日志的公共文本（失败抛 [PlayError]）。 */
    abstract fun action(room: Room, seatId: String, action: String, data: JsonObject): List<String>

    /** 目标玩家对观察者的可见身份；null 表示不公开。 */
    abstract fun visibleRole(room: Room, viewer: String, target: String): String?

    /**
     * 投票结算后淘汰一个人（含判胜负、进入下一阶段）。
     *
     * 默认抛错：没有投票环节的游戏（UNO）不该被迫写两个空桩 —— 空的 [eliminate]
     * 在基类 [settleVote] 里被调到时会静默地「淘汰了但什么都没发生」，比抛错难查得多。
     */
    protected open fun eliminate(room: Room, target: String): List<String> =
        throw PlayError("本游戏没有投票环节")

    /** 平票 / 全员弃票：本轮不淘汰，直接进下一阶段。默认理由同上。 */
    protected open fun skipVote(room: Room, reason: String): List<String> =
        throw PlayError("本游戏没有投票环节")

    /** 该座位能否看到某个 scope 的日志（`public` 恒可见，`wolves` 只给狼人）。 */
    open fun canSeeScope(room: Room, seatId: String, scope: String): Boolean =
        scope == "public"

    /**
     * 该座位此刻能不能发言。
     *
     * 局中出局的人不能再说话 —— 否则被投出去的人还能继续带节奏，投票等于白投。
     * 等待期与结束后不限（那时没有「出局」这回事），观战者也不受限（他压根没进场）。
     */
    fun canChat(room: Room, seatId: String): Boolean {
        if (phase == "waiting" || phase == "finished") return true
        if (seatId in room.spectators) return true
        return seatId in alive
    }

    /**
     * 玩家列表在 [view] 里的展示顺序。默认是座位表插入序（既有游戏零变化）。
     *
     * 回合制卡牌游戏可能每局重排出牌顺序（如 UNO 的「每局打乱座位」），此时覆写本方法
     * 返回引擎内部真实顺序，前端玩家列表才会和出牌顺序一致 —— 否则虽然服务端 order 变了，
     * 前端仍按插入序显示，看起来像「根本没打乱」。
     */
    open fun seatOrder(room: Room): Collection<String> = room.seats.keys

    /** 游戏专属字段，直接合并进 [view] 的顶层。 */
    abstract fun gameState(room: Room, seatId: String): JsonObject

    // ===== 讨论 / 投票（全自动） =====

    private fun now(): Long = System.currentTimeMillis()

    /**
     * 本轮的「应该表态的人」：存活且在线。
     *
     * 退化成全部存活是刻意的：全员掉线时若返回空集合，`all{}` 会恒为真，
     * 任何一次发言/投票都会立刻把自己推进下一阶段。宁可让回来的那个人等，
     * 也不要让流程被一个空集合骗过去。
     */
    protected fun voters(room: Room): List<String> {
        val online = alive.filter { room.seats[it]?.online == true }
        return if (online.isEmpty()) alive.toList() else online
    }

    /**
     * 还有谁没发言（用于 state.speakNeeded 与前端提示）。
     *
     * 卡牌类游戏恒为空：它们不走发言推进流程，若照样返回名单，
     * 前端会在牌桌上显示「还差 N 人发言」这种莫名其妙的提示。
     */
    fun speakNeeded(room: Room): List<String> =
        if (!usesDiscussFlow) emptyList()
        else if (phase == discussPhase) voters(room).filter { it !in spoken } else emptyList()

    /** 还有谁没投票也没弃票。 */
    private fun voteNeeded(room: Room): List<String> =
        if (phase == votePhase) voters(room).filter { it !in votes && it !in abstained } else emptyList()

    /** 进入讨论：清空发言记录，起讨论超时。 */
    protected fun beginDiscuss(room: Room) {
        phase = discussPhase
        spoken.clear()
        resetVote()
        discussDeadlineAt = now() + DISCUSS_MAX_MS
    }

    /** 进入投票：清空票型，起投票超时。 */
    protected fun beginVote(room: Room) {
        phase = votePhase
        spoken.clear()
        resetVote()
        discussDeadlineAt = 0L
        voteDeadlineAt = now() + VOTE_MAX_MS
    }

    /**
     * 记一次发言。全员发完就自动进投票，返回要写进日志的行。
     *
     * 由 [localserver.module.Play] 的 chat 分支调用 —— 发言就是发一条公共频道的聊天，
     * 不额外做一个「我要发言」的按钮：多一个按钮就多一次「点了但没说话」的空转。
     */
    fun noteSpoken(room: Room, seatId: String): List<String> {
        // 卡牌类游戏没有「发言推动流程」这回事：直接返回，绝不能走到下面的 beginVote
        if (!usesDiscussFlow) return emptyList()
        if (phase != discussPhase) return emptyList()
        if (seatId !in alive) return emptyList()
        if (!spoken.add(seatId)) return emptyList()
        if (speakNeeded(room).isEmpty()) {
            beginVote(room)
            return listOf("全员发言完毕，开始投票")
        }
        return emptyList()
    }

    /** 投票（[target] 为 null 表示弃票）。 */
    protected fun castVote(room: Room, seatId: String, target: String?) {
        if (phase != votePhase) throw PlayError("现在不是投票时间")
        if (seatId !in alive) throw PlayError("出局的人不能投票")
        if (target == null) {
            abstained.add(seatId)
            votes.remove(seatId)
        } else {
            if (target !in alive) throw PlayError("目标不在场上")
            if (target == seatId) throw PlayError("不能投给自己")
            votes[seatId] = target
            abstained.remove(seatId)
        }
        // 全员表态完就不再干等了，但留 5 秒给人反悔/看票型
        if (voteNeeded(room).isEmpty()) {
            val soon = now() + voteSettleDelayMs
            if (voteDeadlineAt == 0L || soon < voteDeadlineAt) voteDeadlineAt = soon
        }
    }

    /** 测试用：把「全员表态后等 5 秒」压成 0，省得单测真的睡 5 秒。 */
    internal var voteSettleDelayMs: Long = VOTE_SETTLE_DELAY_MS

    /** 测试用：把讨论/投票的截止时刻拉到过去，逼心跳走超时分支。 */
    internal fun forceDiscussDeadline() {
        discussDeadlineAt = System.currentTimeMillis() - 1
    }

    internal fun forceVoteDeadline() {
        voteDeadlineAt = System.currentTimeMillis() - 1
    }

    /**
     * 秒级心跳：讨论超时强制进投票，投票到点自动结算。
     *
     * 返回值只表示「阶段真的变了」，倒计时本身由 [localserver.module.Play] 靠 [countdownActive] 每秒推一次。
     */
    fun tick(room: Room): Boolean {
        // 子类的自有计时（狼人杀每个夜间角色 1 分钟）
        if (tickOwn(room)) return true
        if (phase == discussPhase && discussDeadlineAt > 0 && now() >= discussDeadlineAt) {
            room.addLog("讨论时间到，开始投票")
            beginVote(room)
            return true
        }
        if (phase == votePhase && voteDeadlineAt > 0 && now() >= voteDeadlineAt) {
            val missing = voteNeeded(room)
            if (missing.isNotEmpty()) {
                room.addLog("投票时间到，未表态的 ${missing.size} 人视为弃票")
                missing.forEach { abstained.add(it) }
            }
            settleVote(room).forEach { room.addLog(it) }
            return true
        }
        return false
    }

    /** 当前有没有正在跑的倒计时（有的话前端要每秒看到新数字）。 */
    val countdownActive: Boolean
        get() = ownCountdownActive || (phase == discussPhase && discussDeadlineAt > 0) ||
            (phase == votePhase && voteDeadlineAt > 0)

    /** 子类自己的计时（狼人杀的夜间每步 1 分钟）。返回 true 表示它推进了阶段。 */
    protected open fun tickOwn(room: Room): Boolean = false

    protected open val ownCountdownActive: Boolean get() = false

    /**
     * 结算投票。平票或全员弃票都算「本轮无人出局」—— 不再让房主裁决，
     * 房主裁决意味着「谁当房主」直接决定谁死，而房主本身已经是最容易被针对的位置。
     */
    protected fun settleVote(room: Room): List<String> {
        val t = tally()
        snapshotVote(t)

        val max = t.values.maxOrNull() ?: 0
        val top = if (max == 0) emptyList() else t.filter { it.value == max }.keys.toList()
        return when {
            top.isEmpty() -> skipVote(room, "全员弃票，本轮无人出局")
            top.size > 1 -> skipVote(
                room,
                "票数相同（" + top.joinToString("、") { room.nameOf(it) } + "），本轮无人出局"
            )
            else -> eliminate(room, top[0])
        }
    }

    // ===== 通用小工具 =====

    /** 当前票数统计：目标 -> 票数。 */
    protected fun tally(): Map<String, Int> {
        val m = LinkedHashMap<String, Int>()
        votes.values.forEach { m[it] = (m[it] ?: 0) + 1 }
        return m
    }

    protected fun resetVote() {
        votes.clear()
        abstained.clear()
        voteDeadlineAt = 0L
    }

    /**
     * 房主出局后把房主转给下一个存活玩家。
     *
     * 房主现在只负责开局/改配置/收局，但房主位置上没人时这些操作就没人能做，
     * 直接导致「想再开一局」也点不了。转移本身要写日志，否则玩家会突然发现
     * 管理面板换了人却不知道为什么。
     */
    fun ensureHost(room: Room) {
        if (phase == "waiting" || phase == "finished") return
        // 观战中的房主（卧底局自设词组）依旧是房主：他只是不参与对局，
        // 改词组、解散房间、下一局还得由他来，转给别人等于把房间的控制权弄丢
        if (room.hostSeat in room.spectators) return
        if (room.hostSeat in alive) return
        val next = alive.firstOrNull() ?: return
        val oldName = room.nameOf(room.hostSeat)
        room.hostSeat = next
        room.addLog("房主 $oldName 已出局，${room.nameOf(next)} 接任房主")
    }

    /** 结算后把本次票型留作回显，再清空实时票。 */
    protected fun snapshotVote(t: Map<String, Int>) {
        lastVotesMap = votes.toMap()
        lastTallyMap = t
        votes.clear()
        abstained.clear()
        voteDeadlineAt = 0L
    }

    /** 收局回到 `waiting`，子类清理自己的私有状态。 */
    open fun endGame(room: Room) {
        phase = "waiting"
        round = 1
        alive.clear()
        spoken.clear()
        resetVote()
        discussDeadlineAt = 0L
        lastVotesMap = emptyMap()
        lastTallyMap = emptyMap()
        result = null
        onEndGame(room)
    }

    open fun onEndGame(room: Room) {}

    /**
     * 生成某个座位能看到的状态。
     *
     * 公共字段（房间/玩家/日志/票型/倒计时）+ 子类的 [gameState] 平铺合并，
     * 前端只需「收到 state 就整页重绘」，不必理解两份结构。
     */
    fun view(room: Room, seatId: String): JsonObject {
        ensureHost(room)
        val votingNow = phase == votePhase
        val discussing = phase == discussPhase

        // 展示顺序 = 引擎的实际出牌顺序（UNO 每局打乱后不再等于入座序）。
        // 用 sortedBy 而非直接遍历 seatOrder：waiting 期引擎还没建立顺序，
        // 或顺序里漏了某个座位（观战者等）时，它仍会按插入序排在末尾，不会凭空消失。
        val seatRank = seatOrder(room).withIndex().associate { it.value to it.index }
        val orderedSeats = room.seats.values.sortedBy { seatRank[it.id] ?: Int.MAX_VALUE }
        val players = buildJsonArray {
            orderedSeats.forEach { s ->
                // waiting 期还没开局，alive 是空的，此时一律显示为存活
                val isAlive = phase == "waiting" || s.id in alive
                add(buildJsonObject {
                    put("id", JsonPrimitive(s.id))
                    put("name", JsonPrimitive(s.name))
                    put("alive", JsonPrimitive(isAlive))
                    put("me", JsonPrimitive(s.id == seatId))
                    put("online", JsonPrimitive(s.online))
                    put("spoken", JsonPrimitive(s.id in spoken))
                    // 观战者不进 alive、不发词、不投票，只留在列表里让大家知道他在
                    put("spectating", JsonPrimitive(s.id in room.spectators))
                    // AI 座位：前端据此显示「机器人」标签并允许房主直接移出
                    // （AI 恒 online，若沿用「只能踢离线的人」那条判据就永远踢不掉）
                    put("ai", JsonPrimitive(s.isAI))
                    val r = visibleRole(room, seatId, s.id)
                    put("role", if (r == null) JsonNull else JsonPrimitive(r))
                })
            }
        }

        // 日志按 scope 裁剪：狼人频道的内容对非狼人根本不存在
        val logs = buildJsonArray {
            room.log.forEach { item ->
                val scope = item["scope"]!!.jsonPrimitive.content
                if (scope == "public" || canSeeScope(room, seatId, scope)) add(item)
            }
        }

        val needSpeak = speakNeeded(room)
        val needVote = voteNeeded(room)
        val base = buildJsonObject {
            put("room", JsonPrimitive(room.id))
            put("title", JsonPrimitive(room.title))
            put("game", JsonPrimitive(game))
            put("seat", JsonPrimitive(seatId))
            put("phase", JsonPrimitive(phase))
            put("round", JsonPrimitive(round))
            put("isHost", JsonPrimitive(room.hostSeat == seatId))
            put("players", players)
            put("log", logs)

            val mine = votes[seatId] ?: lastVotesMap[seatId]
            put("myVote", if (mine == null) JsonNull else JsonPrimitive(mine))
            // 投票进行中只公开自己那一票，票型要等结算后才亮出来
            if (votingNow) {
                put("votes", JsonObject(emptyMap()))
                put("tally", JsonObject(emptyMap()))
            } else {
                put("votes", JsonObject(lastVotesMap.mapValues { JsonPrimitive(it.value) }))
                put("tally", JsonObject(lastTallyMap.mapValues { JsonPrimitive(it.value) }))
            }

            // 流程推进所需的公共进度：前端据此画「还差几个人」与倒计时
            put("spoken", Json.encodeToJsonElement(spoken.toList()))
            put("speakNeeded", Json.encodeToJsonElement(needSpeak))
            put("canSpeak", JsonPrimitive(discussing && seatId in alive && seatId in needSpeak))
            put("myVoted", JsonPrimitive(seatId in votes || seatId in abstained))
            put("votedCount", JsonPrimitive(votes.size + abstained.size))
            put("voteTotal", JsonPrimitive(if (votingNow) voters(room).size else 0))
            put("voteIn", JsonPrimitive(secondsLeft(voteDeadlineAt)))
            put("discussIn", JsonPrimitive(secondsLeft(discussDeadlineAt)))
        }
        return JsonObject(base + gameState(room, seatId))
    }

    private fun secondsLeft(deadline: Long): Int {
        if (deadline <= 0L) return 0
        val ms = deadline - System.currentTimeMillis()
        return if (ms <= 0L) 0 else ((ms + 999) / 1000).toInt()
    }

    companion object {
        /** 全员表态后等多久自动结算 —— 用户明确要求 5 秒。 */
        private const val VOTE_SETTLE_DELAY_MS = 5_000L

        /** 投票兜底：有人挂机时最多等这么久，到点按已投的票结算。 */
        private const val VOTE_MAX_MS = 90_000L

        /** 讨论兜底：有人一直不说话，到点强制进投票。 */
        private const val DISCUSS_MAX_MS = 180_000L
    }
}

class Seat(val id: String) {
    /**
     * 房间里的显示名：优先用 `userList.json` 里登记的名字，没有才退化成
     * 「玩家N」。房间里不再有玩家自己起的昵称 —— 名字归账号所有，换台设备
     * 进来还是同一个名字，也不会有人冒充别人。
     */
    @Volatile var name: String = ""

    /**
     * 座位归属：`userList.json` 里的账号名，未登记则退化成 `ip:<地址>`。
     * **从不发给前端**，只用来判断「同一个人掉线回来该坐哪个位置」。
     */
    @Volatile var owner: String = ""

    @Volatile var online: Boolean = false

    /**
     * AI 座位标记。仅服务端用于「这是机器人，轮到它时由 tickOwn 代它决策」。
     *
     * 刻意**不参与** `nameOf`、也不单独下发给前端做身份判定 —— 前端只按服务端
     * 下发的通用字段显示，避免它拿这个标记自行推规则或推身份。
     */
    @Volatile var isAI: Boolean = false
}

class Room(val id: String, val game: String) {

    companion object {
        /** 房间日志上限：派对游戏没人会往上翻几十屏，无上限增长只会吃内存。 */
        private const val LOG_LIMIT = 100
    }

    /**
     * 房间别名。创建时填的那个「昵称」现在指的是它 —— 玩家名一律来自
     * `userList.json`（见 [Seat.name]），房间本身只是挂个名字方便在列表里认。
     */
    var title: String = ""

    val seats = LinkedHashMap<String, Seat>()

    var hostSeat: String = ""

    /**
     * 观战者座位：在房间里但**不参与对局**（不进 `alive`、不发词、不投票）。
     * 目前只有一种来由 —— 卧底局房主自设词组时他等于握着答案，必须出局观战。
     */
    val spectators = HashSet<String>()

    /**
     * 本房间的引擎。
     *
     * **不要用 `else ->` 兜底**：早先这里是 `else -> PlayWerewolf()`，结果是任何人
     * 拿一个拼错的游戏名建房都会静默开出一个狼人杀房间 —— 不报错、也查不出为什么。
     * 现在未知游戏一律抛 [PlayError]，[localserver.module.Play.doAction] 会把它转成一条 err 帧。
     */
    val engine: GameEngine = when (game) {
        Games.UNDERCOVER -> PlayUndercover()
        Games.WEREWOLF -> PlayWerewolf()
        Games.UNO -> PlayUno()
        Games.DOUDIZHU -> PlayDoudizhu()
        else -> throw PlayError("未知的游戏")
    }

    /** 卧底的房主配置，跨局保留（房主改一次就不必每局重设）。 */
    var undercoverCount: Int = 1

    /**
     * UNO 的非官方玩法开关（叠加 + 乌龟牌 + +4 可质疑），跨局保留。
     * true = 非官方玩法（默认）；false = 官方模式（+2/+4 均不可叠加、无乌龟牌、+4 仍可质疑）。
     *
     * 放在房间上而不是引擎里：它和 `undercoverCount` 一样是「房主改一次就一直生效」的
     * 房间级设置，引擎每次开局都会重置自己的对局状态，不该把配置也一起清掉。
     */
    var unoStacking: Boolean = true

    /**
     * 斗地主的「困难模式」，跨局保留。
     *
     * 开启后，机器人座位能看到**全场**手牌（不再只有农民队友那一份）：
     * - AI 当地主 → 看得见两个农民；
     * - 两个 AI 当农民（真人是地主）→ 两个机器人都看得见地主和彼此，并会互相配合。
     *
     * 纯机器人局（三个都是 AI）开不开没有区别 —— 它只在对人机混合局里生效，
     * 由 [PlayDoudizhu.gameState] 按「本局是否有真人」决定。
     *
     * 放在房间上而不是引擎里，理由同 `unoStacking`：房主改一次就一直生效，
     * 引擎每次开局只重置自己的对局状态，不该把房间级配置一起清掉。
     */
    var ddzHardMode: Boolean = false

    /** 自定义词组：`[平民词, 卧底词]`，恰好两个。null 表示用内置随机词库。 */
    var customGroup: List<String>? = null

    /** 拿到空白词的人数，0 表示不设空白。 */
    var blankCount: Int = 0

    val log = ArrayList<JsonObject>()

    @Volatile var updatedAt: Long = System.currentTimeMillis()

    fun nameOf(seatId: String): String = seats[seatId]?.name ?: "?"

    /** 同一个账号的座位（掉线回来该坐回原位，而不是在旁边多站一个人）。 */
    fun seatByOwner(owner: String): Seat? =
        if (owner.isEmpty()) null else seats.values.firstOrNull { it.owner == owner }

    /** 下一个可用的显示名。`preferred` 是账号名，空则退化成「玩家N」。 */
    fun nextSeatName(preferred: String = ""): String {
        val used = seats.values.map { it.name }.toSet()
        if (preferred.isNotEmpty()) {
            // 同一个人开多个标签页时会出现同名座位；加序号区分，否则「谁是谁」认不出来
            if (preferred !in used) return preferred
            var i = 2
            while ("$preferred$i" in used) i++
            return "$preferred$i"
        }
        var i = 1
        while (("玩家$i") in used) i++
        return "玩家$i"
    }

    /** 账号在 `userList.json` 里改过名时同步显示名；撞名（同名多座位）则不覆盖。 */
    fun syncSeatName(seat: Seat, preferred: String) {
        if (preferred.isEmpty() || seat.name == preferred) return
        if (seats.values.any { it !== seat && it.name == preferred }) return
        seat.name = preferred
    }

    fun addLog(text: String, by: String = "", scope: String = "public") {
        log.add(buildJsonObject {
            put("text", JsonPrimitive(text))
            put("by", JsonPrimitive(by))
            put("ts", JsonPrimitive(System.currentTimeMillis()))
            put("scope", JsonPrimitive(scope))
        })
        // 只保留最近若干条：派对游戏没人会往上翻几十屏，无上限增长只会吃内存
        while (log.size > LOG_LIMIT) log.removeAt(0)
    }
}
