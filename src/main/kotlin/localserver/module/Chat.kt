package localserver.module

import localserver.store.AlbumStore
import localserver.store.AvatarStore
import localserver.store.MuteStore
import localserver.store.PictureStore
import localserver.store.ReportStore
import localserver.types.Content
import localserver.types.Message
import localserver.types.ReplyRef
import localserver.utils.Logger
import localserver.utils.Time
import localserver.utils.Util

import io.ktor.server.auth.*
import io.ktor.server.request.*
import io.ktor.server.routing.*
import io.ktor.server.response.*
import io.ktor.server.websocket.*
import io.ktor.websocket.*
import io.ktor.http.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ClosedReceiveChannelException
import kotlinx.coroutines.launch
import kotlinx.serialization.json.*
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * 聊天模块的路由与会话管理。
 *
 * 图片的落盘/查找/迁移在 [PictureStore]（按用户分目录、内容寻址）。这里负责：
 * - WS 连接表与投递（一个 IP 可以有多条连接）
 * - 消息收发、撤回、历史读写
 * - 图片端点的 HTTP 外壳（`/img`、`/pictures`、`/savePicture`、`/deletePicture`）
 *
 * 鉴权：聊天页、历史读写、图片端点、WS 全在 `auth` 后面（`userList.json` 登记过的 IP，
 * 或 control 白名单，或带 `?p=` 口令）。放在同一层是为了「能进页面」与「能读写数据」用同一套判据 ——
 * 早先只有 `/chat`、`/whoami` 在 auth 后，其余全裸，等于页面白锁。
 * 例外：`/wsSever`、`/clients` 只是裸的服务信息文本，不含任何用户数据（连接数都不带 IP）。
 */
object Chat {

    /**
     * 在线连接。键是「每个 WS 连接一个」的 id，不是 IP。
     *
     * 早先用 IP 当键时，同一个人的第二个标签页会把第一个覆盖掉（第一个从此收不到任何消息），
     * 关掉任一标签页又会把还活着的那条连接从表里摘掉 —— 表现为静默失联直到 ping 超时。
     * 现在 IP 只是连接上的属性，一个 IP 可以有多条连接。
     *
     * 每条连接自带一个出站队列：投递方只入队、不等待，由该连接自己的发送协程按序写出。
     * 这同时解决两件事 —— 慢客户端拖不住别人（早先是 `clients.forEach { it.send() }` 串行 await），
     * 同一条连接上的消息也不会因为并发 send 而乱序（每次 `launch` 一个 send 就有这问题）。
     */
    private class Client(val id: String, val ip: String, val session: DefaultWebSocketServerSession) {
        /** 出站帧。容量给足：图片消息只是短引用，一条几十字节 */
        val outbox = Channel<String>(capacity = OUTBOX_CAPACITY)
    }

    /** 单连接的待发上限。排到这里还发不出去，说明对端已经不读了 */
    private const val OUTBOX_CAPACITY = 512

    private val clients = ConcurrentHashMap<String, Client>()

    /** 某个 IP 当前的所有连接（含自己发给自己时的那条） */
    private fun clientsOf(ip: String): List<Client> = clients.values.filter { it.ip == ip }

    /**
     * 把「你被禁言了 / 你被解除了」推给这个人的全部在线连接。
     *
     * Control 面板改完禁言后调它：被禁的人可能正开着聊天页，不推这一帧他就得等到
     * 打完一段话点发送、收到 err 才知道自己被禁了。
     *
     * 找不到这个人的连接（没在线）就什么都不做 —— 他下次打开页面会走 `/mute` 拿状态。
     */
    fun notifyMute(name: String, muted: MuteStore.Muted?) {
        val targets = clientsOfIpOf(name)
        if (targets.isEmpty()) return
        val frame = buildJsonObject {
            put("type", JsonPrimitive("muted"))
            put("muted", JsonPrimitive(muted != null))
            if (muted != null) {
                put("until", JsonPrimitive(muted.until))
                put("reason", JsonPrimitive(muted.reason))
                put("left", JsonPrimitive(MuteStore.remainingText(muted.until)))
            }
        }.toString()
        deliver(targets, frame)
    }

    /**
     * 当前在线的**连接**数（不是人数）。
     *
     * Control 面板要显示它，而 `/clients` 只回纯文本 "Connected clients: N"，
     * 前端再拿正则去抠一个数字太脆弱。同一个人开两个标签页算两条，这正是面板想看的量
     * （人数在 [onlineNames] 里，按名字去过重）。
     */
    fun onlineClients(): Int = clients.size

    /**
     * 当前在线的用户名。
     *
     * 按名字去重：同一个人开两个标签页只算一次（侧边栏那个绿点是「人」在不在线，
     * 不是「连接」有几条）。解析不出名字的 IP 直接跳过 —— 未登记客户端本来也发不了消息。
     */
    private fun onlineNames(): List<String> = clients.values
        .mapNotNull { runCatching { Util.getUserName(it.ip) }.getOrNull() }
        .distinct()
        .sorted()

    /**
     * 正在广播 presence 的标记。
     *
     * `deliver` 在队列满时会摘连接并补广播一次，而 `broadcastPresence` 自己就是走 `deliver`
     * 发的 —— 一个满队列的客户端会让两者互相调用。这个标记让内层那次广播直接跳过，
     * 外层那次本来就是最新名单，不会漏人。
     */
    private val presenceBroadcasting = java.util.concurrent.atomic.AtomicBoolean(false)

    /**
     * 广播在线名单。
     *
     * 只在连接/断开时各发一次（低频），整份替换而不是增量 —— 前端 `onlineSet` 就是一个
     * 集合，增量协议要处理乱序与丢帧，全量几十个字节反而更省心。
     * 帧形如 `{"type":"presence","names":["alice"]}`；老页面不认这个 type，
     * 它的 onmessage 走不到任何分支，等于忽略，所以不用给协议加版本。
     */
    private fun broadcastPresence() {
        presenceBroadcasting.set(true)
        try {
            val frame = buildJsonObject {
                put("type", JsonPrimitive("presence"))
                put("names", Json.encodeToJsonElement(onlineNames()))
            }.toString()
            deliver(clients.values.toList(), frame)
        } finally {
            presenceBroadcasting.set(false)
        }
    }

