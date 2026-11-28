package localserver.module

import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.http.content.staticResources
import io.ktor.server.response.respondRedirect
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import localserver.utils.VideoGate

/**
 * Play（小游戏）跟随视频模块同一份开关。
 *
 * 需求是「play 模块开关状态同步视频模块」，所以这里**不**另立一套状态去测，
 * 而是直接驱动 [VideoGate]：课表关、手动放行 / 关闭、control 豁免，
 * 视频与小游戏必须一起动。
 *
 * 关闭期间的行为约定：
 * - 页面入口（`/play`、`/play/uno`…）与静态页（`/resources/play` 下的 html/js/css）都拦下；
 * - `/play/ws` 也拦（WS 握手走同一条 pipeline，等于拒绝新连接）；
 * - `/playStatus` **永远可达**，前端靠它知道是被关了而不是网络断了。
 */
class PlayGateTest {

    @BeforeTest
    fun openUp() {
        VideoGate.open = true
        VideoGate.setManualOverride(null)
        VideoGate.isControl = { false }
    }

    @AfterTest
    fun closeDown() {
        VideoGate.open = true
        VideoGate.setManualOverride(null)
        VideoGate.isControl = { Control.allowed(it) }
    }

    /** 装一套最小路由，把 Play 的入口与状态接口都挂上。 */
    private fun withApp(block: suspend (io.ktor.client.HttpClient) -> Unit) = testApplication {
        application {
            routing {
                staticResources("/resources", "")
                with(VideoGate) {
                    blockWhenClosed()
                    videoStatusRoute()
                    playStatusRoute()
                }
                // 冒充 Play 模块的页面跳转与 WS 端点
                get("/play") { call.respondRedirect("/resources/play/index.html") }
                get("/play/uno") { call.respondRedirect("/resources/play/uno.html") }
                get("/play/ws") { call.respondText("ws-handshake") }
                // 冒充 Video 的入口，用来对比两者被拦时的文案
                get("/video") { call.respondRedirect("/resources/video/index.html") }
                // 非娱乐模块的接口，必须照常可用
                get("/whoami") { call.respondText("handler") }
            }
        }
        block(createClient { followRedirects = false })
    }

    // ===== 关闭期间 =====

    @Test
    fun `play entry and pages are blocked while closed`() = withApp { client ->
        VideoGate.open = false
        // 页面跳转入口：不该再把人送到游戏页（接口类回 403 JSON）
        assertEquals(HttpStatusCode.Forbidden, client.get("/play").status)
        assertEquals(HttpStatusCode.Forbidden, client.get("/play/uno").status)
        // 直接输静态页地址同样进不去 —— 但它是「页面」，所以走 302 踢回课表，
        // 和视频页的处理一致（用户看到的是「现在是上课时间」，不是一片报错）
        val pageResp = client.get("/resources/play/index.html")
        assertEquals(HttpStatusCode.Found, pageResp.status, "页面应 302 踢回课表")
        assertEquals("/resources/timetable.html", pageResp.headers["Location"])
        assertEquals(HttpStatusCode.Found, client.get("/resources/play/uno.html").status)
        // 静态脚本也不能拿到（否则能被别处引用）
        assertEquals(HttpStatusCode.Found, client.get("/resources/play/play.js").status)
        // WS 握手端点也拦，等于关闭期间不能建立新连接
        assertEquals(HttpStatusCode.Forbidden, client.get("/play/ws").status)
    }

    @Test
    fun `chat and other modules stay reachable while play is closed`() = withApp { client ->
        VideoGate.open = false
        // 关的是娱乐模块，不是整个服务器
        assertEquals(HttpStatusCode.OK, client.get("/whoami").status)
        assertEquals(HttpStatusCode.OK, client.get("/resources/timetable.html").status)
    }

    @Test
    fun `playStatus stays reachable and reports closed`() = withApp { client ->
        VideoGate.open = false
        val resp = client.get("/playStatus")
        assertEquals(HttpStatusCode.OK, resp.status, "状态接口必须永远可达")
        assertEquals("""{"open":false}""", resp.bodyAsText())
        // 与视频的状态接口同源同判据
        assertEquals("""{"open":false}""", client.get("/videoStatus").bodyAsText())
    }

    @Test
    fun `the play error says which module is closed`() = withApp { client ->
        VideoGate.open = false
        val body = client.get("/play/uno").bodyAsText()
        assertTrue(body.contains("小游戏"), "小游戏应给出自己的说明：$body")
        val videoBody = client.get("/video").bodyAsText()
        assertTrue(videoBody.contains("视频"), "视频保持原有文案：$videoBody")
    }

    // ===== 打开期间 =====

