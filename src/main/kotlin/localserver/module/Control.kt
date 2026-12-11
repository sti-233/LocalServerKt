package localserver.module

import localserver.serverIp
import localserver.store.AlbumStore
import localserver.store.AvatarStore
import localserver.store.KnowledgeStore
import localserver.store.MuteStore
import localserver.store.PictureStore
import localserver.store.ReportStore
import localserver.types.User
import localserver.utils.ControlIp
import localserver.utils.Logger
import localserver.utils.Ports
import localserver.utils.ServerPower
import localserver.utils.Time
import localserver.utils.Timetable
import localserver.utils.Tls
import localserver.utils.Util
import localserver.utils.VideoGate

import io.ktor.server.auth.*
import io.ktor.server.routing.*
import io.ktor.server.response.*
import io.ktor.http.*
import kotlinx.serialization.json.*

object Control {
    /**
     * 全局开关，只由手动 `/start`、`/exit` 改动。
     *
     * 正课时段不再动这里 —— 那会把聊天、课表、文件一起关掉。上课要挡的只有视频模块，
     * 见 [VideoGate]。
     */
    var state: Boolean = true

    // control realm 的 IP 白名单，/canControl 与 Authentication 共用，避免前缀列表两份。
    // 真正的列表在 utils/ControlIp.kt —— utils/ 里的 VideoGate、StreamThrottle 也要用它，
    // 而 utils -> module 是禁止的反向依赖。
    fun allowed(remoteAddress: String) = ControlIp.allowed(remoteAddress)

    /**
     * 页面/接口里判「这个请求方是不是 control」的统一入口（[allowed] 的转发）。
     *
     * 抽成 var 只为测试可替换：测试宿主的 remoteAddress 固定为 localhost，
     * 没法在路由层模拟白名单内的来源 IP（与 VideoGate.isControl 同一套路）。
     * `localhost` 恰好不在前缀列表里，所以测试里的「普通用户」用例天然成立。
     */
    internal var isControl: (String) -> Boolean = { allowed(it) }

    /** 当前请求是否来自 control（相册页、视频豁免等处共用） */
    fun isControlIp(remoteAddress: String): Boolean = isControl(remoteAddress)

    fun Route.controlRoute() {
        log()
        control()
        completelyExit()
        user()
        link()
        userList()
        canControl()
        help()
        myIp()
        block()
        serverStatusRoute()
        page()
        status()
        report()
        mute()
    }

    /**
     * 完全停服：不是把 `Control.state` 置 false（那只是拦住普通用户的鉴权层），
     * 而是**真的把 Ktor 引擎停掉** —— 80 与 1145 的监听套接字一起关闭，浏览器拿到
     * `ERR_CONNECTION_REFUSED`，control 用户也进不来。
     *
     * **免鉴权**：跳转页（browser.html）上的「完全停止」按钮对所有用户开放（用户要求），
     * 挂 `authenticate("control")` 的话普通用户点一下只会撞上用户名密码弹窗。
     * 代价是任何能进到本服务的人都能停服 —— 这是有意接受的。
     *
     * 复活入口在旁路端口上：`http://<本机IP>:${Ports.revive()}/revive`（见 [ServerPower]）。
     * 旁路端口没起来时拒绝执行，免得按一下就再也回不来（这个保护不是鉴权，别删）。
     */
    private fun Route.completelyExit() = get("/completelyExit") {
        if (!ServerPower.reviveAvailable) {
            return@get call.respondText(
                status = HttpStatusCode.ServiceUnavailable,
                text = "拒绝完全停服：旁路端口 ${Ports.revive()} 没起来，" +
                    "停了就没人能复活了。检查该端口是否被占用，详见 logs.txt。"
            )
        }
        if (!ServerPower.shutdown()) {
            return@get call.respondText("服务器已经在停止或已完全停止")
        }
        // 响应必须比引擎先走完：shutdown() 只起线程，真正 stop 在 stopDelayMs 之后
        call.respondText(
            "服务器将完全停止（${Ports.http()}/${Tls.port()} 端口会关闭，客户端会看到连接被拒绝）。\n" +
                "恢复：http://${serverIp}:${Ports.revive()}/revive"
        )
    }

