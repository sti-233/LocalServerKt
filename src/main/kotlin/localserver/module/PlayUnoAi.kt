package localserver.module

import kotlinx.serialization.json.*
import java.security.SecureRandom
import java.util.Random

/**
 * UNO 的 AI 决策模块。
 *
 * 两条硬约束（见 `docs/human-vs-ai-scope.md` HC-1）：
 *
 * - **HC-1a 只看自己可见的信息**：[decide] 的唯一输入是 `engine.view(room, aiSeat)`
 *   产出的裁剪 state。这里**绝不**读 `PlayUno` 的 `hands` / `drawPile` / `discard`，
 *   否则等于开天眼 —— 而其他玩家在协议层根本看不到那些牌。
 * - **HC-1b 不复制规则**：这里只从 state 给出的 `playable` 合法集合里挑一个动作，
 *   动作由调用方经既有 `rejectPlay` 校验后提交，与真人走完全相同的路径。
 *
 * 策略刻意保守：优先出普通数字牌，把功能牌和万能牌留到后面；被 +4 罚牌时默认接受
 * （质疑看不到对方手牌，是纯赌）。这不是追求最强 AI，而是要保证它**永远合规**且行为可复现。
 */
class PlayUnoAi(private val random: Random = SecureRandom()) {

    /** AI 决定提交的动作：动作名 + 参数，形状与真人 WS 帧里的 action 完全一致。 */
    data class Move(val action: String, val data: JsonObject)

    /**
     * 从裁剪后的 state 里选一个动作。
     *
     * 返回 null 表示当下无事可做（不是它的回合、或局面已结束）—— 调用方不应因此报错。
     */
    fun decide(state: JsonObject): Move? {
        if (state.str("phase") != "playing") return null

        // 1) 开局首翻万能：由首个出牌者定色，选自己手上最多的颜色
        if (state.bool("mustChooseColor")) {
            return Move("chooseColor", buildJsonObject {
                put("color", JsonPrimitive(pickColor(state)))
            })
        }

        // 2) 被万能+4 罚牌要表态：默认接受。质疑需要看对方手牌，而 AI 只看得到自己，
        //    质疑对 AI 是纯赌；接受是稳定且合法的选择。
        if (state.bool("mustDecide")) {
            return Move("acceptDraw", JsonObject(emptyMap()))
        }

        if (!state.bool("isMyTurn")) return null

        val playable = state.intSet("playable")
        val drawnId = state["drawnId"]?.jsonPrimitive?.intOrNull

        // 3) 本回合已经摸过牌：通常只能出刚摸到的那一张。
        //    例外：「最后一张功能牌」的解锁摸牌 —— 摸牌后 playable 里是原来那张功能牌
        //    （不再是 last card、已解锁），此时要从 playable 里挑，而不是死盯刚摸的牌，
        //    否则 AI 会一直 pass，永远打不出那张功能牌、对局无法收敛。
        if (drawnId != null) {
            if (state.bool("unlockDrawActive")) {
                val card = pickCard(state, playable)
                return card?.let { playMove(state, it.id) } ?: Move("pass", JsonObject(emptyMap()))
            }
            return if (drawnId in playable) {
                playMove(state, drawnId)
            } else {
                Move("pass", JsonObject(emptyMap()))
            }
        }

        // 4) 叠加罚牌压在头上：能接同类型就接，接不住就摸（服务端会一次摸完并跳过）
        if (state.int("pendingDraw") > 0) {
            val card = pickCard(state, playable)
            return card?.let { playMove(state, it.id) } ?: Move("draw", JsonObject(emptyMap()))
        }

        // 5) 正常回合：有能出的就出，没有就摸一张
        val card = pickCard(state, playable)
        return card?.let { playMove(state, it.id) } ?: Move("draw", JsonObject(emptyMap()))
    }

    /** 从可出牌里挑一张：优先级 数字 > 功能牌 > 万能 > 万能+4；同级用注入的随机源选，保证可复现。 */
    private fun pickCard(state: JsonObject, playable: Set<Int>): CardView? {
        val candidates = handOf(state).filter { it.id in playable }
        if (candidates.isEmpty()) return null
        val best = candidates.minOf { priority(it) }
        val pool = candidates.filter { priority(it) == best }
        return pool[random.nextInt(pool.size)]
    }