    @Test
    fun `play is available when the gate is open`() = withApp { client ->
        assertEquals(HttpStatusCode.Found, client.get("/play").status)
        assertEquals(HttpStatusCode.Found, client.get("/play/uno").status)
        assertEquals(HttpStatusCode.OK, client.get("/resources/play/index.html").status)
        assertEquals(HttpStatusCode.OK, client.get("/play/ws").status)
        assertEquals("""{"open":true}""", client.get("/playStatus").bodyAsText())
    }

    // ===== 手动开关（与视频共用） =====

    @Test
    fun `manual open during class lets play through`() = withApp { client ->
        // 正课中
        VideoGate.open = false
        VideoGate.setManualOverride(true)
        // 一次手动放行同时作用于视频与游戏 —— 这是「同步」的核心
        assertEquals("""{"open":true}""", client.get("/playStatus").bodyAsText())
        assertEquals("""{"open":true}""", client.get("/videoStatus").bodyAsText())
        assertEquals(HttpStatusCode.Found, client.get("/play").status)
    }

    @Test
    fun `manual close outside class blocks play too`() = withApp { client ->
        VideoGate.open = true
        VideoGate.setManualOverride(false)
        assertEquals("""{"open":false}""", client.get("/playStatus").bodyAsText())
        assertEquals(HttpStatusCode.Forbidden, client.get("/play").status)
    }

    @Test
    fun `going back to auto follows the timetable again`() = withApp { client ->
        VideoGate.open = true
        VideoGate.setManualOverride(false)
        assertEquals(HttpStatusCode.Forbidden, client.get("/play").status)

        VideoGate.setManualOverride(null)
        assertNull(VideoGate.manualOverride)
        assertEquals(HttpStatusCode.Found, client.get("/play").status)
    }

    @Test
    fun `a period change drops the manual override for play as well`() = withApp { client ->
        VideoGate.applyPhase("class:2026-11-04:3")
        VideoGate.setManualOverride(true)
        assertEquals(HttpStatusCode.Found, client.get("/play").status)

        // 同一节内不受影响
        VideoGate.applyPhase("class:2026-11-04:3")
        assertTrue(VideoGate.manualOpen)
        assertEquals(HttpStatusCode.Found, client.get("/play").status)

        // 换节 → 手动开关收回，回到课表判定（正课 = 关闭）
        VideoGate.applyPhase("class:2026-11-04:4")
        assertNull(VideoGate.manualOverride)
        assertEquals(HttpStatusCode.Forbidden, client.get("/play").status)
    }

    // ===== control 豁免 =====

    @Test
    fun `control clients keep playing during class`() = withApp { client ->
        VideoGate.isControl = { true }
        VideoGate.open = false
        // 页面与状态接口都要放行，否则控制端会被自己的轮询踢去课表
        assertEquals(HttpStatusCode.Found, client.get("/play").status)
        assertEquals("""{"open":true}""", client.get("/playStatus").bodyAsText())
    }

    // ===== 路径判定 =====

    @Test
    fun `blocks covers every play entry but never the status endpoint`() {
        assertTrue(VideoGate.blocks("/play"))
        assertTrue(VideoGate.blocks("/play/undercover"))
        assertTrue(VideoGate.blocks("/play/werewolf"))
        assertTrue(VideoGate.blocks("/play/uno"))
        assertTrue(VideoGate.blocks("/play/doudizhu"))
        assertTrue(VideoGate.blocks("/play/ws"))
        assertTrue(VideoGate.blocks("/resources/play/index.html"))
        assertTrue(VideoGate.blocks("/resources/play/play.js"))
        assertTrue(VideoGate.blocks("/resources/play/play.css"))
        // 状态接口必须可达，否则前端分不清「被关了」和「断网了」
        assertFalse(VideoGate.blocks("/playStatus"))
        assertFalse(VideoGate.blocks("/videoStatus"))
        // 别的模块不许被牵连
        assertFalse(VideoGate.blocks("/chat"))
        assertFalse(VideoGate.blocks("/message"))
        assertFalse(VideoGate.blocks("/resources/timetable.html"))
        assertFalse(VideoGate.blocks("/resources/chat.html"))
    }

    @Test
    fun `isPlayPath separates the play copy from the video copy`() {
        assertTrue(VideoGate.isPlayPath("/play"))
        assertTrue(VideoGate.isPlayPath("/play/ws"))
        assertTrue(VideoGate.isPlayPath("/resources/play/uno.html"))
        assertFalse(VideoGate.isPlayPath("/video"))
        assertFalse(VideoGate.isPlayPath("/resources/video/watch.html"))
        // 前缀之外的同名片段不算（别把 /players 之类误判）
        assertFalse(VideoGate.isPlayPath("/resources/chat.html"))
        assertFalse(VideoGate.isPlayPath("/players"))
    }
}
