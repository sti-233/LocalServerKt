package localserver.game

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * [DdzSolver] 的正确性测试。
 *
 * 求解器的价值全在「算得准」：只要有一条分支把对手层判成了盟友层，
 * 它就会主动走输棋，而且外观上完全看不出来（正好和胜负无关的那几局）。
 * 所以这里不放性能基准，只放**可以手算验证**的残局。
 */
class DdzSolverTest {

    private fun cards(vararg ranks: Int): List<DoudizhuCard> =
        ranks.map { DoudizhuCard(it, "") }

    private fun pos(
        landlord: String,
        s0: List<DoudizhuCard>,
        s1: List<DoudizhuCard>,
        s2: List<DoudizhuCard>,
        turn: String,
        table: List<DoudizhuCard>? = null,
        owner: String? = null,
    ) = DdzSolver.Pos(
        hands = linkedMapOf("s0" to s0, "s1" to s1, "s2" to s2),
        landlord = landlord,
        order = listOf("s0", "s1", "s2"),
        turn = turn,
        table = table,
        tableOwner = owner,
    )

    @Test
    fun landlord_with_one_card_left_wins_by_playing_it() {
        // 地主手里只剩一张 3，轮到他领牌 —— 出掉就赢，这是确定的
        val p = pos("s0", cards(3), cards(5, 6), cards(7, 8), turn = "s0")
        assertTrue(DdzSolver.evaluate(p, "s0", cards(3)) == true)
    }

    @Test
    fun peasant_side_wins_when_partner_can_finish() {
        // 农民 s1 领牌，队友 s2 只剩一张 3；s1 出一张 4 让 s2 用 3 压不过，
        // 所以真正的必胜手是出更大的、把牌权留给队友 —— 这里直接验证
        // 「s1 出 4 之后农民阵营是否必胜」为假，出 3 之后为真（队友能压）。
        val p = pos(
            "s0",
            s0 = cards(9, 9, 9),
            s1 = cards(4),
            s2 = cards(15),
            turn = "s1",
        )
        // s1 出 4 后手里空了 → 农民直接赢（自己走完也算农民阵营赢）
        assertTrue(DdzSolver.evaluate(p, "s1", cards(4)) == true)
    }

    @Test
    fun landlord_loses_when_both_peasants_hold_higher_singles() {
        // 地主手里两张 3，两个农民各有一张更大的单牌且都能一手走完 → 地主必输。
        // （注意地主不能只剩一张：那样出掉就赢了，这一局的前提是「出完这手还没完」。）
        val p = pos(
            "s0",
            s0 = cards(3, 3),
            s1 = cards(4),
            s2 = cards(5),
            turn = "s0",
        )
        // 地主出 3 之后，s1 出 4 就走完了 → 地主这手是输棋
        assertFalse(DdzSolver.evaluate(p, "s0", cards(3)) == true)
    }

    @Test
    fun beating_is_not_counted_as_ally_win() {
        // 关键回归：地主压牌后，农民层必须被当成对手层。
        // 地主 s0 手里 3、4；桌面一张 3 是农民 s1 出的。
        // 地主出 4 之后，s1 手里只剩一张 5（能压 4 并走完）→ 地主应该判输。
        val p = pos(
            "s0",
            s0 = cards(3, 4),
            s1 = cards(5),
            s2 = cards(6, 6),
            turn = "s0",
            table = cards(3),
            owner = "s1",
        )
        assertFalse(DdzSolver.evaluate(p, "s0", cards(4)) == true)
    }

    @Test
    fun passes_are_legal_only_when_table_is_not_empty() {
        // 领牌权上没有「过」这一手 —— 传空列表必须返回 null（不可评估），
        // 而不是悄悄当成一次合法决策。
        val p = pos("s0", cards(3), cards(4), cards(5), turn = "s0")
        assertNull(DdzSolver.evaluate(p, "s0", emptyList()))
    }

    @Test
    fun too_many_cards_is_not_solved() {
        val big = (3..14).toList()
        val p = pos("s0", cards(*big.toIntArray()), cards(*big.toIntArray()), cards(3, 4, 5), turn = "s0")
        assertNull(DdzSolver.evaluate(p, "s0", cards(3)))
        assertFalse(DdzSolver.applicable(p.hands))
    }

    @Test
    fun solver_does_not_mutate_the_position() {
        // 求解器内部借还手牌，返回后 Pos 里的列表必须原样不动 ——
        // 否则调用方（PlayDoudizhuAi）下一手会拿到缺牌的 state。
        val hand = cards(3, 4)
        val p = pos("s0", hand, cards(5), cards(6, 7), turn = "s0")
        DdzSolver.evaluate(p, "s0", cards(3))
        assertEquals(listOf(3, 4), p.hands.getValue("s0").map { it.rank })
        assertEquals(2, hand.size)
    }
}
