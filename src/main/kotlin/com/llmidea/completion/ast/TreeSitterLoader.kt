package com.llmidea.completion.ast

import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.application.ApplicationManager
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * Tree-sitter 原生库加载器(Phase 1)。
 *
 * 自编译的 tree-sitter 核心库与各语言语法库作为插件资源分发:
 *  - 原生库放在 `resources/native/<platform>/` 下(如 `windows-x86_64/tree_sitter.dll`);
 *  - 运行时提取到插件临时目录,用 `System.load(absolutePath)` 加载;
 *  - 加载失败时降级:AST 功能不可用但补全正常工作,不抛异常。
 *
 * 平台检测:`os.name` + `os.arch` → 选择子目录。
 * 当前仅提供 `windows-x86_64` 编译产物,其余平台后续补充。
 *
 * JNI 桥接:不引入 JNA(与平台自带 JNA 版本冲突),通过 System.load 直接加载
 * 自编译的 JNI 桥接库,调用 tree-sitter C API 的最小子集。
 *
 * 线程安全:[load] 用 `synchronized` 保护,确保原生库只加载一次。
 */
object TreeSitterLoader {

    private val log = logger<TreeSitterLoader>()
    private var loaded = false
    private var loadFailed = false

    /**
     * 当前平台对应的资源子目录名。
     *  - Windows x86_64 → "windows-x86_64"
     *  - Linux x86_64    → "linux-x86_64"
     *  - macOS x86_64    → "darwin-x86_64"
     *  - macOS aarch64   → "darwin-aarch64"
     *  - 其余            → null(不支持,AST 功能不可用)
     */
    val platformDir: String? by lazy { detectPlatformDir() }

    /**
     * 尝试加载 Tree-sitter 原生库。成功后 [isAvailable] 返回 true。
     * 多次调用安全(幂等),首次失败后不再重试。
     *
     * 加载流程:
     *  1. 检测平台 → 无对应平台库则标记失败并返回;
     *  2. 从 classpath 读取 `native/<platform>/` 下的所有 .dll/.so/.dylib;
     *  3. 提取到临时目录(应用级缓存路径 `llmidea-native/`);
     *  4. 依次 `System.load(absolutePath)`。
     */
    @Synchronized
    fun load() {
        if (loaded || loadFailed) return

        val dir = platformDir
        if (dir == null) {
            log.info("Tree-sitter: 当前平台不支持,跳过加载")
            loadFailed = true
            return
        }

        // 原生库文件名(按平台命名约定)
        // tree_sitter_jni 是 JNI 桥接库(静态链接了核心库 + 所有语法库),优先加载
        val libs = listOf(
            "tree_sitter_jni",   // JNI 桥接库(含核心 + 所有语法)
            "tree_sitter",       // 核心库(独立分发,备用)
            "tree_sitter_java",  // Java 语法
            "tree_sitter_kotlin",// Kotlin 语法
            "tree_sitter_python" // Python 语法
        )
        val ext = when {
            dir.startsWith("windows") -> ".dll"
            dir.startsWith("darwin") -> ".dylib"
            else -> ".so"
        }

        val targetDir = File(getNativeCacheDir(), dir).apply { mkdirs() }
        val classLoader = TreeSitterLoader::class.java.classLoader

        for (lib in libs) {
            val resourceName = "native/$dir/$lib$ext"
            val targetFile = File(targetDir, "$lib$ext")

            // 提取到临时目录
            if (!targetFile.exists() || targetFile.length() == 0L) {
                val stream = classLoader.getResourceAsStream(resourceName)
                if (stream == null) {
                    // 该语法库不存在(可能只编译了部分语言),跳过不报错
                    log.info("Tree-sitter: $resourceName 不存在,跳过")
                    continue
                }
                stream.use { input ->
                    Files.copy(input, targetFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
                }
            }

            // 确保目标目录在加载前可读
            if (!targetFile.canRead()) {
                log.warn("Tree-sitter: 无法读取 ${targetFile.absolutePath}")
                loadFailed = true
                return
            }

            try {
                System.load(targetFile.absolutePath)
            } catch (e: UnsatisfiedLinkError) {
                log.warn("Tree-sitter: 加载 ${targetFile.absolutePath} 失败: ${e.message}")
                loadFailed = true
                return
            }
        }

        loaded = true
        log.info("Tree-sitter 原生库加载成功(平台=$dir)")
    }

    /**
     * Tree-sitter 是否可用(已成功加载)。
     * 调用前应先调用 [load] 尝试加载。
     */
    fun isAvailable(): Boolean = loaded

    /**
     * 检测当前平台的资源子目录名。
     */
    private fun detectPlatformDir(): String? {
        val osName = System.getProperty("os.name").lowercase()
        val osArch = System.getProperty("os.arch").lowercase()
        val isX64 = osArch == "amd64" || osArch == "x86_64" || osArch == "x64"
        val isAarch64 = osArch == "aarch64" || osArch == "arm64"
        return when {
            osName.contains("win") && isX64 -> "windows-x86_64"
            osName.contains("linux") && isX64 -> "linux-x86_64"
            osName.contains("mac") && isX64 -> "darwin-x86_64"
            osName.contains("mac") && isAarch64 -> "darwin-aarch64"
            else -> null
        }
    }

    /**
     * 获取原生库提取目标目录。
     * 优先使用 IntelliJ Platform 的临时目录(`PathManager.getPluginTempPath()`);
     * 不可用时(非 IDE 环境,如测试)回退到 `java.io.tmpdir`。
     */
    private fun getNativeCacheDir(): File {
        // 测试环境下 ApplicationManager 可用但 getPluginTempPath 可能未初始化,
        // 用 java.io.tmpdir/llmidea-native 作为稳定回退。
        val tmpDir = try {
            ApplicationManager.getApplication()
            com.intellij.openapi.application.PathManager.getTempPath()
        } catch (_: Exception) {
            System.getProperty("java.io.tmpdir")
        }
        return File(tmpDir, "llmidea-native").apply { mkdirs() }
    }
}