    /**
     * 供前端守卫轮询的服务器开关状态：`{"up":true|false}`。
     *
     * 必须**免鉴权且永远可达**：[state] 变 false 时 auth 的 skipWhen 会把普通用户的
     * 请求挡掉，如果这个端点也挂 auth，已经开着页面的用户连"服务器关了"都读不到，
     * 就没法自动跳走（这正是 /videoStatus 永远可达的原因）。
     *
     * control 用户恒回 true：按了 /exit 的人要能继续待在控制面板点 /start 把服务开回来，
     * 否则自己把自己锁在外面。与 VideoGate.availableTo 对 control 的豁免一致。
     */
    private fun Route.serverStatusRoute() = get("/serverStatus") {
        call.response.header(HttpHeaders.CacheControl, "no-store")
        val up = isControl(call.request.local.remoteAddress) || state
        call.respondText(
            text = """{"up":$up}""",
            contentType = ContentType.Application.Json,
        )
    }
    
    private fun Route.block() = get("/block") {
        call.respondText(
            """
            遥遥致意，远道而来的客人，
 
            「何不尝试，再次开始一场游戏，再次品味其中痛苦，再次为其无情而颤动，再次在内心的地狱徘徊，往返多次，然后你终将会将这游戏玩得更好，也终将学会笑。」
 
            不欢迎你的，阿哈
            """.trimIndent()
        )
    }

    private fun Route.myIp() = get("/myIp") {
        call.respondText(call.request.local.remoteAddress)
    }
    
    // 前端（如 browser.html）据此隐藏需要 control 鉴权的按钮
    private fun Route.canControl() = get("/canControl") {
        call.respondText(allowed(call.request.local.remoteAddress).toString())
    }

    private fun Route.user() = authenticate("control") {
        addUser()
        removeUser()
        resetName()
    }

    private fun Route.link() = authenticate("control") {
        get("/vnc") { call.respondRedirect("http://${serverIp}:5901") }
    }

    // 端点清单：control 鉴权后跳转 resources/help.html（页面 fetch /resources/help.md 用 marked.js 渲染，与 ai.html 一致）
    private fun Route.help() = authenticate("control") {
        get("/help") { call.respondRedirect("/resources/help.html") }
    }

    /**
     * control 快捷操作面板。
     *
     * 这些操作本来各自是裸端点（`/start`、`/addUser`…），要用就得记路径、手拼查询串，
     * 在手机上一个都不好用。这里给一个把它们摆成按钮的页面，页面自身与它调用的接口
     * 都走 control 鉴权，非白名单 IP 连页面都打不开。
     */
    private fun Route.page() = authenticate("control") {
        get("/control") { call.respondRedirect("/resources/control.html") }
    }

    /**
     * 面板的状态汇总。
     *
     * 一次性把页面要显示的东西都给了，而不是让前端去拼 `/log`、`/userList`、`/videoStatus`
     * 再加几个读不到的（`/start` 的当前值根本没有读的端点）：拼端点既慢，又拼不出
     * 「现在是不是正课」「视频模块是被课表关的还是被手动关的」这些真正想知道的信息。
     *
     * **不能加 `no-store` 之外的缓存**：这些值随时在变，缓存住页面就会显示上一分钟的状态。
     */
    private fun Route.status() = authenticate("control") {
        get("/control/status") {
            call.response.header(HttpHeaders.CacheControl, "no-store")
            val body = buildJsonObject {
                put("serverIp", JsonPrimitive(serverIp))
                put("state", JsonPrimitive(state))
                // 键名仍叫 video：视频与 Play 共用同一份开关（见 VideoGate），
                // 改名会让 control.html 与任何在读这个字段的地方一起失效，而值本身没变。
                // 它现在表示的是「娱乐模块（视频 + 小游戏）」的统一状态。
                put("video", buildJsonObject {
                    // 三个值分开给：页面要能说清"课表怎么判、有没有被人为覆盖、普通用户实际看到什么"。
                    // 只给一个布尔值时，"关着"到底是正课还是被人手动关的，界面上分不清。
                    put("open", JsonPrimitive(VideoGate.open))
                    put("manual", JsonPrimitive(
                        when (VideoGate.manualOverride) {
                            true -> "open"
                            false -> "closed"
                            null -> "auto"
                        }
                    ))
                    // 普通用户当前能不能看（control 自己始终能，判据见 VideoGate.availableTo）
                    put("available", JsonPrimitive(VideoGate.manualOverride ?: VideoGate.open))
                })
                put("timetable", buildJsonObject {
                    put("inClass", JsonPrimitive(Timetable.inClass()))
                    // 0 表示节次未知/无课，前端据此决定显不显示
                    put("period", JsonPrimitive(Timetable.currentPeriod(Time.now()) ?: 0))
                    put("week", JsonPrimitive(Timetable.weekOf()))
                })
                put("online", JsonPrimitive(Chat.onlineClients()))
                put("users", Json.encodeToJsonElement(Util.getUserList()))
                // 生效中的禁言：面板要显示「谁、还剩多久、谁禁的」。已到点的不会出现在这里
                put("mutes", buildJsonArray {
                    MuteStore.mutes().forEach { m ->
                        add(buildJsonObject {
                            put("name", JsonPrimitive(m.name))
                            put("until", JsonPrimitive(m.until))
                            put("by", JsonPrimitive(m.by))
                            put("reason", JsonPrimitive(m.reason))
                            put("left", JsonPrimitive(MuteStore.remainingText(m.until)))
                        })
                    }
                })
                put("banned", Json.encodeToJsonElement(ReportStore.banned()))
                put("pending", buildJsonArray {
                    ReportStore.pending().forEach { p ->
                        add(buildJsonObject {
                            put("name", JsonPrimitive(p.name))
                            put("reporters", Json.encodeToJsonElement(p.reporters))
                            put("updatedAt", JsonPrimitive(p.updatedAt))
                        })
                    }
                })
            }
            call.respondText(
                Json.encodeToString(JsonObject.serializer(), body),
                contentType = ContentType.Application.Json
            )
        }
    }

