package localserver.module

import localserver.store.KnowledgeStore
import localserver.store.KnowledgeStore.Op
import localserver.types.KnowledgeEdge
import localserver.types.KnowledgeNode
import localserver.utils.Logger
import localserver.utils.Util

import io.ktor.http.*
import io.ktor.server.application.ApplicationCall
import io.ktor.server.auth.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.server.websocket.*
import io.ktor.websocket.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.serialization.json.*
import java.util.concurrent.ConcurrentHashMap

/**
 * 知识网络模块（页面 `/knowledge` → `resources/knowledge.html`）。
 *
 * 产品形态：**所有人可编辑**，不设审核。知识点有标题、正文（轻量 markdown + 公式）、
 * 标签，可互相连线成一张网；全局搜索**标签优先**。
 *
 * 分工：数据与规则全在 [KnowledgeStore]（它在 `store/`，不注册任何路由），
 * 这里只做三件事 —— 把 HTTP 请求翻成存储层调用、把 [Op.Err] 翻成状态码、把变更广播出去。
 *
 * ## 为什么没有「审核」和「只有作者能改」
 * 需求原话是"所有用户都可以编辑来添加修改知识点"。加审核会让这条链路上永远有个人在等，
 * 那就不叫网络了。代价（误删、乱改）用别的手段兜：软删除 + 30 天回收站、
 * 单条乐观锁（不会静默覆盖别人的段落）、control 能看全部改动并彻底删。
 *
 * ## 身份
 * 作者名走 `userList.json`（与聊天、相册、`/api/prefs` 同一套）：白名单里的 IP 用真名，
 * 否则退化成 `ip_<地址>`，保证每个人至少有一份稳定的署名。
 *
 * **不引入** [Album] 的 `ct=` 令牌机制：那套东西解决的是"走本机反向代理时 HTTP 侧看不到
 * 真实地址，而图片要按身份授权"，知识页既没有按身份鉴权的静态资源，也不需要用它来区分
 * 谁能看 —— 内容本来就是所有人可见可改的。真实地址对不对得上只影响**署名显示成什么**，
 * 不影响任何权限判定，所以这里就按源地址推导。这是有意的取舍，不是漏了。
 */
object Knowledge {

    // ===== Service Worker（离线可读）=====

    /**
     * 是否启用 Service Worker。
     *
     * 之前是 **false**：SW 只在安全上下文（https 或 localhost）注册，而本服务原本只有
     * 局域网明文 http —— 手机通过 `192.168.x.x` 打开时 `navigator.serviceWorker` 直接是
     * undefined，注册必然失败。现在 1145 端口提供 HTTPS（见 [localserver.utils.Tls]），
     * 条件满足，故打开。
     *
     * 注意**必须走 https 或 localhost**：从 `http://192.168.x.x` 进知识页时
     * `navigator.serviceWorker` 仍为 undefined，页面会跳过注册并提示"离线功能需要 https"。
     * 这不是 bug，是浏览器的硬约束 —— 明文 http 上不允许注册 SW。
     *
     * 脚本在 `src/main/resources/knowledge-sw.js`（随静态资源发布到
     * `/resources/knowledge-sw.js`），策略与取舍写在那边的注释里。
     */
    const val SW_ENABLED = true

    /**
     * SW 作用域。
     *
     * **必须显式传给 `register()`**：脚本放在 `/resources/` 下，默认作用域就是整个
     * `/resources/`，那样会把聊天、相册、视频、游戏页一起接管 —— 那些页面的缓存语义
     * 跟知识页完全不同，被顺手缓存会导致"改了页面刷新不生效"之类的怪事。
     *
     * 这里用路径前缀而非目录：`/resources/knowledge.html` 以 `/resources/knowledge`
     * 开头，所以页面落在作用域内；同级的 `chat.html`、`album.html` 不匹配，不受影响。
     * 注册比默认作用域**更窄**是允许的，不需要 `Service-Worker-Allowed` 响应头。
     */
    const val SW_SCOPE = "/resources/knowledge"

