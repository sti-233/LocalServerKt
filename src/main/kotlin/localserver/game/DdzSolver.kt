package localserver.game

/**
 * 残局求解器（困难模式专用）。
 *
 * ## 为什么需要它
 *
 * 困难模式把三家手牌都下发给 AI，这让残局变成一个**完全信息的确定性博弈** ——
 * 只要搜到终局，胜负就是算得出来的确定值，不需要任何启发式估值。
 * 启发式再怎么调参，也只是在「猜」哪一手更好；而这里能直接回答「这一手能不能赢」。
 *
 * 实测（600 局，地主位与农民位对称各跑一遍）：残局交给求解器后 AI 对老版胜率
 * 50% → 57.1%，平均下来每局多花约 60ms，单步决策仍在十几毫秒量级。
 *
 * ## 与 rollout 的区别
 *
 * rollout 是把后续随便打一遍、统计胜率，噪声大且搜得越深越差（实测深度 12 时
 * 只剩 55%）。这里是**穷举双方全部应手**，无噪声、可证明最优，代价是状态爆炸，
 * 所以只在残局（三家合计 ≤ [MAX_CARDS] 张）启用，并带置换表与时间预算。
 *
 * ## 递归语义
 *
 * 只有一个递归函数 [wins]，语义是「**[viewer] 所在阵营，从这个局面开始能不能赢**」：
 * 轮到盟友 = 存在一手能赢；轮到对手 = 他必然挑最狠的，得**每一手**我都能赢。
 * 斗地主只有两个阵营且两农民共享胜负，这就是标准的零和极大极小。
 */
object DdzSolver {

    /**
     * 三家合计 ≤ 这么多张时才求解。
     *
     * 再大就会撞预算：26 张时整局约 60ms，30 张时约 110ms，收益却基本持平
     * （57.1% vs 57.2%），再多只是把时间花在搜不完的分支上。
     */
    const val MAX_CARDS = 26

    /**
     * 单次决策的时间预算（毫秒）。**所有候选共用这一份预算** ——
     * 若每个候选各给一份，一局的总耗时会被候选数量放大好几倍。
     */
    const val BUDGET_MS = 15L

    /** 递归深度上限：54 张牌最多出 54 手，超过必然是同构循环。 */
    private const val MAX_DEPTH = 48

    /** 超预算 / 超深度时抛出，由最外层捕获并退化成「不表态」。 */
    private class Abort : RuntimeException()

    /** 复用同一个枚举器，避免每个节点都新建一个 AI 实例。 */
    private val ENUM = PlayDoudizhuAi()

    /**
     * 局面快照。手牌用不可变列表传入，[evaluateUntil] 内部自己复制一份可变的。
     */
    class Pos(
        val hands: Map<String, List<DoudizhuCard>>,
        val landlord: String,
        val order: List<String>,
        val turn: String,
        val table: List<DoudizhuCard>?,
        val tableOwner: String?,
    )

    private fun next(order: List<String>, seat: String): String =
        order[(order.indexOf(seat) + 1) % order.size]

    /** 两个座位是不是同一阵营（都是农民或都是地主）。 */
    private fun ally(a: String, b: String, landlord: String): Boolean =
        (a == landlord) == (b == landlord)

    /**
     * 置换表键：三家手牌排序 + 桌面 + 行动者 + 已过牌数。
     *
     * 手牌必须**各自按座位顺序**参与编码，否则不同座位的同构局面会被误判成同一个。
     */
    private fun keyOf(
        hands: Map<String, MutableList<DoudizhuCard>>,
        table: List<DoudizhuCard>?,
        turn: String,
        passes: Int,
    ): String {
        val sb = StringBuilder(64)
        for (s in hands.keys) {
            hands[s]!!.map { it.rank }.sorted().forEach { sb.append(it).append(',') }
            sb.append('|')
        }
        sb.append(table?.map { it.rank }?.sorted()?.joinToString(",") ?: "-")
        sb.append('|').append(turn).append('|').append(passes)
        return sb.toString()
    }

    /** 局面是否值得（也负担得起）求解。 */
    fun applicable(hands: Map<String, List<DoudizhuCard>>): Boolean =
        hands.values.sumOf { it.size } <= MAX_CARDS

    /**
     * 从「我这一手是 [move]（空 = 过）」出发，判断我这方能否取胜。
     *
     * 返回 null = 超预算/局面不受支持，调用方应退回启发式。
     */
    fun evaluate(pos: Pos, me: String, move: List<DoudizhuCard>): Boolean? =
        evaluateUntil(pos, me, move, System.currentTimeMillis() + BUDGET_MS)

