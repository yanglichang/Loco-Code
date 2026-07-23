package com.llmidea.completion.rag

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.diagnostic.logger
import com.llmidea.completion.config.CompletionSettings
import com.llmidea.completion.conn.LlamaConnectionService
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * Embedding 模型服务器启停器(Phase 1)。
 *
 * 插件内置 bge-small-en-v1.5 GGUF 模型(35MB),RAG 启用时自动启动一个独立的
 * llama-server 进程加载该模型,监听 `--port`(默认 8089),提供 `/embedding` 端点。
 *
 * 工作流程:
 *  1. [ensureModelExtracted]:从插件 classpath 提取 GGUF 到插件数据目录;
 *  2. [findLlamaServer]:找到 llama-server 可执行文件
 *     (优先用户配置的启动脚本同目录,其次 PATH);
 *  3. [start]:启动 `llama-server --model xxx.gguf --embedding --port 8089`;
 *  4. [stop]:终止进程。
 *
 * Embedding server 与补全 server 独立运行在不同端口,互不干扰。
 * 用户只需配置补全 server 地址,embedding server 由插件自动管理。
 */
class EmbeddingServerRunner {

    private val log = logger<EmbeddingServerRunner>()

    /** Embedding server 进程。 */
    @Volatile
    private var process: Process? = null
    @Volatile
    private var runningPort: Int? = null

    /** 内置 GGUF 模型文件名。 */
    private val modelResource = "/models/bge-small-en-v1.5-q8_0.gguf"

    /** llama-server 在系统 PATH 上的可执行文件名(按平台)。 */
    private val llamaServerNames = listOf(
        "llama-server", "llama-server.exe",
        "llamafile", "llamafile.exe"
    )

    /**
     * 启动 embedding server。
     *
     * @return 成功返回 "已启动(端口 8089)";失败返回错误描述
     */
    @Synchronized
    fun start(): String {
        if (process?.isAlive == true) {
            return "embedding server 已在运行"
        }

        val modelFile = ensureModelExtracted()
        if (modelFile == null) {
            return "无法提取内置 embedding 模型"
        }

        val llamaServer = findLlamaServer()
        if (llamaServer == null) {
            return "未找到 llama-server 可执行文件\n" +
                "请确保 llama.cpp 已安装并在 PATH 中,\n" +
                "或配置补全启动脚本所在的目录包含 llama-server"
        }

        val settings = CompletionSettings.instance
        val port = settings.embeddingPort
        val cmd = mutableListOf(
            llamaServer,
            "--model", modelFile.absolutePath,
            "--embedding",
            "--port", port.toString(),
            "--host", "127.0.0.1"
        )
        log.info("启动 embedding server: ${cmd.joinToString(" ")}")

        return try {
            val pb = ProcessBuilder(cmd)
            pb.redirectErrorStream(true)
            pb.redirectOutput(ProcessBuilder.Redirect.DISCARD)
            val proc = pb.start()
            proc.outputStream.close()
            process = proc
            runningPort = port
            // 不等待,后台运行
            Thread.sleep(500)
            if (!proc.isAlive) {
                process = null
                runningPort = null
                return "embedding server 启动后立即退出,退出码 ${proc.exitValue()}"
            }
            "embedding server 已启动(端口 $port)"
        } catch (e: Exception) {
            log.warn("embedding server 启动失败: ${e.message}")
            "embedding server 启动失败: ${e.message}"
        }
    }

