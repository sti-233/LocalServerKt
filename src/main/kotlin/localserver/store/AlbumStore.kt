package localserver.store

import localserver.utils.AiHistory
import localserver.utils.Logger
import localserver.utils.Util

import kotlinx.serialization.json.*
import java.io.File
import java.security.MessageDigest
import java.util.Base64

/**
 * 相册（album）的存储层。
 *
 * 目录布局：
 * - `cache/album/<用户名>/<sha256>.<ext>` —— **已通过审核**的相册图片，每人一个目录；
 * - `cache/album/review/<sha256>.<ext>` —— **待审核**区，所有人共用（文件名是内容哈希，
 *   同一张图只存一份磁盘副本）；
 * - `cache/album/review/index.json` —— 审核区的归属表：这张图是谁提交的、什么时候、从哪来
 *   （`upload` 上传 / `save` 查看器保存 / `sticker` 从表情包搬来）。文件名里没有用户，
 *   没有这张表就不知道通过审核后该发给谁。
 *
 * `cache/picture/<用户名>/` 仍是聊天表情包，与相册可互相搬运：
 * - [toSticker] 把相册图**复制**进表情包目录（相册里那份保留）；
 * - [fromSticker] 把表情包图**复制**进审核区（表情包那份保留，审核通过后相册多一份）。
 *   两处都是内容寻址，同名即同字节，复制不会产生"两个版本"。
 *
 * 封禁（[ReportStore]）在这里同样生效：提交、通过、列目录、出图都先看黑名单，
 * 否则一张被拉黑的图只要重新上传一次就复活了。
 */
object AlbumStore {

    /** 相册根目录 */
    const val ROOT = "cache/album"

    /** 审核区子目录名，同时也是 `/album/img/review/<name>` 里的伪用户名 */
    const val REVIEW = "review"

    /** 单张图片上限，与聊天图共用一套（[PictureStore.MAX_BYTES]） */
    const val MAX_BYTES = PictureStore.MAX_BYTES

    /** dataURL 上限：base64 比原始字节大 4/3，加上前缀与 JSON 外壳的余量 */
    const val MAX_B64_BYTES = PictureStore.MAX_B64_BYTES

    /** 与聊天图同一份校验：64 位十六进制 + 短扩展名，顺带挡掉路径穿越 */
    val IMAGE_NAME = PictureStore.IMAGE_NAME

    /** 扩展名 → mime（AI 发图要拼 dataURL；相册只存这几种，别的类型进不来） */
    private val MIME = mapOf(
        "png" to "image/png", "jpg" to "image/jpeg", "jpeg" to "image/jpeg",
        "webp" to "image/webp", "gif" to "image/gif", "bmp" to "image/bmp", "avif" to "image/avif"
    )

    fun mimeOf(name: String): String? = MIME[name.substringAfterLast('.', "").lowercase()]

    /** 一页最多几张：控制面板要翻很多人的图，给大一点但仍要有上限 */
    const val MAX_PAGE_SIZE = 60

    // ===== 结果类型 =====

    /** 提交到审核区的结果 */
    sealed class Submit {
        /** [approved] 为 true 表示这张图早就在本人相册里，不必再审 */
        class Ok(val name: String, val existed: Boolean, val approved: Boolean) : Submit()
        object Invalid : Submit()
        object Banned : Submit()
        /** 源文件不存在（表情包 -> 审核区 时出现） */
        object Missing : Submit()
    }

    /** 审核通过的结果 */
    sealed class Approve {
        class Ok(val users: List<String>) : Approve()
        object Missing : Approve()
        object Banned : Approve()
    }

    /** 列表里的一条 */
    class Item(
        /** 目录名（净化后的用户名；审核区的项是该图的提交者之一） */
        val user: String,
        val name: String,
        val ref: String,
        val size: Long,
        val mtime: Long,
        /** true = 还在审核区，未通过 */
        val pending: Boolean
    )

    /** 一页结果 */
    class Page(val items: List<Item>, val total: Int, val page: Int, val size: Int)

    // ===== 路径 =====

