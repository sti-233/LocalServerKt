package localserver.module

import localserver.store.AlbumStore
import localserver.store.PictureStore
import localserver.store.ReportStore
import localserver.utils.LocalIp
import localserver.utils.Logger

import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.auth.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.server.websocket.*
import io.ktor.websocket.*
import kotlinx.serialization.json.*
import java.io.File

/**
 * 相册页（`/album` → `album.html`）与它的接口。
 *
 * 数据布局见 [AlbumStore]：`cache/album/<用户名>/` 是**已审核**的相册，
 * `cache/album/review/` 是所有人共用的**待审核**区。上传与聊天查看器的「保存」都先落审核区，
 * control 在页面的「审核」标签里通过/驳回/拉黑；普通用户只能看到并操作自己的那份。
 *
 * 鉴权分两层：
 * - 页面与自己的相册（列表、上传、删除、与表情包互搬）走 `auth`；
 * - 全站相册、审核队列、通过/驳回/拉黑走 `control`。
 * 页面用 `/album/whoami` 决定显不显示审核标签，服务端这一层才是真正的门。
 */
object Album {

    fun Route.albumRoute() {
        albumPage()
        albumWs()
        albumWhoami()
        albumList()
        albumUpload()
        albumDelete()
        albumCancel()
        albumToSticker()
        albumFromSticker()
        albumImage()
        albumAdmin()
    }

    // ===== 页面 =====

    private fun Route.albumPage() = authenticate("auth") {
        get("/album") { call.respondRedirect("/resources/album.html") }
    }

    /**
     * 我是谁 + 能不能用审核功能。
     *
     * **必须挂在 `auth` 而不是 `control`**：这是页面启动时第一个请求，普通用户也要能拿到
     * （他只是没有审核权限）。挂到 `control` 域的话，非白名单 IP 会收到 basic-auth 的 401
     * 挑战 —— 浏览器直接弹一个用户名/密码框，页面还没画出来就被拦在门外。
     */
    private fun Route.albumWhoami() = authenticate("auth") {
        get("/album/whoami") {
            // 用 ipOf 而不是裸 remoteAddress：反代客户端的真实地址只有在 WS 上才看得到，
            // 而 control 白名单按真实地址判才有意义（令牌本身就是服务端在 WS 握手时写入的，
            // 不接受客户端自报，所以不会因为多一个参数而放宽权限）。
            val ip = ipOf(call)
            // 令牌认出来的地址与 HTTP 源地址不一致 ⇒ 这个客户端是走反向代理进来的：
            // HTTP 那一侧的地址是代理自己的，只有 WS 握手露出了真实地址。
            // 页面据此把**上传**改走 WS（见 album.html 的 shouldUploadViaWs）——
            // 直连的客户端 HTTP/WS 看到同一个地址，没必要换通道。
            val proxied = ip != call.request.local.remoteAddress
            call.respondText(
                buildJsonObject {
                    put("control", JsonPrimitive(Control.isControlIp(ip)))
                    put("me", JsonPrimitive(AlbumStore.dirNameOf(me(call))))
                    put("proxy", JsonPrimitive(proxied))
                }.toString(),
                contentType = ContentType.Application.Json
            )
        }
    }

    // ===== 普通用户 =====

    /** 我自己的相册（含我提交、还在审核中的那几张） */
    private fun Route.albumList() = authenticate("auth") {
        get("/album/list") {
            val page = call.parameters["page"]?.toIntOrNull() ?: 1
            val size = call.parameters["size"]?.toIntOrNull() ?: 24
            val user = me(call)
            val result = AlbumStore.list(user, page, size)
            call.respondText(
                pageJson(result, albumDir = AlbumStore.ROOT + "/" + AlbumStore.dirNameOf(user)),
                contentType = ContentType.Application.Json
            )
        }
    }

