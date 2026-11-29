package localserver.game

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
 * 每个候选都用 [planPlays] 估算**出完这一手之后还剩几手牌**，再叠加控制牌代价：
 *
 * - **手数**是主要项：拆散顺子/连对/飞机让剩余手数暴涨，那一手立刻被否掉；
 * - **控制牌**（2、大小王、炸弹、王炸）是牌权的来源，在不是「压死对手」或
 *   「自己走完」的场合花掉它要付代价，手里还有同类牌时代价减半；
 * - **对手快走完时**（≤2 张）反过来鼓励动用控制牌抢回牌权，别让它一手走掉。
 *
 * ## 新增：算牌（记断张 / 记关键点位 / 算外面还剩什么）
 *
 * 引擎把**已出牌点数统计** `playedCounts` 与**出牌顺序** `turnOrder` 一起下发
 * （都是公开信息，真人自己也能记），于是 AI 能算出「外面还剩哪些牌」——
 * [Remains]。有了它才能：
 *
 * - 判断一手牌**是不是绝张**（[unbeatable]）：外面没有更大的单/对/三张/顺子/炸弹，
 *   这张打出去就一定能拿回牌权；
 * - **叫杀**（残局控牌）：手里还剩两手时，先把「会被压的那一手」出掉，
 *   把绝张留到最后摆尾 —— 这正是「打对 3 扣对 A」的机器版；
 * - **别把牌权白送**：对手只剩一张时领单牌，除非是绝张否则重罚。
 *
 * ## 困难模式：把「全知」用在两处
 *
 * 困难模式引擎会下发全场手牌（[Ctx.opponentsHands]），本模块只把它用在**两件**确实
 * 能换来胜率的事上（其余「锁牌权」「精准打击主跑农民」等想法都实测为负贡献，已删）：
 *
 * 1. **别把牌送给能一手走完的人**（[OppView.goesOutBy]）：压牌/领牌时，凡是对手
 *    正好能压完走人的那一手，重罚 1000 分。这一条单独贡献约 +3.5 个百分点；
 * 2. **残局精确求解**（[DdzSolver]）：三家合计 ≤ 26 张时，局面已是完全信息的
 *    确定性博弈，直接搜到终局判断「这一手能不能赢」。整局平均多花约 60ms，
 *    单独衡量约 +7 个百分点（50% → 57.1%）。
 *
 * ## 农民配合（[Ctx.isLandlord] 为假时生效）
 *
 * - **不压队友**：桌面这手是队友出的就直接 pass，除非自己一手就能走完
 *   （两农民共享胜负，走完 = 农民胜，这时压队友是加分而不是抢功）。
 * - **喂牌**：队友只剩 1 张单牌 / 1 对，且轮到自己领牌时，主动出一手
 *   **比队友那张小**的最低单牌 / 对子，让队友压过去直接走完。
 *   若地主夹在我和队友之间、且地主接得住这手喂牌，就不喂 —— 那等于替地主送牌权。
 *   （常规模式看不到地主手牌，此时一律照喂：用上界式 [Remains] 去拦，
 *   会把大量正常喂牌误杀，实测为负。）
 * - **门板顶牌**（K-5）：坐在门板位（下一位就是地主）时，领单牌要顶到 J/Q/K，
 *   抢单牌的先后手；只有手里已经很整（≤3 手）时才不需要这么打。**压牌时也一样**：
 *   地主出单、门板手上有 J 以上能压的散张，就用最大的那张去顶，把地主的中间张
 *   一并扣死（见 [doorBoardTopCost]）。
 * - **单牌先行**：手牌还多、散单又不止两张时，先把散单打掉再说对子（见 [singleFirstCost]）。
 *
 * ## 被实测否掉的想法
 *
 * experience.txt 里的「留最小单送队友」（K-7）与「地主精准打击主跑农民」（K-6）
 * 都实现过、并用 600 局/组的对称对局量过：前者 −1.0~−1.6 个百分点，后者持平。
 * 已从代码里删除，只保留这里的一行结论，避免以后有人再"顺手加回去"。
 *
 * **「地主后控」（留一手牌权等最关键处）也否掉了，尽管它在人类牌局里是对的**：
 * 四个变体（常规/只困难/收紧到对手≤3 张/只地主用）全部负收益，3000 局 49.6%、
 * 困难 44.1%、收紧后 47.3%、只地主 45.6%。后控赚的是**读牌**收益 —— 人类对手
 * 会因为你「像要跑」而提前交掉大牌，AI 对手不做这种错误推断，让出去的牌权就是
 * 纯亏。这类"依赖对手犯错的战术"不要往 AI 里加，见 experience.txt 的三段经验
 * 都是位置手册而非通法。
 */
class PlayDoudizhuAi(private val random: Random = Random()) {

    /** 决策产物：动作名 + 参数，形状与真人 WS 帧完全一致。 */
    data class Move(val action: String, val data: JsonObject)

    // ===== 决策上下文 =====

