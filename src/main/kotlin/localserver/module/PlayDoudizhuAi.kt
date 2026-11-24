package localserver.module

import kotlinx.serialization.json.*
import java.util.Random

/**
 * 斗地主机器人出牌决策模块（T6）。
 *
 * 两条硬约束（对齐 PlayUnoAi 的 HC-1 / 本任务质量要求）：
 * - **只读裁剪 state**：[decide] 的唯一输入是引擎按座位裁剪后的 gameState，
 *   绝不读 PlayDoudizhu 的 hands / bottom 等服务端内部状态，杜绝开天眼。
 *   唯一的例外是 `partnerHand` —— 它由**引擎**按座位裁剪后主动下发，
 *   且只发给「机器人 + 农民」：队友的牌对同阵营不设防，真人座位与地主座位
 *   永远是空数组（见 [PlayDoudizhu.gameState]）。
 * - **不复制规则**：候选牌一律先经 [DoudizhuRule.identify] 自检合法性，
 *   压牌一律经 [DoudizhuCompare.canBeat] 过滤；产出的动作与真人走同一个
 *   [PlayDoudizhu.action] 入口，由引擎的 rejectPlay 做最终合法性裁决。
 * - **不改共享手牌**：手牌是从 state 反序列化出的新对象，决策只读、产出 Move。
 *
 * 关键裁定（来自盘面核对）：gameState 的 tableCards 是 label 字符串数组
 * （如 ["J","A","大王"]），花色不下发且花色不参与比较，故 [comboFromLabels]
 * 用空花色重建 DoudizhuCard 再交给唯一识别入口，不复制任何牌型判据。
 *
 * ## 打法：不是「尽快把牌甩光」，而是「算清还要几手才能走完」
 *
 * 旧策略是「首引出最长的一手、压牌出最小的一张」，它只会做局部最优：
 * 为了压一张 8 把 9-K 的顺子拆成四张单牌，等于把自己从「一手走完」变成
 * 「四手走完」。现在每个候选都用 [planPlays] 估算**出完这一手之后还剩几手牌**，
 * 再叠加控制牌代价：
 *
 * - **手数**是主要项：拆散顺子/连对/飞机让剩余手数暴涨，那一手立刻被否掉；
 * - **控制牌**（2、大小王、炸弹、王炸）是牌权的来源，在不是「压死对手」或
 *   「自己走完」的场合花掉它要付代价，手里还有同类牌时代价减半；
 * - **对手快走完时**（≤2 张）反过来鼓励动用控制牌抢回牌权，别让它一手走掉。
 *
 * ## 农民配合（[Ctx.isLandlord] 为假时生效）
 *
 * - **不压队友**：桌面这手是队友出的就直接 pass，除非自己一手就能走完
 *   （两农民共享胜负，走完 = 农民胜，这时压队友是加分而不是抢功）。
 * - **喂牌**：队友只剩 1 张单牌 / 1 对，且轮到自己领牌时，主动出一手
 *   **比队友那张小**的最低单牌 / 对子，让队友压过去直接走完。
 *
 * 注入 [Random] 只在完全同档的候选间打破平局，按座位隔离即可复现。
 */
class PlayDoudizhuAi(private val random: Random = Random()) {

    /** 决策产物：动作名 + 参数，形状与真人 WS 帧完全一致。 */
    data class Move(val action: String, val data: JsonObject)

