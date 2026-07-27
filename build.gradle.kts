import org.jetbrains.intellij.platform.gradle.TestFrameworkType

plugins {
    id("java")
    id("org.jetbrains.kotlin.jvm") version "1.9.24"
    id("org.jetbrains.intellij.platform") version "2.1.0"
}

group = providers.gradleProperty("pluginGroup").get()
version = providers.gradleProperty("pluginVersion").get()

repositories {
    mavenCentral()
    intellijPlatform {
        defaultRepositories()
    }
}

dependencies {
    intellijPlatform {
        create(providers.gradleProperty("platformType"), providers.gradleProperty("platformVersion"))
        instrumentationTools()
        testFramework(TestFrameworkType.Platform)
    }
    // Phase 1:RAG 向量存储。sqlite-jdbc 自带各平台原生 SQLite 库(Windows/macOS/Linux),
    // 无需额外安装。向量存 BLOB 列,Kotlin 端做余弦相似度搜索。
    implementation("org.xerial:sqlite-jdbc:3.45.1.0")
    testImplementation(kotlin("test"))
    testImplementation(kotlin("test-junit5"))
    testImplementation("org.junit.jupiter:junit-jupiter:5.9.3")
    // IntelliJ Platform 的 JUnit5 测试框架注册了 com.intellij.tests.JUnit5TestSessionListener,
    // 它依赖 junit.framework.TestCase(JUnit 3 兼容类),需要 junit 4 在测试 classpath 上。
    testImplementation("junit:junit:4.13.2")
}

kotlin {
    jvmToolchain(17)
}

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(17)
    }
}

intellijPlatform {
    pluginConfiguration {
        name = providers.gradleProperty("pluginName")
        version = providers.gradleProperty("pluginVersion")
        ideaVersion {
            // 233 = 2023.3 平台;Inline Completion API 自 2023.3 起才存在
            sinceBuild = provider { "233" }
            // 已检查 261 的兼容层;避免未经验证的新平台继续安装后静默失效。
            untilBuild = provider { "261.*" }
        }
    }
}

// Phase 1:Tree-sitter 原生库随插件分发。
// 编译好的 tree-sitter 核心库与各语言语法库(.dll/.so/.dylib)放在
// src/main/resources/native/<platform>/ 下,打包时复制到插件 ZIP 的 lib/native/ 目录,
// 运行时由 TreeSitterLoader 用 System.load(absolutePath) 加载。
// 当前仅提供 windows-x86_64 编译产物,其余平台后续补充;加载失败时降级。
val copyNativeLibs by tasks.registering(Copy::class) {
    from(layout.projectDirectory.dir("src/main/resources/native"))
    into(layout.buildDirectory.dir("native-libs"))
}

tasks {
    withType<JavaCompile> {
        options.encoding = "UTF-8"
    }
    test {
        useJUnitPlatform()
    }
}
