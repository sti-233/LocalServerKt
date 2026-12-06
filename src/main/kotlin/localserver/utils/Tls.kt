package localserver.utils

import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * HTTPS 连接器用的证书：内嵌 CA 私钥 → 现签一张叶子证书。
 *
 * 为什么要现签：内嵌的 `cert/emudhra-root-aaa.p12` 是**CA 证书**（`CA:TRUE`、`KeyUsage` 只有
 * `keyCertSign/crlSign`、没有 SAN），既不能直接当服务端证书用，也不该这么用 —— 服务端证书必须
 * 带当前访问地址的 SAN，而本机地址是 DHCP 发的、会变。所以每次启动检查一遍：缓存里的叶子证书
 * 若已覆盖当前 IP 且没临近过期就复用，否则用 CA 私钥重签一张。
 *
 * 产物：`<jar 同目录>/localserver-tls.p12`（PKCS12，含叶子私钥 + 叶子证书 + CA 证书）。
 * 放在 jar 同目录是为了「整个目录拷走换台机器跑」时不用重新配置。
 *
 * 注意：这张 CA 在公网信任链里是**已吊销**的（Sectigo / AAA 根，Windows 链构建结果为
 * `Revoked + PartialChain + ExplicitDistrust`），浏览器会报 `NET::ERR_CERT_REVOKED`。
 * 想用 https 就得在客户端自己信任这张 CA（或手动忽略告警）。这不是服务端能解决的。
 */
object Tls {
    /** 内嵌 CA（只含一条 PrivateKeyEntry，alias = emudhra-root-aaa） */
    private const val CA_RESOURCE = "/cert/emudhra-root-aaa.p12"
    private const val CA_PASSWORD = "emudhra"

    /** 生成的 keystore 里叶子证书的 alias */
    const val ALIAS = "localserver"

    /** keystore 口令：Ktor 的 sslConnector 要 `() -> CharArray`，这里直接给 CharArray */
    val STORE_PASSWORD: CharArray get() = "localserver".toCharArray()

    private const val STORE_FILE = "localserver-tls.p12"

    /** 叶子证书有效期；CA 自己 2029-01-01 到期，签出来的不会超过它 */
    private const val VALID_DAYS = 397L
    private const val RENEW_BEFORE_MS = 30L * 24 * 3600 * 1000

    /** 开关：`-Dlocalserver.https=0` 或环境变量 `LOCALSERVER_HTTPS=0` 可关掉 HTTPS */
    private const val DISABLE_PROP = "localserver.https"
    private const val DISABLE_ENV = "LOCALSERVER_HTTPS"

    /** HTTPS 端口（解析逻辑在 [Ports]，默认 1145） */
    fun port(): Int = Ports.https()

    fun disabled(): Boolean {
        val raw = System.getProperty(DISABLE_PROP)?.trim().orEmpty()
            .ifEmpty { System.getenv(DISABLE_ENV)?.trim().orEmpty() }
        return raw == "0" || raw.equals("false", ignoreCase = true) || raw.equals("off", ignoreCase = true)
    }

    /** 缓存的 keystore 路径（jar 同目录；取不到时用工作目录；测试用 `-Dlocalserver.tlsDir=` 改道） */
    fun storeFile(): File {
        val override = System.getProperty("localserver.tlsDir")?.trim().orEmpty()
        val dir = override.ifEmpty { AppDir.path().ifEmpty { "." } }
        return File(dir, STORE_FILE)
    }

    /**
     * 拿到可用的 keystore；任何一步失败都返回 null（调用方退回只开 HTTP），
     * 绝不让证书问题把整个服务拖死。
     */
    fun keyStore(): KeyStore? = runCatching {
        val (caCert, caKey) = loadCa()
        val hosts = sanHosts()
        loadCached(caCert, hosts) ?: issue(caCert, caKey, hosts).also {
            Logger.debug(
                "TLS: 已用内嵌 CA 现签叶子证书，SAN = ${hosts.joinToString(", ")}，" +
                    "写入 ${storeFile().absolutePath}"
            )
        }
    }.getOrElse { e ->
        Logger.error("TLS: 初始化失败，本次只开 HTTP：$e")
        null
    }

    /** 需要出现在 SAN 里的名字：当前内网地址 + 本机回环 */
    private fun sanHosts(): List<String> = buildList {
        add(LocalIp.current())
        add("127.0.0.1")
        add("localhost")
    }.filter { it.isNotBlank() }.distinct()

    // ==================== 内嵌 CA ====================