    /**
     * 决策上下文：从裁剪 state 里读出的「我是谁、谁是对手、还剩多少张」。
     *
     * 全部来自公共字段（`seat`/`landlordSeat`/`handCounts`/`tableOwner`），
     * 不需要任何服务端内部状态 —— 机器人看到的信息与真人完全同源，
     * 唯一多出来的是农民专属的 [partnerHand]。
     */
    private data class Ctx(
        val isLandlord: Boolean,
        /** 农民队友的座位；地主或未定地主时为 null。 */
        val partnerSeat: String?,
        /** 农民队友剩余张数；-1 表示没有队友或未知。 */
        val partnerCount: Int,
        /** 队友手牌（仅机器人农民拿得到；其余情况为空）。 */
        val partnerHand: List<DoudizhuCard>,
        /** 对手里剩牌最少的张数（农民视角 = 地主；地主视角 = 两个农民取小）。 */
        val threatCount: Int,
        /** 桌面这手是不是队友出的。 */
        val tableIsPartner: Boolean,
        /**
         * 困难模式：全部对手的手牌（座位 → 牌）。常规模式为空。
         *
         * 只有 [Play.Room.ddzHardMode] 打开、且本座位是 AI 时才非空，
         * 由引擎按座位裁剪后下发，AI 自己不推断任何东西。
         */
        val opponentsHands: Map<String, List<DoudizhuCard>>,
    )

    /** 从裁剪 state 选一个动作；返回 null 表示当下无我的回合/局面已结束。 */
    fun decide(state: JsonObject): Move? = when (state.str("phase")) {
        "bidding" -> decideBid(state)
        "playing" -> decidePlay(state)
        else -> null
    }

    // ===== 叫分：严格高于已叫分才跟叫，否则不叫（0）——天然满足引擎约束 =====

    private fun decideBid(state: JsonObject): Move? {
        if (!state.bool("isMyTurn")) return null
        val highest = state.int("highestBid")
        val score = chooseBid(bidStrength(handOf(state)), highest)
        return Move("bid", buildJsonObject { put("score", JsonPrimitive(score)) })
    }

    /** 手牌强度启发式：大小王、火箭、2、A、炸弹加权（仅用于叫分，不参与规则判定）。 */
    internal fun bidStrength(hand: List<DoudizhuCard>): Int {
        val counts = hand.groupBy { it.rank }.mapValues { it.value.size }
        var score = 0
        if (DoudizhuCard.RANK_BIG_JOKER in counts) score += 3
        if (DoudizhuCard.RANK_SMALL_JOKER in counts) score += 2
        if (DoudizhuCard.RANK_BIG_JOKER in counts && DoudizhuCard.RANK_SMALL_JOKER in counts) {
            score += 3 // 火箭
        }
        score += (counts[DoudizhuCard.RANK_TWO] ?: 0) * 2
        score += counts[DoudizhuCard.RANK_A] ?: 0
        score += counts.count { it.value == 4 } * 4 // 每个炸弹
        return score
    }

    /** 强度映射的叫分上限；只有严格高于当前最高分才跟叫，否则不叫（合法且确定）。 */
    private fun chooseBid(strength: Int, highest: Int): Int {
        if (highest >= 3) return 0
        val ceiling = when {
            strength >= 12 -> 3
            strength >= 8 -> 2
            strength >= 4 -> 1
            else -> 0
        }
        return if (ceiling > highest) ceiling else 0
    }

    // ===== 出牌 =====

    private fun decidePlay(state: JsonObject): Move? {
        if (!state.bool("isMyTurn")) return null
        val hand = handOf(state)
        if (hand.isEmpty()) return Move("pass", JsonObject(emptyMap()))

        val ctx = ctxOf(state)
        val table = state["tableCards"]
        val freeLead = table == null || table is JsonNull
        // 出牌阶段手牌非空时枚举绝不会空（每张牌本身就是一个合法单张），
        // 但仍留着兜底：与其因为一个空集合崩掉整局，不如出一张最小的单牌。
        val combos = enumerateCombos(hand)
        if (combos.isEmpty()) return playMove(CardCombo(DoudizhuCardType.SINGLE, hand[0].rank, listOf(hand[0])))

        if (freeLead) return chooseLead(hand, combos, ctx)

        val tableCombo = comboFromLabels(table.jsonArray)
            ?: return Move("pass", JsonObject(emptyMap())) // 桌面牌无法解析 → 保守不出
        val beatable = combos.filter { DoudizhuCompare.canBeat(it, tableCombo) }
        return chooseBeat(hand, beatable, ctx, tableCombo)
    }