    /**
     * 决策上下文：从裁剪 state 里读出的「我是谁、谁是对手、外面还剩什么」。
     *
     * 全部来自公共字段（`seat`/`landlordSeat`/`handCounts`/`tableOwner`/`turnOrder`/
     * `playedCounts`），不需要任何服务端内部状态 —— 机器人看到的信息与真人完全同源，
     * 唯一多出来的是农民专属的 [partnerHand]，以及困难模式下的全场手牌。
     */
    private class Ctx(
        val seat: String,
        val isLandlord: Boolean,
        val landlordSeat: String?,
        /** 农民队友的座位；地主或未定地主时为 null。 */
        val partnerSeat: String?,
        /** 农民队友剩余张数；-1 表示没有队友或未知。 */
        val partnerCount: Int,
        /** 队友手牌（仅机器人农民拿得到；其余情况为空）。 */
        val partnerHand: List<DoudizhuCard>,
        /** 对手里剩牌最少的张数（农民视角 = 地主；地主视角 = 两个农民取小）。 */
        val threatCount: Int,
        /** 上面那个「最危险的对手」的座位。 */
        val threatSeat: String?,
        /** 桌面这手是不是队友出的。 */
        val tableIsPartner: Boolean,
        /** 桌面这手是谁出的；领牌时为 null。 */
        val tableOwner: String?,
        /** 困难模式：全部对手的手牌（座位 → 牌）。常规模式为空。 */
        val opponentsHands: Map<String, List<DoudizhuCard>>,
        /** 困难模式下把对手手牌编译成的「可出牌型索引」，常规模式为空。 */
        val oppViews: List<OppView>,
        /** 外面还没露面的牌（54 - 我的牌 - 已出牌）。 */
        val remain: Remains,
        /** 本局出牌顺序（叫分后的座次序），用于判断门板位与喂牌顺序。 */
        val order: List<String>,
        /** 我是不是门板：出牌顺序上紧挨在地主前面那家。 */
        val isDoorBoard: Boolean,
        /** 地主还剩多少张（判断地主还有没有余力）。 */
        val landlordCount: Int,
    ) {
        /** 只剩牌最少那家对手的索引（困难模式才有）。 */
        val threatView: OppView? get() = oppViews.firstOrNull { it.seat == threatSeat }
    }

    /**
     * 对手手牌的合法牌型索引（困难模式专用）。
     *
     * 只做两件事：回答「这一手他能不能压」和「他能不能压完正好走完」。
     * 按 `牌型|张数` 分组 + 点数升序，`cheapestBeater` 是一次二分（这里用线性扫下标，
     * 组内通常只有几十条，够快且不必承担二分的边界 bug 风险）。
     */
    private class OppView(
        val seat: String,
        handSize: Int,
        combos: List<CardCombo>,
    ) {
        private val groups: Map<String, List<CardCombo>> =
            combos.groupBy { key(it) }.mapValues { (_, v) -> v.sortedBy { c -> c.mainRank } }
        private val rocket: CardCombo? = combos.firstOrNull { it.type == DoudizhuCardType.ROCKET }
        private val bombs: List<CardCombo> =
            combos.filter { it.type == DoudizhuCardType.BOMB }.sortedBy { it.mainRank }
        /** 能「一手出完全部手牌」的牌型（通常 0~2 条），用来判断会不会被一拳打穿。 */
        private val wholeHand: List<CardCombo> = combos.filter { it.length == handSize }

        /** 压过 [c] 的最省一手；压不过返回 null。 */
        fun cheapestBeater(c: CardCombo): CardCombo? {
            if (c.type == DoudizhuCardType.ROCKET) return null
            rocket?.let { return it }
            if (c.type == DoudizhuCardType.BOMB) return bombs.firstOrNull { it.mainRank > c.mainRank }
            bombs.firstOrNull()?.let { return it }
            return groups[key(c)]?.firstOrNull { it.mainRank > c.mainRank }
        }

        fun canBeat(c: CardCombo): Boolean = cheapestBeater(c) != null

        /** 他压了这一手之后是不是正好把牌出完（等于他直接赢）。 */
        fun goesOutBy(c: CardCombo): Boolean = wholeHand.any { DoudizhuCompare.canBeat(it, c) }

        private fun key(c: CardCombo): String = "${c.type.name}|${c.length}"
    }

    /**
     * 「外面还剩什么」—— 一副牌减去我的牌、再减去已经打出去的牌。
     *
     * 只做上界判断（[canBeat]）：宁可信其有，让 AI 保守一点，也不会因为算错而乱冲。
     * 困难模式下另有精确的 [OppView] 分析，这里只服务常规模式。
     */
    private class Remains(private val counts: IntArray) {

        fun n(rank: Int): Int = if (rank in counts.indices) counts[rank] else 0

