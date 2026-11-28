package localserver.game

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import localserver.game.DoudizhuCard
import localserver.game.DoudizhuCardType
import localserver.game.DoudizhuCompare
import localserver.game.DoudizhuRule

/**
 * 斗地主牌型识别与比较自测（T5 / A1）。
 *
 * 规则依据：docs/doudizhu-rules-evidence.md R-15~R-31，
 * docs/doudizhu-scope-ac.md SC-04/SC-05。
 */
class DoudizhuRuleTest {

    private fun c(rank: Int, i: Int = 0): DoudizhuCard =
        DoudizhuCard(rank, listOf("♠", "♥", "♣", "♦").getOrElse(i) { "x$i" })

    private fun cards(vararg ranks: Int): List<DoudizhuCard> =
        ranks.mapIndexed { i, r -> c(r, i) }

    @Test
    fun `single pair triple identified`() {
        assertEquals(DoudizhuCardType.SINGLE, DoudizhuRule.identify(cards(7))!!.type)
        assertEquals(DoudizhuCardType.PAIR, DoudizhuRule.identify(cards(7, 7))!!.type)
        assertEquals(DoudizhuCardType.TRIPLE, DoudizhuRule.identify(cards(7, 7, 7))!!.type)
    }

    @Test
    fun `triple one and triple pair separated`() {
        val one = DoudizhuRule.identify(cards(7, 7, 7, 9))!!
        assertEquals(DoudizhuCardType.TRIPLE_ONE, one.type)
        assertEquals(7, one.mainRank)
        val pair = DoudizhuRule.identify(cards(7, 7, 7, 9, 9))!!
        assertEquals(DoudizhuCardType.TRIPLE_PAIR, pair.type)
        assertEquals(7, pair.mainRank)
    }

    @Test
    fun `bomb rocket four-two identified`() {
        assertEquals(DoudizhuCardType.BOMB, DoudizhuRule.identify(cards(6, 6, 6, 6))!!.type)
        val rocket = DoudizhuRule.identify(listOf(c(16), c(17)))!!
        assertEquals(DoudizhuCardType.ROCKET, rocket.type)
        assertEquals(17, rocket.mainRank)
        // 四带二：4 同 + 两单（可同点），按 R-26 不是炸弹
        val fourTwo = DoudizhuRule.identify(cards(6, 6, 6, 6, 9, 9))!!
        assertEquals(DoudizhuCardType.FOUR_TWO, fourTwo.type)
        // 四带两对
        val fourTwoPairs = DoudizhuRule.identify(cards(6, 6, 6, 6, 8, 8, 9, 9))!!
        assertEquals(DoudizhuCardType.FOUR_TWO, fourTwoPairs.type)
    }

    @Test
    fun `straight double-straight airplane and wings identified`() {
        assertEquals(DoudizhuCardType.STRAIGHT, DoudizhuRule.identify(cards(3, 4, 5, 6, 7))!!.type)
        assertEquals(
            DoudizhuCardType.DOUBLE_STRAIGHT,
            DoudizhuRule.identify(cards(3, 3, 4, 4, 5, 5))!!.type,
        )
        assertEquals(
            DoudizhuCardType.AIRPLANE,
            DoudizhuRule.identify(cards(3, 3, 3, 4, 4, 4))!!.type,
        )
        assertEquals(
            DoudizhuCardType.AIRPLANE_SINGLE,
            DoudizhuRule.identify(cards(3, 3, 3, 4, 4, 4, 7, 8))!!.type,
        )
        assertEquals(
            DoudizhuCardType.AIRPLANE_PAIR,
            DoudizhuRule.identify(cards(3, 3, 3, 4, 4, 4, 7, 7, 8, 8))!!.type,
        )
    }

    @Test
    fun `straight excludes two and jokers`() {
        // 2（15）与王（16/17）不得进连续段
        assertNull(DoudizhuRule.identify(cards(11, 12, 13, 14, 15)))
        assertNull(DoudizhuRule.identify(cards(12, 13, 14, 15, 16)))
    }

    @Test
    fun `illegal combos return null`() {
        assertNull(DoudizhuRule.identify(emptyList()))
        assertNull(DoudizhuRule.identify(cards(3, 4, 5, 6))) // 顺子不足 5 张
        assertNull(DoudizhuRule.identify(cards(3, 3, 4, 4))) // 连对不足 3 对
        assertNull(DoudizhuRule.identify(cards(7, 8)))       // 非对非王的非连续牌
    }