    /** 自由首引：能一手走完就走完，其次喂队友，最后按「剩余手数 + 控制牌代价」挑最优。 */
    private fun chooseLead(
        hand: List<DoudizhuCard>,
        combos: List<CardCombo>,
        ctx: Ctx,
    ): Move {
        // 一手出完 = 直接赢。必须先于喂牌判断：手里恰好是一手牌时还要去喂队友，
        // 等于把稳赢的一局拖成看队友脸色。
        combos.firstOrNull { it.length == hand.size }?.let { return playMove(it) }

        // 农民喂队友：队友只剩一手牌时，主动出一张他压得住的低牌送他走。
        // 放在普通评分之前 —— 常规评分只懂「自己怎么快」，不懂「怎么让队友先走」。
        feedPartner(combos, ctx)?.let { return playMove(it) }

        val best = pickBest(combos) { c -> leadCost(c, hand, ctx) }
        return playMove(best)
    }

    /**
     * 压牌。三条优先级：
     * 1. 能一手走完就直接走完（两农民共享胜负，这不叫压队友，叫赢）；
     * 2. 桌面是队友出的 → 让队友继续领牌，不跟自己人抢；
     * 3. 其余按「剩余手数 + 控制牌代价 + 压得越省越好」挑。
     */
    private fun chooseBeat(
        hand: List<DoudizhuCard>,
        beatable: List<CardCombo>,
        ctx: Ctx,
        tableCombo: CardCombo,
    ): Move {
        if (beatable.isEmpty()) return Move("pass", JsonObject(emptyMap()))

        // 一手出完 = 直接赢，任何配合都该让位
        beatable.firstOrNull { it.length == hand.size }?.let { return playMove(it) }

        if (ctx.tableIsPartner) {
            // 队友的牌权让给他；自己拆牌去压只会让地主省一张牌
            return Move("pass", JsonObject(emptyMap()))
        }

        // 困难模式：知道对手手里还有什么，就能判断「这一手压完对手还接不接得住」。
        // 压完对手全接不住 → 相当于把牌权握死了，这时可以放心用大牌；
        // 压完对手还能轻松压回来 → 别浪费控制牌，先过。常规模式下 lockable() 恒 false，
        // 这段不改变任何既有行为。
        if (ctx.opponentsHands.isNotEmpty()) {
            val locking = beatable.filter { lockable(it, ctx) }
            if (locking.isNotEmpty()) {
                // 能锁住牌权时，优先挑「剩余手数最少」的那一手，走牌最快
                val best = pickBest(locking) { c -> planPlays(removeCards(hand, c)) * 10.0 + c.mainRank * 0.4 }
                return playMove(best)
            }
            // 压完对手仍能接住，且自己这一手既走不完也不锁牌 → 省牌，过
            val cheap = beatable.filter { planPlays(removeCards(hand, it)) < planPlays(hand) }
            if (cheap.isEmpty() && ctx.threatCount > 2) {
                return Move("pass", JsonObject(emptyMap()))
            }
        }

        val best = pickBest(beatable) { c -> beatCost(c, hand, ctx) }
        return playMove(best)
    }

    /**
     * 困难模式专用：这一手打出去之后，**所有对手**是不是都接不住了。
     *
     * 判据是「每个对手的手牌里都找不出能压过它的合法组合」—— 对手手牌来自
     * 引擎在困难模式下额外下发的 `partnerHand`，不是 AI 自己推断的。
     * 只在能看见全部对手时才有意义（[Ctx.opponentsHands] 非空）。
     */
    private fun lockable(combo: CardCombo, ctx: Ctx): Boolean =
        ctx.opponentsHands.values.all { cards ->
            if (cards.isEmpty()) return@all true // 已经出完了，自然接不住
            enumerateCombos(cards).none { DoudizhuCompare.canBeat(it, combo) }
        }

