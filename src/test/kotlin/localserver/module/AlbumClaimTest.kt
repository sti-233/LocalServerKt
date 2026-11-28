package localserver.module

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * 「WS 上看到的地址」凭据。
 *
 * 场景：有一种客户端 HTTP 走本机反向代理（源地址被改写成服务器自己），
 * WS 走直连（看得到真实地址）。相册页靠这条 WS 换来的令牌认定自己是谁。
 *
 * 令牌是**服务端在 WS 握手时**写入并绑定地址的，客户端只能拿到、不能声明，
 * 所以下面最重要的是最后两条：伪造/过期/未知令牌都必须退回到源地址。
 */
class AlbumClaimTest {

    private val server = "192.168.3.7"
    private val real = "192.168.3.9"

    @Test
    fun `token carries the address observed on the websocket`() {
        val token = Album.issueClaim(real, now = 1_000L)
        // 反代进来的 HTTP 请求源地址是服务器自己，令牌把真实地址带回来
        assertEquals(real, Album.claimIp(token, server, now = 1_000L))
    }

    @Test
    fun `tokens are unique per issue`() {
        val a = Album.issueClaim(real)
        val b = Album.issueClaim(real)
        assertNotEquals(a, b)
        assertTrue(a.length >= 32)
    }

    @Test
    fun `missing or blank token falls back to the source address`() {
        assertEquals(server, Album.claimIp(null, server))
        assertEquals(server, Album.claimIp("", server))
        assertEquals(server, Album.claimIp("   ", server))
    }

    @Test
    fun `unknown token falls back to the source address`() {
        // 猜一个不存在的令牌不该换来任何身份
        assertEquals(server, Album.claimIp("deadbeef".repeat(8), server))
    }

    @Test
    fun `expired token falls back to the source address`() {
        val token = Album.issueClaim(real, now = 1_000L)
        // 2 小时 1 毫秒后过期
        val later = 1_000L + 2 * 60 * 60 * 1000L + 1
        assertEquals(server, Album.claimIp(token, server, now = later))
    }

    @Test
    fun `a token cannot be replayed after expiry`() {
        val token = Album.issueClaim(real, now = 1_000L)
        val later = 1_000L + 2 * 60 * 60 * 1000L + 1
        assertEquals(server, Album.claimIp(token, server, now = later))
        // 过期项在读到时就被摘掉了，再问一次仍然是源地址（而不是"复活"）
        assertEquals(server, Album.claimIp(token, server, now = 1_000L))
    }
}
