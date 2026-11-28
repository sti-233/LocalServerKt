package localserver.game

import kotlinx.serialization.json.*
import java.util.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import localserver.game.DoudizhuCard
import localserver.game.PlayDoudizhu
import localserver.game.Room
import localserver.game.Seat
import localserver.module.Play

/**
 * 斗地主「出牌提示数据契约」测试（T6 / A1）。
 *
 * 覆盖：
 * - A2 字段可复核：gameState.playableCombos 结构（type/mainRank/cards[].rank,suit,label）。
 * - A3 非法动作仍由服务端裁决：非当前回合/凭空造牌走 rejectPlay 拒绝。
 * - 质量要求 2 提示与裁决一致：每个候选逐一过同一 rejectPlay 判据。
 * - 质量要求 3 不返回非当前座位手牌：非行动座位恒为空；候选每张牌来自本人手牌。
 * - 质量要求 4 覆盖出牌提示数据路径：自由首引与跟牌两种局面。
 */
class PlayDoudizhuHintsTest {

    private fun newRoom(): Room {
        val room = Room("HINT", Play.UNO)
        listOf("甲", "乙", "丙").forEachIndexed { i, n ->
            val id = "s$i"
            room.seats[id] = Seat(id).also {
                it.name = n
                it.online = true
            }
        }
        room.hostSeat = "s0"
        val f = Room::class.java.getDeclaredField("engine")
        f.isAccessible = true
        f.set(room, PlayDoudizhu(Random(20261122L), shuffleSeats = false))
        return room
    }

    private fun engine(room: Room) = room.engine as PlayDoudizhu

    private fun state(room: Room, seat: String): JsonObject = engine(room).gameState(room, seat)

    private fun bid(room: Room, seat: String, score: Int) =
        engine(room).action(room, seat, "bid", buildJsonObject { put("score", JsonPrimitive(score)) })

    /** 从 state 的 hand 取 (rank,suit) 集合，用于校验候选牌确实来自本人手牌。 */
    private fun handKeys(st: JsonObject): Set<Pair<Int, String>> =
        st["hand"]!!.jsonArray.map { o ->
            val c = o.jsonObject
            c["rank"]!!.jsonPrimitive.int to c["suit"]!!.jsonPrimitive.content
        }.toSet()

    /** playableCombos 里每个组合还原成 DoudizhuCard 列表。 */
    private fun comboCards(combo: JsonObject): List<DoudizhuCard> =
        combo["cards"]!!.jsonArray.map { o ->
            val c = o.jsonObject
            DoudizhuCard(c["rank"]!!.jsonPrimitive.int, c["suit"]!!.jsonPrimitive.content)
        }

    /** 反射调用唯一判据 rejectPlay，验证候选与裁决同源。 */
    private fun rejectPlay(room: Room, seat: String, cards: List<DoudizhuCard>): String? {
        val m = PlayDoudizhu::class.java.getDeclaredMethod(
            "rejectPlay",
            Room::class.java, String::class.java, List::class.java,
        )
        m.isAccessible = true
        return m.invoke(engine(room), room, seat, cards) as String?
    }

    @Test
    fun `hint field only non-empty for acting seat in playing phase`() {
        val room = newRoom()
        engine(room).start(room)
        // 叫分阶段：任何座位都没有出牌提示
        assertTrue(state(room, "s0")["playableCombos"]!!.jsonArray.isEmpty())
        bid(room, "s0", 3) // s0 地主首引
        assertEquals("playing", engine(room).phase)

        // 自由首引：当前回合座位的候选非空
        val lead = state(room, "s0")["playableCombos"]!!.jsonArray
        assertTrue(lead.isNotEmpty(), "自由首引应至少枚举出一手合法牌型")
        // 非当前回合座位恒为空——不泄露合法候选
        assertTrue(state(room, "s1")["playableCombos"]!!.jsonArray.isEmpty())
        assertTrue(state(room, "s2")["playableCombos"]!!.jsonArray.isEmpty())

        // 地主出首引的第一手，轮到 s1，桌面有牌
        val first = lead[0].jsonObject
        engine(room).action(room, "s0", "play", buildJsonObject {
            put("cards", buildJsonArray {
                comboCards(first).forEach { c ->
                    add(buildJsonObject {
                        put("rank", JsonPrimitive(c.rank))
                        put("suit", JsonPrimitive(c.suit))
                    })
                }
            })
        })
        assertEquals("s1", state(room, "s1")["turnSeat"]!!.jsonPrimitive.content)
        // 出牌后 s0 不再是当前回合，其提示立即清空
        assertTrue(state(room, "s0")["playableCombos"]!!.jsonArray.isEmpty())
        // 跟牌局面的候选（可能为空，取决于 s1 是否压得过）每张牌都来自 s1 本人手牌
        val s1Keys = handKeys(state(room, "s1"))
        state(room, "s1")["playableCombos"]!!.jsonArray.forEach { el ->
            comboCards(el.jsonObject).forEach { c ->
                assertTrue(c.rank to c.suit in s1Keys, "候选里出现非本人手牌")
            }
        }
    }

    @Test
    fun `every hinted combo agrees with rejectPlay verdict`() {
        val room = newRoom()
        engine(room).start(room)
        bid(room, "s0", 3)
        val combos = state(room, "s0")["playableCombos"]!!.jsonArray
        // 结构字段可复核
        combos.forEach { el ->
            val c = el.jsonObject
            assertNotNull(c["type"]?.jsonPrimitive?.content)
            assertNotNull(c["mainRank"]?.jsonPrimitive?.intOrNull)
            assertTrue(c["cards"]!!.jsonArray.isNotEmpty())
            c["cards"]!!.jsonArray.forEach { cardEl ->
                val card = cardEl.jsonObject
                assertNotNull(card["rank"]?.jsonPrimitive?.intOrNull)
                assertNotNull(card["suit"]?.jsonPrimitive?.contentOrNull)
                assertNotNull(card["label"]?.jsonPrimitive?.contentOrNull)
            }
        }
        // 提示与裁决同源：每个候选过 rejectPlay 均为 null
        combos.forEach { el ->
            assertEquals(null, rejectPlay(room, "s0", comboCards(el.jsonObject)),
                "提示候选被裁决拒绝，出现规则漂移")
        }
    }

    @Test
    fun `illegal play is still rejected by server verdict`() {
        val room = newRoom()
        engine(room).start(room)
        bid(room, "s0", 3)
        // 非当前回合出牌 → NOT_YOUR_TURN
        val e1 = assertFailsWith<PlayError> {
            val c = state(room, "s1")["hand"]!!.jsonArray[0].jsonObject
            engine(room).action(room, "s1", "play", buildJsonObject {
                put("cards", buildJsonArray {
                    add(buildJsonObject {
                        put("rank", JsonPrimitive(c["rank"]!!.jsonPrimitive.int))
                        put("suit", JsonPrimitive(c["suit"]!!.jsonPrimitive.content))
                    })
                })
            })
        }
        assertTrue(e1.message!!.contains("NOT_YOUR_TURN"))
        // 凭空造牌 → CARD_NOT_IN_HAND（裁决仍生效，未因提示而放宽）
        val e2 = assertFailsWith<PlayError> {
            engine(room).action(room, "s0", "play", buildJsonObject {
                put("cards", buildJsonArray {
                    add(buildJsonObject {
                        put("rank", JsonPrimitive(99))
                        put("suit", JsonPrimitive(""))
                    })
                })
            })
        }
        assertTrue(e2.message!!.contains("CARD_NOT_IN_HAND"))
    }
}