    // ===== 农民配合：喂队友 =====

    /**
     * 队友只剩一手牌时，出一张**比他那手小**的最低牌，让他压过来直接走完。
     *
     * 只看得出「他这手是什么型」的情形才喂：1 张 = 单牌，2 张同点 = 对子。
     * 其余（三张以内不成对、或者他还有很多牌）不冒险 —— 盲目出小牌只是给地主送牌权。
     * 喂牌只用 2 以下的散牌，绝不为喂队友花掉控制牌。
     */
    private fun feedPartner(combos: List<CardCombo>, ctx: Ctx): CardCombo? {
        val mate = ctx.partnerHand
        if (mate.isEmpty()) return null
        val target = when {
            mate.size == 1 -> DoudizhuCardType.SINGLE
            mate.size == 2 && mate[0].rank == mate[1].rank -> DoudizhuCardType.PAIR
            else -> return null
        }
        val mateRank = mate[0].rank
        if (mateRank <= DoudizhuCard.STRAIGHT_MIN) return null // 他压不过任何东西，喂也没用
        return combos
            .filter { it.type == target && it.mainRank < mateRank && it.mainRank < DoudizhuCard.RANK_TWO }
            .minByOrNull { it.mainRank }
    }

    // ===== 评估：还要几手才能走完 =====

    /**
     * 估算一手牌需要打几次才能出完（「手数」）。手数越少越接近赢。
     *
     * 贪心分解：先王炸、炸弹，再依次抽最长的顺子（≥5）/ 连对（≥3 对）/ 飞机（≥2 个三张），
     * 剩下的三张、对子、单张各算一手，三张可以带走一张散牌或一对而不额外加手数。
     *
     * 这是**估值**不是判据：结果只用于候选排序，任何候选的合法性仍然只由
     * [DoudizhuRule.identify] / [DoudizhuCompare.canBeat] 与引擎的 rejectPlay 决定。
     */
    internal fun planPlays(hand: List<DoudizhuCard>): Int {
        if (hand.isEmpty()) return 0
        val c = IntArray(18)
        hand.forEach { if (it.rank in 3..17) c[it.rank]++ }
        var plays = 0

        // 王炸
        if (c[DoudizhuCard.RANK_SMALL_JOKER] > 0 && c[DoudizhuCard.RANK_BIG_JOKER] > 0) {
            plays++
            c[DoudizhuCard.RANK_SMALL_JOKER]--
            c[DoudizhuCard.RANK_BIG_JOKER]--
        }
        // 炸弹（3..2 四张同点）
        for (r in 3..DoudizhuCard.RANK_TWO) {
            if (c[r] == 4) {
                plays++
                c[r] = 0
            }
        }
        // 顺子
        while (true) {
            val run = longestRun(c, need = 1, minLen = 5) ?: break
            plays++
            for (r in run.first until run.first + run.second) c[r]--
        }
        // 连对
        while (true) {
            val run = longestRun(c, need = 2, minLen = 3) ?: break
            plays++
            for (r in run.first until run.first + run.second) c[r] -= 2
        }
        // 飞机（连续三张）
        while (true) {
            val run = longestRun(c, need = 3, minLen = 2) ?: break
            plays++
            for (r in run.first until run.first + run.second) c[r] -= 3
        }
        // 三张 / 对子 / 单张
        var triples = 0
        for (r in 3..17) {
            if (c[r] >= 3) {
                triples++
                c[r] -= 3
            }
        }
        var pairs = 0
        for (r in 3..17) {
            if (c[r] >= 2) {
                pairs++
                c[r] -= 2
            }
        }
        var singles = 0
        for (r in 3..17) singles += c[r]
        // 三带一 / 三带二：带牌不额外占一手
        val absorbSingles = minOf(triples, singles)
        singles -= absorbSingles
        val absorbPairs = minOf(triples - absorbSingles, pairs)
        pairs -= absorbPairs
        return plays + triples + pairs + singles
    }