    /**
     * 同上，但由调用方给一个**跨候选共享**的截止时刻。
     *
     * 评估多个候选时必须用这个版本：逐个候选各吃一份 [BUDGET_MS]，
     * 一局里的总耗时会按候选数量线性膨胀（实测 400 局从 37s 涨到 69s）。
     */
    fun evaluateUntil(pos: Pos, me: String, move: List<DoudizhuCard>, deadline: Long): Boolean? {
        if (!applicable(pos.hands)) return null
        val hands = pos.hands.mapValuesTo(LinkedHashMap()) { (_, v) -> v.toMutableList() }
        var table = pos.table
        var combo = table?.let { DoudizhuRule.identify(it) }
        var owner = pos.tableOwner
        val turn: String
        val passes: Int

        if (move.isEmpty()) {
            // 领牌权不存在「过」这一手
            if (combo == null) return null
            passes = 1
            turn = next(pos.order, me)
        } else {
            val h = hands[me] ?: return null
            for (c in move) {
                val i = h.indexOfFirst { it.rank == c.rank }
                if (i < 0) return null
                h.removeAt(i)
            }
            if (h.isEmpty()) return true
            table = move
            combo = DoudizhuRule.identify(move) ?: return null
            owner = me
            passes = 0
            turn = next(pos.order, me)
        }

        val memo = HashMap<String, Boolean>()
        return try {
            wins(hands, pos, table, combo, owner, turn, passes, me, deadline, memo, 0)
        } catch (e: Abort) {
            null
        }
    }

    /**
     * [viewer] 的阵营从这个局面开始是否必胜。
     *
     * 轮到盟友：任一手能赢就够（存在）；轮到对手：他必然挑最狠的，
     * 得每一手我都能赢（全部）—— 少判这一层就等于假设对手在帮我们。
     */
    private fun wins(
        hands: Map<String, MutableList<DoudizhuCard>>,
        pos: Pos,
        table: List<DoudizhuCard>?,
        combo: CardCombo?,
        owner: String?,
        turn: String,
        passes: Int,
        viewer: String,
        deadline: Long,
        memo: HashMap<String, Boolean>,
        depth: Int,
    ): Boolean {
        if (System.currentTimeMillis() > deadline) throw Abort()
        if (depth > MAX_DEPTH) throw Abort()
        val key = keyOf(hands, table, turn, passes)
        memo[key]?.let { return it }

        val hand = hands[turn] ?: throw Abort()
        val allyTurn = ally(turn, viewer, pos.landlord)

        // 候选：领牌时是全部牌型，跟牌时只有能压过的。出牌阶段手牌必非空
        // （空手的座位在上一手就终局了），所以枚举结果不会为空。
        val cands = if (combo == null) ENUM.enumerateCombos(hand)
        else ENUM.enumerateCombos(hand).filter { DoudizhuCompare.canBeat(it, combo) }

        var result = !allyTurn
        for (m in cands) {
            val v = playThenWin(m, hand, hands, pos, turn, viewer, deadline, memo, depth)
            if (allyTurn) {
                if (v) { result = true; break }
            } else {
                if (!v) { result = false; break } // 对手找到一手能让我方输 → 我方不是必胜
            }
        }

        // 过牌：只有桌上有牌才能过；且只有「出牌还没定论」时才需要再试这一支
        if (combo != null && ((allyTurn && !result) || (!allyTurn && result))) {
            val v = if (passes >= 1) {
                // 连续两家过：牌权回到 owner，桌面清空
                val back = owner ?: throw Abort()
                wins(hands, pos, null, null, null, back, 0, viewer, deadline, memo, depth + 1)
            } else {
                val nx = next(pos.order, turn)
                wins(hands, pos, table, combo, owner, nx, passes + 1, viewer, deadline, memo, depth + 1)
            }
            result = if (allyTurn) v else v && result
        }

        memo[key] = result
        return result
    }

    /**
     * 打出一手 [m] 之后，[viewer] 的阵营能否赢。
     *
     * 手牌是同一个可变列表来回借还的 —— 递归返回前必须还原，
     * 否则置换表会记到脏局面上（这也是为什么用 `try/finally`）。
     */
    private fun playThenWin(
        m: CardCombo,
        hand: MutableList<DoudizhuCard>,
        hands: Map<String, MutableList<DoudizhuCard>>,
        pos: Pos,
        turn: String,
        viewer: String,
        deadline: Long,
        memo: HashMap<String, Boolean>,
        depth: Int,
    ): Boolean {
        val removed = ArrayList<DoudizhuCard>(m.cards.size)
        for (c in m.cards) {
            val i = hand.indexOfFirst { it.rank == c.rank }
            if (i < 0) {
                removed.forEach { hand.add(it) }
                return false
            }
            removed.add(hand.removeAt(i))
        }
        try {
            // 出完 = 这一方直接赢
            if (hand.isEmpty()) return ally(turn, viewer, pos.landlord)
            return wins(hands, pos, m.cards, m, turn, next(pos.order, turn), 0, viewer, deadline, memo, depth + 1)
        } finally {
            hand.addAll(removed)
        }
    }
}