    /**
     * 上传：`{"data":"data:image/png;base64,..."}` → 先落审核区。
     *
     * 已经在自己的相册里、或被拉黑的图不重复进审核：
     * 前者回 `approved:true`（不必再审），后者回 403（这张图已被撤下）。
     */
    private fun Route.albumUpload() = authenticate("auth") {
        post("/album/upload") {
            val tooLarge = """{"ok":false,"error":"图片过大（上限 10MB）"}"""
            val declared = call.request.headers[HttpHeaders.ContentLength]?.toLongOrNull()
            if (declared != null && declared > AlbumStore.MAX_B64_BYTES) {
                call.respondText(tooLarge,
                    contentType = ContentType.Application.Json, status = HttpStatusCode.PayloadTooLarge)
                return@post
            }
            val body = call.receiveText()
            if (body.length > AlbumStore.MAX_B64_BYTES) {
                call.respondText(tooLarge,
                    contentType = ContentType.Application.Json, status = HttpStatusCode.PayloadTooLarge)
                return@post
            }
            val dataUrl = runCatching {
                Json.parseToJsonElement(body).jsonObject["data"]?.jsonPrimitive?.content
            }.getOrNull()
            if (dataUrl.isNullOrEmpty()) {
                call.respondText("""{"ok":false,"error":"缺少 data 字段"}""",
                    contentType = ContentType.Application.Json, status = HttpStatusCode.BadRequest)
                return@post
            }
            respondSubmit(call, AlbumStore.submit(dataUrl, me(call), "upload"))
        }
    }

    /** 删除自己相册里的图（只删自己目录里的那一份） */
    private fun Route.albumDelete() = authenticate("auth") {
        post("/album/delete") {
            val body = bodyJson(call)
            val name = nameFrom(call, body) ?: return@post respondBadName(call)
            val ok = AlbumStore.deleteOwn(me(call), name)
            respondSimple(call, ok, name, "相册里没有这张图（可能已被删除，或还在审核中）", HttpStatusCode.NotFound)
        }
    }

    /** 撤回自己提交的待审图 */
    private fun Route.albumCancel() = authenticate("auth") {
        post("/album/cancel") {
            val body = bodyJson(call)
            val name = nameFrom(call, body) ?: return@post respondBadName(call)
            val ok = AlbumStore.cancelPending(name, me(call))
            respondSimple(call, ok, name, "没有这张待审图片", HttpStatusCode.NotFound)
        }
    }

    /** 相册图 → 表情包（复制到 `cache/picture/<我>/`，相册里那份保留） */
    private fun Route.albumToSticker() = authenticate("auth") {
        post("/album/toSticker") {
            val body = bodyJson(call)
            val name = nameFrom(call, body) ?: return@post respondBadName(call)
            val ok = AlbumStore.toSticker(me(call), name)
            call.respondText(
                buildJsonObject {
                    put("ok", JsonPrimitive(ok))
                    put("name", JsonPrimitive(name))
                    put("ref", JsonPrimitive("/img/$name"))
                    if (!ok) put("error", JsonPrimitive("相册里没有这张图，或它已被拉黑"))
                }.toString(),
                contentType = ContentType.Application.Json,
                status = if (ok) HttpStatusCode.OK else HttpStatusCode.NotFound
            )
        }
    }

    /** 表情包 → 相册：复制进审核区等审核（表情包那份不动） */
    private fun Route.albumFromSticker() = authenticate("auth") {
        post("/album/fromSticker") {
            val body = bodyJson(call)
            val name = nameFrom(call, body) ?: return@post respondBadName(call)
            respondSubmit(call, AlbumStore.fromSticker(me(call), name))
        }
    }