    /** 在 [min..STRAIGHT_MAX] 里找「每个点数至少有 need 张」的最长连续段。 */
    private fun longestRun(c: IntArray, need: Int, minLen: Int): Pair<Int, Int>? {
        var bestStart = -1
        var bestLen = 0
        var runStart = -1
        var runLen = 0
        for (r in DoudizhuCard.STRAIGHT_MIN..DoudizhuCard.STRAIGHT_MAX) {
            if (c[r] >= need) {
                if (runStart < 0) {
                    runStart = r
                    runLen = 0
                }
                runLen++
                if (runLen > bestLen) {
                    bestLen = runLen
                    bestStart = runStart
                }
            } else {
                runStart = -1
                runLen = 0
            }
        }
        return if (bestLen >= minLen) bestStart to bestLen else null
    }

    /**
     * 「这一手会把控制牌花掉多少」的代价：2、大小王、炸弹、王炸都是牌权的来源。
     *
     * 手里还有同类牌时代价减半（出了这张 2 还有一张 2，控制力没那么心疼）；
     * 大王比 2 更金贵，额外加一点。
     */
    private fun controlCost(combo: CardCombo, remaining: List<DoudizhuCard>): Double {
        if (combo.type == DoudizhuCardType.ROCKET) return 4.0
        if (combo.type == DoudizhuCardType.BOMB) return 3.0
        val left = remaining.groupingBy { it.rank }.eachCount()
        var w = 0.0
        combo.cards.forEach { card ->
            if (card.rank >= DoudizhuCard.RANK_TWO) {
                w += if ((left[card.rank] ?: 0) > 0) 0.5 else 1.0
                if (card.rank == DoudizhuCard.RANK_BIG_JOKER) w += 0.5
            }
        }
        return w
    }

    /** 压牌代价：剩余手数为主，控制牌次之，压得越省越好。 */
    private fun beatCost(combo: CardCombo, hand: List<DoudizhuCard>, ctx: Ctx): Double {
        val remaining = removeCards(hand, combo)
        if (remaining.isEmpty()) return WIN
        var s = planPlays(remaining) * 10.0
        val control = controlCost(combo, remaining)
        // 对手快走完了：这时候抢回牌权比省牌重要，控制牌代价打折
        s += if (ctx.threatCount in 1..2) control * 3.0 else control * 9.0
        s += combo.mainRank * 0.4
        return s
    }

    /** 领牌代价：剩余手数为主；点数越高越该留到最后，别拿大牌去趟路。 */
    private fun leadCost(combo: CardCombo, hand: List<DoudizhuCard>, ctx: Ctx): Double {
        val remaining = removeCards(hand, combo)
        if (remaining.isEmpty()) return WIN
        var s = planPlays(remaining) * 10.0
        s += controlCost(combo, remaining) * 9.0
        s += combo.mainRank * 1.0
        // 对手只剩 1 张时领单张等于递刀；只剩 2 张时领对子同理
        if (ctx.threatCount == 1 && combo.length == 1) s += 60.0
        if (ctx.threatCount == 2 && combo.length <= 2) s += 30.0
        // 队友快走完：宁可领小牌，把大牌留给最后拼牌权
        if (!ctx.isLandlord && ctx.partnerCount in 1..2) s += combo.mainRank * 0.5
        return s
    }

    /** 从手牌里扣掉这一手（按点数逐张扣，花色不参与比较）。 */
    private fun removeCards(hand: List<DoudizhuCard>, combo: CardCombo): List<DoudizhuCard> {
        val left = ArrayList(hand)
        combo.cards.forEach { card ->
            val i = left.indexOfFirst { it.rank == card.rank }
            if (i >= 0) left.removeAt(i)
        }
        return left
    }