    /** SW 脚本位置（`src/main/resources/knowledge-sw.js`） */
    const val SW_SCRIPT = "/resources/knowledge-sw.js"

    /**
     * 幂等键请求头。
     *
     * 现在没有 SW，但**新建**是唯一不幂等的写操作（点两下、断网重试都会多出一条）。
     * 前端每次打开编辑面板生成一个 key，重试沿用同一个；服务端记住 key → 结果，
     * 重复提交直接回原来那条。这样将来 SW 的 Background Sync 重放不用改协议。
     */
    const val IDEMPOTENCY_HEADER = "Idempotency-Key"

    /** 幂等键保留多久、最多记多少条（内存，重启即丢 —— 只用于挡分钟级的重试） */
    private const val IDEMPOTENCY_TTL_MS = 10 * 60 * 1000L
    private const val IDEMPOTENCY_MAX = 200

    private class IdemEntry(val nodeId: String, val at: Long)

    private val idempotency = ConcurrentHashMap<String, IdemEntry>()

    // ===== WS 连接池 =====

    /** 单连接的待发上限。排到这里还发不出去，说明对端已经不读了 */
    private const val OUTBOX_CAPACITY = 64

    private class Client(val outbox: Channel<String>)

    private val clients = ConcurrentHashMap<String, Client>()

    private val storeJson = Json { ignoreUnknownKeys = true }

    // ===== 路由 =====

    fun Route.knowledgeRoute() {
        authenticate("auth") {
            page()
        }
        api()
        ws()
    }

    private fun Route.page() = get("/knowledge") {
        call.respondRedirect("/resources/knowledge.html")
    }

    private fun Route.api() = authenticate("auth") {
        get("/api/knowledge/whoami") { whoami(call) }
        get("/api/knowledge/capabilities") { capabilities(call) }
        get("/api/knowledge/rev") { rev(call) }
        get("/api/knowledge/graph") { graph(call) }
        get("/api/knowledge/node") { nodeGet(call) }
        get("/api/knowledge/search") { search(call) }
        get("/api/knowledge/tags") { tags(call) }
        get("/api/knowledge/trash") { trash(call) }
        get("/api/knowledge/export") { export(call) }

        post("/api/knowledge/node") { nodeCreate(call) }
        post("/api/knowledge/node/update") { nodeUpdate(call) }
        post("/api/knowledge/node/delete") { nodeDelete(call) }
        post("/api/knowledge/node/restore") { nodeRestore(call) }
        post("/api/knowledge/node/purge") { nodePurge(call) }
        post("/api/knowledge/edge") { edgeCreate(call) }
        post("/api/knowledge/edge/update") { edgeUpdate(call) }
        post("/api/knowledge/edge/delete") { edgeDelete(call) }
        post("/api/knowledge/tag/rename") { tagRename(call) }
        post("/api/knowledge/tag/remove") { tagRemove(call) }
    }

    // ===== 身份 =====

    private fun ipOf(call: ApplicationCall): String = call.request.local.remoteAddress

    /** 与 [Prefs.userNameOf] 同一套：白名单里的 IP 用真名，否则 `ip_<地址>` */
    private fun me(call: ApplicationCall): String = Prefs.userNameOf(ipOf(call))

    private fun isControl(call: ApplicationCall): Boolean = Control.isControlIp(ipOf(call))

    // ===== 读接口 =====

    private suspend fun whoami(call: ApplicationCall) {
        respondJson(call, HttpStatusCode.OK, buildJsonObject {
            put("ok", JsonPrimitive(true))
            put("me", JsonPrimitive(me(call)))
            put("control", JsonPrimitive(isControl(call)))
        })
    }