    fun Route.chatRoute() {
        chatPage()
        whoami()
        history()
        conversations()
        message()
        image()
        pictures()
        savePicture()
        deletePicture()
        avatars()
        avatarFile()
        setAvatar()
        deleteAvatar()
        members()
        muteState()
        migrateImages()
        migratePictures()
        serverInfo()
        clientCount()
    }

    // ===== 页面与历史 =====

    private fun Route.chatPage() = authenticate("auth") {
        get("/chat") {
            call.respondRedirect("/resources/chat.html")
        }
    }

    private fun Route.whoami() = authenticate("auth") {
        get("/whoami") {
            call.respondText(Util.getUserName(call.request.local.remoteAddress))
        }
    }

    private fun Route.history() = authenticate("auth") {
        get("/history") {
            val targetUser = call.parameters["targetuser"]
            val date = call.parameters["date"]?.takeIf { it.matches(Regex("\\d{4}-\\d{2}-\\d{2}")) }
            val current = Util.getUserName(call.request.local.remoteAddress)
            // 只认名字：userExists 连 IP 也算命中，填个内网地址就能过校验，
            // 之后 getUserIp 按名字查不到才炸 —— 这是「User is null!」的来源之一
            if (!targetUser.isNullOrEmpty() && !Util.nameExists(targetUser)) {
                call.respondText(
                    "私聊对象 '$targetUser' 不存在于用户列表，请确认名字正确或先添加该用户",
                    status = HttpStatusCode.BadRequest
                )
                return@get
            }
            val target = if (!targetUser.isNullOrEmpty()) Util.getTarget(current, targetUser) else date
            call.respondText(Util.getHistory(target))
        }
    }

    // 各历史文件的「最后一条消息」缓存：/conversations 会被前端每次 WS 重连调用，
    // 而它原本要把 message/ 下每个文件整份读盘 + 反序列化。归档一天一个文件、只增不减，
    // 久了就是每次重连都解析几十上百个文件。按 (长度, mtime) 命中即可复用。
    private val lastMsgCache = ConcurrentHashMap<String, Pair<Pair<Long, Long>, JsonObject?>>()

    // 群聊归档名就是日期（yyyy-MM-dd）；私聊归档名是 getTarget 排序后拼的「名A-名B」
    private val dateArchive = Regex("\\d{4}-\\d{2}-\\d{2}")

    // 会话列表：扫描 message/ 下的 history_*.json，返回 {today, names, last}：
    // names 为文件名（不含前缀与扩展名），供 chat.html 侧边栏区分群聊（yyyy-MM-dd）与私聊
    // （"名A-名B"，getTarget 排序后命名）；today 为服务端今天（Asia/Shanghai）；
    // last 为各会话最后一条消息的 {time, by, at}，供前端按"最后消息晚于已读时间且非自己/系统发送"点亮未读小红点
    //
    // 只回**与当前用户相关**的归档：日期群聊人人可见，私聊只回文件名含自己的。
    // 不过滤会同时坏两件事：① 把所有人私聊的档案名、最后活动时间、发送者与被 @ 名单
    // 摊给每个登录用户（正文读不到，但谁和谁在聊、几点聊的一清二楚）；② 前端 partnerOf
    // 取「第一个不等于我的段」，aa 收到 bb-cc 的 last 就会把 bb 那一项顶起来并亮红点，
    // 点进去却只有历史消息 —— 红点怎么点都消不干净。
    private fun Route.conversations() = authenticate("auth") {
        get("/conversations") {
            val all = File("message")
                .listFiles { f -> f.isFile && f.name.startsWith("history_") && f.name.endsWith(".json") }
                .orEmpty()
            // 解析不出当前用户时（走 ?p= 或 control 白名单进来的 IP 未必登记在 userList
            // 里，getUserName 会抛）只给群聊日期归档：宁缺勿漏，私聊一条都不放。
            // 用户名可以含 `-`（旧档遗留），所以用 partnerIn 回验，不能 split('-')。
            val me = runCatching { Util.getUserName(call.request.local.remoteAddress) }.getOrNull()
            val files = all.filter { f ->
                val base = f.historyName()
                dateArchive.matches(base) || (me != null && Util.partnerIn(base, me) != null)
            }
            val names = files.map { it.historyName() }.sorted()
            val last = buildMap {
                for (f in files) put(f.historyName(), f.lastMessageCached())
            }
            // 归档被删（deleteEmptyHistory）后别让缓存一直留着。
            // 按**全部**归档清而不是按过滤后的：这份缓存是进程级、按文件路径存的，
            // 若按当前用户的可见集清，别人那些文件每次请求都会把刚读到的条目挤掉。
            lastMsgCache.keys.retainAll(all.map { it.path }.toSet())
            call.respondText(
                buildJsonObject {
                    put("today", JsonPrimitive(Time.getCurrentDate()))
                    put("names", Json.encodeToJsonElement(names))
                    put("last", Json.encodeToJsonElement(last))
                }.toString(),
                contentType = ContentType.Application.Json
            )
        }
    }

    /** `history_<目标>.json` → `<目标>` */
    private fun File.historyName(): String = name.removePrefix("history_").removeSuffix(".json")

    /** 读 history 文件最后一条消息（time 与发送者 name）；文件损坏/为空返回 null（前端视为无未读） */
    private fun File.lastMessageCached(): JsonObject? {
        val stamp = length() to lastModified()
        lastMsgCache[path]?.let { if (it.first == stamp) return it.second }
        val value = lastMessage()
        lastMsgCache[path] = stamp to value
        return value
    }

    private fun File.lastMessage(): JsonObject? = try {
        val list = Util.historyJson.decodeFromString<MutableList<Message>>(readText().trimStart('\uFEFF'))
        val m = list.lastOrNull() ?: return null
        buildJsonObject {
            put("time", JsonPrimitive(m.time))
            put("by", JsonPrimitive(m.name))
            // 最后一条里 @ 了谁：只回名字集合、不回正文。
            // 侧边栏据此把红点升级成「@」胶囊；不回整段文本是为了别把所有人的
            // 私聊内容随 /conversations 一遍遍摊给每个登录用户（虽然 /history 本来就能读）
            put("at", Json.encodeToJsonElement(mentionsIn(m.text)))
        }
    } catch (e: Exception) {
        Logger.error("Failed to parse ${name}: ${e.message}")
        null
    }