    // ===== 候选枚举 =====

    /**
     * 枚举手牌能组成的所有合法牌型候选：按点数分组套各牌型模板生成，
     * 每一组都先过 [DoudizhuRule.identify] 自检（返回 null 即丢弃），绝不自造非法牌。
     * 以 type|mainRank|length 去重——比较时同档等价，压牌选代表足够。
     */
    internal fun enumerateCombos(hand: List<DoudizhuCard>): List<CardCombo> {
        val out = LinkedHashMap<String, CardCombo>()
        val groups = hand.groupBy { it.rank }.mapValues { it.value.toList() }
        val ranks = groups.keys.sorted()

        fun add(cards: List<DoudizhuCard>) {
            if (cards.isEmpty()) return
            val combo = DoudizhuRule.identify(cards) ?: return
            val key = "${combo.type}|${combo.mainRank}|${combo.length}"
            if (key !in out) out[key] = combo
        }

        // 单 / 对 / 三 / 炸弹
        for (r in ranks) {
            add(listOf(groups[r]!![0]))
            if (groups[r]!!.size >= 2) add(groups[r]!!.take(2))
            if (groups[r]!!.size >= 3) add(groups[r]!!.take(3))
            if (groups[r]!!.size == 4) add(groups[r]!!.take(4))
        }
        // 王炸
        if (DoudizhuCard.RANK_BIG_JOKER in groups && DoudizhuCard.RANK_SMALL_JOKER in groups) {
            add(listOf(groups[DoudizhuCard.RANK_BIG_JOKER]!![0], groups[DoudizhuCard.RANK_SMALL_JOKER]!![0]))
        }
        // 三带一 / 三带二
        for (t in ranks.filter { groups[it]!!.size >= 3 }) {
            val three = groups[t]!!.take(3)
            for (side in ranks) {
                if (side == t) continue
                add(three + groups[side]!![0])
                if (groups[side]!!.size >= 2 && side < DoudizhuCard.RANK_SMALL_JOKER) {
                    add(three + groups[side]!!.take(2))
                }
            }
        }
        // 四带二
        for (q in ranks.filter { groups[it]!!.size == 4 }) {
            val side = ranks.filter { it != q }.flatMap { groups[it]!!.take(2) }.take(2)
            if (side.size == 2) add(groups[q]!!.take(4) + side)
        }
        // 单顺（3..A 每点数一张，≥5）
        for (len in 5..12) {
            for (start in DoudizhuCard.STRAIGHT_MIN..(DoudizhuCard.STRAIGHT_MAX - len + 1)) {
                val seq = (start..start + len - 1).toList()
                if (seq.all { it in groups }) add(seq.map { groups[it]!![0] })
            }
        }
        // 连对（≥3 对）
        for (len in 3..12) {
            for (start in DoudizhuCard.STRAIGHT_MIN..(DoudizhuCard.STRAIGHT_MAX - len + 1)) {
                val seq = (start..start + len - 1).toList()
                if (seq.all { (groups[it]?.size ?: 0) >= 2 }) add(seq.flatMap { groups[it]!!.take(2) })
            }
        }
        // 飞机 / 飞机带单 / 飞机带对（≥2 组连续三张）
        for (len in 2..12) {
            for (start in DoudizhuCard.STRAIGHT_MIN..(DoudizhuCard.STRAIGHT_MAX - len + 1)) {
                val seq = (start..start + len - 1).toList()
                if (seq.all { (groups[it]?.size ?: 0) >= 3 }) {
                    val body = seq.flatMap { groups[it]!!.take(3) }
                    add(body)
                    val sides = ranks.filter { it !in seq }.flatMap { groups[it]!!.take(1) }
                    if (sides.size >= len) add(body + sides.take(len))
                    val sidePairs = ranks.filter { it !in seq && it < DoudizhuCard.RANK_SMALL_JOKER }
                        .filter { groups[it]!!.size >= 2 }.flatMap { groups[it]!!.take(2) }
                    if (sidePairs.size >= len * 2) add(body + sidePairs.take(len * 2))
                }
            }
        }
        return out.values.toList()
    }