    /**
     * 用户名 → 目录名。
     *
     * 复用 [AiHistory.sanitizeUser]（与聊天图、AI 会话、配置同一套规则），保证中文/空格
     * 都能安全当目录名、解不出 `..` 之类的穿越片段。唯一特例是用户真的叫 `review`：
     * 那会和审核区目录撞名，退化成 `review_`。
     */
    fun dirNameOf(user: String): String {
        val clean = AiHistory.sanitizeUser(user)
        return if (clean == REVIEW) REVIEW + "_" else clean
    }

    /** 某个用户的相册目录 `cache/album/<目录名>/` */
    fun userDir(user: String): File {
        val dir = File(ROOT, dirNameOf(user))
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    /** 审核区目录 `cache/album/review/` */
    fun reviewDir(): File = File(ROOT, REVIEW).apply { if (!exists()) mkdirs() }

    /** 所有用户的相册目录（不含审核区） */
    private fun userDirs(): List<File> =
        File(ROOT).listFiles { f -> f.isDirectory && f.name != REVIEW }?.toList().orEmpty()

    private fun indexFile(): File = File(reviewDir(), "index.json")

    /** [pending] 的结果缓存（时刻, 结果）。写归属表或删审核区文件时作废，见 [writeIndex] */
    private var pendingCache: Pair<Long, List<Pending>>? = null

    /**
     * 审核区的文件在**归属表之外**被改动时（拉黑、`PictureStore.deleteEverywhere`、
     * 甚至手工删文件）作废 [pending] 的缓存。
     *
     * 缓存只活 1 秒，理论上等一下就自愈；但拉黑之后页面会立刻 re-load，
     * 撞上这 1 秒就会看到"已经删掉的图还在队列里"，点通过又回 404 —— 不如显式清掉。
     */
    @Synchronized
    fun invalidate() {
        pendingCache = null
    }

    /** [pending] 缓存有效期：短到不会让人看出"刚传的图还没出现"，长到够画完一屏缩略图 */
    private const val PENDING_CACHE_MS = 1000L

    private fun ownFile(user: String, name: String): File? =
        if (!IMAGE_NAME.matches(name)) null else File(File(ROOT, dirNameOf(user)), name)

    private fun reviewFile(name: String): File? =
        if (!IMAGE_NAME.matches(name)) null else File(reviewDir(), name)

    // ===== 审核区归属表 =====

    /** 一条待审记录。[users] 是所有提交过这张图的人（同一张图可能被多人各自提交） */
    class Pending(val name: String, val users: List<String>, val at: Long, val source: String)

    /**
     * 读归属表。坏文件当成空表：审核只是多一道人工，读不出来时宁可从"无主"开始，
     * 也不能让整个相册 500。
     */
    @Synchronized
    private fun loadIndex(): MutableMap<String, JsonElement> = try {
        val f = indexFile()
        if (!f.isFile) mutableMapOf()
        else {
            // 文件结构是 {"items":{...}}：只取 items 那一层，别把外层键当成图片名
            val root = Util.historyJson.decodeFromString<JsonObject>(f.readText().trimStart('\uFEFF'))
            (root["items"] as? JsonObject)?.mapValuesTo(mutableMapOf()) { it.value } ?: mutableMapOf()
        }
    } catch (e: Exception) {
        Logger.error("Failed to read album review index: ${e.message}")
        mutableMapOf()
    }

    /**
     * 写归属表。
     *
     * **必须原子写**（临时文件 + rename）：这份表是「读整份 → 改 → 整份覆写」，
     * 直接 writeText 时进程在写一半退出会留下半截 JSON，而 [loadIndex] 把坏文件当空表兜住 ——
     * 于是审核区里的图**全部失去归属**，`approve()` 只回 Missing，谁也审不了。
     * 相册的审核归属表比聊天存档更值得这一下，它没有别的副本可以重建。
     *
     * 写完顺手把 [pendingCache] 作废：那份缓存是 [pending] 的结果快照。
     */
    @Synchronized
    private fun writeIndex(index: Map<String, JsonElement>) {
        try {
            reviewDir()
            Util.writeAtomic(
                indexFile(),
                buildJsonObject { put("items", JsonObject(index)) }.toString()
            )
            pendingCache = null
        } catch (e: Exception) {
            Logger.error("Failed to write album review index: ${e.message}")
        }
    }

    private fun usersOf(value: JsonElement?): List<String> =
        (value as? JsonObject)?.get("users")?.jsonArray
            ?.mapNotNull { it.jsonPrimitive.contentOrNull }?.distinct().orEmpty()

    private fun atOf(value: JsonElement?): Long =
        (value as? JsonObject)?.get("at")?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: 0L

    private fun sourceOf(value: JsonElement?): String =
        (value as? JsonObject)?.get("source")?.jsonPrimitive?.contentOrNull ?: "upload"

    /**
     * 审核区里真正存在的待审图片（文件是权威，index 只是补充）。
     *
     * 只信 index 会漏掉手工拷进来的文件；只信文件则不知道是谁提交的。
     * 两边取并集：文件在、index 里没有的项按"无主"处理（只有 control 看得到）。
     *
     * **结果缓存 1 秒**：`/album/img/review/<name>` 每张缩略图都要问一次"这张是否待审、
     * 谁提交的"，一屏 24 张就是 24 次「扫审核区目录 + 读 index.json + 读举报黑名单」。
     * 缓存只在 [PENDING_CACHE_MS] 内有效，且任何写归属表的动作都会把它作废（[writeIndex]），
     * 所以刚上传/刚审核完的图立刻就能看到，不会出现"传了却看不见"。
     */
    @Synchronized
    fun pending(): List<Pending> {
        val now = System.currentTimeMillis()
        pendingCache?.let { (at, list) -> if (now - at <= PENDING_CACHE_MS) return list }
        val index = loadIndex()
        val files = reviewDir().listFiles { f -> f.isFile && IMAGE_NAME.matches(f.name) }.orEmpty()
        val banned = ReportStore.banned().toSet()
        // 顺手把"文件已不在"的索引条目丢掉，别让它一直留着
        var dirty = false
        for (key in index.keys.toList()) {
            if (files.none { it.name == key }) {
                index.remove(key)
                dirty = true
            }
        }
        if (dirty) writeIndex(index)
        val result = files
            .filter { it.name !in banned }
            .map { f ->
                val value = index[f.name]
                Pending(f.name, usersOf(value), atOf(value).takeIf { it > 0 } ?: f.lastModified(), sourceOf(value))
            }
            .sortedByDescending { it.at }
        pendingCache = now to result
        return result
    }

    /** 我自己提交、还在审核中的图片 */
    fun pendingOf(user: String): List<Pending> = pending().filter { dirNameOf(user) in it.users }

    /**
     * 按「谁的请求」解析 `/album/img/<owner>/<name>` 对应的磁盘文件，看不到就是 null。
     *
     * 规则：自己的目录 + control 全部；审核区（`owner == REVIEW`）只给提交者与 control。
     * 相册出图与 AI 发图共用这一处 —— 两处各写一份迟早会走偏，一处忘了判就会翻到别人的相册。
     */
    fun fileFor(owner: String, name: String, user: String?, control: Boolean): File? {
        if (owner.isEmpty() || !IMAGE_NAME.matches(name) || ReportStore.isBanned(name)) return null
        val myDir = user?.let { dirNameOf(it) }
        val allowed = if (owner == REVIEW) {
            control || (myDir != null && pending().any { it.name == name && myDir in it.users })
        } else {
            control || (myDir != null && owner == myDir)
        }
        return if (allowed) fileRaw(owner, name) else null
    }

    /**
     * 只按目录名 + 文件名取已存在的图（不看黑名单之外的归属，也不判权限）。
     *
     * `owner` 必须是**净化后的目录名**或审核区伪用户名：否则 `..` 之类的片段能跑出 `cache/album/`。
     */
    fun fileRaw(owner: String, name: String): File? {
        if (!IMAGE_NAME.matches(name) || ReportStore.isBanned(name)) return null
        if (owner != REVIEW && owner != dirNameOf(owner)) return null
        return File(File(ROOT, owner), name).takeIf { it.isFile }
    }

    // ===== 提交 =====

    /** 解码 dataURL 并提交到审核区（/savePicture 与相册页上传共用） */
    fun submit(dataUrl: String, user: String, source: String = "upload"): Submit {
        val mimeMatch = Regex("^data:([a-z+/]+);base64,([A-Za-z0-9+/=]+)$").find(dataUrl)
            ?: return Submit.Invalid
        val mime = mimeMatch.groupValues[1]
        if (!mime.startsWith("image/")) return Submit.Invalid
        val ext = mime.substringAfter('/', "")
        if (!PictureStore.isAllowedSubtype(ext)) return Submit.Invalid
        val bytes = try {
            Base64.getDecoder().decode(mimeMatch.groupValues[2])
        } catch (e: Exception) {
            return Submit.Invalid
        }
        return submitBytes(bytes, ext, user, source)
    }

    /**
     * 落盘到审核区并登记归属。
     *
     * 已经在本人的相册里的图直接回 [Submit.Ok.approved] = true —— 再送一次审核只会让人
     * 以为自己的图被撤了。已经在审核区里就只往 [Pending.users] 里加一个人。
     *
     * **这里必须与其它审核动作一样加锁**：归属表是「读整份 → 改 → 整份覆写」，
     * 两个用户同时上传不同图片时若不加锁，后写的那次会覆盖先写的，前一张图就成了
     * "文件在、归属表里没有"的无主项 —— [approve] 只会回 Missing，谁也审不了它。
     */
    @Synchronized
    fun submitBytes(bytes: ByteArray, ext: String, user: String, source: String = "upload"): Submit {
        if (bytes.isEmpty() || bytes.size > MAX_BYTES) return Submit.Invalid
        if (!PictureStore.isAllowedSubtype(ext)) return Submit.Invalid
        val hex = MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }
        val name = "$hex.$ext"
        if (ReportStore.isBanned(name)) return Submit.Banned

        val dirName = dirNameOf(user)
        // 已经在自己的相册里：不必再审（同一张图重复上传是常态）
        if (File(File(ROOT, dirName), name).isFile) return Submit.Ok(name, existed = true, approved = true)

        val target = File(reviewDir(), name)
        val existed = target.exists()
        if (!existed) target.writeBytes(bytes)

        val index = loadIndex()
        val users = usersOf(index[name]).toMutableList()
        if (dirName !in users) users.add(dirName)
        index[name] = buildJsonObject {
            put("users", JsonArray(users.map { JsonPrimitive(it) }))
            put("at", JsonPrimitive(System.currentTimeMillis()))
            put("source", JsonPrimitive(source))
        }
        writeIndex(index)
        return Submit.Ok(name, existed, approved = false)
    }