    /**
     * 出图：`/album/img/<用户名>/<文件名>`，审核区用伪用户名 `review`。
     *
     * 相册不能像 `/img/{*}` 那样只按文件名公开给所有登录用户：那样猜一个目录名就能翻别人
     * 的相册。规则是「自己的 + control 全部」；待审图更严，只有提交者与 control 能看。
     */
    private fun Route.albumImage() = authenticate("auth") {
        get("/album/img/{user}/{name}") {
            val owner = call.parameters["user"].orEmpty()
            val name = call.parameters["name"].orEmpty()
            if (owner.isEmpty() || !AlbumStore.IMAGE_NAME.matches(name) || ReportStore.isBanned(name)) {
                return@get respondNotFound(call)
            }
            val ip = ipOf(call)
            val control = Control.isControlIp(ip)
            val myDir = AlbumStore.dirNameOf(me(call))
            val file: File? = if (owner == AlbumStore.REVIEW) {
                val pending = AlbumStore.pending().firstOrNull { it.name == name }
                when {
                    pending == null -> null
                    // 待审图：提交者自己与 control 能看
                    control || myDir in pending.users -> File(AlbumStore.reviewDir(), name)
                    else -> null
                }
            } else {
                when {
                    owner == myDir || control -> File(File(AlbumStore.ROOT, owner), name)
                    else -> null
                }
            }
            if (file == null || !file.isFile) return@get respondNotFound(call)
            // 文件名是内容寻址的（sha256），字节永不改变，可以长缓存
            call.response.header(HttpHeaders.CacheControl, "public, max-age=31536000, immutable")
            call.response.header("X-Content-Type-Options", "nosniff")
            call.respondFile(file)
        }
    }

    // ===== control =====

    private fun Route.albumAdmin() = authenticate("control") {
        // 全站相册（分页，可按目录名过滤）＋ 用户与张数
        get("/album/all") {
            val page = call.parameters["page"]?.toIntOrNull() ?: 1
            val size = call.parameters["size"]?.toIntOrNull() ?: 24
            val result = AlbumStore.listAll(page, size, call.parameters["user"])
            call.respondText(
                pageJson(result, null, extra = userStatsJson()),
                contentType = ContentType.Application.Json
            )
        }

        // 待审核队列（所有人共用的审核区）
        get("/album/review") {
            val page = call.parameters["page"]?.toIntOrNull() ?: 1
            val size = call.parameters["size"]?.toIntOrNull() ?: 24
            val result = AlbumStore.listReview(page, size)
            val all = AlbumStore.pending()
            call.respondText(
                pageJson(result, null, extra = buildJsonObject {
                    put("owners", buildJsonObject {
                        all.forEach { p -> put(p.name, Json.encodeToJsonElement(p.users)) }
                    })
                    put("sources", buildJsonObject {
                        all.forEach { p -> put(p.name, JsonPrimitive(p.source)) }
                    })
                }),
                contentType = ContentType.Application.Json
            )
        }

        // 审核通过：复制进每个提交者的相册
        post("/album/approve") {
            val body = bodyJson(call)
            val name = nameFrom(call, body) ?: return@post respondBadName(call)
            when (val r = AlbumStore.approve(name)) {
                is AlbumStore.Approve.Ok -> {
                    Logger.debug("album approve: $name -> ${r.users}")
                    call.respondText(
                        buildJsonObject {
                            put("ok", JsonPrimitive(true))
                            put("name", JsonPrimitive(name))
                            put("users", Json.encodeToJsonElement(r.users))
                        }.toString(),
                        contentType = ContentType.Application.Json
                    )
                }
                AlbumStore.Approve.Missing ->
                    respondSimple(call, false, name, "审核区里没有这张图", HttpStatusCode.NotFound)
                AlbumStore.Approve.Banned -> call.respondText(
                    """{"ok":false,"error":"这张图已被拉黑，不能通过审核"}""",
                    contentType = ContentType.Application.Json, status = HttpStatusCode.Forbidden
                )
            }
        }

        // 审核驳回：删掉审核区那份
        post("/album/reject") {
            val body = bodyJson(call)
            val name = nameFrom(call, body) ?: return@post respondBadName(call)
            respondSimple(call, AlbumStore.reject(name), name, "审核区里没有这张图", HttpStatusCode.NotFound)
        }

        // 拉黑：进举报黑名单 + 删掉磁盘上所有副本（相册、审核区、表情包）。control 一票即封
        post("/album/ban") {
            val body = bodyJson(call)
            val name = nameFrom(call, body) ?: return@post respondBadName(call)
            ReportStore.report(name, me(call), control = true)
            val files = PictureStore.deleteEverywhere(name)
            // 磁盘上的副本绕过了归属表的写入路径，要显式把 pending() 的缓存打掉，
            // 否则紧接着的 re-load 可能还看到这张已删的图（缓存 1 秒）
            AlbumStore.invalidate()
            Logger.debug("album ban: $name files=$files")
            call.respondText(
                buildJsonObject {
                    put("ok", JsonPrimitive(true))
                    put("name", JsonPrimitive(name))
                    put("files", JsonPrimitive(files))
                }.toString(),
                contentType = ContentType.Application.Json
            )
        }

        // 保存别人的图到自己相册（复制字节，不动源文件）
        post("/album/save") {
            val body = bodyJson(call)
            val name = nameFrom(call, body) ?: return@post respondBadName(call)
            val owner = fieldOf(call, body, "user")
            if (owner.isNullOrBlank()) return@post respondMissingUser(call)
            val to = me(call)
            val ok = if (owner == AlbumStore.REVIEW) {
                val mine = AlbumStore.pending().firstOrNull { it.name == name } != null
                if (!mine) false else AlbumStore.copyFrom(File(AlbumStore.reviewDir(), name), name, to)
            } else {
                AlbumStore.copyTo(owner, name, to)
            }
            respondSimple(call, ok, name, "找不到这张图，或它已被拉黑", HttpStatusCode.NotFound)
        }

        // 从某个人的相册里删除（只动这一份）
        post("/album/adminDelete") {
            val body = bodyJson(call)
            val name = nameFrom(call, body) ?: return@post respondBadName(call)
            val owner = fieldOf(call, body, "user")
            if (owner.isNullOrBlank()) return@post respondMissingUser(call)
            val ok = AlbumStore.deleteOwn(owner, name)
            Logger.debug("album adminDelete: $owner/$name ok=$ok")
            respondSimple(call, ok, name, "该用户的相册里没有这张图", HttpStatusCode.NotFound)
        }

        // 一次性迁移：把 chat 表情包整批搬进相册
        get("/migrateAlbum") {
            call.respondText(Json.encodeToString(AlbumStore.migrateFromPictures()))
        }
    }