    private fun playMove(combo: CardCombo): Move = Move("play", buildJsonObject {
        put("cards", buildJsonArray {
            combo.cards.forEach { c ->
                add(buildJsonObject {
                    put("rank", JsonPrimitive(c.rank))
                    put("suit", JsonPrimitive(c.suit))
                })
            }
        })
    })

    /** 取代价最小的候选；完全同档的用注入随机源打破平局，保证同种子可复现。 */
    private fun pickBest(items: List<CardCombo>, cost: (CardCombo) -> Double): CardCombo {
        var best = items[0]
        var bestCost = cost(best)
        for (i in 1 until items.size) {
            val c = cost(items[i])
            if (c < bestCost) {
                best = items[i]
                bestCost = c
            }
        }
        val pool = items.filter { cost(it) == bestCost }
        return pool[random.nextInt(pool.size)]
    }

    /** 把桌面 label 字符串还原成 CardCombo；任一 label 不可解析则返回 null。 */
    private fun comboFromLabels(arr: JsonArray): CardCombo? {
        val cards = arr.mapNotNull { el ->
            val label = el.jsonPrimitive.contentOrNull ?: return@mapNotNull null
            labelToRank(label)?.let { DoudizhuCard(it, "") }
        }
        if (cards.size != arr.size) return null
        return DoudizhuRule.identify(cards)
    }

    // ===== state 解析 =====

    /** 从裁剪 state 组装 [Ctx]；缺字段时一律退化成「没有队友、没有威胁信息」。 */
    private fun ctxOf(state: JsonObject): Ctx {
        val seat = state.str("seat") ?: ""
        val landlordSeat = state.str("landlordSeat")
        val counts = (state["handCounts"] as? JsonObject)?.entries?.associate { (k, v) ->
            k to (v.jsonPrimitive.intOrNull ?: 0)
        } ?: emptyMap()
        val isLandlord = landlordSeat != null && seat == landlordSeat
        // 未定地主（叫分阶段）没有阵营可言：此时 partner/threat 全部留空
        val partnerSeat = if (isLandlord || landlordSeat == null || seat.isEmpty()) null
        else counts.keys.firstOrNull { it != seat && it != landlordSeat }
        val opponents = when {
            isLandlord -> counts.keys.filter { it != seat }
            landlordSeat != null -> listOf(landlordSeat)
            else -> emptyList()
        }
        val threatCount = opponents.mapNotNull { counts[it] }.minOrNull() ?: Int.MAX_VALUE
        val tableOwner = state.str("tableOwner")
        return Ctx(
            isLandlord = isLandlord,
            partnerSeat = partnerSeat,
            partnerCount = partnerSeat?.let { counts[it] } ?: -1,
            partnerHand = partnerHandOf(state),
            threatCount = threatCount,
            tableIsPartner = partnerSeat != null && tableOwner == partnerSeat,
            opponentsHands = opponentHandsOf(state, seat, isLandlord, landlordSeat),
        )
    }