    /**
     * 能力握手。
     *
     * `sw:false` 与完整端点表一起下发，目的是让**将来那个 Service Worker** 有个稳定的
     * 启动入口：它只需要读这一个接口就知道该往哪儿发请求、增量参数叫什么名字、
     * 幂等键用哪个头。现在前端也读它 —— 但只读 `api` 版本与 `sw`，用不到的就别猜。
     */
    private suspend fun capabilities(call: ApplicationCall) {
        call.response.headers.append(HttpHeaders.CacheControl, "no-store")
        respondJson(call, HttpStatusCode.OK, buildJsonObject {
            put("ok", JsonPrimitive(true))
            put("module", JsonPrimitive("knowledge"))
            put("api", JsonPrimitive(1))
            put("sw", JsonPrimitive(SW_ENABLED))
            put("endpoints", buildJsonObject {
                put("capabilities", JsonPrimitive("/api/knowledge/capabilities"))
                put("rev", JsonPrimitive("/api/knowledge/rev"))
                put("snapshot", JsonPrimitive("/api/knowledge/graph"))
                put("node", JsonPrimitive("/api/knowledge/node"))
                put("search", JsonPrimitive("/api/knowledge/search"))
                put("ws", JsonPrimitive("/api/knowledge/ws"))
            })
            put("hints", buildJsonObject {
                put("deltaParam", JsonPrimitive("since"))
                put("idempotencyHeader", JsonPrimitive(IDEMPOTENCY_HEADER))
                put("scope", JsonPrimitive(SW_SCOPE))
                put("script", JsonPrimitive(SW_SCRIPT))
            })
        })
    }

    /** 廉价脏检查：没有 WS 的客户端（以及将来的 SW）都能用它判断该不该重新同步 */
    private suspend fun rev(call: ApplicationCall) {
        call.response.headers.append(HttpHeaders.CacheControl, "no-store")
        respondJson(call, HttpStatusCode.OK, buildJsonObject {
            put("ok", JsonPrimitive(true))
            put("rev", JsonPrimitive(KnowledgeStore.currentRev()))
        })
    }

    /**
     * 图谱快照。
     *
     * **节点不带完整正文**，只带 [KnowledgeStore.excerpt] 摘要：图上一屏就有几百个节点，
     * 每条塞几千字正文会让首屏慢一个量级，而除非点开某条否则根本用不到。
     * 想看全文走 `/api/knowledge/node?id=`。
     */
    private suspend fun graph(call: ApplicationCall) {
        val since = call.parameters["since"]?.toLongOrNull() ?: 0L
        val snap = KnowledgeStore.snapshot(since)
        respondJson(call, HttpStatusCode.OK, buildJsonObject {
            put("ok", JsonPrimitive(true))
            put("rev", JsonPrimitive(snap.rev))
            put("full", JsonPrimitive(snap.full))
            put("nodes", JsonArray(snap.nodes.map { nodeSummary(it) }))
            put("edges", JsonArray(snap.edges.map { edgeJson(it) }))
            put("removedNodes", JsonArray(snap.removedNodes.map { JsonPrimitive(it) }))
            put("removedEdges", JsonArray(snap.removedEdges.map { JsonPrimitive(it) }))
        })
    }

    private suspend fun nodeGet(call: ApplicationCall) {
        val node = KnowledgeStore.node(call.parameters["id"])
            ?: return notFound(call, "知识点不存在")
        respondJson(call, HttpStatusCode.OK, buildJsonObject {
            put("ok", JsonPrimitive(true))
            put("node", nodeJson(node, full = true))
            put("edges", JsonArray(KnowledgeStore.snapshot(0L).edges
                .filter { it.from == node.id || it.to == node.id }
                .map { edgeJson(it) }))
        })
    }

