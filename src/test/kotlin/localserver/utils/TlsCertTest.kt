package localserver.utils

import java.io.File
import java.security.KeyStore
import java.security.cert.X509Certificate
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * 叶子证书签发：SAN 覆盖当前 IP、链能验过、缓存能复用、IP 变了会重签。
 *
 * 这些断言直接对应「浏览器会不会认」：SAN 里没有当前地址就会报
 * `NET::ERR_CERT_COMMON_NAME_INVALID`，链验不过就是 `ERR_CERT_AUTHORITY_INVALID`。
 */
class TlsCertTest {
    private val tmp = File("build/test-work/tls-${System.nanoTime()}")

    @BeforeTest
    fun setUp() {
        tmp.mkdirs()
        System.setProperty("localserver.tlsDir", tmp.absolutePath)
        System.setProperty("localserver.ip", "192.168.100.17")
    }

    @AfterTest
    fun tearDown() {
        System.clearProperty("localserver.tlsDir")
        System.clearProperty("localserver.ip")
        tmp.deleteRecursively()
    }

    @Test
    fun `签出来的叶子证书带当前 IP 的 SAN 且能由 CA 验签`() {
        val ks = assertNotNull(Tls.keyStore(), "应当签出 keystore")
        val chain = assertNotNull(ks.getCertificateChain(Tls.ALIAS), "应当有证书链")
        assertEquals(2, chain.size, "链应是 [叶子, CA]")

        val leaf = chain[0] as X509Certificate
        val ca = chain[1] as X509Certificate

        // 由 CA 公钥验签：DER 拼错或签名不对这里就会抛
        leaf.verify(ca.publicKey)
        assertEquals(ca.subjectX500Principal, leaf.issuerX500Principal, "issuer 必须等于 CA 的 subject")

        val sans = leaf.subjectAlternativeNames.map { it[1].toString().lowercase() }.toSet()
        assertTrue("192.168.100.17" in sans, "SAN 应含当前 IP：$sans")
        assertTrue("localhost" in sans, "SAN 应含 localhost：$sans")
        assertTrue("127.0.0.1" in sans, "SAN 应含 127.0.0.1：$sans")

        // 服务端证书必须是叶子：cA=false，否则浏览器会拒绝
        assertEquals(-1, leaf.basicConstraints, "basicConstraints 里不该出现 CA:TRUE")
        val keyUsage = assertNotNull(leaf.keyUsage, "应当有 keyUsage")
        assertEquals(listOf(true, false, false, false, false, false, false, false, false), keyUsage.toList(),
            "keyUsage 只该有 digitalSignature")
        assertTrue(leaf.extendedKeyUsage.contains("1.3.6.1.5.5.7.3.1"), "EKU 必须含 serverAuth")
        assertTrue(leaf.notAfter.after(leaf.notBefore), "有效期方向要对")
    }

    @Test
    fun `keystore 落在 jar 同目录且第二次直接复用`() {
        val first = assertNotNull(Tls.keyStore())
        val file = Tls.storeFile()
        assertTrue(file.isFile, "应当写盘：${file.absolutePath}")
        val firstNotBefore = (first.getCertificateChain(Tls.ALIAS)[0] as X509Certificate).notBefore

        val second = assertNotNull(Tls.keyStore())
        val secondNotBefore = (second.getCertificateChain(Tls.ALIAS)[0] as X509Certificate).notBefore
        assertEquals(firstNotBefore, secondNotBefore, "IP 没变时应复用缓存，不重签")
    }

    @Test
    fun `IP 变了会重签`() {
        assertNotNull(Tls.keyStore())
        val before = readLeaf()

        System.setProperty("localserver.ip", "10.0.0.99")
        val ks = assertNotNull(Tls.keyStore())
        val leaf = ks.getCertificateChain(Tls.ALIAS)[0] as X509Certificate
        val sans = leaf.subjectAlternativeNames.map { it[1].toString() }.toSet()
        assertTrue("10.0.0.99" in sans, "新 IP 应当出现在 SAN 里：$sans")
        assertTrue(leaf.serialNumber != before.serialNumber, "应当重签（序列号不同）")
    }

    @Test
    fun `生成的 p12 能重新加载且私钥可用`() {
        assertNotNull(Tls.keyStore())
        val ks = KeyStore.getInstance("PKCS12")
        File(Tls.storeFile().absolutePath).inputStream().use { ks.load(it, Tls.STORE_PASSWORD) }
        assertNotNull(ks.getKey(Tls.ALIAS, Tls.STORE_PASSWORD), "私钥应当能用同一口令取出")
        val leaf = ks.getCertificateChain(Tls.ALIAS)[0] as X509Certificate
        // 私钥与证书公钥必须是同一对（否则 TLS 握手会失败）
        val signer = java.security.Signature.getInstance("SHA256withECDSA")
        signer.initSign(ks.getKey(Tls.ALIAS, Tls.STORE_PASSWORD) as java.security.PrivateKey)
        signer.update("localserver".toByteArray())
        val sig = signer.sign()
        val verifier = java.security.Signature.getInstance("SHA256withECDSA")
        verifier.initVerify(leaf.publicKey)
        verifier.update("localserver".toByteArray())
        assertTrue(verifier.verify(sig), "私钥与证书公钥必须配对")
    }

    private fun readLeaf(): X509Certificate {
        val ks = KeyStore.getInstance("PKCS12")
        File(Tls.storeFile().absolutePath).inputStream().use { ks.load(it, Tls.STORE_PASSWORD) }
        return ks.getCertificateChain(Tls.ALIAS)[0] as X509Certificate
    }
}
