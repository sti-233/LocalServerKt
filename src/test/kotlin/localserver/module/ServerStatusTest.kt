package localserver.module

import localserver.module.Control.controlRoute

import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.install
import io.ktor.server.auth.Authentication
import io.ktor.server.auth.basic
import io.ktor.server.auth.form
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.*
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * `/serverStatus`：前端全站守卫（lib/server-guard.js）轮询的开关状态。
 *
 * 关键约定：
 * - 免鉴权、永远可达 —— 关服后 auth 会挡普通用户，这个端点若也挂 auth 就读不到"关了"；
 * - control 用户恒回 up:true —— 按了 /exit 的人要能留在控制面板点 /start 恢复；
 * - no-store —— 值随时翻转，缓存住就关不掉。
 */
class ServerStatusTest {

    @BeforeTest
    fun setUp() {
        Control.state = true
        Control.isControl = { false }
    }

    @AfterTest
    fun tearDown() {
        Control.state = true
        Control.isControl = { Control.allowed(it) }
    }

    private fun withApp(block: suspend (io.ktor.client.HttpClient) -> Unit) = testApplication {
        application {
            install(Authentication) {
                form("auth") { }
                basic("control") { }
            }
            routing { controlRoute() }
        }
        block(client)
    }

    @Test
    fun `status reflects the server state without auth`() = withApp { client ->
        // 不装 skipWhen：form("auth") 保持默认挑战，证明这个端点确实不需要鉴权
        val up = client.get("/serverStatus")
        assertEquals(HttpStatusCode.OK, up.status)
        assertEquals("no-store", up.headers["Cache-Control"])
        assertEquals(true, Json.parseToJsonElement(up.bodyAsText()).jsonObject["up"]!!.jsonPrimitive.boolean)

        Control.state = false
        val down = client.get("/serverStatus")
        assertEquals(HttpStatusCode.OK, down.status)
        assertEquals(false, Json.parseToJsonElement(down.bodyAsText()).jsonObject["up"]!!.jsonPrimitive.boolean)
    }

    @Test
    fun `control users stay up after shutdown`() = withApp { client ->
        Control.state = false
        Control.isControl = { true }

        val resp = client.get("/serverStatus")
        assertEquals(HttpStatusCode.OK, resp.status)
        assertEquals(true, Json.parseToJsonElement(resp.bodyAsText()).jsonObject["up"]!!.jsonPrimitive.boolean)
    }
}
