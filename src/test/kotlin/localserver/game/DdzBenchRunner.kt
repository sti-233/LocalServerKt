package localserver.game

import java.util.Random

/**
 * 自对局基准的 runner（`gradle test` 不收集，纯手动）。
 *
 * 走 JUnit 的 @Test 但只在系统属性 `ddz.bench` 存在时才真正跑，
 * 平时是一条空断言 —— 这样既能用 `./gradlew test --tests` 摘出来跑，
 * 又不会给常规构建增加时间。
 */
class DdzBenchRunner {

    @kotlin.test.Test
    fun runBench() {
        // 环境变量会随测试 JVM 继承；不设就整条跳过（常规构建零开销）。
        val n = System.getenv("DDZ_BENCH") ?: return
        DdzBench.main(arrayOf(n, "easy"))
        DdzBench.main(arrayOf(n, "hard"))
    }
}