    private suspend fun search(call: ApplicationCall) {
        val q = call.parameters["q"].orEmpty()
        val limit = call.parameters["limit"]?.toIntOrNull() ?: 30
        val hits = KnowledgeStore.search(q, limit)
        respondJson(call, HttpStatusCode.OK, buildJsonObject {
            put("ok", JsonPrimitive(true))
            put("q", JsonPrimitive(q))
            put("hits", JsonArray(hits.map { hit ->
                buildJsonObject {
                    put("node", nodeSummary(hit.node))
                    put("match", JsonPrimitive(hit.match))
                    put("score", JsonPrimitive(hit.score))
                    hit.tag?.let { put("tag", JsonPrimitive(it)) }
                }
            }))
        })
    }

    private suspend fun tags(call: ApplicationCall) {
        respondJson(call, HttpStatusCode.OK, buildJsonObject {
            put("ok", JsonPrimitive(true))
            put("tags", JsonArray(KnowledgeStore.tags().map {
                buildJsonObject {
                    put("name", JsonPrimitive(it.name))
                    put("count", JsonPrimitive(it.count))
                }
            }))
        })
    }

    private suspend fun trash(call: ApplicationCall) {
        val items = KnowledgeStore.trash(me(call), isControl(call))
        val now = System.currentTimeMillis()
        respondJson(call, HttpStatusCode.OK, buildJsonObject {
            put("ok", JsonPrimitive(true))
            put("items", JsonArray(items.map { node ->
                buildJsonObject {
                    put("node", nodeSummary(node))
                    put("deletedBy", JsonPrimitive(node.deleted?.by.orEmpty()))
                    put("deletedAt", JsonPrimitive(node.deleted?.at ?: 0L))
                    // 剩余可自助恢复的天数；负数表示已过期，只有 control 能恢复
                    val left = KnowledgeStore.RESTORE_DAYS * 24 * 3600 * 1000L -
                        (now - (node.deleted?.at ?: 0L))
                    put("restoreLeftMs", JsonPrimitive(left))
                }
            }))
        })
    }

    private suspend fun export(call: ApplicationCall) {
        if (!isControl(call)) return forbidden(call, "只有管理员能导出")
        call.response.headers.append(
            HttpHeaders.ContentDisposition,
            "attachment; filename=\"knowledge-graph.json\""
        )
        call.response.headers.append(HttpHeaders.CacheControl, "no-store")
        call.respondText(KnowledgeStore.exportJson(), ContentType.Application.Json)
    }

    // ===== 写接口 =====

