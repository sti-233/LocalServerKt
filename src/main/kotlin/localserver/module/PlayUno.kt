package localserver.module

import kotlinx.serialization.json.*
import java.security.SecureRandom
import java.util.Collections
import java.util.Random

/**
 * 「UNO」。
 *
 * 牌堆与规则口径以 `docs/uno-rules-checklist.md`（T1b）为准，支持范围以
 * `docs/uno-support-scope.md`（T3b）为准。这里只写「机器怎么裁决」，规则出处见那两份文档。
 *
 * 与既有两个游戏最大的不同：**这不是社交推理游戏，而是回合制卡牌游戏**。
 * 所以 [usesDiscussFlow] 覆写成 false —— 基类那条「公共发言 → 全员发言完毕 → 自动进投票」
 * 的链路对卡牌游戏是致命的：玩家在牌桌上聊两句，阶段就被推成投票，整局当场错乱。
 * 基类为此留了开关，见 [GameEngine.usesDiscussFlow]。
 *
 * 三条刻意的设计：
 *
 * 1. **万能+4 不在出牌阶段拦截，而是在质疑阶段裁决**。若出牌时就按「手上没有当前颜色」硬拒，
 *    质疑机制永远不可能触发（不存在违例可被质疑），等于白写。所以出牌时只**快照**当时的
 *    合法性（[wild4WasLegal]），等被罚的人选「接受」还是「质疑」再按快照判。
 *
 * 2. **摸牌分两种来由**。官方口径里「无牌可出而摸」与「手上有牌却主动摸」后续允许出的牌
 *    并不一样，[drawMode] 明确区分（[DRAW_NO_PLAYABLE] / [DRAW_VOLUNTARY]），不许共用
 *    一条「摸完随便出」的分支 —— 那等于给主动摸牌的人白送一次换牌机会。
 *
 * 3. **所有等待都必须有出口**。回合 90 秒、质疑 60 秒，到点由服务端代打；行动者全部离线时
 *    只等 [OFFLINE_GRACE_MS]（留给刷新页面）。没有这套兜底，一个人关掉页面整局就永久卡死。
 */