    /**
     * 撤销图片封禁。
     *
     * 封禁是三个用户（或一个 control）就能触发的事，误封一定会发生，所以必须有个出口。
     * 只从黑名单里移除；被封禁时已经删掉的图片文件与消息**不会**回来 —— 那一步不可逆。
     */
    private fun Route.report() = authenticate("control") {
        get("/control/unban") {
            val name = call.parameters["name"].orEmpty()
            if (!PictureStore.IMAGE_NAME.matches(name)) {
                return@get call.respondText(
                    "图片文件名不合法（应为 <sha256>.<ext>）",
                    status = HttpStatusCode.BadRequest
                )
            }
            if (ReportStore.unban(name)) {
                Logger.debug("control: 撤销图片封禁 $name")
                // 手搓 JSON 而不是 encodeToString(mapOf("ok" to true, ...))：
                // Boolean 与 String 混在一个 Map 里，kotlinx 找不到 Any 的序列化器，运行时 500
                call.respondText(
                    buildJsonObject {
                        put("ok", JsonPrimitive(true))
                        put("name", JsonPrimitive(name))
                    }.toString(),
                    contentType = ContentType.Application.Json
                )
            } else {
                call.respondText(
                    buildJsonObject {
                        put("ok", JsonPrimitive(false))
                        put("error", JsonPrimitive("这张图不在封禁名单里"))
                    }.toString(),
                    contentType = ContentType.Application.Json,
                    status = HttpStatusCode.NotFound
                )
            }
        }
    }