    // ===== 小工具 =====

    /**
     * 「通过 WS 看到的地址」的一次性凭据。
     *
     * 起因：有一种客户端把 HTTP 走**本机的反向代理**、WS 走**直连**。
     * 于是同一个浏览器，HTTP 请求的源地址被代理改写成了服务器自己的地址，
     * 而 WS 握手时服务端看到的才是它的真实地址。若两者都按源地址推账号，
     * 这种客户端在相册里就成了 `ip_<服务器地址>`：相册是空的、上传也落错目录。
     *
     * 所以页面先连一次 `/album/ws`，服务端把**在 WS 上观测到的地址**连同一个随机令牌发回去，
     * 之后页面在所有相册请求上带 `?ct=<令牌>`，服务端据此认定"我是谁"。
     *
     * 为什么令牌不能直接换成 `?ip=`：`?ip=` 是个可猜可填的参数，谁都能写别人的地址；
     * 令牌只有**通过那条 WS 连接**才能拿到，且绑定的地址是服务端自己在握手时观测的，
     * 客户端无法声明。即使有人把令牌转给别人，他能冒充的上限也只是"那条 WS 连接的源地址"，
     * 不构成越权（何况令牌 2 小时就失效）。
     */
    private class Claim(val ip: String, val at: Long)

    private val claims = java.util.concurrent.ConcurrentHashMap<String, Claim>()

    /** 令牌有效期：一次浏览会话够用，过期要重连一次 WS */
    private const val CLAIM_TTL_MS = 2 * 60 * 60 * 1000L

    /** 令牌参数名，与 `album.html` 的 `withToken()` 保持一致 */
    private const val CLAIM_PARAM = "ct"