        /** 外面是否还有能压过 [c] 的牌型（炸弹/王炸也算）。 */
        fun canBeat(c: CardCombo): Boolean {
            if (c.type == DoudizhuCardType.ROCKET) return false
            // 外面还有王炸：除王炸外的任何牌型都可能被炸
            if (n(DoudizhuCard.RANK_SMALL_JOKER) > 0 && n(DoudizhuCard.RANK_BIG_JOKER) > 0) return true
            // 外面还有炸弹：非炸弹牌型都可能被炸
            if (c.type != DoudizhuCardType.BOMB && (3..DoudizhuCard.RANK_TWO).any { n(it) == 4 }) return true
            return when (c.type) {
                DoudizhuCardType.SINGLE ->
                    (c.mainRank + 1..DoudizhuCard.RANK_BIG_JOKER).any { n(it) >= 1 }
                DoudizhuCardType.PAIR ->
                    (c.mainRank + 1..DoudizhuCard.RANK_TWO).any { n(it) >= 2 }
                DoudizhuCardType.TRIPLE,
                DoudizhuCardType.TRIPLE_ONE,
                DoudizhuCardType.TRIPLE_PAIR ->
                    (c.mainRank + 1..DoudizhuCard.RANK_TWO).any { n(it) >= 3 }
                DoudizhuCardType.BOMB,
                DoudizhuCardType.FOUR_TWO ->
                    (c.mainRank + 1..DoudizhuCard.RANK_TWO).any { n(it) == 4 }
                DoudizhuCardType.STRAIGHT -> runAfter(1, c.length, c.mainRank)
                DoudizhuCardType.DOUBLE_STRAIGHT -> runAfter(2, c.length / 2, c.mainRank)
                DoudizhuCardType.AIRPLANE -> runAfter(3, c.length / 3, c.mainRank)
                DoudizhuCardType.AIRPLANE_SINGLE -> runAfter(3, c.length / 4, c.mainRank)
                DoudizhuCardType.AIRPLANE_PAIR -> runAfter(3, c.length / 5, c.mainRank)
                DoudizhuCardType.ROCKET -> false
            }
        }

        /** 3..A 里有没有一段长度 [len]、每点至少 [need] 张、且最大点数高过 [above] 的连续段。 */
        private fun runAfter(need: Int, len: Int, above: Int): Boolean {
            if (len < 2) return false
            for (start in DoudizhuCard.STRAIGHT_MIN..(DoudizhuCard.STRAIGHT_MAX - len + 1)) {
                val top = start + len - 1
                if (top <= above) continue
                if ((start..top).all { n(it) >= need }) return true
            }
            return false
        }
    }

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
        planCache.clear()
        val hand = handOf(state)
        if (hand.isEmpty()) return Move("pass", JsonObject(emptyMap()))

        val ctx = ctxOf(state, hand)
        val table = state["tableCards"]
        val freeLead = table == null || table is JsonNull
        // 带牌一律从小往大带：带牌是顺手扔掉的废牌，先扔小的能把大的留到最后。
        val combos = enumerateCombos(hand)
        // 出牌阶段手牌非空时枚举绝不会空（每张牌本身就是一个合法单张），
        // 但仍留着兜底：与其因为一个空集合崩掉整局，不如出一张最小的单牌。
        if (combos.isEmpty()) return playMove(CardCombo(DoudizhuCardType.SINGLE, hand[0].rank, listOf(hand[0])))

        if (freeLead) return chooseLead(hand, combos, ctx, state)