    /**
     * 停止 embedding server。
     */
    @Synchronized
    fun stop() {
        process?.let { proc ->
            if (proc.isAlive) {
                proc.destroy()
                if (!proc.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)) {
                    proc.destroyForcibly()
                }
                log.info("embedding server 已停止")
            }
            process = null
            runningPort = null
        }
    }

    /**
     * embedding server 是否在运行。
     */
    fun isRunning(): Boolean = process?.isAlive == true

    /**
     * embedding server 的 URL(如 `http://127.0.0.1:8089`)。
     */
    fun serverUrl(): String {
        val port = runningPort ?: CompletionSettings.instance.embeddingPort
        return "http://127.0.0.1:$port"
    }

    /**
     * 从插件 classpath 提取 GGUF 模型到插件数据目录。
     * GGUF 文件在 `resources/models/bge-small-en-v1.5-q8_0.gguf`(35MB)。
     *
     * @return 提取后的模型文件;失败返回 null
     */
    private fun ensureModelExtracted(): File? {
        val targetDir = File(PathManager.getSystemPath(), "llmidea-rag")
        targetDir.mkdirs()
        val targetFile = File(targetDir, "bge-small-en-v1.5-q8_0.gguf")

        if (targetFile.exists() && targetFile.length() > 0) {
            return targetFile // 已提取过
        }

        return try {
            val stream = javaClass.getResourceAsStream(modelResource)
            if (stream == null) {
                log.warn("内置 embedding 模型不存在: $modelResource")
                return null
            }
            stream.use { input ->
                Files.copy(input, targetFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
            log.info("已提取 embedding 模型到 ${targetFile.absolutePath}")
            targetFile
        } catch (e: Exception) {
            log.warn("提取 embedding 模型失败: ${e.message}")
            null
        }
    }

    /**
     * 查找 llama-server 可执行文件。
     * 查找顺序:
     *  1. 用户配置的启动脚本同目录;
     *  2. bat/cmd 启动脚本通过 cd/chdir/pushd 指定的工作目录;
     *  3. 系统 PATH。
     */
    private fun findLlamaServer(): String? {
        // 1. 启动脚本同目录
        val settings = CompletionSettings.instance
        val startScript = settings.startScriptPath.trim()
        if (startScript.isNotEmpty()) {
            val scriptDir = File(startScript).parentFile
            if (scriptDir != null && scriptDir.isDirectory) {
                for (name in llamaServerNames) {
                    val candidate = File(scriptDir, name)
                    if (candidate.canExecute()) return candidate.absolutePath
                }
            }

            // 启动脚本经常放在上级目录,再用 `cd /d` 切到 llama.cpp 目录。
            findLlamaServerFromBatchScript(File(startScript), llamaServerNames)?.let { candidate ->
                log.info("从启动脚本工作目录找到 llama-server: ${candidate.absolutePath}")
                return candidate.absolutePath
            }
        }

        // 3. 系统 PATH
        val pathDirs = System.getenv("PATH")?.split(File.pathSeparator) ?: emptyList()
        for (dir in pathDirs) {
            for (name in llamaServerNames) {
                val candidate = File(dir.trim(), name)
                if (candidate.canExecute()) return candidate.absolutePath
            }
        }

        return null
    }

    companion object {
        private val BATCH_WORKING_DIRECTORY = Regex(
            """(?i)^\s*(?:cd|chdir|pushd)\s+(?:/d\s+)?(?:"([^"]+)"|([^\s&|]+))"""
        )

        internal fun findLlamaServerFromBatchScript(script: File, names: List<String>): File? {
            val extension = script.extension.lowercase()
            if (!script.isFile || (extension != "bat" && extension != "cmd")) return null

            return try {
                script.useLines { lines ->
                    lines.mapNotNull { line ->
                        val match = BATCH_WORKING_DIRECTORY.find(line) ?: return@mapNotNull null
                        val rawPath = match.groupValues[1].ifEmpty { match.groupValues[2] }
                        val scriptDir = script.parentFile ?: File(".")
                        val expandedPath = if (rawPath.startsWith("%~dp0", ignoreCase = true)) {
                            File(scriptDir, rawPath.substring(5))
                        } else {
                            File(rawPath).let { if (it.isAbsolute) it else File(scriptDir, rawPath) }
                        }
                        names.asSequence()
                            .map { File(expandedPath, it) }
                            .firstOrNull { it.canExecute() }
                    }.firstOrNull()
                }
            } catch (_: Exception) {
                null
            }
        }

        val instance: EmbeddingServerRunner
            get() = ApplicationManager.getApplication().getService(EmbeddingServerRunner::class.java)
    }
}