    /** 发一个绑定 [ip] 的令牌；顺手清掉过期项，免得表无限长 */
    internal fun issueClaim(ip: String, now: Long = System.currentTimeMillis()): String {
        claims.entries.removeIf { now - it.value.at > CLAIM_TTL_MS }
        val token = java.util.UUID.randomUUID().toString().replace("-", "") +
            java.util.UUID.randomUUID().toString().replace("-", "")
        claims[token] = Claim(ip, now)
        return token
    }

    /**
     * 由令牌与**真实**源地址决定「这次请求算谁的地址」。
     *
     * 没有令牌、或令牌过期/不认识，就退回 [remote]（即老行为，按源地址推导）。
     * 令牌里记录的地址由 WS 握手时的服务端自己写入，不接受任何客户端提供的值。
     */
    internal fun claimIp(
        token: String?,
        remote: String,
        now: Long = System.currentTimeMillis()
    ): String {
        val key = token?.trim()?.takeIf { it.isNotEmpty() } ?: return remote
        val claim = claims[key] ?: return remote
        if (now - claim.at > CLAIM_TTL_MS) {
            claims.remove(key)
            return remote
        }
        return claim.ip
    }

    /** 本次请求的「有效地址」：有合法令牌时用 WS 观测到的那个，否则沿用源地址 */
    private fun ipOf(call: ApplicationCall): String =
        claimIp(call.parameters[CLAIM_PARAM], call.request.local.remoteAddress)

    /**
     * 当前请求对应的用户名（与聊天图、相册目录同一套推导）。
     *
     * 用 [ipOf] 而不是裸 `remoteAddress`：走本机反向代理进来的客户端，
     * 只有在 WS 上才看得到真实地址（见 [Claim]）。
     */
    private fun me(call: ApplicationCall): String = PictureStore.userOf(ipOf(call))

    /**
     * 页面用来「问服务端在 WS 上看到的我是谁」的连接，**同时是反代客户端的上传通道**。
     *
     * ### 为什么上传要能走 WS
     *
     * 有一种客户端把 HTTP 走本机的反向代理、WS 走直连：于是 HTTP 请求到了服务端，
     * 源地址被代理改写成了服务器自己的地址 —— 上传时按 `remoteAddress` 推导用户名，
     * 就会把图存进"服务器"的相册里，用户自己看不到（还会和 control 的相册混在一起）。
     * 只有**这条 WS 连接**的握手能看到它的真实地址。
     *
     * 早先的做法是：WS 上换一个令牌（[Claim]），HTTP 上传再带 `?ct=`。这有两个毛病：
     * ① 令牌在 URL 里，会进日志/历史/截图；② 上传体积受代理的请求体限制，
     * 反代常配 `client_max_body_size`，10MB 的图直接被 413 挡在门外。
     *
     * 所以把上传本身搬上这条 WS：帧格式
     * `{"type":"upload","data":"data:image/png;base64,..."}`，回一帧
     * `{type:"submitted", ok, name, approved, pending, ref, ...}`（与 HTTP 版同构，
     * 都来自 [submitResult]），出错回 `{type:"submitted", ok:false, error}`。
     * 身份直接取这条连接的握手地址，不经过任何客户端可填的参数。
     *
     * 令牌照样发（`hello` 帧）：图片缩略图、删除/审核这些**仍然走 HTTP**，
     * 它们带 `?ct=` 就还是同一个人。
     *
     * 连接不主动断：页面要拿它连续传多张。客户端关掉或服务端 `timeout` 到点即结束。
     */
    private fun Route.albumWs() = authenticate("auth") {
        webSocket("/album/ws") {
            val ip = call.request.local.remoteAddress
            val serverIp = LocalIp.current()
            val user = PictureStore.userOf(ip)
            send(Frame.Text(
                buildJsonObject {
                    put("type", JsonPrimitive("hello"))
                    // 后续相册请求带 ?ct=<token>，服务端据此认出「WS 上看到的地址」
                    put("token", JsonPrimitive(issueClaim(ip)))
                    // ip 只用于诊断显示：它是**这条 WS 连接**的源地址，
                    // 也就是反代客户端唯一露出真实身份的地方
                    put("ip", JsonPrimitive(ip))
                    put("serverIp", JsonPrimitive(serverIp))
                    put("me", JsonPrimitive(user))
                }.toString()
            ))
            // 之后：upload 帧 → 提交审核，其它帧一律忽略（保持向后兼容：
            // 老页面连上后什么都不发，或直接关掉）
            for (frame in incoming) {
                if (frame is Frame.Close) break
                if (frame !is Frame.Text) continue
                val req = runCatching { Json.parseToJsonElement(frame.readText()).jsonObject }.getOrNull()
                    ?: continue
                if (req["type"]?.jsonPrimitive?.contentOrNull != "upload") continue
                val dataUrl = req["data"]?.jsonPrimitive?.contentOrNull.orEmpty()
                // 单帧解析失败只回一帧错误，不断连接：一次传错不该把队列里剩下的图一起废掉
                val (status, body) = submitResult(user, AlbumStore.submit(dataUrl, user, "upload"))
                val reply = if (status == HttpStatusCode.OK) {
                    body
                } else {
                    // 非 2xx 时把 HTTP 状态也带上，页面能区分"格式不对"和"被拉黑"
                    runCatching {
                        Json.parseToJsonElement(body).jsonObject.let { o ->
                            buildJsonObject {
                                o.forEach { (k, v) -> put(k, v) }
                                put("type", JsonPrimitive("submitted"))
                                put("status", JsonPrimitive(status.value))
                            }.toString()
                        }
                    }.getOrDefault(body)
                }
                send(Frame.Text(reply))
            }
        }
    }