    /// 从文本里找出 @了哪些已登记用户
    ///
    /// 两条规则与前端 renderText 保持一致（两边算出来的结果不同步会出现
    /// 「侧边栏挂了 @ 胶囊、气泡里却没高亮」这种自相矛盾的画面）：
    /// - 长名优先：`@张三丰` 不能被当成 `@张三`
    /// - 名字后面紧跟字母/数字/下划线/汉字就不算命中：`@bob123` 不是 `@bob`
    private fun mentionsIn(text: String): List<String> {
        if (!text.contains('@')) return emptyList()
        val names = Util.getUserList().mapNotNull { it.name?.takeIf { n -> n.isNotBlank() } }
            .distinct()
            .sortedByDescending { it.length }
        // 输出按名字排序：长度倒序只用于"长名优先"的匹配过程，
        // 结果顺序若也跟着长度走，前端对比/测试都得猜，没必要
        return names.filter { name -> isMentioned(text, name) }.sorted()
    }

    private fun isMentioned(text: String, name: String): Boolean {
        val token = "@$name"
        var from = 0
        while (from <= text.length - token.length) {
            val at = text.indexOf(token, from)
            if (at < 0) return false
            val next = at + token.length
            if (next >= text.length || !isWordChar(text[next])) return true
            from = at + 1
        }
        return false
    }

    /// 与前端 `/[A-Za-z0-9_\u4e00-\u9fa5]/` 对齐：ASCII 字母数字下划线 + 中日韩统一表意文字
    private fun isWordChar(c: Char): Boolean =
        c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c == '_' || c in '\u4e00'..'\u9fa5'

    // ===== 图片 HTTP 端点 =====

    // 图片懒加载：/img/<sha256>.<ext>
    // 路径必须严格匹配 64 位十六进制 + 短扩展名，防路径穿越。
    // 图片按用户分目录存，但 URL 里不带用户，所以按文件名在各子目录里找（见 PictureStore.find）
    private fun Route.image() = authenticate("auth") {
        get("/img/{*}") {
            // 尾段参数名即 "*"（路径里 /img/ 后的整段）
            val name = call.parameters["*"].orEmpty()
            if (!PictureStore.IMAGE_NAME.matches(name)) {
                call.respondText("image not found", status = HttpStatusCode.NotFound)
                return@get
            }
            // 被封禁的图一律不再提供：封禁时已经尽力删掉磁盘上的副本，这里是兜底 ——
            // 删失败（文件被占用、只读盘）时也不能让它继续被任何人的 <img> 拉下来。
            //
            // 注意浏览器那层拦不住：/img 的响应带一年 immutable，举报前已经看过的客户端
            // 仍会从自己的 HTTP 缓存里画出这张图，服务端没有任何办法回收。
            // 真正让它"消失"的是被撤回的那条消息（前端不再有节点去请求它）。
            if (ReportStore.isBanned(name)) {
                call.response.header(HttpHeaders.CacheControl, "public, max-age=300")
                call.respondText("image not found", status = HttpStatusCode.NotFound)
                return@get
            }
            val file = PictureStore.find(name)
            if (file == null) {
                // 图片被删后文件名是内容哈希、永远不会再出现，但浏览器没有缓存头就会每次进页面
                // 重新请求一遍 404（实测聊天页每轮都发）。给个短缓存，删图后最多 5 分钟内不再问。
                call.response.header(HttpHeaders.CacheControl, "public, max-age=300")
                call.respondText("image not found", status = HttpStatusCode.NotFound)
                return@get
            }
            // 文件名是内容寻址的（sha256），同一 URL 的字节永不改变，所以可以放心长缓存。
            // 不加这条时 Ktor 的 respondFile 只回 Content-Type/Content-Length，浏览器拿不到
            // Cache-Control/ETag/Last-Modified 就认为不可缓存 —— 列表里缩略图已经下过一遍的字节
            // 全白费，点开全屏查看器（新 <img> 用同一个 src）还得整张重新下。
            call.response.header(HttpHeaders.CacheControl, "public, max-age=31536000, immutable")
            // 用户的字节由服务端原样返回，强制浏览器按 Content-Type 处理、不许嗅探成 HTML
            call.response.header("X-Content-Type-Options", "nosniff")
            call.respondFile(file)
        }
    }

    // 图片列表：GET /pictures?limit=60 → 当前用户自己目录下的图片，供聊天页"从缓存中选取"用。
    // 只列自己的：每个人只能看到/发送自己保存过的图。按修改时间倒序（新存的排前面）；
    // 只返回名字与元数据，缩略图仍走 /img/<name> 由浏览器缓存，避免把 base64 塞进 JSON。
    private fun Route.pictures() = authenticate("auth") {
        get("/pictures") {
            val limit = (call.parameters["limit"]?.toIntOrNull() ?: 60).coerceIn(1, 200)
            // 相册页的「从表情包收录」面板也拉这个端点，它会带上 album 页的 WS 令牌；
            // 走本机反代进来的客户端只有这样才看得见自己的表情包（见 Album.claimIp）。
            // 令牌只在 album 页签发、也只有 album 页会用，聊天页不传就退回源地址。
            val user = PictureStore.userOf(Album.claimIp(call.parameters["ct"], call.request.local.remoteAddress))
            // 被封禁的图不列进「从缓存选取」：文件已经删了，列出来也是裂图，
            // 点「发送」还会被服务端拒掉（见 handleSend 的 Banned 分支）
            val bannedNow = ReportStore.banned().toSet()
            val files = PictureStore.userDir(user)
                .listFiles { f -> f.isFile && PictureStore.IMAGE_NAME.matches(f.name) }
                .orEmpty()
                .filter { it.name !in bannedNow }
                .sortedByDescending { it.lastModified() }
            val items = files.take(limit).map { f ->
                buildJsonObject {
                    put("name", JsonPrimitive(f.name))
                    put("ref", JsonPrimitive("/img/${f.name}"))
                    put("size", JsonPrimitive(f.length()))
                    put("mtime", JsonPrimitive(f.lastModified()))
                }
            }
            call.respondText(
                buildJsonObject {
                    // 回给前端的 dir 是相对路径（不含绝对盘符），仅用于提示文案
                    put("dir", JsonPrimitive(PictureStore.DIR + "/" + user))
                    put("user", JsonPrimitive(user))
                    put("total", JsonPrimitive(files.size))
                    put("items", Json.encodeToJsonElement(items))
                }.toString(),
                contentType = ContentType.Application.Json
            )
        }
    }