    // ===== 审核动作 =====

    /**
     * 审核通过：把审核区那份复制进每个提交者自己的相册，然后删掉审核区那份并清索引。
     *
     * 「每个提交者」而不是一个人：同一张图可能被几个人各自提交过，审一次就该都放行，
     * 否则第二个人永远等不到结果。复制而不是改名，是因为要落到多个目录。
     */
    @Synchronized
    fun approve(name: String): Approve {
        if (!IMAGE_NAME.matches(name)) return Approve.Missing
        val src = File(reviewDir(), name)
        if (!src.isFile) return Approve.Missing
        // 通过前再看一次黑名单：审核队列可能是几分钟前拉的，这期间它可能已经被拉黑
        if (ReportStore.isBanned(name)) return Approve.Banned
        val index = loadIndex()
        val users = usersOf(index[name])
        // 没有归属记录（手工拷进来的）就放进审核区里也说不清该给谁，退回失败
        if (users.isEmpty()) return Approve.Missing
        val bytes = src.readBytes()
        for (u in users) {
            try {
                val dir = File(ROOT, u).apply { if (!exists()) mkdirs() }
                val dest = File(dir, name)
                if (!dest.exists()) dest.writeBytes(bytes)
            } catch (e: Exception) {
                Logger.error("album approve: cannot copy $name to $u: ${e.message}")
            }
        }
        try {
            if (!src.delete()) Logger.debug("album approve: cannot delete review file $name")
        } catch (e: Exception) {
            Logger.error("album approve: cannot delete $name: ${e.message}")
        }
        index.remove(name)
        writeIndex(index)
        return Approve.Ok(users)
    }