    /** 出牌：万能牌必须带颜色，乌龟牌必须带目标，其余牌只带 id。 */
    private fun playMove(state: JsonObject, cardId: Int): Move {
        val card = handOf(state).firstOrNull { it.id == cardId }
        return when {
            card != null && (card.kind == PlayUno.KIND_WILD || card.kind == PlayUno.KIND_WILD4) ->
                Move("play", buildJsonObject {
                    put("cardId", JsonPrimitive(cardId))
                    put("color", JsonPrimitive(pickColor(state)))
                })

            card != null && card.kind == PlayUno.KIND_TURTLE -> {
                // 乌龟牌必须指定目标，否则服务端会以「打乌龟牌必须指定一个玩家」拒绝，
                // 然后 runAiTurn 兜底成摸牌 —— AI 就永远打不出这张牌。
                val target = pickTurtleTarget(state)
                if (target == null) {
                    // 没有合法目标（理论上至少 2 人局不会发生），退化为摸牌
                    Move("draw", JsonObject(emptyMap()))
                } else {
                    Move("play", buildJsonObject {
                        put("cardId", JsonPrimitive(cardId))
                        put("target", JsonPrimitive(target))
                    })
                }
            }

            else -> Move("play", buildJsonObject { put("cardId", JsonPrimitive(cardId)) })
        }
    }

    /**
     * 挑一个乌龟牌目标：从 state 的公开 players 里选「存活、非自己、非观战」的座位。
     * 这些都是 [PlayUno.gameState] + 基类 view 下发的公开信息，不是开天眼（HC-1a）。
     * 选谁由各座位独立的随机源决定，保证可复现。
     */
    private fun pickTurtleTarget(state: JsonObject): String? {
        val candidates = (state["players"] as? JsonArray).orEmpty().mapNotNull { el ->
            val o = el as? JsonObject ?: return@mapNotNull null
            val id = o["id"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            val me = o["me"]?.jsonPrimitive?.booleanOrNull == true
            val alive = o["alive"]?.jsonPrimitive?.booleanOrNull != false
            val spectating = o["spectating"]?.jsonPrimitive?.booleanOrNull == true
            if (!me && alive && !spectating) id else null
        }
        return if (candidates.isEmpty()) null else candidates[random.nextInt(candidates.size)]
    }

    /** 选颜色：统计自己手上的非万能牌，取最多的颜色；没有则给红色兜底。 */
    private fun pickColor(state: JsonObject): String {
        val counts = handOf(state)
            .filter { it.color != PlayUno.COLOR_WILD }
            .groupingBy { it.color }
            .eachCount()
        // 按「张数降序、颜色名升序」取第一：平手时结果确定，便于复现
        return counts.entries.sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }
            .thenBy { it.key }).firstOrNull()?.key ?: PlayUno.COLOR_RED
    }

    private data class CardView(val id: Int, val color: String, val kind: String)

    /** 只读 state 里自己的手牌，不碰任何服务端内部牌堆。 */
    private fun handOf(state: JsonObject): List<CardView> =
        (state["hand"] as? JsonArray).orEmpty().mapNotNull { el ->
            val o = el as? JsonObject ?: return@mapNotNull null
            val id = o["id"]?.jsonPrimitive?.intOrNull ?: return@mapNotNull null
            CardView(
                id = id,
                color = o["color"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null,
                kind = o["kind"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            )
        }

    /** 数字牌最优先，其次功能牌，万能与 +4 留到没得选时再出。 */
    private fun priority(card: CardView): Int = when (card.kind) {
        PlayUno.KIND_NUM -> 0
        PlayUno.KIND_SKIP, PlayUno.KIND_REVERSE, PlayUno.KIND_DRAW2 -> 1
        PlayUno.KIND_WILD -> 2
        PlayUno.KIND_WILD4 -> 3
        else -> 4
    }

    private fun JsonObject.str(key: String): String? = this[key]?.jsonPrimitive?.contentOrNull

    private fun JsonObject.bool(key: String): Boolean =
        this[key]?.jsonPrimitive?.booleanOrNull == true

    private fun JsonObject.int(key: String): Int =
        this[key]?.jsonPrimitive?.intOrNull ?: 0

    private fun JsonObject.intSet(key: String): Set<Int> =
        (this[key] as? JsonArray).orEmpty().mapNotNull { it.jsonPrimitive.intOrNull }.toSet()
}