    /**
     * 禁言 / 取消禁言 / 修改时长。
     *
     * 三个动作合成一个端点，靠 `action` 区分（`mute` / `unmute`），而不是三个路径：
     * 「修改时长」与「重新禁言」在存储上就是同一件事（覆盖那条记录的 `until`），
     * 分成两个端点只会让前端多一个分支、让两处逻辑有分叉的机会。
     *
     * 不传 `minutes` 时用 [MuteStore.DEFAULT_MINUTES]；超过上限会被夹到 [MuteStore.MAX_MINUTES]
     * （一天），再长就不是临时静音了，管理员也没有回头改的机会。
     */
    private fun Route.mute() = authenticate("control") {
        get("/control/mute") {
            val action = call.parameters["action"] ?: "mute"
            val name = call.parameters["name"].orEmpty()
            // 只认已登记的用户名：禁一个不存在的名字不会生效（active() 按名字查），
            // 却会在面板上凭空多出一行，看着像禁成功了
            if (name.isEmpty() || !Util.nameExists(name)) {
                return@get call.respondText(
                    buildJsonObject {
                        put("ok", JsonPrimitive(false))
                        put("error", JsonPrimitive("用户名 '$name' 不在白名单里"))
                    }.toString(),
                    contentType = ContentType.Application.Json,
                    status = HttpStatusCode.BadRequest
                )
            }
            if (action == "unmute") {
                val changed = MuteStore.unmute(name)
                Chat.notifyMute(name, null)
                if (changed) Logger.debug("control: 解除 $name 的禁言")
                return@get call.respondText(
                    buildJsonObject {
                        put("ok", JsonPrimitive(changed))
                        put("muted", JsonPrimitive(false))
                        put("name", JsonPrimitive(name))
                    }.toString(),
                    contentType = ContentType.Application.Json
                )
            }
            val minutes = call.parameters["minutes"]?.toIntOrNull() ?: MuteStore.DEFAULT_MINUTES
            if (minutes <= 0) {
                return@get call.respondText(
                    buildJsonObject {
                        put("ok", JsonPrimitive(false))
                        put("error", JsonPrimitive("时长必须是正整数分钟"))
                    }.toString(),
                    contentType = ContentType.Application.Json,
                    status = HttpStatusCode.BadRequest
                )
            }
            val reason = call.parameters["reason"].orEmpty().take(200)
            val me = runCatching { Util.getUserName(call.request.local.remoteAddress) }.getOrNull()
            val entry = MuteStore.mute(name, minutes, me ?: "control", reason)
            // 立刻推给被禁的人：他可能正开着聊天页，不推这一帧他要等到点发送才知道
            Chat.notifyMute(name, entry)
            Logger.debug("control: 禁言 $name ${minutes.coerceIn(1, MuteStore.MAX_MINUTES)} 分钟")
            call.respondText(
                buildJsonObject {
                    put("ok", JsonPrimitive(true))
                    put("name", JsonPrimitive(name))
                    put("until", JsonPrimitive(entry.until))
                    put("left", JsonPrimitive(MuteStore.remainingText(entry.until)))
                    put("reason", JsonPrimitive(entry.reason))
                }.toString(),
                contentType = ContentType.Application.Json
            )
        }
    }

    private fun Route.control() = authenticate("control") {
        get("/start") {
            if (!state) {
                state = true
                call.respondText("Server started")
            } else {
                call.respondText("Server already started")
            }
        }
        get("/exit") {
            if (state) {
                state = false
                call.respondText("Server stopped")
            } else {
                call.respondText("Server already stopped")
            }
        }


        // 主端口上的 /revive 只给指路：完全停服后这个端口根本不存在，
        // 真正的复活入口在旁路端口（见 ServerPower.reviveRoute）。有人把地址记成
        // http://ip/revive 时，至少要告诉他去哪点，而不是回一个 404。
        get("/revive") {
            call.respondText(
                "复活接口在旁路端口：http://${serverIp}:${Ports.revive()}/revive\n" +
                    "主服务在跑时不需要复活；完全停服后请用上面这个地址。"
            )
        }

        // 手动开关视频模块，**只到下次上下课切换为止**
        // （阶段变化时 VideoGate.followTimetable 会把手动开关清回 null，见 VideoGate.manualOverride）
        get("/openVideo") {
            val changed = VideoGate.setManualOverride(true)
            call.respondText(if (changed) "Video manually opened" else "Video is already manually open")
        }
        // 非正课期间也能关：早先只清"手动放行"标记，课表门开着时等于什么都没做，
        // control 想临时关掉视频只能去改课表 —— 现在直接盖成关闭。
        get("/closeVideo") {
            val changed = VideoGate.setManualOverride(false)
            call.respondText(if (changed) "Video manually closed" else "Video is already manually closed")
        }
        // 回到跟随课表。手动开关有有效期，但没有这个出口的话，想立刻恢复自动判定
        // 就只能干等到下一次上下课（课间点了关闭、下节课还想按课表走就得等）。
        get("/autoVideo") {
            val changed = VideoGate.setManualOverride(null)
            call.respondText(if (changed) "Video follows the timetable again" else "Video already follows the timetable")
        }
    }

    private fun Route.log() = get("/log") {
        call.respondText(Logger.export())
    }

    private fun Route.userList() = get("/userList") {
        call.respondText(Util.prettyJson.encodeToString(Util.getUserList()))
    }

    private fun Route.addUser() = get("/addUser") {
        val ip = call.parameters["ip"] ?: return@get call.respondText("No parameter \"ip\" was given.")
        val name = call.parameters["username"] ?: ""
        if (!Util.isValidUserName(name)) {
            return@get call.respondText(
                "用户名 '$name' 不可用：不能含 '-'（私聊归档名用 '-' 分隔两人，"
                    + "带 '-' 的名字会让文件名解析出歧义），也不能含控制字符",
                status = HttpStatusCode.BadRequest
            )
        }
        val userList = Util.getUserList()
        val user = User(ip, name)
        userList.add(user)
        Util.setUserList(userList)
        call.respondText(Json.encodeToString(userList))
    }