    @Test
    fun `canBeat same type same length bigger rank`() {
        val small = DoudizhuRule.identify(cards(7))!!
        val big = DoudizhuRule.identify(cards(9))!!
        assertTrue(DoudizhuCompare.canBeat(big, small))
        assertFalse(DoudizhuCompare.canBeat(small, big))
        assertFalse(DoudizhuCompare.canBeat(big, big))
    }

    @Test
    fun `bomb and rocket beat everything`() {
        val single = DoudizhuRule.identify(cards(14))!!
        val bomb = DoudizhuRule.identify(cards(5, 5, 5, 5))!!
        val bigBomb = DoudizhuRule.identify(cards(8, 8, 8, 8))!!
        val rocket = DoudizhuRule.identify(listOf(c(16), c(17)))!!
        assertTrue(DoudizhuCompare.canBeat(bomb, single))
        assertTrue(DoudizhuCompare.canBeat(bigBomb, bomb))
        assertFalse(DoudizhuCompare.canBeat(bomb, bigBomb))
        assertTrue(DoudizhuCompare.canBeat(rocket, bigBomb))
        assertFalse(DoudizhuCompare.canBeat(bomb, rocket))
    }

    @Test
    fun `different type or length cannot beat`() {
        val pair = DoudizhuRule.identify(cards(9, 9))!!
        val single = DoudizhuRule.identify(cards(10))!!
        assertFalse(DoudizhuCompare.canBeat(single, pair))
        assertFalse(DoudizhuCompare.canBeat(pair, single))
        val straight = DoudizhuRule.identify(cards(3, 4, 5, 6, 7))!!
        val longerStraight = DoudizhuRule.identify(cards(4, 5, 6, 7, 8, 9))!!
        assertFalse(DoudizhuCompare.canBeat(longerStraight, straight))
    }

    @Test
    fun `wings do not affect comparison main rank`() {
        val tripleOne = DoudizhuRule.identify(cards(9, 9, 9, 3))!!
        val tripleOneBigWing = DoudizhuRule.identify(cards(9, 9, 9, 17))!!
        assertEquals(9, tripleOne.mainRank)
        assertEquals(9, tripleOneBigWing.mainRank)
        assertFalse(DoudizhuCompare.canBeat(tripleOneBigWing, tripleOne))
        val tripleOneHigh = DoudizhuRule.identify(cards(10, 10, 10, 3))!!
        assertTrue(DoudizhuCompare.canBeat(tripleOneHigh, tripleOne))
    }

    @Test
    fun `four-two is not a bomb and cannot beat a bomb`() {
        // R-26：四带二不是炸弹，不能压炸弹；炸弹可以压四带二
        val fourTwo = DoudizhuRule.identify(cards(6, 6, 6, 6, 9, 9))!!
        val bomb = DoudizhuRule.identify(cards(3, 3, 3, 3))!!
        assertEquals(DoudizhuCardType.FOUR_TWO, fourTwo.type)
        assertFalse(DoudizhuCompare.canBeat(fourTwo, bomb))
        assertTrue(DoudizhuCompare.canBeat(bomb, fourTwo))
    }

    @Test
    fun `straight compares by its highest rank`() {
        // R-30：顺子按最大一张比大小，而不是按张数
        val low = DoudizhuRule.identify(cards(3, 4, 5, 6, 7))!!
        val high = DoudizhuRule.identify(cards(4, 5, 6, 7, 8))!!
        assertEquals(7, low.mainRank)
        assertEquals(8, high.mainRank)
        assertTrue(DoudizhuCompare.canBeat(high, low))
        assertFalse(DoudizhuCompare.canBeat(low, high))
    }

    @Test
    fun `jokers cannot be paired as wings R31`() {
        // R-31：王作带牌只能单张，不得成对作带
        assertNull(DoudizhuRule.identify(cards(7, 7, 7, 16, 16))) // 三带一对小王 → 非法
        assertNull(DoudizhuRule.identify(cards(7, 7, 7, 17, 17))) // 三带一对大王 → 非法
        // 单张王作带牌合法
        assertEquals(
            DoudizhuCardType.TRIPLE_ONE,
            DoudizhuRule.identify(listOf(c(7), c(7), c(7), c(17)))!!.type,
        )
    }
}