    private fun loadCa(): Pair<X509Certificate, PrivateKey> {
        val stream = Tls::class.java.getResourceAsStream(CA_RESOURCE)
            ?: error("内嵌 CA 缺失：$CA_RESOURCE")
        val ks = KeyStore.getInstance("PKCS12")
        stream.use { ks.load(it, CA_PASSWORD.toCharArray()) }
        val alias = ks.aliases().toList().firstOrNull { ks.isKeyEntry(it) }
            ?: error("$CA_RESOURCE 里没有私钥条目")
        val key = ks.getKey(alias, CA_PASSWORD.toCharArray()) as? PrivateKey
            ?: error("$CA_RESOURCE 里的 $alias 不是私钥条目")
        val cert = ks.getCertificate(alias) as? X509Certificate
            ?: error("$CA_RESOURCE 里的 $alias 没有证书")
        return cert to key
    }

    // ==================== 缓存 ====================

    /** 缓存可用就返回，否则 null（覆盖不到当前 IP / 快过期 / 被换过 CA / 文件坏了） */
    private fun loadCached(caCert: X509Certificate, hosts: List<String>): KeyStore? = runCatching {
        val file = storeFile()
        if (!file.isFile) return null
        val ks = KeyStore.getInstance("PKCS12")
        FileInputStream(file).use { ks.load(it, STORE_PASSWORD) }
        val leaf = ks.getCertificateChain(ALIAS)?.firstOrNull() as? X509Certificate ?: return null
        val fresh = leaf.notAfter.time - System.currentTimeMillis() > RENEW_BEFORE_MS
        val sameIssuer = leaf.issuerX500Principal == caCert.subjectX500Principal
        if (!fresh || !sameIssuer || !covers(leaf, hosts)) {
            Logger.debug("TLS: 缓存的叶子证书已不适用（IP 变了 / 临近过期 / CA 换了），重新签发")
            return null
        }
        ks
    }.getOrNull()

    private fun covers(cert: X509Certificate, hosts: List<String>): Boolean {
        val names = runCatching { cert.subjectAlternativeNames }.getOrNull()
            ?.mapNotNull { row -> row.getOrNull(1)?.toString()?.lowercase() }
            ?.toSet()
            ?: return false
        return hosts.all { it.lowercase() in names }
    }

    // ==================== 签发 ====================

    private fun issue(caCert: X509Certificate, caKey: PrivateKey, hosts: List<String>): KeyStore {
        val kpg = KeyPairGenerator.getInstance("EC")
        kpg.initialize(ECGenParameterSpec("secp256r1"))
        val keyPair = kpg.generateKeyPair()

        val now = System.currentTimeMillis()
        // 回拨 1 小时：容忍客户端时钟略慢，免得刚签出来就报 "not yet valid"
        val notBefore = Date(now - 3600_000L)
        val notAfter = Date(minOf(now + VALID_DAYS * 86_400_000L, caCert.notAfter.time - 86_400_000L))
        val serial = BigInteger(63, SecureRandom()).max(BigInteger.ONE)

        val sigAlg = Der.seq(Der.oid(OID_ECDSA_SHA256))
        val subject = Der.seq(
            Der.set(Der.seq(Der.oid(OID_CN), Der.utf8(hosts.first()))),
            Der.set(Der.seq(Der.oid(OID_O), Der.utf8("LocalServer")))
        )

        val aki = caKeyIdentifier(caCert)
            ?: sha1(Der.bitStringOf(caCert.publicKey.encoded))
        val ski = sha1(Der.bitStringOf(keyPair.public.encoded))

        val extensions = Der.seq(
            // basicConstraints: cA = FALSE（空 SEQUENCE）
            extension(OID_BASIC_CONSTRAINTS, true, Der.seq()),
            // keyUsage: digitalSignature（bit 0）
            extension(OID_KEY_USAGE, true, Der.bitString(byteArrayOf(0x80.toByte()), 7)),
            // extKeyUsage: serverAuth
            extension(OID_EXT_KEY_USAGE, false, Der.seq(Der.oid(OID_SERVER_AUTH))),
            // subjectAltName
            extension(OID_SAN, false, Der.seq(*hosts.map { Der.generalName(it) }.toTypedArray())),
            // subjectKeyIdentifier
            extension(OID_SKI, false, Der.octetString(ski)),
            // authorityKeyIdentifier
            extension(OID_AKI, false, Der.seq(Der.implicit(0, aki)))
        )

        val tbs = Der.seq(
            Der.explicit(0, Der.integer(BigInteger.valueOf(2))), // version v3
            Der.integer(serial),
            sigAlg,
            Der.subjectNameOf(caCert.encoded), // issuer = CA 的 subject，原样搬 DER
            Der.seq(Der.utcTime(notBefore), Der.utcTime(notAfter)),
            subject,
            keyPair.public.encoded, // SubjectPublicKeyInfo 本身就是 DER
            Der.explicit(3, extensions)
        )

        val signer = Signature.getInstance("SHA256withECDSA")
        signer.initSign(caKey)
        signer.update(tbs)
        val der = Der.seq(tbs, sigAlg, Der.bitString(signer.sign()))

        val leaf = CertificateFactory.getInstance("X.509")
            .generateCertificate(ByteArrayInputStream(der)) as X509Certificate

        // 自检：DER 拼错或签名对不上都在这里炸，而不是等浏览器报错
        leaf.verify(caCert.publicKey)

        val ks = KeyStore.getInstance("PKCS12")
        ks.load(null, null)
        ks.setKeyEntry(ALIAS, keyPair.private, STORE_PASSWORD, arrayOf(leaf, caCert))

        val file = storeFile()
        file.parentFile?.mkdirs()
        FileOutputStream(file).use { ks.store(it, STORE_PASSWORD) }
        return ks
    }