    /** 审核不通过：删掉审核区那份，清索引。返回是否真的删掉了 */
    @Synchronized
    fun reject(name: String): Boolean {
        if (!IMAGE_NAME.matches(name)) return false
        val src = File(reviewDir(), name)
        val index = loadIndex()
        index.remove(name)
        writeIndex(index)
        return try {
            src.isFile && src.delete()
        } catch (e: Exception) {
            Logger.error("album reject: cannot delete $name: ${e.message}")
            false
        }
    }

    /** 拉黑时把审核区里的登记也一并清掉（文件由 [PictureStore.deleteEverywhere] 删） */
    @Synchronized
    fun forget(name: String) {
        val index = loadIndex()
        if (index.remove(name) != null) writeIndex(index)
    }

    /**
     * 撤回自己提交的待审图。
     *
     * 同一张图可能还有别人也提交过：那就只把自己从归属名单里摘掉，文件留着给别人审；
     * 名单空了才连文件一起删。
     */
    @Synchronized
    fun cancelPending(name: String, user: String): Boolean {
        if (!IMAGE_NAME.matches(name)) return false
        val dirName = dirNameOf(user)
        val index = loadIndex()
        val users = usersOf(index[name]).toMutableList()
        if (dirName !in users) return false
        users.remove(dirName)
        if (users.isEmpty()) {
            index.remove(name)
            writeIndex(index)
            val f = File(reviewDir(), name)
            return try {
                f.isFile && f.delete()
            } catch (e: Exception) {
                Logger.error("album cancel: cannot delete $name: ${e.message}")
                false
            }
        }
        index[name] = buildJsonObject {
            put("users", JsonArray(users.map { JsonPrimitive(it) }))
            put("at", JsonPrimitive(atOf(index[name])))
            put("source", JsonPrimitive(sourceOf(index[name])))
        }
        writeIndex(index)
        return true
    }

