package localserver.game

import kotlinx.serialization.json.*
import java.util.Random

/**
 * 自对局基准（手动运行，不进 `gradle test`：类名不以 Test 结尾）。
 *
 * 用来量化「这次改动到底有没有变强」，而不是只靠单元测试的个案。
 * 三个座位都用同一套 AI，地主先手；统计地主胜率与平均对局手数。
 *
 * 运行方式：IDE 里直接跑 main，或
 * `./gradlew -q --no-daemon -PmainClass=... ` 之类（本仓库未挂 application 插件，最省事是 IDE）。
 */
object DdzBench {

    private fun card(rank: Int, suit: String) = buildJsonObject {
        put("rank", JsonPrimitive(rank))
        put("suit", JsonPrimitive(suit))
    }

    /**
     * 造一个「只看得到给定信息」的 state —— 与引擎的裁剪口径一致：
     * 手牌只有自己的、别人只给张数、桌面给牌面、已出牌给点数统计。
     */
    private fun stateOf(
        hands: Map<String, List<DoudizhuCard>>,
        seat: String,
        landlord: String,
        table: List<DoudizhuCard>?,
        tableOwner: String?,
        played: IntArray,
        turn: String,
        aiHands: Map<String, List<DoudizhuCard>>?,
    ): JsonObject = buildJsonObject {
        put("phase", JsonPrimitive("playing"))
        put("isMyTurn", JsonPrimitive(seat == turn))
        put("seat", JsonPrimitive(seat))
        put("landlordSeat", JsonPrimitive(landlord))
        put("turnSeat", JsonPrimitive(turn))
        put("hand", buildJsonArray { hands[seat]!!.forEach { add(card(it.rank, it.suit)) } })
        put("handCounts", buildJsonObject {
            hands.forEach { (s, v) -> put(s, JsonPrimitive(v.size)) }
        })
        put("turnOrder", buildJsonArray { hands.keys.forEach { add(JsonPrimitive(it)) } })
        put("playedCounts", buildJsonObject {
            played.forEachIndexed { rank, n -> if (n > 0) put(rank.toString(), JsonPrimitive(n)) }
        })
        put("tableOwner", if (tableOwner == null) JsonNull else JsonPrimitive(tableOwner))
        put("tableCards", if (table == null) JsonNull else buildJsonArray {
            table.forEach { add(JsonPrimitive(it.label())) }
        })
        // 困难模式：全场除自己以外的手牌，每张带 seat
        put("partnerHand", buildJsonArray {
            aiHands?.forEach { (who, cards) ->
                if (who != seat) cards.forEach { c ->
                    add(buildJsonObject {
                        put("rank", JsonPrimitive(c.rank))
                        put("suit", JsonPrimitive(c.suit))
                        put("seat", JsonPrimitive(who))
                    })
                }
            }
        })
    }

    /** 把一手 Move 落到牌局上；返回是否结束与赢家。 */
    private class Table(
        val hands: MutableMap<String, MutableList<DoudizhuCard>>,
        val landlord: String,
    ) {
        var table: List<DoudizhuCard>? = null
        var tableCombo: CardCombo? = null
        var owner: String? = null
        var turn: String = landlord
        var passes = 0
        val played = IntArray(18)
        var winner: String? = null
        var plays = 0

        fun next(seat: String, order: List<String>): String =
            order[(order.indexOf(seat) + 1) % order.size]

        fun apply(seat: String, move: PlayDoudizhuAi.Move, order: List<String>, aiHands: Boolean): Boolean {
            if (move.action == "play") {
                val hand = hands[seat]!!
                val cards = move.data["cards"]!!.jsonArray.map { o ->
                    val c = o.jsonObject
                    DoudizhuCard(c["rank"]!!.jsonPrimitive.int, c["suit"]!!.jsonPrimitive.content)
                }
                val combo = DoudizhuRule.identify(cards) ?: return false
                if (tableCombo != null && !DoudizhuCompare.canBeat(combo, tableCombo!!)) return false
                cards.forEach { c ->
                    val i = hand.indexOfFirst { it.rank == c.rank }
                    if (i < 0) return false
                    hand.removeAt(i)
                    played[c.rank]++
                }
                table = cards
                tableCombo = combo
                owner = seat
                passes = 0
                plays++
                if (hand.isEmpty()) {
                    winner = seat
                    return true
                }
            } else {
                if (tableCombo == null) return false
                passes++
                if (passes >= 2) {
                    table = null
                    tableCombo = null
                    turn = owner!!
                    passes = 0
                    return true
                }
            }
            turn = next(seat, order)
            return true
        }
    }

    @JvmStatic
    fun main(args: Array<String>) {
        val games = args.firstOrNull()?.toIntOrNull() ?: 200
        val hard = args.getOrNull(1) == "hard"
        val rng = Random(20261129)
        var landlordWin = 0
        var peasantWin = 0
        var totalPlays = 0
        var errors = 0

        repeat(games) { g ->
            val deck = DoudizhuCard.buildDoudizhuDeck().shuffled(rng)
            val order = listOf("s0", "s1", "s2")
            val hands: MutableMap<String, MutableList<DoudizhuCard>> = order.associateWithTo(LinkedHashMap()) { s ->
                deck.subList(order.indexOf(s) * 17, order.indexOf(s) * 17 + 17).toMutableList()
            }
            // 叫分：谁手牌最强谁叫地主（简化，基准只关心出牌 AI 强弱）
            val ai = PlayDoudizhuAi(Random(g.toLong()))
            val landlord = order.maxByOrNull { ai.bidStrength(hands[it]!!) }!!
            hands[landlord]!!.addAll(deck.subList(51, 54))
            val table = Table(hands, landlord)
            val guards = 400
            var steps = 0
            while (table.winner == null && steps < guards) {
                steps++
                val seat = table.turn
                val st = stateOf(
                    hands, seat, landlord,
                    if (table.passes >= 2) null else table.table,
                    if (table.passes >= 2) null else table.owner,
                    table.played, table.turn,
                    if (hard) hands else null,
                )
                val move = ai.decide(st) ?: break
                if (!table.apply(seat, move, order, hard)) {
                    errors++
                    break
                }
            }
            totalPlays += table.plays
            val w = table.winner
            if (w == null) {
                errors++
            } else if (w == landlord) landlordWin++ else peasantWin++
        }
        val done = landlordWin + peasantWin
        println("hard=$hard games=$done errors=$errors " +
            "landlord=${"%.1f".format(landlordWin * 100.0 / done)}% " +
            "avgPlays=${"%.1f".format(totalPlays.toDouble() / done)}")
    }
}