    private fun Route.removeUser() = get("/removeUser") {
        val ip = call.parameters["ip"] ?: return@get call.respondText("No parameter \"ip\" was given.")
        val userList = Util.getUserList()
        userList.removeIf { it.ip == ip }
        Util.setUserList(userList)
        call.respondText(Json.encodeToString(userList))
    }

    /**
     * 改名。用户名同时是「私聊归档文件名的一半」「消息体里的发送者」「图片/AI/配置的目录名」，
     * 光改 userList.json 会留下对不上的旧数据（详见 [Util.migrateRename] 的注释），
     * 所以这里改完名单后立刻迁移各类存档，并把迁移统计一并回给调用方。
     *
     * 顺序是「先改名单、再迁移」：迁移只依赖传进来的两个名字，与名单状态无关；
     * 万一迁移半途失败，新名字已经生效，用户能正常聊天，旧数据留在原地不会更糟。
     * 每一步都单独 try：图片迁移炸了不该连累聊天记录。
     */
    private fun Route.resetName() = get("/resetName") {
        val ip = call.parameters["ip"] ?: return@get call.respondText("No parameter \"ip\" was given.")
        val name = call.parameters["username"] ?: ""
        if (!Util.isValidUserName(name)) {
            return@get call.respondText(
                "用户名 '$name' 不可用：不能含 '-'（私聊归档名用 '-' 分隔两人，"
                    + "带 '-' 的名字会让文件名解析出歧义），也不能含控制字符",
                status = HttpStatusCode.BadRequest
            )
        }
        val userList = Util.getUserList()
        val user = userList.firstOrNull { (it.ip == ip).and(!it.name.isNullOrEmpty()) }
            ?: return@get call.respondText("No user was found.")
        val oldName = user.name
        // 重名保护：改名迁移是按名字合并的，改到别人正在用的名字上就等于把两份存档搅在一起，
        // 而且之后 getUserIp 只会返回其中一个，另一个人的私聊静默丢。宁可拒绝。
        val taken = userList.firstOrNull {
            it.ip != ip && !it.name.isNullOrEmpty() && it.name == name
        }
        if (taken != null) {
            return@get call.respondText(
                "用户名 '$name' 已被 ${taken.ip} 占用，改名会把两个人的记录混在一起，请换一个名字",
                status = HttpStatusCode.BadRequest
            )
        }
        user.name = name
        Util.setUserList(userList)
        val migrated = mutableMapOf<String, Map<String, Int>>()
        if (!oldName.isNullOrEmpty() && oldName != name) {
            fun step(label: String, block: () -> Map<String, Int>) {
                migrated[label] = try {
                    block()
                } catch (e: Exception) {
                    Logger.error("resetName: migrate $label '$oldName' -> '$name' failed: ${e.message}")
                    mapOf("failed" to 1)
                }
            }
            step("history") { Util.migrateRename(oldName, name) }
            step("pictures") { PictureStore.renameUser(oldName, name) }
            step("album") { AlbumStore.renameUser(oldName, name) }
            step("avatars") { AvatarStore.renameUser(oldName, name) }
            step("ai") { localserver.utils.AiHistory.renameUser(oldName, name) }
            step("prefs") { Prefs.renameUser(oldName, name) }
            // 知识点的作者/最后修改人也是名字：不改的话改名的人看不见自己写的条目
            // （回收站按作者过滤），旧名字还会挂在"最后修改人"上，像是个已不存在的人。
            step("knowledge") { KnowledgeStore.renameUser(oldName, name) }
        }
        // 手搓 JsonObject：migrated 是「步骤 → 统计」的两层 Map，用 Map<String, Any> 交给
        // kotlinx 会被拒（Any 没有序列化器）。这里每层都显式转成 JsonElement。
        val body = buildJsonObject {
            put("users", Json.encodeToJsonElement(userList))
            put("migrated", buildJsonObject {
                migrated.forEach { (label, stats) ->
                    put(label, buildJsonObject {
                        stats.forEach { (key, value) -> put(key, JsonPrimitive(value)) }
                    })
                }
            })
        }
        call.respondText(Json.encodeToString(JsonObject.serializer(), body))
    }
}