    private fun extension(oid: String, critical: Boolean, value: ByteArray): ByteArray = Der.seq(
        Der.oid(oid),
        *(if (critical) arrayOf(Der.bool(true)) else emptyArray<ByteArray>()),
        Der.octetString(value)
    )

    /** 从 CA 证书里取出它的 SKI 扩展值（KeyIdentifier 字节），取不到返回 null */
    private fun caKeyIdentifier(caCert: X509Certificate): ByteArray? = runCatching {
        val raw = caCert.getExtensionValue(OID_SKI) ?: return null
        // getExtensionValue 返回「包着 extnValue 的 OCTET STRING」，里面还套一层 OCTET STRING
        Der.contentOf(Der.contentOf(raw, 0), 0)
    }.getOrNull()

    private fun sha1(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-1").digest(bytes)

    // OID 常量（DER 里只写点分形式，集中一份便于对照）
    private const val OID_CN = "2.5.4.3"
    private const val OID_O = "2.5.4.10"
    private const val OID_ECDSA_SHA256 = "1.2.840.10045.4.3.2"
    private const val OID_BASIC_CONSTRAINTS = "2.5.29.19"
    private const val OID_KEY_USAGE = "2.5.29.15"
    private const val OID_EXT_KEY_USAGE = "2.5.29.37"
    private const val OID_SERVER_AUTH = "1.3.6.1.5.5.7.3.1"
    private const val OID_SAN = "2.5.29.17"
    private const val OID_SKI = "2.5.29.14"
    private const val OID_AKI = "2.5.29.35"
}

/**
 * 只够拼 X.509 证书用的最小 DER 编码器。
 *
 * 为什么不引 BouncyCastle：这里要签的东西固定到不能再固定（一张 v3 叶子证书、六个固定扩展），
 * 为此往 fat jar 里塞 10MB 依赖不值当。DER 是纯字节拼接，签完立刻用 JDK 自己的
 * `CertificateFactory` 解析 + `verify()` 自检，拼错不会静默通过。
 */
private object Der {
    fun tlv(tag: Int, content: ByteArray): ByteArray =
        byteArrayOf(tag.toByte()) + length(content.size) + content

    private fun length(n: Int): ByteArray = when {
        n < 0x80 -> byteArrayOf(n.toByte())
        n <= 0xFF -> byteArrayOf(0x81.toByte(), n.toByte())
        n <= 0xFFFF -> byteArrayOf(0x82.toByte(), (n shr 8).toByte(), n.toByte())
        else -> byteArrayOf(0x83.toByte(), (n shr 16).toByte(), (n shr 8).toByte(), n.toByte())
    }

    private fun cat(vararg parts: ByteArray): ByteArray {
        val out = ByteArray(parts.sumOf { it.size })
        var at = 0
        for (p in parts) {
            System.arraycopy(p, 0, out, at, p.size)
            at += p.size
        }
        return out
    }

    fun seq(vararg parts: ByteArray) = tlv(0x30, cat(*parts))
    fun set(vararg parts: ByteArray) = tlv(0x31, cat(*parts))

    /** [n] EXPLICIT：显式标签（version 用 [0]、extensions 用 [3]） */
    fun explicit(n: Int, inner: ByteArray) = tlv(0xA0 + n, inner)

    /** [n] IMPLICIT primitive：GeneralName / AKI 的 keyIdentifier 用 */
    fun implicit(n: Int, content: ByteArray) = tlv(0x80 + n, content)

    fun bool(b: Boolean) = tlv(0x01, byteArrayOf(if (b) 0xFF.toByte() else 0x00))
    fun integer(v: BigInteger) = tlv(0x02, v.toByteArray())
    fun octetString(b: ByteArray) = tlv(0x04, b)
    fun bitString(b: ByteArray, unusedBits: Int = 0) = tlv(0x03, byteArrayOf(unusedBits.toByte()) + b)
    fun utf8(s: String) = tlv(0x0C, s.toByteArray(Charsets.UTF_8))

