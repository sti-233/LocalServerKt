package localserver.module

import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * 前端「房主移出」按钮的一致性守卫。
 *
 * 为什么需要静态检查：四个游戏页里只有 `play.js` 的 `renderPlayers()` 是共用的，
 * UNO 与斗地主各自有一份自己的玩家列表（它们要显示剩余张数、「轮到他」等
 * 游戏专属信息），所以「谁能被移出」这条判据散落在**三个**地方。
 *
 * 真实事故：服务端放开「房主可移出 AI」之后，只改了 `play.js` 与 `doudizhu.html`，
 * `uno.html` 漏改 —— 协议层完全正常（房主发 kick 服务端照办），但页面上根本不
 * 显示那个按钮，表现就是「UNO 仍然不能踢 AI」。
 *
 * 这类漏改不会让任何 WS 协议测试失败，只能靠扫源码守住。
 */
class PlayFrontendKickGuardTest {

    /**
     * 找到 `src/main/resources/play`。
     *
     * 测试的工作目录是 `build/test-work`（见 build.gradle.kts 的 `tasks.test.workingDir`），
     * 相对路径直接指源码目录会找不到；一路向上回溯到仓库根再拼。
     */
    private fun playDir(): File {
        var dir: File? = File(".").absoluteFile
        while (dir != null) {
            val candidate = File(dir, "src/main/resources/play")
            if (candidate.isDirectory) return candidate
            dir = dir.parentFile
        }
        throw AssertionError("找不到 src/main/resources/play（当前工作目录 ${File(".").absolutePath}）")
    }

    /** 要扫的页面与脚本：四个游戏页 + 共用 play.js */
    private fun targets(): List<File> {
        val dir = playDir()
        return dir.listFiles { f ->
            f.isFile && (f.name.endsWith(".js") || f.name.endsWith(".html"))
        }?.sortedBy { it.name } ?: emptyList()
    }

    /**
     * 每一处渲染「移出」按钮的判据都必须包含 AI。
     *
     * 判据是「这个文件里有 canKick，就必须有 p.ai」——新增游戏页只要照抄这份
     * 渲染逻辑就会自动被这条规则覆盖。
     */
    @Test
    fun `every kick button also allows AI seats`() {
        val offenders = ArrayList<String>()
        var checked = 0
        targets().forEach { f ->
            val text = f.readText()
            if (!text.contains("canKick")) return@forEach
            checked++
            // 只要出现 canKick，同一文件里就必须有 p.ai 这个判据
            if (!text.contains("p.ai")) offenders += f.name
        }
        assertTrue(checked >= 3, "至少应扫到 play.js / uno.html / doudizhu.html 三处，实际 $checked")
        assertTrue(
            offenders.isEmpty(),
            "这些页面有「移出」按钮却只允许离线玩家，AI 永远踢不掉：$offenders"
        )
    }

    /**
     * 判据必须**同时**包含 `p.ai` 与 `p.online === false`。
     *
     * 只查 `p.ai` 会放过「把离线的人也一起禁掉」这种写反的情况。
     */
    @Test
    fun `kick condition keeps offline humans as well as AI`() {
        val offenders = ArrayList<String>()
        targets().forEach { f ->
            val text = f.readText()
            if (!text.contains("canKick")) return@forEach
            // 找到带 canKick 的那条 if，看它有没有同时覆盖两种来源
            val line = text.lines().firstOrNull {
                it.contains("canKick") && it.contains(".me") && it.contains("if (")
            } ?: ""
            if (line.isEmpty()) {
                offenders += "${f.name}(找不到判据行)"
            } else if (!(line.contains("p.ai") && line.contains("p.online === false"))) {
                offenders += "${f.name}: ${line.trim()}"
            }
        }
        assertTrue(offenders.isEmpty(), "移出判据必须同时允许「离线的人」与「AI」：$offenders")
    }
}