    // ===== 搬运 =====

    /** 相册图复制进表情包目录 `cache/picture/<用户名>/`，返回是否成功（源不在就是 false） */
    fun toSticker(user: String, name: String): Boolean {
        val src = ownFile(user, name) ?: return false
        if (!src.isFile) return false
        if (ReportStore.isBanned(name)) return false
        return try {
            val dir = PictureStore.userDir(user)
            val dest = File(dir, name)
            if (!dest.exists()) dest.writeBytes(src.readBytes())
            true
        } catch (e: Exception) {
            Logger.error("album toSticker failed on $name: ${e.message}")
            false
        }
    }

    /** 表情包图复制进审核区，等待审核通过后进相册；原表情包不动 */
    fun fromSticker(user: String, name: String): Submit {
        if (!IMAGE_NAME.matches(name)) return Submit.Invalid
        val src = File(PictureStore.userDir(user), name)
        if (!src.isFile) return Submit.Missing
        val bytes = try {
            src.readBytes()
        } catch (e: Exception) {
            Logger.error("album fromSticker read failed on $name: ${e.message}")
            return Submit.Missing
        }
        val ext = name.substringAfterLast('.').lowercase()
        return submitBytes(bytes, ext, user, source = "sticker")
    }

    /** 删掉自己相册里的那一份（不影响别人的同名副本） */
    fun deleteOwn(user: String, name: String): Boolean {
        val f = ownFile(user, name) ?: return false
        return try {
            f.isFile && f.delete()
        } catch (e: Exception) {
            Logger.error("album delete failed on ${f.path}: ${e.message}")
            false
        }
    }

