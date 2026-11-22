package localserver.module

/**
 * 斗地主连续牌型识别（T5 规则引擎）。
 *
 * 规则依据：docs/doudizhu-rules-evidence.md R-22/R-23/R-24/R-25/R-31，
 * docs/doudizhu-scope-ac.md §2 D-10（不设人为封顶，上界由 3~A 物理牌序自然界定）。
 *
 * 连续段只取 rank 3..14（3..A），2 与双王不参与（[DoudizhuCard.STRAIGHT_MAX] = 14）。
 */
internal object DoudizhuSequence {

    /** 一段连续点数：从 min 到 max 每个点数恰出现 [perRank] 次。 */
    private fun contiguousRun(
        counts: Map<Int, Int>,
        perRank: Int,
    ): List<Int>? {
        val ranks = counts.filter { (r, c) ->
            r in DoudizhuCard.STRAIGHT_MIN..DoudizhuCard.STRAIGHT_MAX && c == perRank
        }.keys.sorted()
        if (ranks.isEmpty()) return null
        // 从最小点数起找最长连续段；只允许被“缺口”截断，不允许跳过缺口的点数
        val runs = mutableListOf<List<Int>>()
        var cur = mutableListOf(ranks[0])
        for (i in 1 until ranks.size) {
            if (ranks[i] == ranks[i - 1] + 1) cur.add(ranks[i])
            else {
                runs.add(cur)
                cur = mutableListOf(ranks[i])
            }
        }
        runs.add(cur)
        return runs.maxByOrNull { it.size }
    }

    fun identifySequence(cards: List<DoudizhuCard>): CardCombo? {
        if (cards.isEmpty()) return null
        val counts = cards.groupBy { it.rank }.mapValues { it.value.size }
        val n = cards.size

        // 单顺 R-22：≥5 张连续单牌，每点数 1 张
        val singleRun = contiguousRun(counts, 1)
        if (singleRun != null && singleRun.size >= 5 &&
            singleRun.size == counts.size && n == singleRun.size
        ) {
            return CardCombo(
                DoudizhuCardType.STRAIGHT, singleRun.maxOrNull()!!, cards,
            )
        }

        // 连对 R-23：≥3 对连续对牌，每点数 2 张
        val pairRun = contiguousRun(counts, 2)
        if (pairRun != null && pairRun.size >= 3 &&
            pairRun.size == counts.size && n == pairRun.size * 2
        ) {
            return CardCombo(
                DoudizhuCardType.DOUBLE_STRAIGHT, pairRun.maxOrNull()!!, cards,
            )
        }

        // 飞机 R-24：≥2 组连续三张（纯三顺），无带牌
        val tripleRun = contiguousRun(counts, 3)
        if (tripleRun != null && tripleRun.size >= 2 &&
            tripleRun.size == counts.size && n == tripleRun.size * 3
        ) {
            return CardCombo(DoudizhuCardType.AIRPLANE, tripleRun.maxOrNull()!!, cards)
        }

        // 飞机带翅膀 R-25：三顺 + 等量单牌或等量对牌。
        // 主体必须是**恰好一组**连续三张段，且段内每个点数恰 3 张；带牌点数不得与主体相同。
        if (tripleRun != null && tripleRun.size >= 2) {
            val mainRanks = tripleRun.toSet()
            val side = cards.filter { it.rank !in mainRanks }
            val k = tripleRun.size
            // 带单：每张带牌各占一个点数（王只能单带，R-31），且不与主体同点数——已由 filter 保证
            if (side.size == k) {
                return CardCombo(
                    DoudizhuCardType.AIRPLANE_SINGLE, tripleRun.maxOrNull()!!, cards,
                )
            }
            // 带对：每个带牌点数恰 2 张且非王（王不能成对作带，R-31）
            if (side.size == k * 2) {
                val sideCounts = side.groupBy { it.rank }.mapValues { it.value.size }
                if (sideCounts.size == k && sideCounts.values.all { it == 2 } &&
                    sideCounts.keys.all { it < DoudizhuCard.RANK_SMALL_JOKER }
                ) {
                    return CardCombo(
                        DoudizhuCardType.AIRPLANE_PAIR, tripleRun.maxOrNull()!!, cards,
                    )
                }
            }
        }

        return null
    }
}