class PlayUno(
    private val random: Random = SecureRandom(),
    /**
     * 测试可注入的决策器工厂：给座位号返回该座位专属的决策器。
     *
     * 生产用默认实现 —— 每个 AI 座位用「共享种子 + 座位号哈希」派生**独立**随机源，
     * 这样两个 AI 交错行动时互不污染，同一座位在同样种子下可复现。
     */
    private val aiFactory: (String) -> PlayUnoAi = { seat ->
        PlayUnoAi(Random(seat.hashCode().toLong() xor AI_SEED_SALT))
    }
) : GameEngine(Play.UNO) {

    /** 各 AI 座位专属的决策器，惰性创建、按座位隔离。 */
    private val aiBySeat = HashMap<String, PlayUnoAi>()

    override val discussPhase: String = "playing"
    override val votePhase: String = "vote"

    /** 卡牌游戏没有「发言推动流程」这回事，见类注释。 */
    override val usesDiscussFlow: Boolean = false

    /**
     * 抽牌堆，末尾是下一张要摸的（摸牌 = `removeAt(last)`）。
     *
     * 刻意不用 [ArrayDeque]：它不实现 `MutableList`，而 `Collections.shuffle` 只吃
     * `MutableList` —— 要么自己写洗牌，要么换成 [ArrayList]。牌堆最多 108 张，
     * 从头挪动的 O(n) 代价可以忽略，换成 ArrayList 换来的是能直接复用 JDK 的洗牌。
     */
    private val drawPile = ArrayList<UnoCard>()

    /** 弃牌堆，末位是顶牌（must-match 的判据）。 */
    private val discard = ArrayList<UnoCard>()

    /** 座位 -> 手牌。**只用来裁决**，下发时每个座位只拿自己的那一份。 */
    private val hands = LinkedHashMap<String, MutableList<UnoCard>>()

    /** 参战座位顺序（座位表插入序）。方向与「下家」都按它算。 */
    private val order = ArrayList<String>()

    /** 发牌者座位（房主）。首个出牌者是他的下家，首翻反转时反过来由他先出。 */
    private var dealerSeat: String = ""

    /** 当前生效颜色。万能牌打出后由出牌者指定，与顶牌自身的颜色（wild）不是一回事。 */
    private var currentColor: String = COLOR_RED

    /** 方向：+1 顺着座位表，-1 逆着。 */
    private var dir: Int = 1

    /** 当前轮到谁。 */
    private var turnSeat: String = ""

    /**
     * 待摸累计。**非叠加模式恒为 0**（罚牌当场结清）；叠加模式里累计到接不住的人身上。
     */
    private var pendingDraw: Int = 0

    /** 待摸的类型（`draw2` / `wild4`），叠加模式只允许同类累加，靠它判跨类型。 */
    private var pendingKind: String? = null

    /**
     * 首翻是万能牌时置 true：由首个出牌者选色，**选完之前谁都不能出牌**。
     *
     * 官方口径：首翻万能由「庄家左手位」定色；本实现的庄家左手位就是首个出牌者。
     */
    private var awaitingColor: Boolean = false

    /** 万能+4 打出后等谁表态（接受罚牌 / 质疑）。null 表示没有待决的质疑。 */
    private var challengerSeat: String? = null

    /** 打出万能+4 的人。质疑成立时要罚他，所以必须记住是谁打的。 */
    private var wild4Player: String? = null

    /**
     * 打出万能+4 那一刻，他手上是否**没有**当前颜色的牌（true = 合规）。
     *
     * 这是质疑裁决的唯一依据：必须在出牌那一瞬间快照，事后再算手牌已经变了。
     */
    private var wild4WasLegal: Boolean = true

    /** 质疑窗口的截止时刻，0 = 没有窗口。 */
    private var challengeDeadlineAt: Long = 0L

    /** 回合截止时刻，0 = 没有计时。 */
    private var turnDeadlineAt: Long = 0L

    /** 当前回合的行动者全离线是从什么时候开始的，0 = 不是在离线状态。 */
    private var allOfflineSince: Long = 0L

    /** 本回合摸到的牌 id（摸完之后只允许出这一张），null = 本回合没摸牌。 */
    private var drawnThisTurn: Int? = null

    /** 本回合摸牌是因为没有可出的牌，还是玩家主动摸。见类注释第 2 条。 */
    private var drawMode: String = ""

    /** 赢家座位，null = 还没结束。 */
    private var winnerSeat: String? = null

    /** 本局结算：座位 -> 手牌分。仅展示，不做多局累计（单局定胜负）。 */
    private val roundScores = LinkedHashMap<String, Int>()

    // ===== 开局 =====

    override fun start(room: Play.Room): String? {
        val seats = room.seats.keys.filter { it !in room.spectators }
        if (seats.size < MIN_PLAYERS) return "至少需要 $MIN_PLAYERS 名玩家"
        if (seats.size > MAX_PLAYERS) return "最多支持 $MAX_PLAYERS 名玩家"
        // 开局必须全员在线：离线的人收不到自己那 7 张牌，也轮不到他出牌，
        // 一开局就得靠服务端代打，等于替他对局
        val offline = seats.filter { room.seats[it]?.online != true }
        if (offline.isNotEmpty()) {
            return "还有 ${offline.size} 名玩家不在线（" +
                offline.joinToString("、") { room.nameOf(it) } + "），请等他们回来再开始"
        }

        resetAll()
        order.addAll(seats)
        // 房主就是发牌者：首个出牌者是「庄家的下家」，这条在范围单 S-05 里定死了，
        // 所以不能凭空造一个「庄家」概念下发前端
        dealerSeat = room.hostSeat.takeIf { it in seats } ?: seats.first()

        drawPile.addAll(buildDeck())
        shuffleDrawPile()
        // 测试用：洗牌之后、发牌之前替换抽牌堆，用来构造「首翻恰好是某张功能牌」的
        // 确定性场景。必须放在洗牌**之后**——放在前面会被洗掉，测试又退化成靠种子碰运气。
        drawPileOverrideForTest?.invoke(drawPile)

        hands.clear()
        order.forEach { hands[it] = ArrayList(HAND_SIZE) }
        repeat(HAND_SIZE) {
            order.forEach { seat ->
                drawOne()?.let { card -> hands[seat]!!.add(card) }
            }
        }

        alive.clear()
        alive.addAll(order)
        round = 1
        result = null
        phase = "playing"

        // 首翻：这里处理特殊牌的开局效果（官方口径见范围单 S-07）
        val first = flipFirstCard()
            ?: return "牌堆不够发牌，请重新开始".also { resetAll() }

        var firstSeat = nextOf(dealerSeat, 1, dir)
        when (first.kind) {
            KIND_WILD -> {
                // 首翻万能：由首个出牌者选色，选完之前不能出牌
                awaitingColor = true
                currentColor = COLOR_RED
            }

            KIND_WILD4 -> {
                // 官方：首翻 +4 收回牌堆重洗再翻。flipFirstCard 内部已处理，走不到这里
                currentColor = COLOR_RED
            }

            KIND_SKIP -> {
                // 首个出牌者被跳过，由他的下家开始
                room.addLog("首张翻出「跳过」，${room.nameOf(firstSeat)} 被跳过")
                firstSeat = nextOf(firstSeat, 1, dir)
            }

            KIND_REVERSE -> {
                // 官方：首翻反转由庄家先出，且方向反向
                dir = -1
                firstSeat = dealerSeat
                room.addLog("首张翻出「反转」，由 ${room.nameOf(dealerSeat)} 先出，方向改为逆序")
            }

            KIND_DRAW2 -> {
                // 官方：首个出牌者摸 2 张并被跳过
                val got = drawMany(firstSeat, 2)
                room.addLog(
                    "首张翻出「+2」，${room.nameOf(firstSeat)} 摸 $got 张并被跳过"
                )
                firstSeat = nextOf(firstSeat, 1, dir)
            }

            else -> currentColor = first.color
        }

        turnSeat = firstSeat
        armTurn()
        return null
    }

    /**
     * 翻开局第一张。首翻万能+4 要收回牌堆重洗再翻（官方口径），所以包一层循环。
     *
     * 循环有上限：牌堆里恰有 [WILD4_COUNT] 张，理论上翻不到这么多次，
     * 但「理论上有界」不等于不会因为实现 bug 死循环 —— 上限就是那道保险。
     */
    private fun flipFirstCard(): UnoCard? {
        repeat(WILD4_COUNT + 1) {
            val card = drawOne() ?: return null
            if (card.kind != KIND_WILD4) {
                discard.add(card)
                return card
            }
            // 首翻 +4：收回牌堆、重洗、再翻一张
            drawPile.add(card)
            shuffleDrawPile()
        }
        return null
    }

    private fun resetAll() {
        // 换局时按座位隔离的决策器也重置：新一局从干净状态开始，
        // 但工厂（含种子）不变，所以同座位同种子仍可复现
        aiBySeat.clear()
        drawPile.clear()
        discard.clear()
        hands.clear()
        order.clear()
        roundScores.clear()
        alive.clear()
        dealerSeat = ""
        turnSeat = ""
        dir = 1
        currentColor = COLOR_RED
        pendingDraw = 0
        pendingKind = null
        awaitingColor = false
        challengerSeat = null
        wild4Player = null
        wild4WasLegal = true
        challengeDeadlineAt = 0L
        turnDeadlineAt = 0L
        allOfflineSince = 0L
        drawnThisTurn = null
        drawMode = ""
        winnerSeat = null
        phase = "waiting"
        round = 1
        result = null
    }

    // ===== 牌堆 =====

    /**
     * 建一副 108 张的经典牌堆（口径见 T1b §1.1）。
     *
     * 每色 25 张 = 数字 19（0 一张、1~9 各两张）+ 跳过/反转/+2 各两张；
     * 再加万能 4、万能+4 4。四种颜色共 100 + 8 = 108。
     */
    internal fun buildDeck(): List<UnoCard> {
        val cards = ArrayList<UnoCard>(DECK_SIZE)
        var id = 0
        COLOR_SUITS.forEach { color ->
            cards += UnoCard(id++, color, KIND_NUM, 0)
            (1..9).forEach { n ->
                repeat(2) { cards += UnoCard(id++, color, KIND_NUM, n) }
            }
            repeat(2) {
                cards += UnoCard(id++, color, KIND_SKIP, -1)
                cards += UnoCard(id++, color, KIND_REVERSE, -1)
                cards += UnoCard(id++, color, KIND_DRAW2, -1)
            }
        }
        repeat(WILD_COUNT) { cards += UnoCard(id++, COLOR_WILD, KIND_WILD, -1) }
        repeat(WILD4_COUNT) { cards += UnoCard(id++, COLOR_WILD, KIND_WILD4, -1) }
        return cards
    }

    private fun shuffleDrawPile() {
        Collections.shuffle(drawPile, random)
    }

    /**
     * 摸一张。
     *
     * 抽牌堆空了就**保留弃牌堆顶**、把其余的重洗成新抽牌堆再摸 —— 顶牌必须留在桌上，
     * 否则玩家就不知道当前该匹配什么颜色和符号了（官方口径）。
     * 连顶牌都没有（只剩一张）时返回 null，由调用方按「少摸一张」处理，不抛异常。
     */
    private fun drawOne(): UnoCard? {
        if (drawPile.isEmpty()) refillDrawPile()
        return if (drawPile.isEmpty()) null else drawPile.removeAt(drawPile.size - 1)
    }

    private fun refillDrawPile() {
        if (discard.size <= 1) return
        val top = discard.removeAt(discard.size - 1)
        drawPile.addAll(discard)
        discard.clear()
        discard.add(top)
        shuffleDrawPile()
    }

    /** 给某人摸 [n] 张，返回**实际**摸到的张数（牌堆真的不够时可能少）。 */
    private fun drawMany(seatId: String, n: Int): Int {
        val hand = hands[seatId] ?: return 0
        var got = 0
        repeat(n) {
            val card = drawOne() ?: return got
            hand.add(card)
            got++
        }
        return got
    }

    // ===== 座位 / 回合推进 =====

    /** 从 [from] 出发沿 [direction] 走 [steps] 步后的座位。 */
    private fun nextOf(from: String, steps: Int, direction: Int): String {
        if (order.isEmpty()) return from
        val idx = order.indexOf(from)
        if (idx < 0) return order.first()
        val n = order.size
        val raw = idx + direction * steps
        val wrapped = ((raw % n) + n) % n
        return order[wrapped]
    }

    /** 给当前回合上表（[TURN_MS] 到点由服务端代打）。 */
    private fun armTurn() {
        turnDeadlineAt = System.currentTimeMillis() + TURN_MS
        allOfflineSince = 0L
        drawnThisTurn = null
        drawMode = ""
    }

    /** 结束当前回合、轮到 [next]。顺手清掉回合内的临时状态。 */
    private fun moveTo(next: String) {
        turnSeat = next
        armTurn()
    }

    // ===== 动作 =====

    override fun action(
        room: Play.Room,
        seatId: String,
        action: String,
        data: JsonObject
    ): List<String> {
        if (phase != "playing") throw PlayError("本局还没开始或已经结束")
        if (seatId in room.spectators) throw PlayError("你在观战，不参与这一局")

        return when (action) {
            "play" -> playCard(room, seatId, data)
            "chooseColor" -> chooseFirstColor(room, seatId, data)
            "draw" -> drawCard(room, seatId)
            "pass" -> passTurn(room, seatId)
            "acceptDraw" -> acceptDraw(room, seatId)
            "challenge" -> challengeWild4(room, seatId)
            else -> throw PlayError("未知动作：$action")
        }
    }

    /** 出牌。合法性一律由服务端判，前端只能出 [state.playable] 里给出的牌。 */
    private fun playCard(room: Play.Room, seatId: String, data: JsonObject): List<String> {
        val cardId = data["cardId"]?.jsonPrimitive?.intOrNull
            ?: throw PlayError("缺少要出的牌")
        val hand = hands[seatId] ?: throw PlayError("你不在这一局里")
        val card = hand.firstOrNull { it.id == cardId }
            ?: throw PlayError("你手上没有这张牌")

        // 合法性只有一个判据来源：rejectPlay（选色窗口、质疑窗口、回合归属、刚摸到的牌、
        // 匹配/叠加判据全在里面）。出牌动作与可出牌集合都走它，两处各写一份迟早漂移
        // （改一处忘另一处就是「按钮亮着却出不去」）。这里不再重复写任何一条前置判断。
        val reject = rejectPlay(room, seatId, card)
        if (reject != null) throw PlayError(reject.message)

        // 万能牌的颜色必须**在动任何状态之前**校验完。
        // 早先这段在 hand.remove() 之后，结果一次「忘了指定颜色」的失败出牌会把牌
        // 从手上移走却留在弃牌堆之外 —— 玩家眼睁睁看牌少一张，还不知道为什么。
        val isWild = card.kind == KIND_WILD || card.kind == KIND_WILD4
        val chosenColor = if (isWild) {
            data["color"]?.jsonPrimitive?.contentOrNull
                ?.takeIf { it in COLOR_SUITS }
                ?: throw PlayError("打万能牌必须指定颜色（red/yellow/green/blue）")
        } else {
            card.color
        }

        val lines = ArrayList<String>()

        // 万能+4 的合法性必须**在移出手牌之前**快照：移出之后再数手牌就晚了一拍
        val wasLegal = if (card.kind == KIND_WILD4) wild4LegalFor(seatId) else true

        hand.remove(card)
        discard.add(card)
        drawnThisTurn = null
        drawMode = ""
        currentColor = chosenColor

        lines += "${room.nameOf(seatId)} 打出 ${cardLabel(card)}" +
            if (isWild) "，指定${colorLabel(currentColor)}" else ""

        // 手牌清空 = 本局结束。注意最后一张若是 +2/+4，罚牌要先执行再结算（官方口径）
        if (hand.isEmpty()) {
            finishRound(room, seatId, card, lines)
            return lines
        }

        when (card.kind) {
            KIND_SKIP -> {
                val victim = nextOf(seatId, 1, dir)
                lines += "${room.nameOf(victim)} 被跳过"
                moveTo(nextOf(seatId, 2, dir))
            }

            KIND_REVERSE -> {
                // 方向字段**一律先翻转，两人局也一样**（AC-P1 ① 要求 dir 由 +1 变 -1）。
                // 翻转与算下家的顺序不能颠倒：必须先翻转再 nextOf，否则会绕回出牌者自己。
                // 两人局此前只 moveTo(seatId) 不翻转 dir，方向语义与官方口径不符（设计 §5.1）。
                dir = -dir
                if (order.size == 2) {
                    // 两人局：反转让出牌权回到自己手上，等效于跳过。
                    // 这条是官方口径不是简化（范围单 S-29c），所以必须单列
                    lines += "两人局的反转等同跳过，${room.nameOf(seatId)} 再来一回合"
                    moveTo(seatId)
                } else {
                    lines += "方向改为${if (dir > 0) "顺时针" else "逆时针"}"
                    moveTo(nextOf(seatId, 1, dir))
                }
            }

            KIND_DRAW2 -> {
                if (room.unoStacking) {
                    pendingDraw += 2
                    pendingKind = KIND_DRAW2
                    lines += "待摸累计 $pendingDraw 张，下家可选择叠加同类型罚牌"
                    moveTo(nextOf(seatId, 1, dir))
                } else {
                    val victim = nextOf(seatId, 1, dir)
                    val got = drawMany(victim, 2)
                    lines += "${room.nameOf(victim)} 摸 $got 张并失去回合"
                    moveTo(nextOf(seatId, 2, dir))
                }
            }

            KIND_WILD4 -> {
                if (room.unoStacking) {
                    // 叠加模式下 +4 无颜色限制，违例无从判定，因此**不提供质疑**
                    pendingDraw += 4
                    pendingKind = KIND_WILD4
                    lines += "待摸累计 $pendingDraw 张，下家可选择叠加同类型罚牌"
                    moveTo(nextOf(seatId, 1, dir))
                } else {
                    wild4Player = seatId
                    wild4WasLegal = wasLegal
                    challengerSeat = nextOf(seatId, 1, dir)
                    challengeDeadlineAt = System.currentTimeMillis() + CHALLENGE_MS
                    turnDeadlineAt = 0L
                    lines += "等待 ${room.nameOf(challengerSeat!!)} 选择接受 +4 或质疑"
                    // 出牌者的回合到此结束，但要等质疑窗口关掉才轮到下家
                    turnSeat = challengerSeat!!
                }
            }

            else -> moveTo(nextOf(seatId, 1, dir))
        }
        return lines
    }

    /**
     * **唯一**的出牌合法性判定入口。返回 null = 合法；否则给出原因标识 + 回给玩家的话。
     *
     * 为什么必须收敛成一个函数：出牌动作（[playCard]）与可出牌集合（[playableCards]）
     * 若各写一份判据，改一处忘一处就会出现「按钮亮着却提示不匹配」或反过来的漂移。
     * 所以两边都只调这一个入口，测试也直接打它 —— 「可独立调用」由用例兜住。
     *
     * 三个刻意的性质：
     * 1. **只读**：不摸牌、不换回合、不改 `currentColor`。判定与结算彻底分离，
     *    非法出牌后手牌/顶牌/回合三者必然不变（AC-11 因此是结构性成立，而非靠调用方自觉）。
     * 2. **返回原因而非布尔**：`code` 是给机器与测试的稳定标识，`message` 才是给玩家看的。
     *    早先只回一个 Boolean，用例只能断言「被拒了」，说不出为什么被拒（AC-12 的
     *    两种来由也无法区分）。
     * 3. **固定优先级**：先挡不该你操作的窗口（选色/质疑），再挡回合，再挡牌本身，
     *    最后才是匹配规则。顺序固定，错误文案才不会随实现细节漂。
     */
    internal fun rejectPlay(room: Play.Room, seatId: String, card: UnoCard): PlayRejection? {
        if (phase != "playing") return PlayRejection(RejectCode.NOT_PLAYING, "本局还没开始或已经结束")
        if (seatId in room.spectators) return PlayRejection(RejectCode.SPECTATOR, "你在观战，不参与这一局")
        if (awaitingColor) return PlayRejection(RejectCode.AWAITING_COLOR, "请先选择开局首张万能牌的颜色")
        if (challengerSeat != null) return PlayRejection(RejectCode.PENDING_CHALLENGE, "正在等待 +4 罚牌的表态")
        if (seatId != turnSeat) return PlayRejection(RejectCode.NOT_YOUR_TURN, "还没轮到你出牌")

        val hand = hands[seatId] ?: return PlayRejection(RejectCode.CARD_NOT_IN_HAND, "你不在这一局里")
        if (hand.none { it.id == card.id }) {
            return PlayRejection(RejectCode.CARD_NOT_IN_HAND, "你手上没有这张牌")
        }

        // 摸过牌之后只能出刚摸到的那一张 —— 否则主动摸牌就等于白换一张。
        // 两种来由分开报，玩家才知道自己是「主动摸牌被锁」还是「没牌可出摸到的那张」
        if (drawnThisTurn != null && card.id != drawnThisTurn) {
            return if (drawMode == DRAW_VOLUNTARY) {
                PlayRejection(RejectCode.VOLUNTARY_DRAW_LOCKED, "主动摸牌后本回合只能出刚摸到的那一张")
            } else {
                PlayRejection(RejectCode.MUST_PLAY_DRAWN, "摸牌后本回合只能出刚摸到的那一张")
            }
        }

        // 有待摸累计时判据整体切换成「只许同类累加」，普通匹配完全不参与 ——
        // 否则会出现「叠加模式下用同色数字牌接住罚牌」的漏洞
        return if (pendingDraw > 0) stackingReject(card) else normalReject(card)
    }

    /** 便捷形式：只要布尔结果（判定自身含全部前置条件，无需调用方先挡窗口）。 */
    internal fun canPlayCard(room: Play.Room, seatId: String, card: UnoCard): Boolean =
        rejectPlay(room, seatId, card) == null

    /**
     * 非叠加模式下的匹配判据。返回 null 表示合法，否则给出原因。
     *
     * 万能牌任何时候都能出（官方：即使手上有别的能出的牌）；
     * 万能+4 **不在这里拦**（见类注释第 1 条），合法与否由 [wild4LegalFor] 单独判定、
     * 在出牌瞬间快照，留待质疑裁决 —— 出牌本身就要求「先允许打出，再追究违例」。
     */
    private fun normalReject(card: UnoCard): PlayRejection? {
        if (card.kind == KIND_WILD || card.kind == KIND_WILD4) return null
        val colorOk = card.color == currentColor
        val top = discard.lastOrNull()
        val numOk = card.kind == KIND_NUM && top?.kind == KIND_NUM && card.num == top.num
        val symbolOk = card.kind != KIND_NUM && top?.kind == card.kind
        return if (colorOk || numOk || symbolOk) null
        else PlayRejection(RejectCode.MISMATCH, "这张牌和当前颜色、数字、符号都不匹配")
    }

    /** 叠加模式下「有待摸张数」时的合法性：**只允许同类累加**，跨类型一律拒绝。 */
    private fun stackingReject(card: UnoCard): PlayRejection? {
        val kind = pendingKind ?: return null
        if (card.kind == kind) return null
        return PlayRejection(
            RejectCode.STACKING_KIND_MISMATCH,
            "只能接同类型的罚牌（当前待摸的是 ${kindLabel(kind)}）"
        )
    }

    /**
     * 万能+4 的**合法使用条件**（官方条款，范围单 S-13）：出牌者手上没有与当前生效颜色
     * 同色的牌才算合规。**持有同数字或同符号的牌不算违例** —— 这条是范围单的硬口径，
     * 民间「有同数字不能出 +4」的变体已被显式拒绝（N-10）。
     *
     * 注意它**不参与** [rejectPlay] 的放行/拒绝：违规的 +4 仍可打出，只是会被标记为
     * 可被质疑（否则质疑机制永远无法触发）。所以这里刻意叫 LegalFor 而不是 reject。
     */
    internal fun wild4LegalFor(seatId: String): Boolean {
        val hand = hands[seatId] ?: return true
        return hand.none { it.color == currentColor }
    }

    /** 首翻万能时由首个出牌者选色。 */
    private fun chooseFirstColor(room: Play.Room, seatId: String, data: JsonObject): List<String> {
        if (!awaitingColor) throw PlayError("现在不需要选颜色")
        if (seatId != turnSeat) throw PlayError("只有首个出牌者可以选颜色")
        val chosen = data["color"]?.jsonPrimitive?.contentOrNull
            ?.takeIf { it in COLOR_SUITS }
            ?: throw PlayError("请选择一个颜色（red/yellow/green/blue）")
        currentColor = chosen
        awaitingColor = false
        return listOf("${room.nameOf(seatId)} 把开局首张万能牌定为${colorLabel(chosen)}")
    }

    /** 摸牌。有待摸累计时是「接不住、一次摸完并失去回合」。 */
    private fun drawCard(room: Play.Room, seatId: String): List<String> {
        if (awaitingColor) throw PlayError("请先选择开局首张万能牌的颜色")
        if (challengerSeat != null) throw PlayError("正在等待 +4 罚牌的表态")
        if (seatId != turnSeat) throw PlayError("还没轮到你摸牌")
        if (drawnThisTurn != null) throw PlayError("本回合已经摸过牌了")

        val lines = ArrayList<String>()
        if (pendingDraw > 0) {
            val total = pendingDraw
            val got = drawMany(seatId, total)
            pendingDraw = 0
            pendingKind = null
            lines += "${room.nameOf(seatId)} 接不住罚牌，摸 $got 张并失去回合"
            moveTo(nextOf(seatId, 1, dir))
            return lines
        }

        // 摸牌来由必须**在摸之前**判定：摸完之后手上多了那一张，可出牌集合已经变了，
        // 再判会把「没牌可出才摸」误算成「主动摸牌」（摸到的那张若能出，集合就非空）。
        val hadPlayable = playableCards(room, seatId).isNotEmpty()

        val card = drawOne() ?: throw PlayError("抽牌堆和弃牌堆都空了，摸不到牌")
        hands[seatId]?.add(card)
        drawnThisTurn = card.id
        // 两种来由分开记：后续允许出的牌不同，见类注释第 2 条
        drawMode = if (hadPlayable) DRAW_VOLUNTARY else DRAW_NO_PLAYABLE
        lines += "${room.nameOf(seatId)} 摸了一张牌"
        if (!canPlayCard(room, seatId, card)) {
            lines += "摸到的牌出不了，回合结束"
            moveTo(nextOf(seatId, 1, dir))
        }
        return lines
    }

    /** 过牌：只在摸过之后才能过（没摸牌就过等于跳过整回合）。 */
    private fun passTurn(room: Play.Room, seatId: String): List<String> {
        if (challengerSeat != null) throw PlayError("正在等待 +4 罚牌的表态")
        if (seatId != turnSeat) throw PlayError("还没轮到你")
        if (drawnThisTurn == null) throw PlayError("只有摸过牌之后才能过牌")
        moveTo(nextOf(seatId, 1, dir))
        return listOf("${room.nameOf(seatId)} 选择过牌")
    }

    /** 接受 +4 的罚牌：摸 4 张并失去回合。 */
    private fun acceptDraw(room: Play.Room, seatId: String): List<String> {
        if (challengerSeat != seatId) throw PlayError("现在没有要你表态的 +4")
        val lines = ArrayList<String>()
        val got = drawMany(seatId, 4)
        lines += "${room.nameOf(seatId)} 接受罚牌，摸 $got 张并失去回合"
        closeChallenge()
        moveTo(nextOf(seatId, 1, dir))
        return lines
    }

    /**
     * 质疑 +4。按出牌那一刻的快照裁决：
     * - 出牌者**确实**有当前颜色的牌（违例）→ 改罚出牌者摸 4，质疑者不摸、正常出牌；
     * - 出牌者清白 → 质疑者摸 **6** 张（4+2）并失去回合。
     *
     * 无论哪种结果，出牌者指定的颜色都照常生效（范围单 S-29）。
     */
    private fun challengeWild4(room: Play.Room, seatId: String): List<String> {
        if (challengerSeat != seatId) throw PlayError("现在没有要你表态的 +4")
        val lines = ArrayList<String>()
        val player = wild4Player

        if (!wild4WasLegal) {
            val got = if (player != null) drawMany(player, 4) else 0
            val name = if (player != null) room.nameOf(player) else "出牌者"
            lines += "质疑成立！$name 手上还有${colorLabel(currentColor)}牌，改为自己摸 $got 张"
            lines += "${room.nameOf(seatId)} 不摸牌，正常出牌"
            closeChallenge()
            // 质疑成立时质疑者的回合继续（他不必再摸），所以停在原位
            moveTo(seatId)
        } else {
            val got = drawMany(seatId, CHALLENGE_FAIL_DRAW)
            lines += "质疑失败，${room.nameOf(seatId)} 摸 $got 张并失去回合"
            closeChallenge()
            moveTo(nextOf(seatId, 1, dir))
        }
        return lines
    }

    private fun closeChallenge() {
        challengerSeat = null
        wild4Player = null
        wild4WasLegal = true
        challengeDeadlineAt = 0L
    }

    /**
     * 结算本局。
     *
     * [lastCard] 是刚打出的最后一张：若是 +2 / +4，**先让下家摸牌再计分**
     * （官方：这些牌要计入被罚者的手牌分）。单局定胜负，不做 500 分累计。
     */
    private fun finishRound(
        room: Play.Room,
        winner: String,
        lastCard: UnoCard,
        lines: MutableList<String>
    ): String? {
        when (lastCard.kind) {
            KIND_DRAW2 -> {
                val victim = nextOf(winner, 1, dir)
                val got = drawMany(victim, 2)
                lines += "${room.nameOf(victim)} 摸 $got 张（最后一张是 +2，计入计分）"
            }

            KIND_WILD4 -> {
                val victim = nextOf(winner, 1, dir)
                val got = drawMany(victim, 4)
                lines += "${room.nameOf(victim)} 摸 $got 张（最后一张是 +4，计入计分）"
            }

            else -> Unit
        }

        winnerSeat = winner
        phase = "finished"
        result = RESULT_WIN
        turnDeadlineAt = 0L
        challengeDeadlineAt = 0L
        challengerSeat = null
        pendingDraw = 0
        pendingKind = null

        roundScores.clear()
        order.forEach { seat -> roundScores[seat] = handScore(seat) }
        // 赢家手上是 0 分；分数是「他还剩多少没出完」，只用于展示
        lines += "${room.nameOf(winner)} 出完了所有手牌，本局获胜！"
        lines += roundScores.entries.joinToString("　") { (seat, score) ->
            "${room.nameOf(seat)} $score 分"
        }
        return null
    }

    /** 手牌分：数字=面值，跳过/反转/+2=20，万能/万能+4=50。 */
    internal fun handScore(seatId: String): Int =
        hands[seatId]?.sumOf { cardScore(it) } ?: 0

    internal fun cardScore(card: UnoCard): Int = when (card.kind) {
        KIND_NUM -> card.num
        KIND_SKIP, KIND_REVERSE, KIND_DRAW2 -> 20
        else -> 50
    }

    // ===== 可出牌判定（前端直接读，不自己算规则） =====

    /**
     * 这个座位此刻能出的所有牌。前端只按这个列表亮按钮，绝不自己比颜色数字。
     *
     * 判据全部来自 [rejectPlay] —— 包括「选色窗口未关」「质疑窗口未关」「不是本人回合」
     * 这些前置条件。早先这里另写了一遍前置判断，与出牌路径各判一份，是典型的漂移源。
     */
    internal fun playableCards(room: Play.Room, seatId: String): List<UnoCard> {
        val hand = hands[seatId] ?: return emptyList()
        return hand.filter { canPlayCard(room, seatId, it) }
    }

    override fun visibleRole(room: Play.Room, viewer: String, target: String): String? = null

    // ===== 心跳：回合超时与质疑超时的代打 =====

    override fun tickOwn(room: Play.Room): Boolean {
        if (phase != "playing") {
            allOfflineSince = 0L
            return false
        }

        // ===== AI 座位：轮到它（或被它表态）时立即决策 =====
        // 多 AI：必须按**当前权威回合**选座位，不能像单 AI 那样取 `firstOrNull{isAI}` ——
        // 否则两个 AI 交替行动时永远只有第一个在动，第二个回合会干等到 90 秒超时。
        // 决策器只消费 engine.view(room, actor) 裁剪后的 state（HC-1a），产出的动作经
        // 与真人完全相同的 action 路径提交（HC-1b），绝不绕过 rejectPlay。
        val actor = when {
            // +4 质疑窗口：被罚的那位若是 AI，由它立即表态
            challengerSeat != null && room.seats[challengerSeat]?.isAI == true -> challengerSeat
            // 正常回合：轮到的那位若是 AI，由它立即出牌
            challengerSeat == null && room.seats[turnSeat]?.isAI == true -> turnSeat
            else -> null
        }
        if (actor != null) {
            runAiTurn(room, actor)
            return true
        }

        // 先处理质疑窗口：它比回合计时更紧急，超过时限就视为接受罚牌
        val challenger = challengerSeat
        if (challenger != null) {
            val online = room.seats[challenger]?.online == true
            val now = System.currentTimeMillis()
            if (!online) {
                if (allOfflineSince == 0L) allOfflineSince = now
                if (now - allOfflineSince < OFFLINE_GRACE_MS) return false
                val got = drawMany(challenger, 4)
                room.addLog("${room.nameOf(challenger)} 离线，视为接受罚牌，摸 $got 张")
                closeChallenge()
                moveTo(nextOf(challenger, 1, dir))
                return true
            }
            allOfflineSince = 0L
            if (challengeDeadlineAt > 0L && now >= challengeDeadlineAt) {
                val got = drawMany(challenger, 4)
                room.addLog("+4 罚牌超时未回应，${room.nameOf(challenger)} 视为接受，摸 $got 张")
                closeChallenge()
                moveTo(nextOf(challenger, 1, dir))
                return true
            }
            return false
        }

        // 再处理回合超时：替当前玩家摸 1 张并过牌。不代打就会「一个人关页面整局永久卡死」
        val online = room.seats[turnSeat]?.online == true
        val now = System.currentTimeMillis()
        if (!online) {
            if (allOfflineSince == 0L) allOfflineSince = now
            if (now - allOfflineSince < OFFLINE_GRACE_MS) return false
            autoDrawAndPass(room, offline = true)
            return true
        }
        allOfflineSince = 0L
        if (turnDeadlineAt > 0L && now >= turnDeadlineAt) {
            autoDrawAndPass(room, offline = false)
            return true
        }
        return false
    }

    /**
     * 驱动一个 AI 座位行动。
     *
     * [aiSeat] 此刻要么轮到它出牌、要么等它对 +4 表态。做法：
     * 1. 用 `view(room, aiSeat)` 生成**只含它可见信息**的 state（HC-1a）；
     * 2. 决策器从 state 里挑一个动作；
     * 3. 把动作喂给 [action] —— 与真人 WS 帧完全相同的入口，自动继承 [rejectPlay]（HC-1b）；
     * 4. 动作返回的日志行写进房间日志，并加 AI 前缀与代打文案区分（Q3）。
     *
     * 万一决策器给出非法动作（理论上不会，它只从 playable 里选），[action] 会抛
     * [PlayError]。这里捕获并退化成摸牌，绝不让一条坏决策污染对局状态。
     */
    private fun runAiTurn(room: Play.Room, aiSeat: String) {
        val state = view(room, aiSeat)
        // 按座位取专属决策器：多 AI 交错行动时随机源互不污染（T5）
        val ai = aiBySeat.getOrPut(aiSeat) { aiFactory(aiSeat) }
        val move = ai.decide(state) ?: return
        val lines = try {
            action(room, aiSeat, move.action, move.data)
        } catch (e: PlayError) {
            // 兜底：非法决策不破坏状态，改走最保守的摸牌；日志写明是 AI 自我修正
            val fallback = try {
                action(room, aiSeat, "draw", JsonObject(emptyMap()))
            } catch (_: PlayError) { emptyList() }
            listOf("AI 决策被规则拒绝（${e.message}），改为摸牌") + fallback
        }
        lines.forEach { room.addLog("🤖 $it") }
        ensureHost(room)
    }

    /** 服务端代打：摸 1 张并过牌。[offline] 只影响日志措辞。 */
    private fun autoDrawAndPass(room: Play.Room, offline: Boolean) {
        val who = room.nameOf(turnSeat)
        val why = if (offline) "离线" else "超时未行动"
        if (pendingDraw > 0) {
            val total = pendingDraw
            val got = drawMany(turnSeat, total)
            pendingDraw = 0
            pendingKind = null
            room.addLog("$who $why，接不住罚牌，摸 $got 张并失去回合")
        } else {
            val card = drawOne()
            if (card == null) {
                room.addLog("$who $why，牌堆已空，直接过牌")
            } else {
                hands[turnSeat]?.add(card)
                room.addLog("$who $why，已自动摸 1 张并过牌")
            }
        }
        moveTo(nextOf(turnSeat, 1, dir))
        ensureHost(room)
    }

    override val ownCountdownActive: Boolean
        get() = phase == "playing" &&
            (turnDeadlineAt > 0L || (challengerSeat != null && challengeDeadlineAt > 0L))

    // ===== 对外状态 =====

    override fun gameState(room: Play.Room, seatId: String): JsonObject = buildJsonObject {
        val started = phase != "waiting"
        val myHand = hands[seatId] ?: emptyList()
        val playableIds = playableCards(room, seatId).map { it.id }.toSet()

        // 手牌只发本人的：别人的牌一张都不能出现在任何字段里
        put("hand", buildJsonArray {
            myHand.forEach { card ->
                add(buildJsonObject {
                    put("id", JsonPrimitive(card.id))
                    put("color", JsonPrimitive(card.color))
                    put("kind", JsonPrimitive(card.kind))
                    put("num", JsonPrimitive(card.num))
                    put("playable", JsonPrimitive(card.id in playableIds))
                })
            }
        })

        // 可出牌集合单独给一份：前端凭它亮按钮，不需要（也不允许）自己推规则
        put("playable", buildJsonArray { playableIds.forEach { add(JsonPrimitive(it)) } })

        // 必须写成 if/else，不能写成 `discard.lastOrNull()?.let { put(...) } ?: put(...)`：
        // `JsonObjectBuilder.put` 返回的是**旧值**（新键就是 null），所以 let 块的最后一句话
        // 求值成 null，elvis 分支照常执行，把刚写进去的顶牌又盖成 JsonNull。
        // 这个坑很隐蔽 —— 编译不报错、牌桌上却永远没有顶牌。
        val top = discard.lastOrNull()
        if (top == null) {
            put("top", JsonNull)
        } else {
            put("top", buildJsonObject {
                put("color", JsonPrimitive(top.color))
                put("kind", JsonPrimitive(top.kind))
                put("num", JsonPrimitive(top.num))
            })
        }

        // 别人只给张数：知道谁快出完了就够了，牌面是私人信息
        put("handCounts", buildJsonObject {
            order.forEach { seat -> put(seat, JsonPrimitive(hands[seat]?.size ?: 0)) }
        })
        put("myCount", JsonPrimitive(myHand.size))

        // 人机对战：只下发**派生字段**，不把 isAI 当身份字段发给前端去做判断。
        // 多 AI：aiCount 是权威数量（前端据此显示"N 个 AI"），canAddAI 由房主+waiting+
        // 是否还有空位共同派生 —— 与 Play.addAI 的容量判据同源，前端永远不算规则。
        val aiCount = room.seats.values.count { it.isAI }
        put("aiCount", JsonPrimitive(aiCount))
        // 保留 hasAI 兼容旧前端：语义仍是"有没有 AI"
        put("hasAI", JsonPrimitive(aiCount > 0))
        put(
            "canAddAI",
            JsonPrimitive(
                room.hostSeat == seatId && phase == "waiting" &&
                    aiCount < Play.MAX_AI_PER_ROOM && room.seats.size < Play.MAX_SEATS
            )
        )

        put("currentColor", JsonPrimitive(currentColor))
        put("dir", JsonPrimitive(dir))
        put("turnSeat", if (turnSeat.isEmpty()) JsonNull else JsonPrimitive(turnSeat))
        put("isMyTurn", JsonPrimitive(started && seatId == turnSeat && challengerSeat == null))
        put("deckCount", JsonPrimitive(drawPile.size))
        put("discardCount", JsonPrimitive(discard.size))

        put("pendingDraw", JsonPrimitive(pendingDraw))
        put("pendingKind", pendingKind?.let { JsonPrimitive(it) } ?: JsonNull)
        put("stacking", JsonPrimitive(room.unoStacking))

        put("mustChooseColor", JsonPrimitive(awaitingColor && seatId == turnSeat))
        // 是否轮到我表态「接受 +4 还是质疑」
        put("mustDecide", JsonPrimitive(challengerSeat == seatId))
        put("challengeIn", JsonPrimitive(secondsLeft(challengeDeadlineAt)))
        put("turnIn", JsonPrimitive(secondsLeft(turnDeadlineAt)))

        // 自己手上有当前颜色的牌却打了 +4，被质疑就要反过来摸 4 —— 提示但不禁止
        put(
            "wild4Risky",
            JsonPrimitive(
                started && !room.unoStacking && seatId == turnSeat &&
                    myHand.any { it.kind == KIND_WILD4 } && wild4LegalFor(seatId).not()
            )
        )

        put("drawnId", drawnThisTurn?.let { JsonPrimitive(it) } ?: JsonNull)
        put("canDraw", JsonPrimitive(started && seatId == turnSeat && challengerSeat == null && drawnThisTurn == null))
        put("canPass", JsonPrimitive(started && seatId == turnSeat && drawnThisTurn != null))

        val host = room.hostSeat == seatId
        val allOnline = room.seats.values.all { it.online }
        val players = room.seats.keys.count { it !in room.spectators }
        put(
            "canStart",
            JsonPrimitive(
                host && phase == "waiting" && allOnline &&
                    players in MIN_PLAYERS..MAX_PLAYERS
            )
        )

        put("winnerSeat", winnerSeat?.let { JsonPrimitive(it) } ?: JsonNull)
        put("result", result?.let { JsonPrimitive(it) } ?: JsonNull)
        put("scores", buildJsonObject {
            roundScores.forEach { (seat, score) -> put(seat, JsonPrimitive(score)) }
        })
    }

    private fun secondsLeft(deadline: Long): Int {
        if (deadline <= 0L) return 0
        val ms = deadline - System.currentTimeMillis()
        return if (ms <= 0L) 0 else ((ms + 999) / 1000).toInt()
    }

    override fun onEndGame(room: Play.Room) {
        resetAll()
    }

    // ===== 文案小工具 =====

    private fun cardLabel(card: UnoCard): String = when (card.kind) {
        KIND_NUM -> "${colorLabel(card.color)}${card.num}"
        KIND_SKIP -> "${colorLabel(card.color)}「跳过」"
        KIND_REVERSE -> "${colorLabel(card.color)}「反转」"
        KIND_DRAW2 -> "${colorLabel(card.color)}「+2」"
        KIND_WILD -> "「万能」"
        else -> "「万能+4」"
    }

    private fun colorLabel(color: String): String = when (color) {
        COLOR_RED -> "红色"
        COLOR_YELLOW -> "黄色"
        COLOR_GREEN -> "绿色"
        COLOR_BLUE -> "蓝色"
        else -> "万能"
    }

    private fun kindLabel(kind: String): String = when (kind) {
        KIND_DRAW2 -> "+2"
        KIND_WILD4 -> "+4"
        else -> kind
    }

    private fun JsonObject.string(key: String): String? =
        this[key]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }

    /** 测试用：把回合截止时刻拉到过去，逼心跳走超时分支。 */
    internal fun forceTurnDeadline() {
        turnDeadlineAt = System.currentTimeMillis() - 1
    }

    /** 测试用：把质疑截止时刻拉到过去。 */
    internal fun forceChallengeDeadline() {
        challengeDeadlineAt = System.currentTimeMillis() - 1
    }

    /** 测试用：直接看某人的手牌（断言发牌、罚摸张数用）。 */
    internal fun handOf(seatId: String): List<UnoCard> = hands[seatId]?.toList() ?: emptyList()

    internal fun drawPileSize(): Int = drawPile.size

    internal fun discardSize(): Int = discard.size

    /** 测试用：抽牌堆的 id 序列（验证「同种子可复现」时不能只看手牌）。 */
    internal fun drawPileIds(): List<Int> = drawPile.map { it.id }

    /** 测试用：弃牌堆的 id 序列。 */
    internal fun discardIds(): List<Int> = discard.map { it.id }

    internal fun currentTurn(): String = turnSeat

    internal fun currentDir(): Int = dir

    internal fun awaitingChallenger(): String? = challengerSeat

    /** 测试用：给某人塞指定的牌（构造边界场景比从牌堆碰运气可靠）。 */
    internal fun setHandForTest(seatId: String, cards: List<UnoCard>) {
        hands[seatId] = ArrayList(cards)
    }

    /** 测试用：设置牌堆顶，构造「当前颜色/数字」的精确前提。 */
    internal fun setTopForTest(card: UnoCard, color: String = currentColor) {
        if (discard.isEmpty()) discard.add(card) else discard[discard.size - 1] = card
        currentColor = color
    }

    /**
     * 测试用：在洗牌之后、发牌与首翻之前整体重置抽牌堆。
     *
     * 首翻五种牌型各占约 2%~4%，靠「找一个恰好翻出 Skip 的种子」写用例既脆又不自证，
     * 所以开这道门：用例自己排好牌序（末位 = 第一张被摸出的牌），再走**真实的**
     * flipFirstCard 逻辑，首翻规则才谈得上被确定性验证。
     */
    internal var drawPileOverrideForTest: ((MutableList<UnoCard>) -> Unit)? = null

    /** 测试用：把抽牌堆替换成指定的牌（验证重洗与摸牌张数）。 */
    internal fun setDrawPileForTest(cards: List<UnoCard>) {
        drawPile.clear()
        drawPile.addAll(cards)
    }

    /** 测试用：把弃牌堆整体替换（末位是顶牌），同时设定当前颜色。 */
    internal fun setDiscardForTest(cards: List<UnoCard>, color: String = currentColor) {
        discard.clear()
        discard.addAll(cards)
        currentColor = color
    }

    /** 测试用：把回合直接拨到某个座位（构造「轮到谁」的确定前提）。 */
    internal fun setTurnForTest(seatId: String) {
        turnSeat = seatId
        armTurn()
    }

    /** 测试用：把方向直接设为 [d]（+1 顺序 / -1 逆序），构造确定的方向前提。 */
    internal fun setDirForTest(d: Int) {
        require(d == 1 || d == -1) { "方向只能是 +1 或 -1，实际 $d" }
        dir = d
    }

    companion object {
        const val MIN_PLAYERS = 2
        const val MAX_PLAYERS = 10

        /** 派生各座位 AI 随机源用的盐，避免不同座位种子撞车。 */
        private const val AI_SEED_SALT = 0x5A17_2026L

        /** 每人初始手牌。 */
        const val HAND_SIZE = 7

        /** 经典牌堆总张数（口径见 T1b §1.1）。 */
        const val DECK_SIZE = 108

        private const val WILD_COUNT = 4
        private const val WILD4_COUNT = 4

        const val COLOR_RED = "red"
        const val COLOR_YELLOW = "yellow"
        const val COLOR_GREEN = "green"
        const val COLOR_BLUE = "blue"
        const val COLOR_WILD = "wild"

        val COLOR_SUITS = listOf(COLOR_RED, COLOR_YELLOW, COLOR_GREEN, COLOR_BLUE)

        const val KIND_NUM = "num"
        const val KIND_SKIP = "skip"
        const val KIND_REVERSE = "reverse"
        const val KIND_DRAW2 = "draw2"
        const val KIND_WILD = "wild"
        const val KIND_WILD4 = "wild4"

        /** 摸牌的两种来由，见类注释第 2 条。 */
        const val DRAW_NO_PLAYABLE = "noPlayable"
        const val DRAW_VOLUNTARY = "voluntary"

        /** 结算结果标记。单局定胜负，所以只有「有人出完」这一种。 */
        const val RESULT_WIN = "win"

        /** 一回合的时限。到点服务端代打（摸 1 张并过牌）。 */
        private const val TURN_MS = 90_000L

        /** 质疑窗口时限。超时视为接受罚牌（范围单 Q4 裁决）。 */
        private const val CHALLENGE_MS = 60_000L

        /** 质疑失败罚摸张数：4 张罚牌 + 2 张惩罚。 */
        const val CHALLENGE_FAIL_DRAW = 6

        /** 行动者全离线后先等这么久再代打 —— 留给刷新页面。 */
        private const val OFFLINE_GRACE_MS = 5_000L
    }
}

