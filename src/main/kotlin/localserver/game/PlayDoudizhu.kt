package localserver.game

import kotlinx.serialization.json.*
import java.util.Collections
import java.util.Random

/**
 * 「斗地主」规则引擎（T5）。
 *
 * 规则口径以 docs/doudizhu-rules-evidence.md（T1，R-01~R-36 事实 + D-01~D-10 差异）
 * 与 docs/doudizhu-scope-ac.md（T2，§2 差异裁决 + SC-01~SC-16 验收）为准，
 * 接入点按 docs/doudizhu-access-points.md（T3）。这里只写「机器怎么裁决」，
 * AI 决策（T6）与 play 模块接入（T7）不在本类范围内。
 *
 * 关键裁决（T2 §2）：
 * - D-01 叫分制：不叫/1/2/3 递增，3 分立即定地主，最高分者当地主。
 * - D-02 全不叫重新发牌；D-08 亮底；D-09 地主首引；D-03 三带一/三带二分列；
 *   D-10 连续牌型不设人为封顶；D-06 抽象分不封顶。
 * - 明确不做：明牌/加倍（D-04）、癞子（D-05）、四人两副牌（D-07）。
 *
 * 防泄漏铁律（Play.kt:41-43）：[gameState] 按单个座位裁剪，只下发本人手牌，
 * 他人只给剩余张数；底牌在定地主前不下发给任何人。
 *
 * 单一判据：出牌合法性统一走 [rejectPlay]，牌型识别统一走 [DoudizhuRule.identify]，
 * 比较统一走 [DoudizhuCompare.canBeat]；AI 与真人共用 [action] 入口。
 */