    fun oid(dotted: String): ByteArray {
        val parts = dotted.split('.').map { it.toLong() }
        require(parts.size >= 2) { "OID 至少要两段：$dotted" }
        val out = ArrayList<Byte>(8)
        out.add((parts[0] * 40 + parts[1]).toByte())
        for (p in parts.drop(2)) {
            val stack = ArrayList<Byte>(4)
            var v = p
            do {
                stack.add((v and 0x7F).toByte())
                v = v shr 7
            } while (v > 0)
            for (i in stack.indices.reversed()) {
                out.add(if (i == 0) stack[i] else (stack[i].toInt() or 0x80).toByte())
            }
        }
        return tlv(0x06, out.toByteArray())
    }

    /** UTCTime：`yyMMddHHmmssZ`（2050 年前都用它，本项目的有效期到不了 2050） */
    fun utcTime(date: Date): ByteArray {
        val fmt = SimpleDateFormat("yyMMddHHmmss'Z'", Locale.US)
        fmt.timeZone = TimeZone.getTimeZone("UTC")
        return tlv(0x17, fmt.format(date).toByteArray(Charsets.US_ASCII))
    }

    /** GeneralName：能解析成 IPv4 字面量就发 iPAddress([7])，否则发 dNSName([2]) */
    fun generalName(host: String): ByteArray {
        val ip = parseIpv4(host)
        return if (ip != null) implicit(7, ip) else tlv(0x82, host.toByteArray(Charsets.US_ASCII))
    }

    private fun parseIpv4(host: String): ByteArray? {
        val m = Regex("""^(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})$""").find(host) ?: return null
        val bytes = m.groupValues.drop(1).map { it.toInt() }
        if (bytes.any { it !in 0..255 }) return null
        return ByteArray(4) { bytes[it].toByte() }
    }

    /** 取一个完整 TLV 的 content（tag + len 之后的部分），at 是 tag 的下标 */
    fun contentOf(bytes: ByteArray, at: Int): ByteArray {
        val (len, contentAt) = readLength(bytes, at + 1)
        return bytes.copyOfRange(contentAt, contentAt + len)
    }

    /** 取 BIT STRING 的实际比特内容（跳过 unused-bits 字节），用来算 SKI */
    fun bitStringOf(spkiDer: ByteArray): ByteArray {
        // SubjectPublicKeyInfo ::= SEQUENCE { AlgorithmIdentifier, BIT STRING }
        var p = firstChildAt(spkiDer, 0) // 外层 SEQUENCE 的 content 起点
        p = elementEnd(spkiDer, p) // 跳过 AlgorithmIdentifier
        val bits = contentOf(spkiDer, p)
        require(bits.size >= 1) { "SPKI 里没有 BIT STRING 内容" }
        return bits.copyOfRange(1, bits.size) // 去掉 unused-bits 字节
    }

    /** 从证书 DER 里原样取出 subject 字段（作为新证书的 issuer），避免 DN 重新编码走样 */
    fun subjectNameOf(certDer: ByteArray): ByteArray {
        // Certificate ::= SEQUENCE { tbsCertificate, signatureAlgorithm, signatureValue }
        // TBSCertificate ::= SEQUENCE { [0] version, serialNumber, signature, issuer, validity, subject, ... }
        var p = firstChildAt(certDer, 0) // tbsCertificate 的 tag 位置
        p = firstChildAt(certDer, p) // tbs 的第一个子元素（v3 是 [0] version）
        if ((certDer[p].toInt() and 0xFF) == 0xA0) p = elementEnd(certDer, p) // 跳过 version
        p = elementEnd(certDer, p) // serialNumber
        p = elementEnd(certDer, p) // signature
        p = elementEnd(certDer, p) // issuer
        p = elementEnd(certDer, p) // validity
        return certDer.copyOfRange(p, elementEnd(certDer, p)) // subject（含 tag + len）
    }

    /** 某 TLV 的第一个子元素位置（content 起点），at 是 tag 的下标 */
    private fun firstChildAt(bytes: ByteArray, at: Int): Int = readLength(bytes, at + 1).second

    /** 某 TLV 的结束位置（下一个 TLV 的起点） */
    private fun elementEnd(bytes: ByteArray, at: Int): Int {
        val (len, contentAt) = readLength(bytes, at + 1)
        return contentAt + len
    }

    /** 返回 (内容长度, 内容起点)；at 是长度字段的下标 */
    private fun readLength(bytes: ByteArray, at: Int): Pair<Int, Int> {
        val first = bytes[at].toInt() and 0xFF
        if (first < 0x80) return first to at + 1
        val n = first and 0x7F
        var v = 0
        for (i in 0 until n) v = (v shl 8) or (bytes[at + 1 + i].toInt() and 0xFF)
        return v to at + 1 + n
    }
}