/**
 * 非法出牌的**原因标识**。
 *
 * 刻意不用布尔值：调用方与测试需要能区分「不是你的回合」和「牌不匹配」，
 * 前端也能按 code 决定提示语气（比如 NOT_YOUR_TURN 不必高亮）。code 是稳定契约，
 * [PlayRejection.message] 才是给人看的文案，两者不混用。
 */
enum class RejectCode {
    /** 本局还没开始或已经结束。 */
    NOT_PLAYING,

    /** 观战者不能出牌。 */
    SPECTATOR,

    /** 开局首翻万能牌还没定色。 */
    AWAITING_COLOR,

    /** +4 质疑窗口还没关。 */
    PENDING_CHALLENGE,

    /** 不是这个座位的回合。 */
    NOT_YOUR_TURN,

    /** 这张牌不在该座位手上（含「你不在这一局里」）。 */
    CARD_NOT_IN_HAND,

    /** 本回合已主动摸牌，只能出刚摸到的那张。 */
    VOLUNTARY_DRAW_LOCKED,

    /** 本回合因无牌可出而摸牌，只能出刚摸到的那张。 */
    MUST_PLAY_DRAWN,

    /** 颜色、数字、符号三者都不匹配。 */
    MISMATCH,

    /** 叠加模式下接的罚牌类型不同（+2 接 +4 之类）。 */
    STACKING_KIND_MISMATCH
}

/** 一次非法出牌的判定结果：[code] 给机器与测试，[message] 给玩家。 */
data class PlayRejection(val code: RejectCode, val message: String)

/**
 * 一张 UNO 牌。
 *
 * [id] 在整副牌里唯一，前端出牌只传 id —— 用「颜色+数字」当标识会让两张同名牌分不开
 * （比如手上两张红色 5），也容易被前端拿错牌。
 */
data class UnoCard(
    val id: Int,
    /** `red` / `yellow` / `green` / `blue` / `wild` */
    val color: String,
    /** `num` / `skip` / `reverse` / `draw2` / `wild` / `wild4` */
    val kind: String,
    /** 只有 [PlayUno.KIND_NUM] 有意义，其余为 -1。 */
    val num: Int
)