        val tableCombo = comboFromLabels(table.jsonArray)
            ?: return Move("pass", JsonObject(emptyMap())) // 桌面牌无法解析 → 保守不出
        val beatable = combos.filter { DoudizhuCompare.canBeat(it, tableCombo) }
        return chooseBeat(hand, beatable, ctx, tableCombo, state)
    }

    /** 自由首引：能一手走完就走完，其次喂队友，最后按「剩余手数 + 控制牌代价」挑最优。 */
    private fun chooseLead(
        hand: List<DoudizhuCard>,
        combos: List<CardCombo>,
        ctx: Ctx,
        state: JsonObject,
    ): Move {
        // 一手出完 = 直接赢。必须先于喂牌判断：手里恰好是一手牌时还要去喂队友，
        // 等于把稳赢的一局拖成看队友脸色。
        combos.firstOrNull { it.length == hand.size }?.let { return playMove(it) }

        // 农民喂队友：队友只剩一手牌时，主动出一张他压得住的低牌送他走。
        // 放在普通评分之前 —— 常规评分只懂「自己怎么快」，不懂「怎么让队友先走」。
        feedPartner(combos, ctx)?.let { return playMove(it) }

        solverPick(hand, combos, ctx, state, null)?.let { return it }

        val best = pickBest(combos) { c -> leadCost(c, hand, ctx) }
        return playMove(best)
    }

    /**
     * 压牌。四条优先级：
     * 1. 能一手走完就直接走完（两农民共享胜负，这不叫压队友，叫赢）；
     * 2. 桌面是队友出的 → 默认让队友继续领牌，只有「接过来自己就能收尾」时接手；
     * 3. 困难模式残局 → 交给 [DdzSolver] 精确求解，直接出必胜的那一手；
     * 4. 其余按「剩余手数 + 控制牌代价 + 压得越省越好」挑。
     */
    private fun chooseBeat(
        hand: List<DoudizhuCard>,
        beatable: List<CardCombo>,
        ctx: Ctx,
        tableCombo: CardCombo,
        state: JsonObject,
    ): Move {
        if (beatable.isEmpty()) return Move("pass", JsonObject(emptyMap()))

        // 一手出完 = 直接赢，任何配合都该让位
        beatable.firstOrNull { it.length == hand.size }?.let { return playMove(it) }

        // 队友的牌权一般让给他；只有接过来自己就能收尾时才值得抢（见 [takeOverFromPartner]）
        if (ctx.tableIsPartner) {
            val takeOver = takeOverFromPartner(hand, beatable, tableCombo, ctx)
                ?: return Move("pass", JsonObject(emptyMap()))
            return playMove(takeOver)
        }

        solverPick(hand, beatable, ctx, state, tableCombo)?.let { return it }

        val best = pickBest(beatable) { c -> beatCost(c, hand, ctx, tableCombo) }
        return playMove(best)
    }

    /**
     * 队友领牌时该不该接过来。
     *
     * 默认**不接**：拆自己的牌去压队友，只会让两人一起变薄。所以这里的门槛
     * 是「白捡」—— 只有当压这一手既不拆散自己的牌、又不消耗控制牌时，才顺手接：
     *
     * 1. **队友这手要丢**：地主压得住。困难模式下看得到地主手牌就精确判断，
     *    常规模式用上界式的 [Remains] 估。队友能保住牌权时接手纯属白亏。
     * 2. **压完不比现在更散**：`planPlays(压完之后) < planPlays(现在)`。手里那几张
     *    牌本来就打算这么出，队友先出了同样的牌型，顺手接过来等于把自己要打的
     *    一手提前打掉，手数真的少了一手 —— 这不是抢牌权，是省一手。
     * 3. **不拿大牌换**：主牌点数不超过 K。用 A/2/王去接队友的牌，等于把控制牌
     *    廉价卖掉，残局就没得打了。
     *
     * 三条同时成立才接手，取代价最小的那一手。返回 null = 照旧让给队友。
     *
     * 为什么必须有这条路：门板位的农民在出牌顺序上排在地主下家之后，只要队友
     * 一直握着牌权，它就会永远看到「桌面是队友的牌」而一路 pass —— 手里 17 张牌
     * 一张也打不出去。旧版把「让给队友」写成无条件 return，两个 AI 农民对局时
     * 就是一个人从头领到尾、另一个人全程观战。实测（2000 局头对头）这条规则
     * 把胜率从 51.4% 提到 54.1%，同时把「队友领牌时的出手率」从 0.15% 提到
     * 两位数 —— 既不亏牌，也不再站着看。
     */
    private fun takeOverFromPartner(
        hand: List<DoudizhuCard>,
        beatable: List<CardCombo>,
        tableCombo: CardCombo,
        ctx: Ctx,
    ): CardCombo? {
        // 队友这手保不保得住：农民视角 oppViews 里只有地主这一家
        val landlordCanBeat = ctx.oppViews.firstOrNull()?.canBeat(tableCombo)
            ?: ctx.remain.canBeat(tableCombo)
        if (!landlordCanBeat) return null

        val before = planPlays(hand)
        return beatable
            .filter { c ->
                c.mainRank <= 12 && planPlays(removeCards(hand, c)) < before
            }
            .minByOrNull { c -> beatCost(c, hand, ctx, tableCombo) }
    }

    /**
     * 困难模式残局精确求解：返回「一定能赢」的那一手；返回 null 表示
     * 不适合求解（常规模式 / 手牌还太多 / 超时间预算）或**没有必胜手**，交给启发式。
     *
     * 只在困难模式生效 —— 常规模式看不到对手手牌，求解器拿不到真实局面。
     *
     * 没有必胜手时**不做任何改动**（不强行挑「输得慢」的那手）：实测把无解局也
     * 强行交给搜索，会因为丢弃启发式的细粒度偏好而变弱。求解器的职责很窄：
     * 抓出那些「一眼看不出、但确实能赢」的手。
     */
    private fun solverPick(
        hand: List<DoudizhuCard>,
        combos: List<CardCombo>,
        ctx: Ctx,
        state: JsonObject,
        tableCombo: CardCombo?,
    ): Move? {
        // 求解器需要三家的**完整**局面：自己 + 对手 + 农民队友。
        // 少任何一家都算不完整，宁可交给启发式，也不拿残缺信息假装精确。
        if (ctx.opponentsHands.isEmpty()) return null
        val hands = LinkedHashMap<String, List<DoudizhuCard>>()
        hands[ctx.seat] = hand
        hands.putAll(ctx.opponentsHands)
        ctx.partnerSeat?.let { hands[it] = ctx.partnerHand }
        if (hands.size != ctx.order.size) return null
        if (!DdzSolver.applicable(hands)) return null

        val pos = DdzSolver.Pos(
            hands = hands,
            landlord = ctx.landlordSeat ?: return null,
            order = ctx.order,
            turn = ctx.seat,
            table = tableCombo?.cards,
            tableOwner = state.str("tableOwner"),
        )
        // 所有候选共用一份预算：逐个候选各吃一份，一局的总耗时会按候选数放大
        val deadline = System.currentTimeMillis() + DdzSolver.BUDGET_MS
        for (combo in combos) {
            if (DdzSolver.evaluateUntil(pos, ctx.seat, combo.cards, deadline) == true) return playMove(combo)
        }
        // 压牌时「过」也是一种选择，且常常是唯一能赢的那一种（把牌权留给队友）
        if (tableCombo != null && DdzSolver.evaluateUntil(pos, ctx.seat, emptyList(), deadline) == true) {
            return Move("pass", JsonObject(emptyMap()))
        }
        return null
    }

    /** 这一手是不是绝张（外面已经没有能压它的牌）。 */
    private fun unbeatable(combo: CardCombo, ctx: Ctx): Boolean {
        if (combo.type == DoudizhuCardType.ROCKET) return true
        if (ctx.oppViews.isNotEmpty()) return ctx.oppViews.all { it.cheapestBeater(combo) == null }
        return !ctx.remain.canBeat(combo)
    }

    // ===== 农民配合：喂队友 =====

    /**
     * 队友只剩一手牌时，出一张**比他那手小**的最低牌，让他压过来直接走完。
     *
     * 只看得出「他这手是什么型」的情形才喂：1 张 = 单牌，2 张同点 = 对子。
     * 其余（三张以内不成对、或者他还有很多牌）不冒险 —— 盲目出小牌只是给地主送牌权。
     * 喂牌只用 2 以下的散牌，绝不为喂队友花掉控制牌。
     *
     * 出牌顺序上地主夹在我和队友中间时，除非地主肯定压不住这手喂牌，否则不喂：
     * 那等于把牌权双手奉给地主。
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
        val feed = combos
            .filter { it.type == target && it.mainRank < mateRank && it.mainRank < DoudizhuCard.RANK_TWO }
            .minByOrNull { it.mainRank }
            ?: return null
        if (!feedReachesPartner(ctx, feed)) return null
        return feed
    }

    /**
     * 喂的这一手能不能安全落到队友手里（地主没机会截胡）。
     *
     * 只有「地主恰好夹在我和队友中间、且**确知**他压得住这手」时才拦（K-7 的反面）。
     * 常规模式看不到地主手牌，此时一律放行 —— 保持旧行为：
     * 拿「外面还有没有更大的牌」去拦太糙（队友自己的牌也算在里面），
     * 会把本来能赢的喂牌全误杀掉。
     */
    private fun feedReachesPartner(ctx: Ctx, feed: CardCombo): Boolean {
        val order = ctx.order
        val me = order.indexOf(ctx.seat)
        val mate = ctx.partnerSeat?.let { order.indexOf(it) } ?: -1
        val landlord = ctx.landlordSeat?.let { order.indexOf(it) } ?: -1
        // 顺序未知（老 state / 测试）→ 保持旧行为：直接喂
        if (order.isEmpty() || me < 0 || mate < 0 || landlord < 0) return true
        // 队友就在我下家：牌权直接落到他手上，地主插不进来
        if ((me + 1) % order.size == mate) return true
        // 常规模式看不穿地主手牌 → 不拿模糊信息否掉喂牌
        val view = ctx.oppViews.firstOrNull { it.seat == ctx.landlordSeat } ?: return true
        return !view.canBeat(feed)
    }

    // ===== 评估：还要几手才能走完 =====

    /** 手牌分解结果缓存（按点数签名），一次决策内复用。 */
    private val planCache = HashMap<String, List<CardCombo>>()

    /**
     * 估算一手牌需要打几次才能出完（「手数」）。手数越少越接近赢。
     *
     * 见 [decompose]：它就是把手牌真的拆成一串合法牌型，长度即手数。
     *
     * 这是**估值**不是判据：结果只用于候选排序，任何候选的合法性仍然只由
     * [DoudizhuRule.identify] / [DoudizhuCompare.canBeat] 与引擎的 rejectPlay 决定。
     */
    internal fun planPlays(hand: List<DoudizhuCard>): Int = decompose(hand).size

    /**
     * 把手牌贪心拆成一串**合法**牌型（每个都过 [DoudizhuRule.identify] 自检）。
     *
     * 王炸与炸弹永远先摘（它们是牌权的来源，拆开并不省手数），剩下的三种长牌
     * （顺子 / 连对 / 飞机）**先后顺序全试一遍**，取手数最少的那份：
     * 单一顺序只在自己那类牌型上最优 —— 比如 333444555 先抽连对会剩三张单牌
     * （4 手），先抽飞机则一整手走完（1 手）。光这一条就差三手牌。
     *
     * 比「只数个数」多出来的价值：残局能看出**最后那一手具体是什么**
     * （是不是绝张），这才谈得上叫杀。
     */
    internal fun decompose(hand: List<DoudizhuCard>): List<CardCombo> {
        if (hand.isEmpty()) return emptyList()
        val key = hand.map { it.rank }.sorted().joinToString(",")
        planCache[key]?.let { return it }
        if (planCache.size > 4096) planCache.clear()

        var best: List<CardCombo>? = null
        for (blocks in BLOCK_ORDERS) {
            val plan = greedyPlan(hand, blocks)
            val cur = best
            if (cur == null || plan.size < cur.size) best = plan
        }
        val result = best ?: emptyList()
        planCache[key] = result
        return result
    }

    /**
     * 按给定的「长牌抽取顺序」[blocks] 做一次贪心分解（0=顺子、1=连对、2=飞机）。
     *
     * 每个候选牌型都经 [DoudizhuRule.identify] 自检，识别不了就退回单张 —— 宁可多算一手，
     * 也绝不把非法牌型当成一手。三张带单/带对不额外占手数（带牌顺手走掉）。
     */
    private fun greedyPlan(hand: List<DoudizhuCard>, blocks: IntArray): List<CardCombo> {
        val c = IntArray(18)
        hand.forEach { if (it.rank in 3..17) c[it.rank]++ }
        // 每个点数的牌堆，按 rank 取牌（花色不参与判定，随便取）
        val pool = HashMap<Int, ArrayDeque<DoudizhuCard>>()
        hand.forEach { pool.getOrPut(it.rank) { ArrayDeque() }.addLast(it) }

        fun take(rank: Int, n: Int): List<DoudizhuCard> {
            val q = pool[rank] ?: return emptyList()
            val out = ArrayList<DoudizhuCard>(n)
            repeat(n) { if (q.isNotEmpty()) out.add(q.removeFirst()) }
            return out
        }

        val out = ArrayList<CardCombo>(8)
        fun emit(cards: List<DoudizhuCard>) {
            if (cards.isEmpty()) return
            val combo = DoudizhuRule.identify(cards)
            if (combo != null) out.add(combo)
            // 理论上不会走到这里；万一规则识别不了，退回单张，至少不丢牌。
            else cards.forEach { out.add(CardCombo(DoudizhuCardType.SINGLE, it.rank, listOf(it))) }
        }

        // 王炸
        if (c[DoudizhuCard.RANK_SMALL_JOKER] > 0 && c[DoudizhuCard.RANK_BIG_JOKER] > 0) {
            c[DoudizhuCard.RANK_SMALL_JOKER]--
            c[DoudizhuCard.RANK_BIG_JOKER]--
            emit(
                take(DoudizhuCard.RANK_SMALL_JOKER, 1) +
                    take(DoudizhuCard.RANK_BIG_JOKER, 1)
            )
        }
        // 炸弹（3..2 四张同点）
        for (r in 3..DoudizhuCard.RANK_TWO) {
            if (c[r] == 4) {
                c[r] = 0
                emit(take(r, 4))
            }
        }
        // 长牌：按 blocks 给的顺序依次抽到抽不动为止
        for (b in blocks) {
            val (need, minLen) = when (b) {
                1 -> 2 to 3   // 连对
                2 -> 3 to 2   // 飞机
                else -> 1 to 5 // 顺子
            }
            while (true) {
                val run = longestRun(c, need = need, minLen = minLen) ?: break
                val cards = ArrayList<DoudizhuCard>()
                for (r in run.first until run.first + run.second) {
                    c[r] -= need
                    cards += take(r, need)
                }
                emit(cards)
            }
        }

        // 三张 / 对子 / 单张
        val triples = ArrayList<Int>()
        for (r in 3..17) if (c[r] >= 3) {
            c[r] -= 3
            triples.add(r)
        }
        val pairs = ArrayList<Int>()
        for (r in 3..17) if (c[r] >= 2) {
            c[r] -= 2
            pairs.add(r)
        }
        val singles = ArrayList<Int>()
        for (r in 3..17) repeat(c[r]) { singles.add(r) }

        // 三带一 / 三带二：带牌不额外占一手（先带单，再带对，与老版手数口径一致）
        var si = 0
        var pi = 0
        for (t in triples) {
            val body = take(t, 3)
            when {
                si < singles.size -> emit(body + take(singles[si++], 1))
                pi < pairs.size -> emit(body + take(pairs[pi++], 2))
                else -> emit(body)
            }
        }
        while (pi < pairs.size) emit(take(pairs[pi++], 2))
        while (si < singles.size) emit(take(singles[si++], 1))
        return out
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

    /**
     * 残局奖励：剩下的牌**一手就能走完**时，越是「谁都拦不住」越该留着摆尾。
     *
     * 这正是「叫杀」的核心 —— 手里还剩两手时，先把会被压的那一手卖掉，
     * 把绝张留到最后；只按手数平铺打分的话，这两种顺序看起来一样好。
     *
     * 反过来，如果**卖不掉**（剩下这几张本身就压不住外面）：留到最后也只是
     * 换个人先出，不构成叫杀，此时只给一点点「少留一张」的偏好，不能和真绝张同价，
     * 否则 AI 会为了一个假绝张去拆掉本来能赢的牌型。
     */
    private fun finishingBonus(remaining: List<DoudizhuCard>, ctx: Ctx): Double {
        val plan = decompose(remaining)
        if (plan.size != 1) return 0.0
        return if (unbeatable(plan[0], ctx)) -45.0 else -8.0
    }

    /** 压牌代价：剩余手数为主，控制牌次之，压得越省越好。 */
    private fun beatCost(combo: CardCombo, hand: List<DoudizhuCard>, ctx: Ctx, tableCombo: CardCombo): Double {
        val remaining = removeCards(hand, combo)
        if (remaining.isEmpty()) return WIN
        var s = planPlays(remaining) * 10.0
        s += finishingBonus(remaining, ctx)
        val control = controlCost(combo, remaining)
        // 对手快走完了：这时候抢回牌权比省牌重要，控制牌代价打折
        s += if (ctx.threatCount in 1..2) control * 3.0 else control * 9.0
        s += combo.mainRank * 0.4
        s += doorBoardTopCost(combo, ctx, tableCombo)
        // 困难模式：压完正好让对手把牌出完 = 直接送掉这一局
        if (ctx.oppViews.any { it.goesOutBy(combo) }) s += 1000.0
        return s
    }

    /** 领牌代价：剩余手数为主；点数越高越该留到最后，别拿大牌去趟路。 */
    private fun leadCost(combo: CardCombo, hand: List<DoudizhuCard>, ctx: Ctx): Double {
        val remaining = removeCards(hand, combo)
        if (remaining.isEmpty()) return WIN
        var s = planPlays(remaining) * 10.0
        s += finishingBonus(remaining, ctx)
        s += controlCost(combo, remaining) * 9.0
        s += combo.mainRank * 0.5
        // 对手只剩 1 张时领单张等于递刀；只剩 2 张时领对子同理 —— 除非这一手是绝张
        if (ctx.threatCount == 1 && combo.length == 1 && !unbeatable(combo, ctx)) s += 60.0
        if (ctx.threatCount == 2 && combo.length <= 2 && !unbeatable(combo, ctx)) s += 30.0
        // 门板顶牌：地主还有余力时，领单要顶到 J/Q/K，抢单牌的先后手
        if (ctx.isDoorBoard && combo.type == DoudizhuCardType.SINGLE &&
            ctx.landlordCount >= 5 && planPlays(hand) >= 4 && combo.mainRank in 3..DoudizhuCard.RANK_A
        ) {
            s += if (combo.mainRank >= DoudizhuCard.RANK_J) -10.0 else 6.0
        }
        s += singleFirstCost(combo, hand, ctx)
        // 队友快走完：宁可领小牌，把大牌留给最后拼牌权
        if (!ctx.isLandlord && ctx.partnerCount in 1..2) s += combo.mainRank * 0.5
        // 困难模式：领出去正好被对手一手走完 = 送局
        if (ctx.oppViews.any { it.goesOutBy(combo) }) s += 1000.0
        return s
    }

    /**
     * 单牌先行：手牌还多、散单又不止一张时，先把散单打掉，别惦记对子和三带。
     *
     * 散单在残局是最难处理的牌型 —— 队友想出牌送你都送不过来，地主一压就死。
     * 对子、三带在手里还能「等着配」，散单只会越拖越死。所以：
     *
     * - 手里有 **≥2 个散单**（点数 < 2，2 和王算控制牌不算负担）且还有 ≥7 张牌时，
     *   领单牌优先，领别的（对子 / 三带 / 顺子）加一点惩罚；
     * - 但**保留最大那张**：散单里点数最高的那张要留着，先出小散单；
     * - 手里有**三张**就不管：那时候散单是「三带一」的免费带牌，先出掉反而亏。
     *
     * 只在农民身上生效：地主的目标是尽快甩完牌，散单可以直接跟着对子带出去；
     * 农民才需要「把牌理顺，好接队友的喂牌」。这也是 experience.txt 里
     * 「地主的下家不要跑得快」那一段的原意。
     *
     * 实测（各 1600 局，基准 50.0%）：这条单独 50.0%、和无三张的收紧合起来 50.2%
     * —— 在 AI 对局里是**中性**的：AI 本来就不会「一直惦记对子把自己拖死」，
     * 但也没坏处。保留它是为了让出牌节奏更像人，而不是为了赢率。
     */
    private fun singleFirstCost(combo: CardCombo, hand: List<DoudizhuCard>, ctx: Ctx): Double {
        if (ctx.isLandlord) return 0.0
        if (hand.size < 7) return 0.0 // 残局不再谈「局势不明」；7 张起才谈「先把单张理顺」
        if (ctx.partnerCount in 1..2) return 0.0 // 队友报单，优先喂牌
        val singles = hand.groupBy { it.rank }
            .filter { (rank, cards) -> cards.size == 1 && rank < DoudizhuCard.RANK_TWO }
            .keys
        if (singles.size < 2) return 0.0
        // 手里有三张时散单是「三带一」的免费带牌，先出散单反而亏
        // （实测：不排除三张时这条从 0 掉到 −0.5%）
        val hasTriple = hand.groupBy { it.rank }.any { it.value.size >= 3 && it.key < DoudizhuCard.RANK_TWO }
        if (hasTriple) return 0.0
        if (combo.type != DoudizhuCardType.SINGLE) return 3.0
        // 散单里最大的那张留着，先出小的
        return if (combo.mainRank == singles.max()) 0.0 else -2.0
    }

    /**
     * 门板抗牌：地主出单，门板要用**中高张**顶住，把地主的中间张（J/K 这一档）扣死。
     *
     * experience.txt 的例子：地主剩双王 5 J K，门板 KKQQJ —— 用 K 抗 5 而不是用 J，
     * 地主后面 J 就再也过不去了。反过来用最小的能压住的牌去抗，等于给地主让路。
     *
     * 系数是踩出来的：[beatCost] 里本来有 `+mainRank * 0.4`（「大牌压得越早越亏」），
     * 这一项的作用正好相反，**系数必须大于 0.4 才有净效果** —— 最初写成同样的 0.4
     * 时两项精确抵消，整条规则等于空操作（基准里 17925 次决策只改了 16 次，
     * 全是浮点误差）。取 1.2 后净效果是 `-mainRank * 0.8`。
     *
     * 实测（1000 局，基准 50.0%）：系数 1.2 → 50.1%，2.5 → 49.8%，4.0 → 50.3%。
     * 都在噪声内，取 1.2 这个最小的有效值。
     */
    private fun doorBoardTopCost(combo: CardCombo, ctx: Ctx, tableCombo: CardCombo): Double {
        if (!ctx.isDoorBoard) return 0.0
        if (ctx.landlordCount < 5) return 0.0
        if (tableCombo.type != DoudizhuCardType.SINGLE || combo.type != DoudizhuCardType.SINGLE) return 0.0
        if (ctx.tableOwner != ctx.landlordSeat) return 0.0
        if (combo.mainRank > DoudizhuCard.RANK_A) return 0.0
        // 顶到 J 以上才有意义；J/K/Q 越高越能扣住地主的中张
        return if (combo.mainRank >= DoudizhuCard.RANK_J) -combo.mainRank * 1.2 else 0.0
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
     *
     * 带牌一律从**小**往大带：带牌是「顺手扔掉的废牌」，先扔小的能给手里留下
     * 更大的单张与对子。早期版本按「农民留最小单送队友」的思路反过来带大牌，
     * 实测对胜率是负贡献（600 局 −1.0~−1.6 个百分点），已删。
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
            for (side in ranks.filter { it != t }) {
                add(three + groups[side]!![0])
                if (groups[side]!!.size >= 2 && side < DoudizhuCard.RANK_SMALL_JOKER) {
                    add(three + groups[side]!!.take(2))
                }
            }
        }
        // 四带二
        for (q in ranks.filter { groups[it]!!.size == 4 }) {
            val side = ranks.filter { it != q }
                .flatMap { groups[it]!!.take(2) }.take(2)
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
        val costs = DoubleArray(items.size) { cost(items[it]) }
        var best = 0
        for (i in 1 until items.size) if (costs[i] < costs[best]) best = i
        val pool = items.indices.filter { costs[it] == costs[best] }
        return items[pool[random.nextInt(pool.size)]]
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
    private fun ctxOf(state: JsonObject, hand: List<DoudizhuCard>): Ctx {
        val seat = state.str("seat") ?: ""
        val landlordSeat = state.str("landlordSeat")
        val counts = (state["handCounts"] as? JsonObject)?.entries?.associate { (k, v) ->
            k to (v.jsonPrimitive.intOrNull ?: 0)
        } ?: emptyMap()
        val order = (state["turnOrder"] as? JsonArray)
            ?.mapNotNull { it.jsonPrimitive.contentOrNull } ?: emptyList()
        val isLandlord = landlordSeat != null && seat == landlordSeat
        // 未定地主（叫分阶段）没有阵营可言：此时 partner/threat 全部留空
        val partnerSeat = if (isLandlord || landlordSeat == null || seat.isEmpty()) null
        else counts.keys.firstOrNull { it != seat && it != landlordSeat }
        val opponents = when {
            isLandlord -> counts.keys.filter { it != seat }
            landlordSeat != null -> listOf(landlordSeat)
            else -> emptyList()
        }
        val threatSeat = opponents.minByOrNull { counts[it] ?: Int.MAX_VALUE }
        val opponentsHands = opponentHandsOf(state, seat, isLandlord, landlordSeat)
        val oppViews = opponentsHands.entries.map { (who, cards) ->
            OppView(who, cards.size, enumerateCombos(cards))
        }
        // 门板 = 出牌顺序上紧挨在地主前面那家，地主出完牌他最后表态
        val landlordIdx = order.indexOf(landlordSeat)
        val isDoorBoard = !isLandlord && landlordIdx >= 0 && order.isNotEmpty() &&
            order[(landlordIdx - 1 + order.size) % order.size] == seat
        return Ctx(
            seat = seat,
            isLandlord = isLandlord,
            landlordSeat = landlordSeat,
            partnerSeat = partnerSeat,
            partnerCount = partnerSeat?.let { counts[it] } ?: -1,
            partnerHand = partnerHandOf(state),
            threatCount = opponents.mapNotNull { counts[it] }.minOrNull() ?: Int.MAX_VALUE,
            threatSeat = threatSeat,
            tableIsPartner = partnerSeat != null && state.str("tableOwner") == partnerSeat,
            tableOwner = state.str("tableOwner"),
            opponentsHands = opponentsHands,
            oppViews = oppViews,
            remain = remainOf(state, hand),
            order = order,
            isDoorBoard = isDoorBoard,
            landlordCount = landlordSeat?.let { counts[it] } ?: -1,
        )
    }

    /** 外面还剩什么：整副牌 - 我的牌 - 已出牌。 */
    private fun remainOf(state: JsonObject, hand: List<DoudizhuCard>): Remains {
        val counts = IntArray(18)
        for (r in 3..DoudizhuCard.RANK_TWO) counts[r] = 4
        counts[DoudizhuCard.RANK_SMALL_JOKER] = 1
        counts[DoudizhuCard.RANK_BIG_JOKER] = 1
        hand.forEach { if (it.rank in counts.indices) counts[it.rank] = maxOf(0, counts[it.rank] - 1) }
        // playedCounts 是引擎下发的已出牌点数统计（公开信息）
        (state["playedCounts"] as? JsonObject)?.entries?.forEach { (k, v) ->
            val rank = k.toIntOrNull() ?: return@forEach
            val n = v.jsonPrimitive.intOrNull ?: return@forEach
            if (rank in counts.indices) counts[rank] = maxOf(0, counts[rank] - n)
        }
        return Remains(counts)
    }

    /** 只读 state 里的本人手牌，构造全新对象，不碰引擎内部 hands。 */
    private fun handOf(state: JsonObject): List<DoudizhuCard> = cardsOf(state["hand"])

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

        /**
         * 长牌抽取顺序的全排列（顺子 / 连对 / 飞机 → 0/1/2）。
         *
         * 三种牌型会互相抢牌（333444555 既能拆成三连对也能当飞机），
         * 只试一种顺序必然在其中一类上吃亏，所以六种都试、取手数最少的。
         * 六次贪心对 20 张以内的手牌是微秒级，且结果按点数签名缓存。
         */
        val BLOCK_ORDERS: List<IntArray> = listOf(
            intArrayOf(0, 1, 2),
            intArrayOf(0, 2, 1),
            intArrayOf(1, 0, 2),
            intArrayOf(1, 2, 0),
            intArrayOf(2, 0, 1),
            intArrayOf(2, 1, 0),
        )
    }
}