    /**
     * 弹幕对手手牌：只有困难模式下引擎才会给 AI 下发（每张牌带 `seat` 标明归属）。
     *
     * 常规模式下 `partnerHand` 只有队友那一份，这里会把它过滤掉 —— 它已经由
     * [Ctx.partnerHand] 单独承载，混进对手集合会让 AI 把自己的队友当成敌人来针对。
     */
    private fun opponentHandsOf(
        state: JsonObject,
        seat: String,
        isLandlord: Boolean,
        landlordSeat: String?,
    ): Map<String, List<DoudizhuCard>> {
        if (landlordSeat == null) return emptyMap()
        val arr = state["partnerHand"] as? JsonArray ?: return emptyMap()
        val grouped = LinkedHashMap<String, MutableList<DoudizhuCard>>()
        arr.forEach { item ->
            val o = item as? JsonObject ?: return@forEach
            val who = o["seat"]?.jsonPrimitive?.contentOrNull ?: return@forEach
            val rank = o["rank"]?.jsonPrimitive?.intOrNull ?: return@forEach
            val suit = o["suit"]?.jsonPrimitive?.contentOrNull ?: ""
            grouped.getOrPut(who) { mutableListOf() }.add(DoudizhuCard(rank, suit))
        }
        // 只留真正的对手：不是自己、也不是农民队友
        val mate = if (isLandlord) null else grouped.keys.firstOrNull { it != seat && it != landlordSeat }
        return grouped.filterKeys { it != seat && it != mate }
    }

    /** 只读 state 里的本人手牌，构造全新对象，不碰引擎内部 hands。 */
    private fun handOf(state: JsonObject): List<DoudizhuCard> = cardsOf(state["hand"])

    /**
     * 队友手牌：常规模式下只有「机器人 + 农民」的 state 里才有内容；
     * 困难模式下同一个字段还混着对手的牌，故按 `seat` 过滤出队友那一份。
     * 真人座位拿到的是空数组，这里直接当空处理，不做任何推断。
     */
    private fun partnerHandOf(state: JsonObject): List<DoudizhuCard> {
        val arr = state["partnerHand"] as? JsonArray ?: return emptyList()
        val partnerSeat = state.str("landlordSeat")?.let { landlord ->
            val me = state.str("seat") ?: ""
            (state["handCounts"] as? JsonObject)?.keys
                ?.firstOrNull { it != me && it != landlord }
        } ?: return emptyList()
        return arr.mapNotNull { item ->
            val o = item as? JsonObject ?: return@mapNotNull null
            // 困难模式下每张牌都带 seat；常规模式（老格式）没带，就整份都算队友的
            val who = o["seat"]?.jsonPrimitive?.contentOrNull
            if (who != null && who != partnerSeat) return@mapNotNull null
            val rank = o["rank"]?.jsonPrimitive?.intOrNull ?: return@mapNotNull null
            DoudizhuCard(rank, o["suit"]?.jsonPrimitive?.contentOrNull ?: "")
        }
    }

    private fun cardsOf(el: JsonElement?): List<DoudizhuCard> =
        (el as? JsonArray).orEmpty().mapNotNull { item ->
            val o = item as? JsonObject ?: return@mapNotNull null
            val rank = o["rank"]?.jsonPrimitive?.intOrNull ?: return@mapNotNull null
            val suit = o["suit"]?.jsonPrimitive?.contentOrNull ?: ""
            DoudizhuCard(rank, suit)
        }

    /** gameState 下发的 label → rank（3..10 原样，J/Q/K/A/2/大小王）。 */
    private fun labelToRank(label: String): Int? = when (label) {
        "J" -> DoudizhuCard.RANK_J
        "Q" -> DoudizhuCard.RANK_Q
        "K" -> DoudizhuCard.RANK_K
        "A" -> DoudizhuCard.RANK_A
        "2" -> DoudizhuCard.RANK_TWO
        "小王" -> DoudizhuCard.RANK_SMALL_JOKER
        "大王" -> DoudizhuCard.RANK_BIG_JOKER
        else -> label.toIntOrNull()?.takeIf { it in 3..10 }
    }

    private fun JsonObject.str(key: String): String? = this[key]?.jsonPrimitive?.contentOrNull
    private fun JsonObject.bool(key: String): Boolean = this[key]?.jsonPrimitive?.booleanOrNull == true
    private fun JsonObject.int(key: String): Int = this[key]?.jsonPrimitive?.intOrNull ?: 0

    private companion object {
        /** 「这一手直接走完」的代价：比任何分段出牌都小一个量级。 */
        const val WIN = -1000.0
    }
}