    // 保存图片：全屏查看器「保存」按钮的落盘端点。POST JSON {"data":"data:image/png;base64,..."}
    // 前端把当前查看的图片读成 dataURL 后发来（聊天图与 B 站代理图同一条路径），
    // 复用 PictureStore 的 mime 白名单 + SHA-256 去重；
    // 该图若本来就来自缓存，哈希相同 → 直接命中已存在的文件，不产生副本。
    // 只收白名单图片类型、单张 ≤10MB，目录名由当前 IP 推导、文件名由内容哈希决定，请求无法控制落盘路径。
    private fun Route.savePicture() = authenticate("auth") {
        post("/savePicture") {
            val tooLarge = """{"ok":false,"error":"图片过大（上限 10MB）"}"""
            val declared = call.request.headers[HttpHeaders.ContentLength]?.toLongOrNull()
            if (declared != null && declared > PictureStore.MAX_B64_BYTES) {
                call.respondText(tooLarge, contentType = ContentType.Application.Json,
                    status = HttpStatusCode.PayloadTooLarge)
                return@post
            }
            val body = call.receiveText()
            if (body.length > PictureStore.MAX_B64_BYTES) {
                call.respondText(tooLarge, contentType = ContentType.Application.Json,
                    status = HttpStatusCode.PayloadTooLarge)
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
            // 落点改成了相册：保存先提交到 cache/album/review/（等 control 审核），
            // 表情包目录 cache/picture/ 只放"从相册移过来"的那份，不再由这里写。
            val user = PictureStore.userOf(Album.claimIp(call.parameters["ct"], call.request.local.remoteAddress))
            val result = when (val r = AlbumStore.submit(dataUrl, user, "save")) {
                is AlbumStore.Submit.Ok -> r
                AlbumStore.Submit.Banned -> {
                    call.respondText(
                        """{"ok":false,"error":"这张图已被举报并撤下，不能再保存"}""",
                        contentType = ContentType.Application.Json, status = HttpStatusCode.Forbidden
                    )
                    return@post
                }
                AlbumStore.Submit.Invalid, AlbumStore.Submit.Missing -> {
                    call.respondText(
                        """{"ok":false,"error":"无效图片：需为 data:image/(png|jpeg|webp|gif|bmp|avif);base64,，且不超过 10MB"}""",
                        contentType = ContentType.Application.Json, status = HttpStatusCode.BadRequest
                    )
                    return@post
                }
            }
            Logger.debug("savePicture: ${result.name} (existed=${result.existed}, approved=${result.approved})")
            // 已审核进相册的给相册地址，还在审核区的给审核区地址 —— 前端据此提示不同的话
            val ref = if (result.approved) {
                "/album/img/${AlbumStore.dirNameOf(user)}/${result.name}"
            } else {
                "/album/img/${AlbumStore.REVIEW}/${result.name}"
            }
            call.respondText(
                buildJsonObject {
                    put("ok", JsonPrimitive(true))
                    put("ref", JsonPrimitive(ref))
                    put("name", JsonPrimitive(result.name))
                    put("dir", JsonPrimitive(if (result.approved) {
                        AlbumStore.ROOT + "/" + AlbumStore.dirNameOf(user)
                    } else {
                        AlbumStore.ROOT + "/" + AlbumStore.REVIEW
                    }))
                    put("user", JsonPrimitive(user))
                    put("existed", JsonPrimitive(result.existed))
                    // approved=false 表示进了审核区，页面要说"已提交，等待审核"
                    put("approved", JsonPrimitive(result.approved))
                    put("pending", JsonPrimitive(!result.approved))
                }.toString(),
                contentType = ContentType.Application.Json
            )
        }
    }

    // 删除图片：图片选择面板里点「删除」时调用。POST JSON {"name":"<sha256>.<ext>"}
    // 只删当前用户自己目录里的文件 —— 别人目录里即使有同名文件也不碰（文件名是内容哈希，
    // 同一份内容可能被多个人各自保存过，删自己的那份不该影响别人）。
    // 用 POST 而非 GET：这是有副作用的操作，避免被预取/图片标签顺手触发。
    private fun Route.deletePicture() = authenticate("auth") {
        post("/deletePicture") {
            val user = PictureStore.userOf(call.request.local.remoteAddress)
            val name = runCatching {
                Json.parseToJsonElement(call.receiveText()).jsonObject["name"]?.jsonPrimitive?.content
            }.getOrNull()
            // 文件名必须符合内容寻址格式，顺带挡掉 ../ 之类的路径穿越
            if (name.isNullOrEmpty() || !PictureStore.IMAGE_NAME.matches(name)) {
                call.respondText("""{"ok":false,"error":"图片名不合法"}""",
                    contentType = ContentType.Application.Json, status = HttpStatusCode.BadRequest)
                return@post
            }
            val file = File(PictureStore.userDir(user), name)
            if (!file.isFile) {
                call.respondText("""{"ok":false,"error":"图片不存在（可能已被删除）"}""",
                    contentType = ContentType.Application.Json, status = HttpStatusCode.NotFound)
                return@post
            }
            val deleted = file.delete()
            Logger.debug("deletePicture: $user/$name deleted=$deleted")
            call.respondText(
                buildJsonObject {
                    put("ok", JsonPrimitive(deleted))
                    put("name", JsonPrimitive(name))
                    put("user", JsonPrimitive(user))
                    // 删失败（文件被占用等）时给个原因，前端好提示
                    if (!deleted) put("error", JsonPrimitive("文件被占用，删除失败"))
                }.toString(),
                contentType = ContentType.Application.Json,
                status = if (deleted) HttpStatusCode.OK else HttpStatusCode.InternalServerError
            )
        }
    }

    // ===== 头像 =====

    // 头像列表：GET /avatars → {"me":"<我的用户名>","items":{"<用户名>":"/img/<name>"}}
    // 前端渲染每条消息时按 msg.name 查这张表；查不到就用默认首字头像。
    // 一次回全部（用户数是个位到十位数，几十字节一条），比每条消息单独请求划算得多。
    private fun Route.avatars() = authenticate("auth") {
        get("/avatars") {
            val me = runCatching { Util.getUserName(call.request.local.remoteAddress) }.getOrNull()
            val items = AvatarStore.all()
            call.respondText(
                buildJsonObject {
                    put("me", JsonPrimitive(me.orEmpty()))
                    put("items", buildJsonObject {
                        items.forEach { (user, ref) -> put(user, JsonPrimitive(ref)) }
                    })
                }.toString(),
                contentType = ContentType.Application.Json
            )
        }
    }

    // 我的头像文件：GET /avatar → 直接回当前 IP 对应用户头像的图片字节。
    // 用户名只从源地址推导、不接受参数 —— 写头像（/setAvatar）也是同一套推导，
    // 两边必须一致，否则自己设的图自己取不到。
    // 未设置头像、图已被删、记录损坏都回 404 —— 服务端不生成图片，默认首字头像由调用方自己画。
    private fun Route.avatarFile() = authenticate("auth") {
        get("/avatar") {
            val user = PictureStore.userOf(call.request.local.remoteAddress)
            val ref = AvatarStore.get(user)
            val file = ref?.let { PictureStore.find(it.substringAfterLast('/')) }
            if (file == null) {
                call.respondText("avatar not found", status = HttpStatusCode.NotFound)
                return@get
            }
            // 换头像后 URL 不变（不像 /img 是内容寻址），故不能给 immutable，只短缓存
            call.response.header(HttpHeaders.CacheControl, "public, max-age=60")
            call.response.header("X-Content-Type-Options", "nosniff")
            call.respondFile(file)
        }
    }

    // 设置头像：POST /setAvatar JSON {"name":"<sha256>.<ext>"}
    // 只接受自己 cache/picture/<用户名>/ 里已有的文件（面板里挑的那张），不复制字节、不接收 base64。
    private fun Route.setAvatar() = authenticate("auth") {
        post("/setAvatar") {
            val user = PictureStore.userOf(call.request.local.remoteAddress)
            val name = runCatching {
                Json.parseToJsonElement(call.receiveText()).jsonObject["name"]?.jsonPrimitive?.content
            }.getOrNull()
            if (name.isNullOrEmpty() || !PictureStore.IMAGE_NAME.matches(name)) {
                call.respondText("""{"ok":false,"error":"图片名不合法"}""",
                    contentType = ContentType.Application.Json, status = HttpStatusCode.BadRequest)
                return@post
            }
            // gif 单独回一条明确的原因：它名字合法、图也确实在自己库里的，
            // 落到下面那句「不在你的图片库里」会让人以为文件找不到。
            if (!AvatarStore.isAllowedName(name)) {
                call.respondText("""{"ok":false,"error":"头像不支持 GIF 动图，请选一张静态图片"}""",
                    contentType = ContentType.Application.Json, status = HttpStatusCode.BadRequest)
                return@post
            }
            val ref = AvatarStore.set(user, name)
            if (ref == null) {
                call.respondText("""{"ok":false,"error":"这张图不在你的图片库里，请先保存再设为头像"}""",
                    contentType = ContentType.Application.Json, status = HttpStatusCode.NotFound)
                return@post
            }
            Logger.debug("setAvatar: $user -> $name")
            call.respondText(
                """{"ok":true,"user":${jsonStr(user)},"ref":${jsonStr(ref)}}""",
                contentType = ContentType.Application.Json
            )
        }
    }

    // 清除头像：POST /deleteAvatar → 回默认首字头像
    private fun Route.deleteAvatar() = authenticate("auth") {
        post("/deleteAvatar") {
            val user = PictureStore.userOf(call.request.local.remoteAddress)
            val ok = AvatarStore.clear(user)
            call.respondText(
                """{"ok":$ok,"user":${jsonStr(user)}}""",
                contentType = ContentType.Application.Json,
                status = if (ok) HttpStatusCode.OK else HttpStatusCode.InternalServerError
            )
        }
    }

    // ===== @ 提及 =====

    // 成员名单：GET /members → {"me":"<我的名字>","names":["alice","bob"]}
    //
    // 只回**名字**，不回 IP。/userList 那份是 IP→名字的完整映射（而且要 control 才该看），
    // 输入框里补全 @ 只需要一串名字，没理由把内网地址摊给每个聊天的人。
    // 名字本身已经是全站公开的：谁发过言，气泡上就写着谁。
    private fun Route.members() = authenticate("auth") {
        get("/members") {
            val me = runCatching { Util.getUserName(call.request.local.remoteAddress) }.getOrNull()
            val names = Util.getUserList()
                .mapNotNull { it.name?.takeIf { n -> n.isNotBlank() } }
                .distinct()
                .sorted()
            call.respondText(
                buildJsonObject {
                    put("me", JsonPrimitive(me.orEmpty()))
                    put("names", Json.encodeToJsonElement(names))
                }.toString(),
                contentType = ContentType.Application.Json
            )
        }
    }

    /**
     * 我自己是否被禁言（`auth` 鉴权，只回自己的状态）。
     *
     * 禁言只拦「发」，不拦「看」：被禁的人照常收消息、看历史，只是输入框要置灰。
     * 页面靠这个端点知道该不该拦，而不是等服务端回一条 err 才发现 —— 后者要等到
     * 用户打完一整段话点发送才告诉他，那段话就白写了。
     */
    private fun Route.muteState() = authenticate("auth") {
        get("/mute") {
            val me = runCatching { Util.getUserName(call.request.local.remoteAddress) }.getOrNull()
            val muted = me?.let { MuteStore.active(it) }
            call.respondText(
                buildJsonObject {
                    put("muted", JsonPrimitive(muted != null))
                    if (muted != null) {
                        put("until", JsonPrimitive(muted.until))
                        put("reason", JsonPrimitive(muted.reason))
                        // 剩余时长由服务端算：客户端的时钟可能差几分钟，禁言是服务端时间说了算
                        put("left", JsonPrimitive(MuteStore.remainingText(muted.until)))
                    }
                }.toString(),
                contentType = ContentType.Application.Json
            )
        }
    }

    /** 把一个字符串编成 JSON 字面量（用户名里可能有引号、中文） */
    private fun jsonStr(s: String): String = JsonPrimitive(s).toString()

    // 一次性迁移端点（control 鉴权）：/migratePictures
    // 把旧版直接摊在 cache/ 根下的 <sha256>.<ext> 图片搬进 cache/picture/（新目录）。
    // 幂等：新目录已有同名文件时只删旧文件（内容哈希相同必然重复）；非图片文件一概不动。
    private fun Route.migratePictures() = authenticate("control") {
        get("/migratePictures") {
            call.respondText(Json.encodeToString(PictureStore.migrateFromCacheRoot()))
        }
    }

    // 一次性迁移端点（control 鉴权）：/migrateImages
    // 扫描 message/history_*.json 里的 ImageB64:dataURL 旧消息，把 base64 图片落盘，
    // 并把存档 text 改写为 ImageRef:/img/<sha256>.<ext>。幂等：已 ImageRef: 的不重复处理，
    // 同一 base64 去重只落盘一次；只回写有改动的文件。跑完可不再访问。
    private fun Route.migrateImages() = authenticate("control") {
        get("/migrateImages") {
            val files = File("message")
                .listFiles { f -> f.isFile && f.name.startsWith("history_") && f.name.endsWith(".json") }
                .orEmpty()
            var migrated = 0
            var dropped = 0
            for (f in files) {
                val text = f.readText().trimStart('\uFEFF')
                if (text.isBlank()) continue
                val original = Util.historyJson.decodeFromString<MutableList<Message>>(text)
                var changed = false
                val result = original.mapNotNull { m ->
                    if (m.text.startsWith("ImageB64:")) {
                        when (val r = PictureStore.save(m.text.removePrefix("ImageB64:"))) {
                            is PictureStore.SaveResult.Ok -> {
                                changed = true
                                migrated++
                                Message(m.name, m.time, r.saved.ref)
                            }
                            // 被封禁的图（举报后又被这轮迁移碰到）：存档里那条直接删掉，
                            // 否则迁移会把一张已经撤下的图重新落盘回来
                            PictureStore.SaveResult.Banned -> {
                                changed = true
                                dropped++
                                null
                            }
                            PictureStore.SaveResult.Invalid -> m // 解析不出 mime 保持原样
                        }
                    } else m
                }
                if (changed) f.writeText(Util.prettyJson.encodeToString(result))
            }
            call.respondText(Json.encodeToString(mapOf("files" to files.size, "migrated" to migrated, "dropped" to dropped)))
        }
    }

    private fun Route.serverInfo() = get("/wsSever") {
        call.respondText(
            """
            WebSocket Chat Server
            Connect to: ws://localhost:1919/ws
            Active clients: ${clients.size}
            """.trimIndent()
        )
    }

    // 在线连接数（不列 IP：这个端点没有鉴权，内网 IP 列表没必要暴露给任何访问者）
    private fun Route.clientCount() = get("/clients") {
        call.respondText("Connected clients: ${clients.size}")
    }

    // ===== WebSocket =====

    private fun Route.message() = authenticate("auth") {
        webSocket("/message") {
            val ip = call.request.local.remoteAddress
            val clientId = ip + "#" + java.util.UUID.randomUUID().toString().take(8)
            val me = Client(clientId, ip, this)
            clients[clientId] = me
            // 新连接落地就广播一次：连上的这个客户端自己也收得到，
            // 于是「刚打开页面时没有绿点、要等别人上下线才亮」这个空窗就不存在了
            broadcastPresence()
            //Logger.debug("Client $clientId connected. Total clients: ${clients.size}")

            // 本连接的发送协程：按入队顺序逐条写出（保证同一连接上的消息不乱序）。
            // 写失败（客户端已断）就关掉队列并摘表；读循环随后会因 incoming 关闭而退出
            val writer = launch {
                try {
                    for (frame in me.outbox) me.session.send(frame)
                } catch (e: Exception) {
                    //Logger.debug("Writer for $clientId stopped: ${e.message}")
                } finally {
                    // 队列被 deliver 关掉（对端不读了）时这条连接也要算下线；
                    // 已经在读循环那边摘过表就返回 null，别重复广播（presence 帧不贵，但没必要发两遍）
                    if (clients.remove(clientId) != null) broadcastPresence()
                    me.outbox.close()
                }
            }

            try {
                for (frame in incoming) {
                    if (frame !is Frame.Text) continue
                    // 单帧解析失败只丢这一帧：整块 try 会把一个坏帧升级成整条连接断开
                    val json = try {
                        Json.decodeFromString<Content>(frame.readText())
                    } catch (e: Exception) {
                        Logger.error("Bad frame from $clientId: ${e.message}")
                        continue
                    }
                    val current = try {
                        Util.getUserName(ip)
                    } catch (e: Exception) {
                        err(me, "", "当前 IP 未登记用户名，无法发送消息")
                        continue
                    }
                    when (json.type) {
                        "send" -> handleSend(me, json, current)
                        // 超窗的撤回不回 err 就成了「点了没反应」：前端渲染时不会挂按钮，
                        // 但一直开着的页面里那个旧按钮还在，点下去总得给个说法
                        "del" -> if (Time.withinTwoMin(json.time)) {
                            handleDel(me, json, current)
                        } else {
                            err(me, current, "超过 2 分钟，无法撤回", json.sendTo)
                        }
                        "report" -> handleReport(me, json, current)
                    }
                }
            } catch (e: ClosedReceiveChannelException) {
                //Logger.debug("Client $clientId disconnected")
            } catch (e: Exception) {
                Logger.error("Error with client $clientId: ${e.message}")
            } finally {
                // 只摘自己这一条：早先按 IP 删会把同一个人的其他标签页一起摘掉
                clients.remove(clientId)
                // 读循环结束 = 这条连接不会再有人读：关掉队列并停掉发送协程，避免协程泄漏
                me.outbox.close()
                writer.cancel()
                // 摘表之后再广播：这个人如果还开着别的标签页，他仍然留在名单里
                broadcastPresence()
                //Logger.debug("Client $clientId removed. Total clients: ${clients.size}")
            }
        }
    }

    // ===== 消息处理 =====

    /**
     * 给若干条连接投递一帧：只入队，不等待对方的写。
     *
     * 一个卡住（或已死）的连接不会拖住其他人的消息，也不会拖住发送者自己的读循环。
     * 队列满了说明对端已经不读了，摘掉它 —— 留着只会一直堆积。
     */
    private fun deliver(targets: Collection<Client>, frame: String) {
        var dropped = false
        for (c in targets) {
            if (c.outbox.trySend(frame).isFailure) {
                Logger.debug("Outbox full for ${c.id}, dropping connection")
                if (clients.remove(c.id, c)) dropped = true
                c.outbox.close()
            }
        }
        // 被摘掉的连接算下线，得让别人的绿点跟着灭。
        // 内层（broadcastPresence 自己触发的那次）不再递归，见 presenceBroadcasting
        if (dropped && !presenceBroadcasting.get()) broadcastPresence()
    }

    /** 只回给发送者一个人的错误提示（同样走出站队列，保证与消息的顺序一致） */
    private fun err(
        to: Client,
        current: String,
        text: String,
        sendTo: String? = null
    ) = deliver(listOf(to), Json.encodeToString(Content("err", current, Time.getCurrentTimeWithDate(), text, sendTo)))

    /**
     * 这条消息该发给谁：群聊是所有人；私聊是对方的全部连接 ∪ 自己的全部连接。
     *
     * 解析不出对方的 IP（名字不在名单里、或名单刚被改名/删掉）时**只影响发给谁**，
     * 不能让异常冒到读循环把整条连接拆了 —— 那是「User is null!」把用户踢下线的老路径。
     * 这种情况下至少把自己这条回执发回去，发送者的页面照常显示，不是静默失败。
     */
    private fun targetsFor(me: Client, sendTo: String?): List<Client> =
        if (sendTo.isNullOrEmpty()) clients.values.toList()
        // 自己发给自己时两边是同一批 IP，按 id 去重后每部设备只收一次；
        // 多标签页时自己的另一个标签页也能同步看到。
        else {
            val otherIp = runCatching { Util.getUserIp(sendTo) }.getOrNull()
            (otherIp?.let { clientsOf(it) }.orEmpty() + clientsOf(me.ip)).distinctBy { it.id }
        }

    /**
     * 一条 `send` 消息：校验私聊对象与图片引用，落历史并广播。
     *
     * 图片只存档与广播短引用 `ImageRef:/img/<name>`：
     * - `ImageB64:` 解码落盘到发送者自己的目录（内容哈希去重）
     * - `ImageRef:` 从「缓存图片」面板挑的图，只校验文件真在自己目录里、原样转发
     */
    private fun handleSend(me: Client, json: Content, current: String) {
        val sendTo = json.sendTo
        // 禁言只拦「发」，不拦「看」与「撤回」：能读历史、能收回自己说错的话，
        // 但新消息一律挡住。判定在**服务端**，前端置灰只是提示 —— 被禁的人手搓一个
        // WS 帧也发不出去。图片走同一个入口，所以文字与图片一起被拦。
        MuteStore.active(current)?.let { mute ->
            err(me, current, "你已被禁言，${MuteStore.remainingText(mute.until)}后恢复" +
                (if (mute.reason.isNotBlank()) "（原因：${mute.reason}）" else ""), sendTo)
            return
        }
        // 私聊对象不在用户列表时直接回 err，避免 getUserIp 抛异常导致整个连接被断开。
        // 必须按**名字**校验：userExists 连 IP 也算命中，往输入框里填个内网地址就能过这一关，
        // 消息先落盘（archive 里多出一份 history_192.168.3.32-我.json），广播时 getUserIp
        // 按名字查不到才抛 "User is null!" —— 连接被拆、消息却已经进存档。
        if (!sendTo.isNullOrEmpty() && !Util.nameExists(sendTo)) {
            err(me, current, "私聊对象 '$sendTo' 不是已登记的用户名（这里填名字，不是 IP），请用侧边栏或 @ 选择", sendTo)
            return
        }

        var imageRef: String? = null
        if (json.text.startsWith("ImageB64:")) {
            when (val r = PictureStore.save(json.text.removePrefix("ImageB64:"), PictureStore.userOf(me.ip))) {
                is PictureStore.SaveResult.Ok -> imageRef = r.saved.ref
                PictureStore.SaveResult.Banned -> {
                    err(me, current, "这张图已被举报并撤下，不能再发送", sendTo)
                    return
                }
                PictureStore.SaveResult.Invalid -> {
                    err(me, current, "图片消息无效：仅支持 png/jpeg/webp/gif/bmp/avif，且不超过 10MB", sendTo)
                    return
                }
            }
        } else if (json.text.startsWith("ImageRef:")) {
            // 只允许发自己的图 —— 别人的图连名字都不该被拿来转发
            val name = json.text.removePrefix("ImageRef:").substringAfterLast('/')
            // 黑名单先判：封禁会删文件，但删失败（占用/只读盘）或迁移刚把它写回来时，
            // 文件仍可能躺在磁盘上，那种情况下"文件存在"就当合法转发会把封禁绕过去
            if (PictureStore.IMAGE_NAME.matches(name) && ReportStore.isBanned(name)) {
                err(me, current, "这张图已被举报并撤下，不能再发送", sendTo)
                return
            }
            val cached = PictureStore.IMAGE_NAME.matches(name) &&
                File(PictureStore.userDir(PictureStore.userOf(me.ip)), name).isFile
            if (!cached) {
                err(me, current, "缓存里没有这张图片了，请刷新列表后重选", sendTo)
                return
            }
            imageRef = "ImageRef:/img/$name"
        }

        val textToSend = imageRef ?: json.text
        val now = Time.getCurrentTimeWithDate()
        // 回复引用：只留一小段文本快照，并做长度截断。发送者自己伪造的 reply 也照收 ——
        // 它只是气泡里的一块引用文字（前端用 textContent 渲染），不参与任何权限判断。
        val reply = json.reply?.takeIf { it.name.isNotBlank() && it.time.isNotBlank() }?.let {
            ReplyRef(it.name, it.time, it.text.take(ReplyRef.TEXT_LIMIT))
        }
        // 先落盘再广播：反过来的话，收到消息的一方立刻点「刷新」会看不到这条
        // （/history 读的正是还没写进去的归档），看着像消息丢了。
        // 顺序反过来也意味着进程在两步之间挂掉时，这条消息在存档里凭空消失。
        //
        // 但存档失败不能把连接带走：读写异常若直接冒到读循环的 catch(Exception)，
        // 那条连接就被关了，之后每次重连再发还是撞同一个坏文件、还是断 —— 表现为
        // 「聊天突然发不出任何消息」。这里兜住、回一条 err 让用户看见原因。
        val target = if (sendTo.isNullOrEmpty()) null else Util.getTarget(current, sendTo)
        try {
            Util.addHistory(Message(current, now, textToSend, reply), target)
        } catch (e: Exception) {
            Logger.error("Failed to archive message from $current: ${e.message}")
            err(me, current, "消息未能存档（聊天记录文件损坏或不可写），已取消发送", sendTo)
            return
        }
        deliver(targetsFor(me, sendTo), Json.encodeToString(Content("send", current, now, textToSend, sendTo, reply)))
    }

    /**
     * 一条 `report` 消息：举报某条图片消息。
     *
     * 前端只说「我举报 <发送者> <时间> 那条」，**不说图片文件名** —— 让客户端指定要删的
     * 文件名，等于给它一个「报谁的名字就删谁的图」的后门。文件名一律由服务端从存档里
     * 读出来的那条消息解析。
     *
     * 累计规则见 [ReportStore]：6 个不同用户，或 1 个 control 用户（[Control.allowed]
     * 的 IP 前缀白名单，与 `/canControl`、视频限速豁免同一份判据）。
     * 到底后：删盘上所有副本 → 把引用它的消息从全部存档里抹掉 → 广播 `del` → 记进黑名单
     * （[PictureStore.saveBytes] 与 `/img` 都会挡住这张图）。
     */
    private fun handleReport(me: Client, json: Content, current: String) {
        val sendTo = json.sendTo
        // 只认「发送者 + 时间」定位消息；找不到就是过期视图（那条已经被撤回了）
        val found = Util.findMessage(json.name, json.time)
        if (found == null) {
            err(me, current, "这条消息已经不存在了", sendTo)
            return
        }
        val (base, msg) = found
        // 私聊归档只有那两个人能举报：不然随便填个"某人 某时刻"就能报掉一场自己看不到的对话
        if (!Regex("\\d{4}-\\d{2}-\\d{2}").matches(base) && Util.partnerIn(base, current) == null) {
            err(me, current, "这条消息不属于你能看到的会话", sendTo)
            return
        }
        // 文字消息没什么可举报的：本功能只管图片（图片有独立的文件可删、有哈希可永久封禁）
        val imageName = msg.text.removePrefix("ImageRef:").substringAfterLast('/')
            .takeIf { msg.text.startsWith("ImageRef:") && PictureStore.IMAGE_NAME.matches(it) }
        if (imageName == null) {
            err(me, current, "只能举报图片消息", sendTo)
            return
        }
        // 自己发的图不必举报（自己撤回就行），允许的话就成了「一个人点三下封掉自己的图」，
        // 平白占一份举报计数
        if (msg.name == current) {
            err(me, current, "不能举报自己发的图片，需要的话直接撤回", sendTo)
            return
        }

        val control = runCatching { Control.allowed(me.ip) }.getOrDefault(false)
        val result = ReportStore.report(imageName, current, control)
        if (!result.banned) {
            // 还没到阈值：只回给举报者本人，别广播（谁举报了谁是隐私）
            deliver(listOf(me), Json.encodeToString(
                Content("reported", current, Time.getCurrentTimeWithDate(), "已收到举报，正在核实", sendTo)
            ))
            return
        }

        // 到阈值了：删图 → 清存档 → 广播撤回
        val removedFiles = PictureStore.deleteEverywhere(imageName)
        val removedMsgs = runCatching { Util.purgeImageRef(imageName) }.getOrElse {
            Logger.error("purgeImageRef failed for $imageName: ${it.message}")
            emptyList()
        }
        Logger.debug("Image $imageName banned: files=$removedFiles messages=${removedMsgs.size}")
        for ((archiveBase, m) in removedMsgs) {
            deliver(
                recipientsOfArchive(archiveBase, m.name),
                Json.encodeToString(Content("del", m.name, m.time, m.text, sendToOfArchive(archiveBase, m.name)))
            )
        }
        // 一条消息都没删掉（比如那张图只在缓存里、没发过）也要给个回执，否则点完没反应
        if (removedMsgs.isEmpty()) {
            deliver(listOf(me), Json.encodeToString(
                Content("reported", current, Time.getCurrentTimeWithDate(), "该图片已被撤下", sendTo)
            ))
        }
    }

    /**
     * 一封归档的所有在线读者：日期档是群聊（全体连接），私聊档只有那两个人。
     *
     * **不能用 [targetsFor]**：它的私聊分支是按「发起这次操作的人」算对方的，
     * 举报者自己并不一定是那场对话的参与者 —— 拿举报者的 IP 去算，会漏发真正的当事人，
     * 反而把撤回通知发给一个和这条消息无关的人。
     */
    private fun recipientsOfArchive(base: String, speaker: String): List<Client> {
        if (Regex("\\d{4}-\\d{2}-\\d{2}").matches(base)) return clients.values.toList()
        val other = Util.partnerIn(base, speaker) ?: return clients.values.toList()
        return (clientsOfIpOf(speaker) + clientsOfIpOf(other)).distinctBy { it.id }
    }

    /** 某个用户名当前的所有连接；名字查不到（刚被删/改名）就退化为空，别抛 */
    private fun clientsOfIpOf(name: String): List<Client> =
        runCatching { clientsOf(Util.getUserIp(name)) }.getOrDefault(emptyList())

    /**
     * 从归档基名反推出广播用的 `sendTo`：日期档是群聊（`""`），
     * 私聊档用 [Util.partnerIn] 找出说话人以外的那一方（名字里可能含 `-`，不能 split）。
     */
    private fun sendToOfArchive(base: String, speaker: String): String {
        if (Regex("\\d{4}-\\d{2}-\\d{2}").matches(base)) return ""
        return Util.partnerIn(base, speaker) ?: ""
    }

    /**
     * 一条 `del` 消息：从历史里抹掉并广播撤回。
     *
     * 撤回窗口由调用方用 [Time.withinTwoMin] 校验（超窗的消息连处理都不进来，
     * 前端也不再挂撤回按钮）。
     */
    private fun handleDel(me: Client, json: Content, current: String) {
        val sendTo = json.sendTo
        if (!sendTo.isNullOrEmpty() && !Util.nameExists(sendTo)) {
            err(me, current, "私聊对象 '$sendTo' 不是已登记的用户名（这里填名字，不是 IP），无法撤回", sendTo)
            return
        }
        // 同样先改存档再广播：撤回后立刻刷新不该又看见那条消息。
        // 存档失败只回 err，不能让连接跟着陪葬（见 handleSend 里的说明）。
        val target = if (sendTo.isNullOrEmpty()) null else Util.getTarget(current, sendTo)
        try {
            Util.delHistory(current, json.time, target)
        } catch (e: Exception) {
            Logger.error("Failed to revoke message from $current: ${e.message}")
            err(me, current, "撤回未能写入存档（聊天记录文件损坏或不可写），已取消", sendTo)
            return
        }
        deliver(targetsFor(me, sendTo), Json.encodeToString(Content("del", current, json.time, json.text, sendTo)))
    }
}