class PlayDoudizhu(
    private val random: Random = Random(),
    /**
     * 测试可注入的决策器工厂：给座位号返回该座位专属的决策器（T7 接入 T6）。
     *
     * 生产用默认实现 —— 每个 AI 座位用「共享种子 + 座位号哈希」派生独立随机源，
     * 多 AI 交错行动时互不污染，同一座位同样子可复现。与 [PlayUno] 的注入口径一致。
     */
    private val aiFactory: (String) -> PlayDoudizhuAi = { seat ->
        PlayDoudizhuAi(Random(seat.hashCode().toLong() xor AI_SEED_SALT))
    },
    /**
     * 每局开始是否打乱座次。生产恒 true；测试可传 false，让固定种子用例继续保持
     * 「座位插入序 = 叫分序 = 出牌序」的确定性（如「s0 的下家是 s1」）—— 与 [PlayUno] 同口径。
     */
    private val shuffleSeats: Boolean = true
) : GameEngine(Games.DOUDIZHU) {

    /** 各 AI 座位专属的决策器，惰性创建、按座位隔离。 */
    private val aiBySeat = HashMap<String, PlayDoudizhuAi>()

    /**
     * 出牌提示专用的组合枚举器（T6）。[PlayDoudizhuAi.enumerateCombos] 无状态、不依赖 random，
     * 复用 AI 的同一份枚举实现，避免在引擎里再写一套牌型枚举造成规则双源漂移。
     */
    private val comboEnumerator = PlayDoudizhuAi()

    override val discussPhase: String = "playing"
    override val votePhase: String = "vote"
    override val usesDiscussFlow: Boolean = false

    /** 参战座位顺序（本局出牌序，每次发牌前按 [shuffleSeats] 重排）。 */
    private val order = ArrayList<String>()

    /** 座位 -> 手牌（只用来裁决，下发时按座位裁剪）。 */
    private val hands = LinkedHashMap<String, MutableList<DoudizhuCard>>()

    /** 3 张底牌；定地主前对所有人不可见。 */
    private val bottom = ArrayList<DoudizhuCard>()

    /** 当前轮到谁。 */
    private var turnSeat: String = ""

    /** 叫分阶段：座位 -> 已叫分（0..3）。 */
    private val bids = LinkedHashMap<String, Int>()

    /** 当前已叫最高分（0 = 还没人叫）。 */
    private var highestBid: Int = 0

    /** 叫到最高分的座位。 */
    private var highestBidder: String = ""

    /** 地主座位。 */
    private var landlordSeat: String = ""

    /** 桌面当前待压的一手牌与出牌人；null = 新一轮自由首引。 */
    private var tableCards: List<DoudizhuCard>? = null
    private var tableCombo: CardCombo? = null
    private var tableOwner: String = ""

    /** 统计每人出牌手数（春天/反春判定）与炸弹/火箭总数。 */
    private val playsCount = LinkedHashMap<String, Int>()
    private var bombCount: Int = 0
    private var rocketCount: Int = 0

    /**
     * 已经打出去的牌按点数计数（rank → 张数）。
     *
     * 这是**公开信息**：桌上出过什么牌三个人都看得见，真人本来就要自己记。
     * 引擎把它整理成结构化字段下发（`playedCounts`），机器人据此算「外面还剩哪些牌」——
     * 记断张、算关键点位、判断绝张全靠它。不含任何人的手牌信息。
     */
    private val playedCounts = LinkedHashMap<Int, Int>()

    /** 本局三人得分（座位 -> 分），结算时写入。 */
    private val scores = LinkedHashMap<String, Int>()

    /** 底分（叫分制里 = 地主叫的分数，R-09）。 */
    private var baseScore: Int = 1

    /** 用于测试可复现：把整副牌按构建顺序摆成指定牌堆（洗牌前调用）。 */
    private var deckOverrideForTest: ((MutableList<DoudizhuCard>) -> Unit)? = null

    internal fun setDeckForTest(override: (MutableList<DoudizhuCard>) -> Unit) {
        deckOverrideForTest = override
    }

    override fun start(room: Room): String? {
        val seats = room.seats.keys.filter { it !in room.spectators }
        if (seats.size != 3) return "斗地主需要恰好 3 名玩家"
        val offline = seats.filter { room.seats[it]?.online != true }
        if (offline.isNotEmpty()) {
            return "还有 ${offline.size} 名玩家不在线（" +
                offline.joinToString("、") { room.nameOf(it) } + "），请等他们回来再开始"
        }
        deal(room, seats)
        return null
    }

    /**
     * 洗牌并发牌：每人 17 张、留 3 张底牌（R-01/R-04）。
     *
     * 发牌前按 [shuffleSeats] 重排本局座次（与 UNO 同一口径）：叫分顺序、出牌方向、
     * 前端玩家列表都跟着 [order] 走，同一群人连开两局上下家不再固定 ——
     * 否则固定座次会让「谁先叫分、谁在地主下家」变成可预期的固定优势。
     * 全不叫重发时传的是上一局的 [order]，再洗一次，仍是一局一个新的排列。
     */
    private fun deal(room: Room, seats: List<String>) {
        resetAll()
        val shuffledSeats = ArrayList(seats)
        if (shuffleSeats) Collections.shuffle(shuffledSeats, random)
        order.addAll(shuffledSeats)
        if (shuffleSeats) {
            room.addLog("本局座次已打乱：" + order.joinToString(" → ") { room.nameOf(it) })
        }
        val deck = DoudizhuCard.buildDoudizhuDeck().toMutableList()
        deck.shuffle(random)
        deckOverrideForTest?.invoke(deck)
        // 末尾 3 张是底牌，其余 51 张按座位轮流发（每人 17）
        bottom.clear()
        repeat(3) { bottom.add(deck.removeAt(deck.lastIndex)) }
        hands.clear()
        order.forEach { hands[it] = ArrayList(17) }
        repeat(17) {
            order.forEach { seat -> hands[seat]!!.add(deck.removeAt(deck.lastIndex)) }
        }
        // 自动理牌：发完就按点数排好，玩家上手即是规整手牌，不必自己在页面里拖牌。
        order.forEach { sortHand(hands[it]!!) }
        alive.clear()
        alive.addAll(order)
        round = 1
        result = null
        phase = "bidding"
        bids.clear()
        highestBid = 0
        highestBidder = ""
        landlordSeat = ""
        turnSeat = order.first()
        room.addLog("发牌完成，每人 17 张，底牌 3 张；请依次叫分")
    }

    /** 叫分结束后确定地主：拿底牌、亮底、首引（R-05/D-08/D-09）。 */
    private fun finishBidding(room: Room) {
        if (highestBidder.isEmpty()) {
            // D-02：全部不叫则重新发牌
            room.addLog("三人全部不叫，重新发牌")
            deal(room, order.toList())
            return
        }
        landlordSeat = highestBidder
        baseScore = highestBid
        hands[landlordSeat]!!.addAll(bottom)
        // 底牌并入后点数顺序被打乱，再理一次（地主拿到的 3 张会插到正确位置）。
        sortHand(hands[landlordSeat]!!)
        phase = "playing"
        turnSeat = landlordSeat
        tableCards = null
        tableCombo = null
        tableOwner = ""
        playsCount.clear()
        order.forEach { playsCount[it] = 0 }
        bombCount = 0
        rocketCount = 0
        playedCounts.clear()
        room.addLog(
            "${room.nameOf(landlordSeat)} 以 $highestBid 分成为地主，" +
                "拿走底牌 ${bottom.joinToString(" ") { it.label() }}（共 ${hands[landlordSeat]!!.size} 张）并先出牌"
        )
    }

    override fun action(
        room: Room,
        seatId: String,
        action: String,
        data: JsonObject,
    ): List<String> {
        if (seatId in room.spectators) throw PlayError("你在观战，不参与这一局")
        if (seatId !in order) throw PlayError("你不在这一局里")
        return when (phase) {
            "bidding" -> when (action) {
                "bid" -> bid(room, seatId, data)
                else -> throw PlayError("叫分阶段只支持 bid 动作")
            }

            "playing" -> when (action) {
                "play" -> play(room, seatId, data)
                "pass" -> pass(room, seatId)
                else -> throw PlayError("出牌阶段只支持 play 或 pass 动作")
            }

            else -> throw PlayError("本局还没开始或已经结束")
        }
    }

    /** 叫分：必须严格高于已叫最高分，或选择不叫（score=0）。叫到 3 分立即结束（D-01/R-09）。 */
    private fun bid(room: Room, seatId: String, data: JsonObject): List<String> {
        if (seatId != turnSeat) throw PlayError("还没轮到你叫分")
        val score = data["score"]?.jsonPrimitive?.intOrNull
            ?: throw PlayError("缺少叫分分值")
        if (score !in 0..3) throw PlayError("叫分只能是 0 到 3")
        if (score != 0 && score <= highestBid) {
            throw PlayError("叫分必须比已叫分高（当前最高 $highestBid 分）")
        }
        bids[seatId] = score
        if (score > highestBid) {
            highestBid = score
            highestBidder = seatId
        }
        val label = if (score == 0) "不叫" else "$score 分"
        val lines = mutableListOf("${room.nameOf(seatId)} 叫 $label")
        turnSeat = nextSeat(seatId)
        if (score == 3 || bids.size == order.size) {
            finishBidding(room)
        } else {
            lines.add("轮到 ${room.nameOf(turnSeat)} 叫分")
        }
        return lines
    }

    /**
     * 出牌。合法性只有单一判据 [rejectPlay]：非法一律抛带稳定 code 的 [PlayError]，
     * 便于上层与测试识别（质量要求 3）。
     */
    private fun play(room: Room, seatId: String, data: JsonObject): List<String> {
        val cards = parseCards(data)
        // 走类型化判据：抛出的 PlayError 带稳定 code，err 帧据此下发结构化原因数据（T7）。
        val reject = rejectPlayTyped(room, seatId, cards)
        if (reject != null) {
            throw PlayError(rejectionText(reject), reject.code.name)
        }

        val combo = DoudizhuRule.identify(cards)!!
        val hand = hands[seatId]!!
        cards.forEach { card ->
            val it = hand.indexOfFirst { it.rank == card.rank && it.suit == card.suit }
            hand.removeAt(it)
        }
        cards.forEach { c -> playedCounts[c.rank] = (playedCounts[c.rank] ?: 0) + 1 }
        when (combo.type) {
            DoudizhuCardType.BOMB -> bombCount++
            DoudizhuCardType.ROCKET -> rocketCount++
            else -> Unit
        }
        playsCount[seatId] = (playsCount[seatId] ?: 0) + 1
        tableCards = cards
        tableCombo = combo
        tableOwner = seatId
        passCount = 0
        turnSeat = nextSeat(seatId)

        val lines = mutableListOf(
            "${room.nameOf(seatId)} 打出 ${combo.type.name}：" +
                cards.joinToString(" ") { it.label() }
        )
        reportSingleDouble(room, seatId, lines)
        if (hand.isEmpty()) {
            settle(room, seatId, lines)
        }
        return lines
    }

    /** 不出：把回合让给下家；若桌面无人跟牌，则由最后出牌者取得新一轮首引（R-12）。 */
    private fun pass(room: Room, seatId: String): List<String> {
        if (seatId != turnSeat) throw PlayError("PASS_NOT_YOUR_TURN:还没轮到你出牌")
        if (tableCombo == null) throw PlayError("PASS_NO_TABLE_CARDS:新一轮由你首引，不能不出")
        val lines = mutableListOf("${room.nameOf(seatId)} 不出")
        // 下家若也不出，最后出牌者重新首引（table 清空）。用连续 pass 计数实现：
        // tableOwner 出牌后记录两个 pass 名额，两人都不出即回到 tableOwner。
        val next = nextSeat(seatId)
        val passes = passCount + 1
        if (passes >= 2) {
            passCount = 0
            tableCards = null
            tableCombo = null
            turnSeat = tableOwner
            lines.add("无人跟牌，${room.nameOf(turnSeat)} 取得新一轮首引")
        } else {
            passCount = passes
            turnSeat = next
        }
        return lines
    }

    /** 连续 pass 计数：出牌时清零，两人都不出后回到出牌者。 */
    private var passCount: Int = 0

    /**
     * 计算某座位此刻的合法出牌组合（T6 出牌提示）。
     * 只在「出牌阶段 + 该座位正是当前回合」时非空——避免把当前合法候选泄露给其他人。
     * 枚举与压牌分别复用 [comboEnumerator] 和 [DoudizhuCompare.canBeat]，与 [rejectPlay] 的
     * 桌面依据同为 [tableCombo]；最后再逐一过 [rejectPlay] 对拍，杜绝「提示可出但提交被拒」。
     */
    private fun playableCombosFor(room: Room, seatId: String): List<CardCombo> {
        if (phase != "playing" || seatId != turnSeat) return emptyList()
        val hand = hands[seatId] ?: return emptyList()
        if (hand.isEmpty()) return emptyList()
        return comboEnumerator.enumerateCombos(hand)
            .filter { DoudizhuCompare.canBeat(it, tableCombo) }
            // 与裁决唯一判据对拍：组合里的牌即本人手牌原对象，再走一次 rejectPlay，
            // 只有裁决也认可的组合才下发，保证提示与结果严格一致。
            .filter { combo -> rejectPlay(room, seatId, combo.cards) == null }
    }

    /** 手牌减到 2/1 张的报双/报单提示（R-13，不参与胜负与倍数）。 */
    private fun reportSingleDouble(room: Room, seatId: String, lines: MutableList<String>) {
        when (hands[seatId]!!.size) {
            2 -> lines.add("${room.nameOf(seatId)} 报双：还剩 2 张")
            1 -> lines.add("${room.nameOf(seatId)} 报单：还剩 1 张")
        }
    }

    /**
     * 出牌合法性唯一判据（旧签名，保持兼容）：返回稳定 `CODE:文案`；合法返回 null。
     *
     * 内部委托 [rejectPlayTyped]，保证「裁决」与「原因数据」只有同一份判据，杜绝规则双源。
     * 保留此签名是因为 PlayDoudizhuHintsTest 用反射调用它做「提示与裁决对拍」。
     */
    private fun rejectPlay(room: Room, seatId: String, cards: List<DoudizhuCard>): String? =
        rejectPlayTyped(room, seatId, cards)?.let(::rejectionText)

    /** 把一条原因数据拼成兼容旧文案的 `CODE:文案`（既有 contains(CODE) 断言继续成立）。 */
    private fun rejectionText(r: DoudizhuRejection): String = "${r.code.name}:${r.message}"

    /**
     * 出牌合法性的类型化判据（T7 不可出原因数据契约）。
     *
     * 判定分支与 [rejectPlay] 旧实现逐条一致，仅在压不过时把笼统的 CANNOT_BEAT
     * 细分为三类，覆盖 T2 §1 的四类不可出。判据仍只来自 [DoudizhuRule.identify]
     * 与 [DoudizhuCompare.canBeat]，不新增任何规则。
     */
    private fun rejectPlayTyped(
        room: Room,
        seatId: String,
        cards: List<DoudizhuCard>,
    ): DoudizhuRejection? {
        if (cards.isEmpty()) {
            return DoudizhuRejection(DoudizhuRejectCode.EMPTY_PLAY, "没有选择任何牌")
        }
        if (seatId != turnSeat) {
            return DoudizhuRejection(DoudizhuRejectCode.NOT_YOUR_TURN, "还没轮到你出牌")
        }

        val combo = DoudizhuRule.identify(cards)
            ?: return DoudizhuRejection(
                DoudizhuRejectCode.ILLEGAL_COMBO, "不是合法的斗地主牌型")

        // 检查所选牌确实在本人手牌里（逐张比对，防止凭空造牌）
        val hand = hands[seatId]
            ?: return DoudizhuRejection(DoudizhuRejectCode.NOT_IN_GAME, "你不在这一局里")
        val remaining = ArrayList(hand)
        for (c in cards) {
            val idx = remaining.indexOfFirst { it.rank == c.rank && it.suit == c.suit }
            if (idx < 0) {
                return DoudizhuRejection(DoudizhuRejectCode.CARD_NOT_IN_HAND, "你手上没有这张牌")
            }
            remaining.removeAt(idx)
        }
        val table = tableCombo
        if (table != null && !DoudizhuCompare.canBeat(combo, table)) {
            val code = classifyCannotBeat(combo, table)
            return DoudizhuRejection(code, cannotBeatMessage(code))
        }
        return null
    }

    /** 把一次压不过细分为张数/牌型/点数三类，判据逐分支镜像 [DoudizhuCompare.canBeat]。 */
    private fun classifyCannotBeat(play: CardCombo, table: CardCombo): DoudizhuRejectCode {
        // 桌面是王炸：除王炸外一律压不过（王炸在 canBeat 里已提前放行，走不到这里）。
        if (table.type == DoudizhuCardType.ROCKET) return DoudizhuRejectCode.CANNOT_BEAT_RANK
        // 桌面是炸弹：只有更大的炸弹能压。
        if (table.type == DoudizhuCardType.BOMB) {
            if (play.type != DoudizhuCardType.BOMB) return DoudizhuRejectCode.CANNOT_BEAT_TYPE
            return DoudizhuRejectCode.CANNOT_BEAT_RANK // 同为炸弹但点数不足
        }
        // 一般牌型：先张数（T2 ①），再牌型（T2 ②），最后点数（T2 ③）。
        if (play.length != table.length) return DoudizhuRejectCode.CANNOT_BEAT_COUNT
        if (play.type != table.type) return DoudizhuRejectCode.CANNOT_BEAT_TYPE
        return DoudizhuRejectCode.CANNOT_BEAT_RANK
    }

    /** 三类压不过原因的可读文案，统一以「牌型或点数压不过桌面上的牌」开头保持语义连贯。 */
    private fun cannotBeatMessage(code: DoudizhuRejectCode): String = when (code) {
        DoudizhuRejectCode.CANNOT_BEAT_COUNT -> "牌型或点数压不过桌面上的牌：张数与桌面不同"
        DoudizhuRejectCode.CANNOT_BEAT_TYPE -> "牌型或点数压不过桌面上的牌：牌型与桌面不同"
        DoudizhuRejectCode.CANNOT_BEAT_RANK -> "牌型或点数压不过桌面上的牌：点数不足以压过"
        else -> "牌型或点数压不过桌面上的牌"
    }

    private fun parseCards(data: JsonObject): List<DoudizhuCard> {
        val arr = data["cards"]?.jsonArray ?: throw PlayError("MISSING_CARDS:缺少要出的牌")
        return arr.map { el ->
            val o = el.jsonObject
            val rank = o["rank"]?.jsonPrimitive?.intOrNull
                ?: throw PlayError("INVALID_CARD:牌缺少 rank")
            val suit = o["suit"]?.jsonPrimitive?.contentOrNull ?: ""
            DoudizhuCard(rank, suit)
        }
    }

    /** 结算：胜负 + 连乘倍数 + 对称得分（R-32~R-36 / SC-12~14）。 */
    private fun settle(room: Room, winner: String, lines: MutableList<String>) {
        val landlordWon = winner == landlordSeat
        val landlordPlays = playsCount[landlordSeat] ?: 0
        // 春天：地主出完且两农民一张未出；反春：农民出完且地主只出过一手
        val spring = landlordWon && order.filter { it != landlordSeat }
            .all { (playsCount[it] ?: 0) == 0 }
        val antiSpring = !landlordWon && landlordPlays == 1
        val mult = DoudizhuScoring.multiplier(bombCount, rocketCount, spring, antiSpring)
        val result3 = DoudizhuScoring.settle(landlordWon, baseScore, mult)
        scores.clear()
        order.forEachIndexed { i, seat -> scores[seat] = result3[i] }

        val extras = mutableListOf<String>()
        repeat(bombCount) { extras.add("炸弹") }
        repeat(rocketCount) { extras.add("火箭") }
        if (spring) extras.add("春天")
        if (antiSpring) extras.add("反春")
        val reason = if (extras.isEmpty()) "" else "（${extras.joinToString("×2 ")}×2）"
        lines.add("${room.nameOf(winner)} 出完牌，${if (landlordWon) "地主胜" else "农民胜"}")
        lines.add(
            "底分 $baseScore，倍数 ×$mult$reason，" +
                order.joinToString("，") { "${room.nameOf(it)} ${scores[it]!!} 分" }
        )
        result = if (landlordWon) "地主胜" else "农民胜"
        phase = "finished"
        room.addLog("本局结束：$result，倍数 ×$mult")
    }

    /**
     * 自动理牌：把一手牌整理成「点数从大到小 + 同点数按花色归拢」的顺序。
     *
     * 用 [sortWith] 而非 [sortedBy]：要在原可变列表上原地排，避免发牌后还要把新列表
     * 写回 `hands`。compareByDescending 只按 rank 排，同 rank 用 rank 相同时比较器返回 0，
     * Kotlin 的 sortWith 是稳定排序，所以同为 4 张的 A 会保留发牌时的花色相对次序 ——
     * 王（rank 16/17，suit 空）自然排在最前。
     */
    private fun sortHand(hand: MutableList<DoudizhuCard>) {
        hand.sortWith(compareByDescending<DoudizhuCard> { it.rank }.thenBy { it.suit })
    }

    private fun nextSeat(seat: String): String {
        val i = order.indexOf(seat)
        return order[(i + 1) % order.size]
    }

    override fun visibleRole(room: Room, viewer: String, target: String): String? =
        when (target) {
            landlordSeat -> "地主"
            else -> "农民"
        }.takeIf { phase != "bidding" }

    /**
     * 玩家列表按本局打乱后的座次顺序展示 —— 否则前端仍按入座序显示，
     * 即便服务端 [order] 已经洗过、叫分与出牌都按新序走，用户也看不出「每局打乱座位」的效果。
     * 与 [PlayUno.seatOrder] 同口径：waiting 期 [order] 还是空的，退回入座序。
     */
    override fun seatOrder(room: Room): Collection<String> =
        if (order.isEmpty()) room.seats.keys else order

    // ===== 心跳：驱动 AI 座位自动叫分/出牌（T7 接入 T6 决策模块） =====

    /**
     * 秒级节拍由 [localserver.module.Play.tickAll] 调用。轮到 AI 座位时立即驱动它走一步：
     * 只在 bidding / playing 阶段且轮到的人确为 AI 时才行动（多 AI 按当前权威回合选座位，
     * 不能只取第一个 AI，否则两个 AI 交替时永远只有第一个在动）。
     */
    override fun tickOwn(room: Room): Boolean {
        if (phase != "bidding" && phase != "playing") return false
        if (turnSeat.isEmpty()) return false
        if (room.seats[turnSeat]?.isAI != true) return false
        runAiTurn(room, turnSeat)
        return true
    }

    /**
     * 驱动一个 AI 座位行动，做法与 [PlayUno.runAiTurn] 对齐：
     * 1. 用 [view] 生成只含该座位可见信息的 state（不把引擎私有手牌/底牌泄漏给决策器）；
     * 2. 决策器只消费裁剪 state 选一个动作；
     * 3. 把动作喂给与真人完全相同的 [action] 入口，继承 [rejectPlay] 单一判据；
     * 4. 决策异常时退化为最保守的「不叫 / 不出」，绝不让一条坏决策污染对局状态。
     */
    private fun runAiTurn(room: Room, aiSeat: String) {
        val state = view(room, aiSeat)
        val ai = aiBySeat.getOrPut(aiSeat) { aiFactory(aiSeat) }
        val move = ai.decide(state) ?: return
        val lines = try {
            action(room, aiSeat, move.action, move.data)
        } catch (e: PlayError) {
            val fallbackName = if (phase == "bidding") "bid" else "pass"
            val fallbackData = if (phase == "bidding") {
                buildJsonObject { put("score", JsonPrimitive(0)) }
            } else JsonObject(emptyMap())
            val fallback = try {
                action(room, aiSeat, fallbackName, fallbackData)
            } catch (_: PlayError) { emptyList() }
            listOf("AI 决策被规则拒绝（${e.message}），改为最保守动作") + fallback
        }
        lines.forEach { room.addLog("🤖 $it") }
    }

    override fun gameState(room: Room, seatId: String): JsonObject = buildJsonObject {
        put("phase", JsonPrimitive(phase))
        put("landlordSeat", if (landlordSeat.isEmpty()) JsonNull else JsonPrimitive(landlordSeat))
        put("turnSeat", if (turnSeat.isEmpty()) JsonNull else JsonPrimitive(turnSeat))
        put("isMyTurn", JsonPrimitive(seatId == turnSeat && phase in setOf("bidding", "playing")))

        // 手牌只发本人；他人只给张数（防泄漏铁律）
        val myHand = hands[seatId] ?: emptyList()
        put("hand", buildJsonArray {
            myHand.forEach { c ->
                add(buildJsonObject {
                    put("rank", JsonPrimitive(c.rank))
                    put("suit", JsonPrimitive(c.suit))
                    put("label", JsonPrimitive(c.label()))
                })
            }
        })
        put("handCounts", buildJsonObject {
            order.forEach { put(it, JsonPrimitive(hands[it]?.size ?: 0)) }
        })
        put("myCount", JsonPrimitive(myHand.size))

        // 底牌：定地主后才亮给所有人
        put("bottom", if (landlordSeat.isEmpty()) JsonNull else buildJsonArray {
            bottom.forEach { c ->
                add(buildJsonObject {
                    put("rank", JsonPrimitive(c.rank))
                    put("suit", JsonPrimitive(c.suit))
                    put("label", JsonPrimitive(c.label()))
                })
            }
        })

        put("highestBid", JsonPrimitive(highestBid))
        put("bids", buildJsonObject {
            bids.forEach { (s, v) -> put(s, JsonPrimitive(v)) }
        })
        // 派生字段：本座位此刻可叫的分值（0=不叫 + 严格高于当前最高分）。
        // 与 canAddAI 同口径——由服务端算好下发，前端只照渲染，杜绝前端推规则（T4 铁律）。
        put("availableBids", buildJsonArray {
            add(JsonPrimitive(0))
            if (phase == "bidding" && seatId == turnSeat) {
                ((highestBid + 1)..3).forEach { add(JsonPrimitive(it)) }
            }
        })

        // 出牌提示派生字段（T6）：当前座位此刻的合法出牌组合全集。
        // 规则单一源——枚举复用 PlayDoudizhuAi.enumerateCombos（逐项经 DoudizhuRule.identify 自检），
        // 压牌过滤与 rejectPlay 用同一个 tableCombo + DoudizhuCompare.canBeat，不做第二套判定。
        // 逐座位裁剪：只对「出牌阶段 + 本回合 + 该座位本人」生成，其他人恒为空数组，不开天眼。
        // 每张牌只带 rank/suit/label（与 hand 同源），不含他人手牌、底牌或内部 hands 对象。
        val playable = playableCombosFor(room, seatId)
        put("playableCombos", buildJsonArray {
            playable.forEach { combo ->
                add(buildJsonObject {
                    put("type", JsonPrimitive(combo.type.name))
                    put("mainRank", JsonPrimitive(combo.mainRank))
                    put("cards", buildJsonArray {
                        combo.cards.forEach { c ->
                            add(buildJsonObject {
                                put("rank", JsonPrimitive(c.rank))
                                put("suit", JsonPrimitive(c.suit))
                                put("label", JsonPrimitive(c.label()))
                            })
                        }
                    })
                })
            }
        })

        // 桌面牌：只下发牌面，不下发出牌人以外的任何隐私
        put("tableCards", if (tableCards == null) JsonNull else buildJsonArray {
            tableCards!!.forEach { c -> add(JsonPrimitive(c.label())) }
        })
        put("tableOwner", if (tableOwner.isEmpty()) JsonNull else JsonPrimitive(tableOwner))

        // 本局出牌顺序（叫分后座次序）。这是公开信息：谁坐在谁上家看得见，
        // 机器人靠它判断「门板位」「喂队友会不会被地主截胡」，真人界面上也有座位顺序。
        put("turnOrder", buildJsonArray { order.forEach { add(JsonPrimitive(it)) } })

        // 已出牌点数统计（公开信息，桌上出过什么三个人都看得见）。
        // 机器人据此算「外面还剩什么」，判断绝张/叫杀；不含任何人的手牌。
        put("playedCounts", buildJsonObject {
            playedCounts.forEach { (rank, n) -> put(rank.toString(), JsonPrimitive(n)) }
        })

        put("baseScore", JsonPrimitive(baseScore))
        put("bombCount", JsonPrimitive(bombCount))
        put("rocketCount", JsonPrimitive(rocketCount))
        put("result", result?.let { JsonPrimitive(it) } ?: JsonNull)
        put("scores", buildJsonObject {
            scores.forEach { (s, v) -> put(s, JsonPrimitive(v)) }
        })

        // 人机对战：只下发派生字段，不把 isAI 当身份字段发给前端做判断（与 UNO 一致）。
        val aiCount = room.seats.values.count { it.isAI }
        put("aiCount", JsonPrimitive(aiCount))
        put("hasAI", JsonPrimitive(aiCount > 0))

        // 机器人当农民时，能看到另一个农民的手牌以便配合（「队友的牌对我方不设防」）。
        //
        // 只给 **AI 农民** 下发，且只给 *农民队友* 的那一份：
        // - 真人座位永远是 null —— 前端拿到就等于开天眼，防泄漏铁律针对的是这个；
        // - 地主座位永远是 null —— 地主是对手，看农民手牌等于作弊；
        // - 还没定地主（叫分阶段）时也没有「队友」可言，一律 null。
        // 键名刻意与 hand 区分开（`partnerHand` 只喂给 AI，前端不应据此渲染）。
        //
        // 困难模式（[Room.ddzHardMode]）下这一份放宽成**全场除自己以外**的手牌，
        // 但仍然只下发给 AI 座位；真人座位在这条路径上拿到的永远是空数组。
        val partnerHand = buildJsonArray {
            val viewerIsPeasant = landlordSeat.isNotEmpty() &&
                seatId != landlordSeat && seatId in order
            val viewerIsAI = room.seats[seatId]?.isAI == true
            // 困难模式也必须等定了地主才下发：叫分阶段还没有阵营，
            // 让 AI 提前看到别人 17 张牌等于把叫分变成明牌，反而破坏对局。
            val hard = room.ddzHardMode && landlordSeat.isNotEmpty()
            if (viewerIsAI && seatId in order && (viewerIsPeasant || hard)) {
                val visible = if (hard) {
                    // 困难模式：全场除自己以外的所有手牌（AI 地主看两个农民，
                    // AI 农民看地主和另一个农民），用来算「怎么才能赢」。
                    order.filter { it != seatId }
                } else {
                    // 常规模式：只有农民队友的那一份
                    listOfNotNull(order.firstOrNull { it != seatId && it != landlordSeat })
                }
                visible.forEach { who ->
                    hands[who]?.forEach { c ->
                        add(buildJsonObject {
                            put("rank", JsonPrimitive(c.rank))
                            put("suit", JsonPrimitive(c.suit))
                            put("label", JsonPrimitive(c.label()))
                            // 多人手牌拼在一个数组里，必须标出这是谁的牌，AI 才能分清
                            // 哪一份是对手、哪一份是队友。
                            put("seat", JsonPrimitive(who))
                        })
                    }
                }
            }
        }
        put("partnerHand", partnerHand)

        // 困难模式开关：前端只据此显示「困难模式已开启」，**不解释它意味着什么**
        // （用户要求界面只显示生效，不提及 AI 可看所有人手牌）。
        put("hardMode", JsonPrimitive(room.ddzHardMode))
        put("canConfig", JsonPrimitive(room.hostSeat == seatId && phase == "waiting"))
        put(
            "canAddAI",
            JsonPrimitive(room.hostSeat == seatId && phase == "waiting" && aiCount < 2)
        )
        put("canStart", JsonPrimitive(
            room.hostSeat == seatId && phase == "waiting" &&
                room.seats.values.all { it.online } && room.seats.size == 3
        ))
    }

    private fun resetAll() {
        aiBySeat.clear()
        order.clear()
        hands.clear()
        bottom.clear()
        turnSeat = ""
        bids.clear()
        highestBid = 0
        highestBidder = ""
        landlordSeat = ""
        tableCards = null
        tableCombo = null
        tableOwner = ""
        passCount = 0
        playsCount.clear()
        bombCount = 0
        rocketCount = 0
        scores.clear()
        baseScore = 1
    }

    override fun onEndGame(room: Room) {
        resetAll()
    }

    companion object {
        /** 混合进座位哈希，派生每座位独立随机源（与 PlayUno 同口径）。 */
        private const val AI_SEED_SALT = 0x5DD7_1C0L
    }
}