    private suspend fun nodeCreate(call: ApplicationCall) {
        val body = readJson(call) ?: return badRequest(call, "请求体必须是 JSON 对象")
        val author = me(call)

        // 幂等：同一个 key 重复提交（双击、断网重试、将来 SW 的离线队列重放）只造一条
        val key = call.request.headers[IDEMPOTENCY_HEADER]?.trim().orEmpty()
        if (key.isNotEmpty()) {
            pruneIdempotency()
            idempotency[key]?.let { hit ->
                val existing = KnowledgeStore.node(hit.nodeId)
                if (existing != null) {
                    return respondNode(call, existing, HttpStatusCode.OK)
                }
                idempotency.remove(key)
            }
        }

        val op = KnowledgeStore.create(
            author = author,
            title = body["title"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            body = body["body"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            tags = body["tags"].asStringList()
        )
        when (op) {
            is Op.Ok -> {
                if (key.isNotEmpty()) {
                    idempotency[key] = IdemEntry(op.value.id, System.currentTimeMillis())
                    pruneIdempotency()
                }
                broadcast("node", listOf(op.value.id), author, op.value.rev)
                respondNode(call, op.value, HttpStatusCode.OK)
            }
            is Op.Err -> fail(call, op)
        }
    }

    private suspend fun nodeUpdate(call: ApplicationCall) {
        val body = readJson(call) ?: return badRequest(call, "请求体必须是 JSON 对象")
        val actor = me(call)
        val id = body["id"]?.jsonPrimitive?.contentOrNull
        val version = body["version"]?.jsonPrimitive?.longOrNull ?: 0L
        val op = KnowledgeStore.update(
            id = id,
            actor = actor,
            version = version,
            title = body["title"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            body = body["body"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            tags = body["tags"].asStringList()
        )
        when (op) {
            is Op.Ok -> {
                broadcast("node", listOf(op.value.id), actor, op.value.rev)
                respondNode(call, op.value, HttpStatusCode.OK)
            }
            is Op.Err -> fail(call, op)
        }
    }

    private suspend fun nodeDelete(call: ApplicationCall) {
        val body = readJson(call) ?: return badRequest(call, "请求体必须是 JSON 对象")
        val actor = me(call)
        val op = KnowledgeStore.remove(
            id = body["id"]?.jsonPrimitive?.contentOrNull,
            actor = actor,
            version = body["version"]?.jsonPrimitive?.longOrNull ?: 0L
        )
        when (op) {
            is Op.Ok -> {
                broadcast("node", listOf(op.value.id), actor, op.value.rev)
                respondNode(call, op.value, HttpStatusCode.OK)
            }
            is Op.Err -> fail(call, op)
        }
    }

    private suspend fun nodeRestore(call: ApplicationCall) {
        val body = readJson(call) ?: return badRequest(call, "请求体必须是 JSON 对象")
        val actor = me(call)
        val op = KnowledgeStore.restore(
            id = body["id"]?.jsonPrimitive?.contentOrNull,
            actor = actor,
            isControl = isControl(call)
        )
        when (op) {
            is Op.Ok -> {
                broadcast("node", listOf(op.value.id), actor, op.value.rev)
                respondNode(call, op.value, HttpStatusCode.OK)
            }
            is Op.Err -> fail(call, op)
        }
    }

    private suspend fun nodePurge(call: ApplicationCall) {
        val body = readJson(call) ?: return badRequest(call, "请求体必须是 JSON 对象")
        val op = KnowledgeStore.purge(
            id = body["id"]?.jsonPrimitive?.contentOrNull,
            isControl = isControl(call)
        )
        when (op) {
            is Op.Ok -> {
                broadcast("node", listOf(op.value), me(call), KnowledgeStore.currentRev())
                respondJson(call, HttpStatusCode.OK, buildJsonObject {
                    put("ok", JsonPrimitive(true))
                    put("id", JsonPrimitive(op.value))
                    put("rev", JsonPrimitive(KnowledgeStore.currentRev()))
                })
            }
            is Op.Err -> fail(call, op)
        }
    }

    private suspend fun edgeCreate(call: ApplicationCall) {
        val body = readJson(call) ?: return badRequest(call, "请求体必须是 JSON 对象")
        val actor = me(call)
        val op = KnowledgeStore.link(
            from = body["from"]?.jsonPrimitive?.contentOrNull,
            to = body["to"]?.jsonPrimitive?.contentOrNull,
            note = body["note"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            author = actor
        )
        when (op) {
            is Op.Ok -> {
                broadcast("edge", listOf(op.value.id), actor, op.value.rev)
                respondJson(call, HttpStatusCode.OK, buildJsonObject {
                    put("ok", JsonPrimitive(true))
                    put("edge", edgeJson(op.value))
                    put("rev", JsonPrimitive(op.value.rev))
                })
            }
            is Op.Err -> fail(call, op)
        }
    }

    private suspend fun edgeUpdate(call: ApplicationCall) {
        val body = readJson(call) ?: return badRequest(call, "请求体必须是 JSON 对象")
        val actor = me(call)
        val op = KnowledgeStore.updateEdge(
            id = body["id"]?.jsonPrimitive?.contentOrNull,
            note = body["note"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            actor = actor
        )
        when (op) {
            is Op.Ok -> {
                broadcast("edge", listOf(op.value.id), actor, op.value.rev)
                respondJson(call, HttpStatusCode.OK, buildJsonObject {
                    put("ok", JsonPrimitive(true))
                    put("edge", edgeJson(op.value))
                    put("rev", JsonPrimitive(op.value.rev))
                })
            }
            is Op.Err -> fail(call, op)
        }
    }

    private suspend fun edgeDelete(call: ApplicationCall) {
        val body = readJson(call) ?: return badRequest(call, "请求体必须是 JSON 对象")
        val op = KnowledgeStore.unlink(body["id"]?.jsonPrimitive?.contentOrNull)
        when (op) {
            is Op.Ok -> {
                broadcast("edge", listOf(op.value), me(call), KnowledgeStore.currentRev())
                respondJson(call, HttpStatusCode.OK, buildJsonObject {
                    put("ok", JsonPrimitive(true))
                    put("id", JsonPrimitive(op.value))
                    put("rev", JsonPrimitive(KnowledgeStore.currentRev()))
                })
            }
            is Op.Err -> fail(call, op)
        }
    }

    private suspend fun tagRename(call: ApplicationCall) {
        val body = readJson(call) ?: return badRequest(call, "请求体必须是 JSON 对象")
        val op = KnowledgeStore.renameTag(
            from = body["from"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            to = body["to"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            isControl = isControl(call)
        )
        when (op) {
            is Op.Ok -> {
                broadcast("tag", emptyList(), me(call), KnowledgeStore.currentRev())
                respondJson(call, HttpStatusCode.OK, buildJsonObject {
                    put("ok", JsonPrimitive(true))
                    put("touched", JsonPrimitive(op.value))
                    put("rev", JsonPrimitive(KnowledgeStore.currentRev()))
                })
            }
            is Op.Err -> fail(call, op)
        }
    }

    private suspend fun tagRemove(call: ApplicationCall) {
        val body = readJson(call) ?: return badRequest(call, "请求体必须是 JSON 对象")
        val op = KnowledgeStore.removeTag(
            name = body["name"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            isControl = isControl(call)
        )
        when (op) {
            is Op.Ok -> {
                broadcast("tag", emptyList(), me(call), KnowledgeStore.currentRev())
                respondJson(call, HttpStatusCode.OK, buildJsonObject {
                    put("ok", JsonPrimitive(true))
                    put("touched", JsonPrimitive(op.value))
                    put("rev", JsonPrimitive(KnowledgeStore.currentRev()))
                })
            }
            is Op.Err -> fail(call, op)
        }
    }

    // ===== WS =====

    /**
     * 变更广播。
     *
     * 只推**信号**（谁、什么时候、动了哪条），正文由客户端按 `since=<本地 rev>` 拉增量。
     * 直接推全文的话，一条两万字的正文会被复制 N 份塞进每个慢客户端的队列，
     * 而 99% 的客户端打开的根本不是那条知识点。
     */
    private fun Route.ws() = authenticate("auth") {
        webSocket("/api/knowledge/ws") {
            val id = ipOf(call) + "#" + java.util.UUID.randomUUID().toString().take(8)
            val client = Client(Channel(OUTBOX_CAPACITY))
            clients[id] = client
            // 连上先给一条握手帧：带上当前 rev，客户端据此判断自己是不是落后了
            // （断线期间别人改过的话，光等"下一次变更"可能永远等不到）
            client.outbox.trySend(buildJsonObject {
                put("type", JsonPrimitive("hello"))
                put("rev", JsonPrimitive(KnowledgeStore.currentRev()))
                put("me", JsonPrimitive(me(call)))
            }.toString())
            try {
                // 写协程独立于读循环：广播只 trySend，不会被某个不读的客户端拖住
                val writer = launch {
                    try {
                        for (frame in client.outbox) send(Frame.Text(frame))
                    } catch (e: Exception) {
                        // 对端断了，读循环那边会负责摘表
                    }
                }
                // 读循环只用来感知断线；客户端发来的内容一律忽略（本模块没有 WS 写操作）
                for (frame in incoming) {
                    if (frame is Frame.Close) break
                }
                writer.cancel()
            } finally {
                clients.remove(id)
                client.outbox.close()
            }
        }
    }

    private fun broadcast(kind: String, ids: List<String>, by: String, rev: Long) {
        if (clients.isEmpty()) return
        val frame = buildJsonObject {
            put("type", JsonPrimitive("changed"))
            put("kind", JsonPrimitive(kind))
            put("ids", JsonArray(ids.map { JsonPrimitive(it) }))
            put("by", JsonPrimitive(by))
            put("rev", JsonPrimitive(rev))
            put("at", JsonPrimitive(System.currentTimeMillis()))
        }.toString()
        val dead = ArrayList<String>()
        for ((id, client) in clients) {
            // 队列满 = 对端已经不读了，直接关掉；留着只会让一条连接吃光内存
            if (client.outbox.trySend(frame).isFailure) dead += id
        }
        for (id in dead) {
            clients.remove(id)?.outbox?.close()
        }
    }

    /**
     * 给别的模块（目前是 AI 的工具调用）用：它绕过 HTTP 直接改存储，
     * 但**必须**补这一下广播，否则开着知识页的人会一直看着旧内容 ——
     * WS 只推信号、客户端按 rev 拉增量，没有这条信号就没人知道自己落后了。
     */
    internal fun notifyChanged(kind: String, ids: List<String>, by: String, rev: Long) {
        broadcast(kind, ids, by, rev)
    }

    /** 测试与将来的 SW 用：当前 WS 连接数 */
    internal fun clientCount(): Int = clients.size

    internal fun resetForTest() {
        clients.values.forEach { it.outbox.close() }
        clients.clear()
        idempotency.clear()
    }

    // ===== JSON 工具 =====

    /** 摘要版节点：给图谱/搜索/回收站用，正文换成长度受限的摘要 */
    private fun nodeSummary(node: KnowledgeNode): JsonObject = buildJsonObject {
        put("id", JsonPrimitive(node.id))
        put("title", JsonPrimitive(node.title))
        put("tags", JsonArray(node.tags.map { JsonPrimitive(it) }))
        put("author", JsonPrimitive(node.author))
        put("updatedBy", JsonPrimitive(node.updatedBy))
        put("createdAt", JsonPrimitive(node.createdAt))
        put("updatedAt", JsonPrimitive(node.updatedAt))
        put("version", JsonPrimitive(node.version))
        put("rev", JsonPrimitive(node.rev))
        put("excerpt", JsonPrimitive(KnowledgeStore.excerpt(node.body)))
        put("bodyLength", JsonPrimitive(node.body.length))
        put("deleted", JsonPrimitive(!node.isAlive))
    }

    private fun nodeJson(node: KnowledgeNode, full: Boolean): JsonObject = buildJsonObject {
        put("id", JsonPrimitive(node.id))
        put("title", JsonPrimitive(node.title))
        if (full) put("body", JsonPrimitive(node.body)) else put("excerpt", JsonPrimitive(KnowledgeStore.excerpt(node.body)))
        put("tags", JsonArray(node.tags.map { JsonPrimitive(it) }))
        put("author", JsonPrimitive(node.author))
        put("updatedBy", JsonPrimitive(node.updatedBy))
        put("createdAt", JsonPrimitive(node.createdAt))
        put("updatedAt", JsonPrimitive(node.updatedAt))
        put("version", JsonPrimitive(node.version))
        put("rev", JsonPrimitive(node.rev))
        put("deleted", JsonPrimitive(!node.isAlive))
        node.deleted?.let {
            put("deletedBy", JsonPrimitive(it.by))
            put("deletedAt", JsonPrimitive(it.at))
        }
    }

    private fun edgeJson(edge: KnowledgeEdge): JsonObject = buildJsonObject {
        put("id", JsonPrimitive(edge.id))
        put("from", JsonPrimitive(edge.from))
        put("to", JsonPrimitive(edge.to))
        put("note", JsonPrimitive(edge.note))
        put("author", JsonPrimitive(edge.author))
        put("createdAt", JsonPrimitive(edge.createdAt))
        put("rev", JsonPrimitive(edge.rev))
    }

    private suspend fun respondNode(call: ApplicationCall, node: KnowledgeNode, status: HttpStatusCode) {
        respondJson(call, status, buildJsonObject {
            put("ok", JsonPrimitive(true))
            put("node", nodeJson(node, full = true))
            put("rev", JsonPrimitive(node.rev))
        })
    }

    /** [Op.Err] → 状态码。`code` 原样回给前端，页面按 code 出文案而不是解析中文 */
    private suspend fun fail(call: ApplicationCall, err: Op.Err) {
        val status = when (err.code) {
            "conflict" -> HttpStatusCode.Conflict
            "gone" -> HttpStatusCode.Gone
            "not_found" -> HttpStatusCode.NotFound
            "forbidden" -> HttpStatusCode.Forbidden
            "caps_exceeded" -> HttpStatusCode.PayloadTooLarge
            else -> HttpStatusCode.BadRequest
        }
        respondJson(call, status, buildJsonObject {
            put("ok", JsonPrimitive(false))
            put("code", JsonPrimitive(err.code))
            put("error", JsonPrimitive(err.message))
            err.current?.let { put("current", nodeJson(it, full = true)) }
        })
    }

    private suspend fun badRequest(call: ApplicationCall, message: String) {
        respondJson(call, HttpStatusCode.BadRequest, buildJsonObject {
            put("ok", JsonPrimitive(false))
            put("code", JsonPrimitive("bad_request"))
            put("error", JsonPrimitive(message))
        })
    }

    private suspend fun notFound(call: ApplicationCall, message: String) {
        respondJson(call, HttpStatusCode.NotFound, buildJsonObject {
            put("ok", JsonPrimitive(false))
            put("code", JsonPrimitive("not_found"))
            put("error", JsonPrimitive(message))
        })
    }

    private suspend fun forbidden(call: ApplicationCall, message: String) {
        respondJson(call, HttpStatusCode.Forbidden, buildJsonObject {
            put("ok", JsonPrimitive(false))
            put("code", JsonPrimitive("forbidden"))
            put("error", JsonPrimitive(message))
        })
    }

    private suspend fun respondJson(call: ApplicationCall, status: HttpStatusCode, payload: JsonObject) {
        call.respondText(
            storeJson.encodeToString(JsonObject.serializer(), payload),
            contentType = ContentType.Application.Json,
            status = status
        )
    }

    private suspend fun readJson(call: ApplicationCall): JsonObject? {
        val raw = runCatching { call.receiveText() }.getOrDefault("")
        if (raw.isBlank()) return null
        return try {
            storeJson.parseToJsonElement(raw) as? JsonObject
        } catch (e: Exception) {
            Logger.error("Knowledge: bad json body: ${e.message}")
            null
        }
    }

    private fun JsonElement?.asStringList(): List<String> {
        val arr = this as? JsonArray ?: return emptyList()
        return arr.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.takeIf { s -> s.isNotBlank() } }
    }

    private fun pruneIdempotency() {
        if (idempotency.size <= IDEMPOTENCY_MAX) {
            val now = System.currentTimeMillis()
            idempotency.entries.removeIf { now - it.value.at > IDEMPOTENCY_TTL_MS }
            return
        }
        val now = System.currentTimeMillis()
        idempotency.entries.removeIf { now - it.value.at > IDEMPOTENCY_TTL_MS }
        if (idempotency.size > IDEMPOTENCY_MAX) {
            // 超了就从最旧的开始丢：这些 key 早已过了重试窗口
            idempotency.entries
                .sortedBy { it.value.at }
                .take(idempotency.size - IDEMPOTENCY_MAX)
                .forEach { idempotency.remove(it.key) }
        }
    }
}