    /** 读一次请求体（每个 POST 只读一次：Ktor 的 body 通道读完就没了） */
    private suspend fun bodyJson(call: ApplicationCall): JsonObject =
        runCatching { Json.parseToJsonElement(call.receiveText()).jsonObject }.getOrDefault(JsonObject(emptyMap()))

    /** 先查询串、再请求体；名字必须符合内容寻址格式，顺带挡掉路径穿越 */
    private fun nameFrom(call: ApplicationCall, body: JsonObject): String? =
        fieldOf(call, body, "name")?.takeIf { AlbumStore.IMAGE_NAME.matches(it) }

    private fun fieldOf(call: ApplicationCall, body: JsonObject, key: String): String? =
        call.parameters[key]?.takeIf { it.isNotBlank() }
            ?: body[key]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }

    private suspend fun respondBadName(call: ApplicationCall) = call.respondText(
        """{"ok":false,"error":"图片名不合法（应为 <sha256>.<ext>）"}""",
        contentType = ContentType.Application.Json, status = HttpStatusCode.BadRequest
    )

    private suspend fun respondMissingUser(call: ApplicationCall) = call.respondText(
        """{"ok":false,"error":"缺少 user 字段"}""",
        contentType = ContentType.Application.Json, status = HttpStatusCode.BadRequest
    )

    /**
     * 找不到这张图。
     *
     * **不能给 404 加 `max-age`**：审核通过时图片地址会从 `/album/img/review/<name>`
     * 变成 `/album/img/<我>/<name>`（目录变了，URL 也变了），但审核**驳回**或**别人先撤回**
     * 之后重新上传的是同一个 URL。更要紧的是负缓存会盖住"刚通过审核"这件事 ——
     * 页面在审核通过前拉过一次 review 地址、拿到 404，若这个 404 被缓存 5 分钟，
     * 通过之后缩略图仍然是裂的，用户只能刷新整页。
     *
     * 改成 `no-store`：相册页的图本来就不多，一次 404 多走一趟不值得用正确性去换。
     */
    private suspend fun respondNotFound(call: ApplicationCall) {
        call.response.header(HttpHeaders.CacheControl, "no-store")
        call.respondText("image not found", status = HttpStatusCode.NotFound)
    }

    private suspend fun respondSimple(
        call: ApplicationCall,
        ok: Boolean,
        name: String,
        error: String,
        status: HttpStatusCode
    ) = call.respondText(
        buildJsonObject {
            put("ok", JsonPrimitive(ok))
            put("name", JsonPrimitive(name))
            if (!ok) put("error", JsonPrimitive(error))
        }.toString(),
        contentType = ContentType.Application.Json,
        status = if (ok) HttpStatusCode.OK else status
    )

    /**
     * 提交类端点共用的响应体构造：已进相册 / 已进审核区 / 被拉黑 / 格式不对。
     *
     * 返回「HTTP 状态码 to 响应 JSON」，HTTP 端点与 WS 上传（[albumWs]）共用一份，
     * 两条通道的文案与字段**必须一致** —— 否则同一次上传，走 HTTP 和走 WS 得到的
     * `approved`/`pending` 语义会不一样，前端要写两套判断。
     */
    private fun submitResult(user: String, r: AlbumStore.Submit): Pair<HttpStatusCode, String> {
        val myDir = AlbumStore.dirNameOf(user)
        return when (r) {
            is AlbumStore.Submit.Ok -> HttpStatusCode.OK to buildJsonObject {
                put("type", JsonPrimitive("submitted"))
                put("ok", JsonPrimitive(true))
                put("name", JsonPrimitive(r.name))
                put("existed", JsonPrimitive(r.existed))
                // approved=true 表示这张图早就在本人相册里，没有再进审核区
                put("approved", JsonPrimitive(r.approved))
                put("pending", JsonPrimitive(!r.approved))
                put("ref", JsonPrimitive(
                    if (r.approved) "/album/img/$myDir/${r.name}"
                    else "/album/img/${AlbumStore.REVIEW}/${r.name}"
                ))
                put("dir", JsonPrimitive(
                    if (r.approved) AlbumStore.ROOT + "/" + myDir
                    else AlbumStore.ROOT + "/" + AlbumStore.REVIEW
                ))
                put("message", JsonPrimitive(if (r.approved) "已在相册中" else "已提交审核"))
            }.toString()
            AlbumStore.Submit.Banned -> HttpStatusCode.Forbidden to
                """{"ok":false,"error":"这张图已被举报并撤下，不能再保存"}"""
            AlbumStore.Submit.Missing -> HttpStatusCode.NotFound to
                """{"ok":false,"error":"表情包里没有这张图"}"""
            AlbumStore.Submit.Invalid -> HttpStatusCode.BadRequest to
                """{"ok":false,"error":"无效图片：需为 data:image/(png|jpeg|webp|gif|bmp|avif);base64,，且不超过 10MB"}"""
        }
    }

    /** 提交类端点共用的响应 */
    private suspend fun respondSubmit(call: ApplicationCall, r: AlbumStore.Submit) {
        val (status, body) = submitResult(me(call), r)
        call.respondText(body, contentType = ContentType.Application.Json, status = status)
    }

    private fun userStatsJson(): JsonObject = buildJsonObject {
        put("users", buildJsonArray {
            AlbumStore.userStats().forEach { s ->
                add(buildJsonObject {
                    put("user", JsonPrimitive(s.user))
                    put("count", JsonPrimitive(s.count))
                    put("pending", JsonPrimitive(s.pending))
                })
            }
        })
    }

    private fun pageJson(page: AlbumStore.Page, albumDir: String?, extra: JsonObject? = null): String =
        buildJsonObject {
            put("ok", JsonPrimitive(true))
            put("page", JsonPrimitive(page.page))
            put("size", JsonPrimitive(page.size))
            put("total", JsonPrimitive(page.total))
            put("pages", JsonPrimitive(if (page.total == 0) 1 else (page.total + page.size - 1) / page.size))
            if (albumDir != null) put("dir", JsonPrimitive(albumDir))
            put("items", buildJsonArray {
                page.items.forEach { it ->
                    add(buildJsonObject {
                        put("user", JsonPrimitive(it.user))
                        put("name", JsonPrimitive(it.name))
                        put("ref", JsonPrimitive(it.ref))
                        put("size", JsonPrimitive(it.size))
                        put("mtime", JsonPrimitive(it.mtime))
                        put("pending", JsonPrimitive(it.pending))
                    })
                }
            })
            extra?.forEach { (k, v) -> put(k, v) }
        }.toString()
}
