package localserver.utils

import java.io.File

/**
 * 运行中代码所在目录：jar 形态 = jar 的父目录（`java -jar xxx/LocalServerKt-1.0.jar` 就是 `xxx/`），
 * `./gradlew run` 形态 = classes 目录（`build/classes/kotlin/main`）。
 *
 * 取不到时返回空串，调用方各自兜底（Terminal 退回用户目录、`/defaultFileDir` 回 500、
 * TLS 的 keystore 退回工作目录）。
 *
 * 放在 utils 而不是 module：`utils/Tls` 要用它生成 keystore，而 utils → module 是禁止的反向依赖。
 */
object AppDir {
    fun path(): String = runCatching {
        val f = File(AppDir::class.java.protectionDomain.codeSource.location.toURI())
        if (f.isFile) f.parentFile else f
    }.getOrNull()?.absolutePath ?: ""
}