    /** control 保存别人相册里的图：复制进自己的相册目录 */
    fun copyTo(owner: String, name: String, toUser: String): Boolean {
        val src = ownFile(owner, name) ?: return false
        return copyFrom(src, name, toUser)
    }

    /** 把任意一张存在的图片字节复制进 [toUser] 的相册（control 保存待审图也用这条路） */
    fun copyFrom(src: File, name: String, toUser: String): Boolean {
        if (!IMAGE_NAME.matches(name) || !src.isFile) return false
        if (ReportStore.isBanned(name)) return false
        return try {
            val dest = File(userDir(toUser), name)
            if (!dest.exists()) dest.writeBytes(src.readBytes())
            true
        } catch (e: Exception) {
            Logger.error("album copy $name to $toUser failed: ${e.message}")
            false
        }
    }

    // ===== 列表 =====

    private fun fileItem(user: String, f: File, pending: Boolean, at: Long = 0L): Item {
        val ref = if (pending) "/album/img/$REVIEW/${f.name}" else "/album/img/${dirNameOf(user)}/${f.name}"
        return Item(dirNameOf(user), f.name, ref, f.length(), if (at > 0) at else f.lastModified(), pending)
    }

    /** 自己的相册 + 自己提交的待审图，按时间倒序分页 */
    fun list(user: String, page: Int, size: Int): Page {
        val banned = ReportStore.banned().toSet()
        val approved = File(ROOT, dirNameOf(user))
            .listFiles { f -> f.isFile && IMAGE_NAME.matches(f.name) && f.name !in banned }
            .orEmpty()
            .map { fileItem(user, it, pending = false) }
        val pendingItems = pendingOf(user)
            .filter { it.name !in banned }
            .mapNotNull { p ->
                val f = File(reviewDir(), p.name)
                if (f.isFile) fileItem(user, f, pending = true, at = p.at) else null
            }
        return slice(approved + pendingItems, page, size)
    }

    /** control：所有人的相册（不含待审），可按目录名过滤 */
    fun listAll(page: Int, size: Int, filterUser: String? = null): Page {
        val banned = ReportStore.banned().toSet()
        val wanted = filterUser?.takeIf { it.isNotBlank() }?.let { dirNameOf(it) }
        val items = userDirs()
            .filter { wanted == null || it.name == wanted }
            .flatMap { dir ->
                val display = dir.name
                dir.listFiles { f -> f.isFile && IMAGE_NAME.matches(f.name) && f.name !in banned }
                    .orEmpty()
                    .map { f ->
                        Item(
                            display, f.name, "/album/img/$display/${f.name}",
                            f.length(), f.lastModified(), pending = false
                        )
                    }
            }
            .sortedByDescending { it.mtime }
        return slice(items, page, size)
    }

    /** control：全站待审队列 */
    fun listReview(page: Int, size: Int): Page {
        val items = pending().map { p ->
            val f = File(reviewDir(), p.name)
            val owner = p.users.firstOrNull().orEmpty()
            Item(owner, p.name, "/album/img/$REVIEW/${p.name}", f.length(), p.at, pending = true)
        }
        return slice(items, page, size)
    }

    /** control：有相册的用户名 + 张数（相册 / 待审） */
    class UserStat(val user: String, val count: Int, val pending: Int)

    fun userStats(): List<UserStat> {
        val banned = ReportStore.banned().toSet()
        val pendingBy = mutableMapOf<String, Int>()
        for (p in pending()) for (u in p.users) pendingBy[u] = (pendingBy[u] ?: 0) + 1
        return userDirs().map { dir ->
            val count = dir.listFiles { f -> f.isFile && IMAGE_NAME.matches(f.name) && f.name !in banned }
                ?.size ?: 0
            UserStat(dir.name, count, pendingBy[dir.name] ?: 0)
        }.filter { it.count > 0 || it.pending > 0 }
            .sortedBy { it.user }
    }

