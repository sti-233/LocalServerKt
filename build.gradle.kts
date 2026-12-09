plugins {
    kotlin("jvm") version "2.1.0"
    kotlin("plugin.serialization") version "2.1.0"
    application
}

group = "lib.server.local"
version = "1.0"

repositories {
    mavenCentral()
}

tasks.test {
    useJUnitPlatform()
    testLogging {
        events("passed", "skipped", "failed")
    }
    // 测试在 build/test-work 下运行：服务端按工作目录写 userList.json / cache/ / logs.txt，
    // 放这里避免污染仓库根目录（build/ 已在 .gitignore 中）
    workingDir = layout.buildDirectory.dir("test-work").get().asFile
    doFirst {
        workingDir.mkdirs()
    }
}
kotlin {
    jvmToolchain(23)
}

application {
    mainClass.set("localserver.ServerKt")
}

/**
 * 生成 `lib/tikzjax/tex_files/index.json`：TeX 宏包数据清单。
 *
 * 为什么要它：知识页的 Service Worker 要在安装时把这些 `.dat` 全部预装进缓存，
 * 否则离线时画一张"没用过的宏包"的图就会编译失败（`tex_files/${sty}.dat` 拉不到）。
 * 但资源都打进 jar 里，**运行时无法枚举目录** —— 所以清单得在构建期定下来。
 *
 * 不把 249 个文件名硬编码进 SW：宏包集变了就得手工同步，漏一个就有一张图坏掉。
 */
val generateTikzIndex by tasks.registering {
    val srcDir = layout.projectDirectory.dir("src/main/resources/lib/tikzjax/tex_files")
    val outFile = layout.buildDirectory.file("generated/tikz/tex_files/index.json")

    inputs.dir(srcDir)
    outputs.file(outFile)

    doLast {
        val dir = srcDir.asFile
        val names = if (dir.isDirectory) {
            dir.listFiles { f -> f.isFile && f.name.endsWith(".dat") }
                ?.map { it.name }
                ?.sorted()
                ?: emptyList()
        } else {
            emptyList()
        }
        val out = outFile.get().asFile
        out.parentFile.mkdirs()
        // 手写 JSON 够用：文件名只含字母/数字/点/下划线/连字符，不存在转义问题
        out.writeText(names.joinToString(",", "[", "]") { "\"$it\"" }, Charsets.UTF_8)
        println("tikz index: ${names.size} 个宏包数据已登记")
    }
}

tasks.processResources {
    // 清单在打包时混进 resources 的同一路径下
    from(generateTikzIndex) {
        into("lib/tikzjax/tex_files")
    }
}

tasks.jar {
    manifest {
        attributes["Main-Class"] = "localserver.ServerKt"
    }
    from(configurations.runtimeClasspath.get().map { if (it.isDirectory) it else zipTree(it) }) {
        duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    }
}

val ktorVersion = "3.1.1"

dependencies {
    testImplementation(kotlin("test"))
    testImplementation("org.junit.jupiter:junit-jupiter:5.10.2")
    testImplementation("io.ktor:ktor-server-test-host-jvm:$ktorVersion")
    // 私聊/群聊的 WS 广播去重需要真的开一条 WebSocket 连接来验（自己发给自己时只能收到一条）
    testImplementation("io.ktor:ktor-client-websockets-jvm:$ktorVersion")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
    implementation("io.ktor:ktor-server-core-jvm:$ktorVersion")
    implementation("io.ktor:ktor-server-netty:$ktorVersion")
    implementation("io.ktor:ktor-serialization-kotlinx-json:$ktorVersion")
    implementation("io.ktor:ktor-server-websockets-jvm:$ktorVersion")
    implementation("io.ktor:ktor-server-resources:$ktorVersion")
    implementation("io.ktor:ktor-server-auth:$ktorVersion")
    implementation("io.ktor:ktor-server-sse:$ktorVersion")
    implementation("io.ktor:ktor-server-status-pages:$ktorVersion")
    // 条件请求（If-Modified-Since → 304）：静态资源每次进页面都要重下的根源是既没有
    // Cache-Control 也没人处理版本头，见 Server.kt 的 staticResources 配置
    implementation("io.ktor:ktor-server-conditional-headers:$ktorVersion")
    implementation("io.ktor:ktor-client-core:$ktorVersion")
    implementation("io.ktor:ktor-client-cio:$ktorVersion")
    implementation("ch.qos.logback:logback-classic:1.5.26")
}