    private fun slice(items: List<Item>, page: Int, size: Int): Page {
        val per = size.coerceIn(1, MAX_PAGE_SIZE)
        val total = items.size
        val pages = if (total == 0) 1 else (total + per - 1) / per
        val p = page.coerceIn(1, pages)
        val from = (p - 1) * per
        val to = (from + per).coerceAtMost(total)
        return Page(if (from >= total) emptyList() else items.subList(from, to), total, p, per)
    }

    // ===== 迁移 =====

    /**
     * 一次性迁移（control，`/migrateAlbum`）：把 `cache/picture/<用户名>/` 里的图片
     * 全部搬进相册 `cache/album/<用户名>/`。
     *
     * 幂等：目标已有同内容文件时只删源文件。搬完表情包面板就空了，聊天里已发出的
     * `ImageRef:/img/<name>` 仍能显示 —— [PictureStore.find] 会把相册目录也当兜底查找位置。
     */
    fun migrateFromPictures(): Map<String, Int> {
        var scanned = 0
        var moved = 0
        var deduped = 0
        var failed = 0
        for (dir in PictureStore.userDirs()) {
            val dest = File(ROOT, dir.name).apply { if (!exists()) mkdirs() }
            for (f in dir.listFiles { f -> f.isFile && IMAGE_NAME.matches(f.name) }.orEmpty()) {
                scanned++
                try {
                    val target = File(dest, f.name)
                    if (target.exists()) {
                        if (f.delete()) deduped++ else failed++
                    } else if (f.renameTo(target)) {
                        moved++
                    } else {
                        target.writeBytes(f.readBytes())
                        if (f.delete()) moved++ else failed++
                    }
                } catch (e: Exception) {
                    Logger.error("migrateAlbum failed on ${f.path}: ${e.message}")
                    failed++
                }
            }
        }
        return mapOf("scanned" to scanned, "moved" to moved, "deduped" to deduped, "failed" to failed)
    }

    /**
     * 改名迁移：把旧目录的相册并进新目录（`/resetName` 调用）。
     * 文件名是内容哈希，同名必然同字节，所以「目标没有就搬、有了就删多余的」即可。
     */
    fun renameUser(from: String, to: String): Map<String, Int> {
        val stats = mutableMapOf("album" to 0, "failed" to 0)
        val oldName = dirNameOf(from)
        val newName = dirNameOf(to)
        if (oldName == newName) return stats
        val src = File(ROOT, oldName)
        if (src.isDirectory) {
            val dest = File(ROOT, newName)
            for (f in src.listFiles { f -> f.isFile }.orEmpty()) {
                try {
                    if (!dest.exists() && !dest.mkdirs()) throw IllegalStateException("cannot create ${dest.path}")
                    val target = File(dest, f.name)
                    if (target.exists()) {
                        f.delete()
                    } else if (!f.renameTo(target)) {
                        target.writeBytes(f.readBytes())
                        f.delete()
                    }
                    stats["album"] = stats["album"]!! + 1
                } catch (e: Exception) {
                    Logger.error("album rename failed on ${f.name}: ${e.message}")
                    stats["failed"] = stats["failed"]!! + 1
                }
            }
            src.delete()
        }
        // 审核区的归属表里也要把旧名字换成新名字，否则改名后自己的待审图就"失主"了
        try {
            renameInIndex(oldName, newName)
        } catch (e: Exception) {
            Logger.error("album rename index failed: ${e.message}")
        }
        return stats
    }

    /** 把审核归属表里的旧目录名换成新目录名 */
    @Synchronized
    private fun renameInIndex(oldName: String, newName: String) {
        val index = loadIndex()
        if (index.isEmpty()) return
        var dirty = false
        for ((name, value) in index.toList()) {
            val users = usersOf(value)
            if (oldName !in users) continue
            val updated = users.map { if (it == oldName) newName else it }.distinct()
            index[name] = buildJsonObject {
                put("users", JsonArray(updated.map { JsonPrimitive(it) }))
                put("at", JsonPrimitive(atOf(value)))
                put("source", JsonPrimitive(sourceOf(value)))
            }
            dirty = true
        }
        if (dirty) writeIndex(index)
    }
}
