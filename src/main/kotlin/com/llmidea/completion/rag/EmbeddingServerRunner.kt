package com.llmidea.completion.rag

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.diagnostic.logger
import com.llmidea.completion.config.CompletionSettings
import java.io.File
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.Duration
import java.util.concurrent.TimeUnit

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
 *  3. [start]:启动 CPU-only 的
 *     `llama-server --model xxx.gguf --embedding --n-gpu-layers 0 --port 8089`;
 *  4. [stop]:终止进程。
 *
 * Embedding server 与补全 server 独立运行在不同端口,互不干扰。
 * 用户只需配置补全 server 地址,embedding server 由插件自动管理。
 */
class EmbeddingServerRunner : Disposable {

    private val log = logger<EmbeddingServerRunner>()

    /** Embedding server 进程。 */
    @Volatile
    private var process: Process? = null
    @Volatile
    private var runningPort: Int? = null
    @Volatile
    private var reusedExistingServer: Boolean = false
    @Volatile
    private var lastSuccessfulProbeNanos: Long = 0L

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
        val port = CompletionSettings.instance.embeddingPort
        if (runningPort == port && isRunning()) {
            return if (reusedExistingServer) {
                "复用已有 embedding server(端口 $port)"
            } else {
                "embedding server 已在运行"
            }
        }

        // 句柄只存在于当前 IDE 进程。IDE 异常退出或插件热更新后，旧 server
        // 可能仍正常监听端口；先验证协议并复用，禁止再启动一个重复进程。
        stopOwnedProcess()
        clearAvailability()
        val expectedModelFile = modelTargetFile()
        cleanupLegacyOrDuplicateServers(expectedModelFile, port)
        if (probeEmbeddingEndpoint(port)) {
            runningPort = port
            reusedExistingServer = true
            lastSuccessfulProbeNanos = System.nanoTime()
            log.info("embedding.server outcome=reused port=$port ownership=external")
            return "复用已有 embedding server(端口 $port)"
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

        val cmd = buildCommand(llamaServer, modelFile, port)
        log.info("启动 embedding server: ${cmd.joinToString(" ")}")

        return try {
            val pb = ProcessBuilder(cmd)
            pb.redirectErrorStream(true)
            pb.redirectOutput(ProcessBuilder.Redirect.DISCARD)
            val proc = pb.start()
            proc.outputStream.close()
            process = proc
            runningPort = port
            reusedExistingServer = false
            if (!waitUntilReady(proc, port)) {
                val reason = if (proc.isAlive) {
                    "启动超时"
                } else {
                    "启动后退出,退出码 ${proc.exitValue()}"
                }
                stopOwnedProcess()
                clearAvailability()
                log.warn("embedding.server outcome=start_failed port=$port reason=$reason")
                return "embedding server $reason"
            }
            lastSuccessfulProbeNanos = System.nanoTime()
            log.info("embedding.server outcome=started port=$port device=cpu ownership=plugin")
            "embedding server 已启动(端口 $port,CPU)"
        } catch (e: Exception) {
            stopOwnedProcess()
            clearAvailability()
            log.warn("embedding server 启动失败: ${e.message}")
            "embedding server 启动失败: ${e.message}"
        }
    }

    /**
     * 停止 embedding server。
     */
    @Synchronized
    fun stop() {
        val owned = process != null
        val reused = reusedExistingServer
        stopOwnedProcess()
        clearAvailability()
        when {
            owned -> log.info("embedding.server outcome=stopped ownership=plugin")
            reused -> log.info("embedding.server outcome=detached ownership=external")
        }
    }

    /**
     * embedding server 是否在运行。
     */
    @Synchronized
    fun isRunning(): Boolean {
        val port = runningPort ?: return false
        val ownedProcess = process
        if (ownedProcess != null && !ownedProcess.isAlive) {
            clearAvailability()
            return false
        }

        val sinceLastProbe = System.nanoTime() - lastSuccessfulProbeNanos
        if (lastSuccessfulProbeNanos > 0L && sinceLastProbe < PROBE_CACHE_NANOS) {
            return true
        }

        val healthy = probeEmbeddingEndpoint(port)
        if (healthy) {
            lastSuccessfulProbeNanos = System.nanoTime()
        } else if (ownedProcess == null) {
            clearAvailability()
        }
        return healthy
    }

    /**
     * embedding server 的 URL(如 `http://127.0.0.1:8089`)。
     */
    fun serverUrl(): String {
        val port = runningPort ?: CompletionSettings.instance.embeddingPort
        return "http://127.0.0.1:$port"
    }

    private fun waitUntilReady(proc: Process, port: Int): Boolean {
        val deadline = System.nanoTime() + STARTUP_TIMEOUT_NANOS
        while (System.nanoTime() < deadline) {
            if (!proc.isAlive) return false
            if (probeEmbeddingEndpoint(port)) return true
            try {
                Thread.sleep(STARTUP_POLL_MILLIS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            }
        }
        return false
    }

    private fun stopOwnedProcess() {
        val proc = process ?: return
        try {
            if (proc.isAlive) {
                proc.destroy()
                if (!proc.waitFor(STOP_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                    proc.destroyForcibly()
                    proc.waitFor(STOP_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                }
            }
        } catch (e: Exception) {
            log.warn("embedding.server outcome=stop_failed reason=${e::class.simpleName}")
        } finally {
            process = null
        }
    }

    private fun clearAvailability() {
        process = null
        runningPort = null
        reusedExistingServer = false
        lastSuccessfulProbeNanos = 0L
    }

    /**
     * 0.4.1 及更早版本只保存当前 IDE 会话的 Process 句柄。IDE 异常结束后，
     * 子进程会留在系统中；下一次启动又会创建一个。这里仅匹配插件自己的模型
     * 绝对路径、embedding 参数和目标端口，绝不触碰 8080 补全模型或用户的
     * 其他 llama-server。
     */
    private fun cleanupLegacyOrDuplicateServers(modelFile: File, port: Int) {
        val matches = mutableListOf<Pair<ProcessHandle, Array<String>>>()
        try {
            ProcessHandle.allProcesses().use { handles ->
                handles.forEach { handle ->
                    val arguments = handle.info().arguments().orElse(null) ?: return@forEach
                    if (matchesPluginEmbeddingProcess(arguments, modelFile, port)) {
                        matches += handle to arguments
                    }
                }
            }
        } catch (e: Exception) {
            log.warn("embedding.server phase=legacy_scan outcome=error reason=${e::class.simpleName}")
            return
        }
        if (matches.isEmpty()) return

        // 已经只有一个新版 CPU server 时保留并复用。
        if (matches.size == 1 &&
            usesCpuOnly(matches[0].second) &&
            probeEmbeddingEndpoint(port)
        ) {
            log.info("embedding.server phase=legacy_scan outcome=keep_cpu count=1 port=$port")
            return
        }

        log.info(
            "embedding.server phase=legacy_scan outcome=cleanup count=${matches.size} port=$port"
        )
        matches.forEach { (handle, _) ->
            try {
                handle.destroy()
            } catch (_: Exception) {
                // 统一在下一阶段检查并强制终止仍存活的精确匹配进程。
            }
        }

        val deadline = System.nanoTime() + LEGACY_STOP_TIMEOUT_NANOS
        while (matches.any { it.first.isAlive } && System.nanoTime() < deadline) {
            try {
                Thread.sleep(LEGACY_STOP_POLL_MILLIS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                break
            }
        }
        val forced = matches.filter { it.first.isAlive }
        forced.forEach { (handle, _) ->
            try {
                handle.destroyForcibly()
            } catch (_: Exception) {
                // start() 后续的端口探测会决定是否能够安全启动新服务。
            }
        }
        val forcedDeadline = System.nanoTime() + LEGACY_FORCE_STOP_TIMEOUT_NANOS
        while (forced.any { it.first.isAlive } && System.nanoTime() < forcedDeadline) {
            try {
                Thread.sleep(LEGACY_STOP_POLL_MILLIS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                break
            }
        }
        val remaining = forced.count { it.first.isAlive }
        if (remaining > 0) {
            log.warn(
                "embedding.server phase=legacy_scan outcome=cleanup_incomplete " +
                    "remaining=$remaining port=$port"
            )
        }
    }

    /**
     * 从插件 classpath 提取 GGUF 模型到插件数据目录。
     * GGUF 文件在 `resources/models/bge-small-en-v1.5-q8_0.gguf`(35MB)。
     *
     * @return 提取后的模型文件;失败返回 null
     */
    private fun ensureModelExtracted(): File? {
        val targetFile = modelTargetFile()
        val targetDir = targetFile.parentFile
        targetDir.mkdirs()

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

    private fun modelTargetFile(): File =
        File(File(PathManager.getSystemPath(), "llmidea-rag"), "bge-small-en-v1.5-q8_0.gguf")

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
        private const val STARTUP_POLL_MILLIS = 100L
        private const val LEGACY_STOP_POLL_MILLIS = 50L
        private const val STOP_TIMEOUT_SECONDS = 5L
        private val STARTUP_TIMEOUT_NANOS = TimeUnit.SECONDS.toNanos(10)
        private val LEGACY_STOP_TIMEOUT_NANOS = TimeUnit.SECONDS.toNanos(2)
        private val LEGACY_FORCE_STOP_TIMEOUT_NANOS = TimeUnit.SECONDS.toNanos(1)
        private val PROBE_CACHE_NANOS = TimeUnit.SECONDS.toNanos(30)
        private val PROBE_TIMEOUT = Duration.ofMillis(1_500)
        private val PROBE_HTTP_CLIENT: HttpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofMillis(500))
            .build()
        private val BATCH_WORKING_DIRECTORY = Regex(
            """(?i)^\s*(?:cd|chdir|pushd)\s+(?:/d\s+)?(?:"([^"]+)"|([^\s&|]+))"""
        )

        internal fun buildCommand(
            llamaServer: String,
            modelFile: File,
            port: Int
        ): List<String> = listOf(
            llamaServer,
            "--model", modelFile.absolutePath,
            "--embedding",
            // 小型 BGE 模型放在 CPU，避免与主补全模型争抢 8GB 显存。
            "--n-gpu-layers", "0",
            "--port", port.toString(),
            "--host", "127.0.0.1"
        )

        internal fun matchesPluginEmbeddingProcess(
            arguments: Array<String>,
            modelFile: File,
            port: Int
        ): Boolean {
            if ("--embedding" !in arguments) return false
            val actualModel = optionValue(arguments, "--model", "-m") ?: return false
            val actualPort = optionValue(arguments, "--port")?.toIntOrNull() ?: return false
            if (actualPort != port) return false

            val expectedPath = modelFile.absoluteFile.toPath().normalize().toString()
            val actualPath = File(actualModel).absoluteFile.toPath().normalize().toString()
            return if (File.separatorChar == '\\') {
                expectedPath.equals(actualPath, ignoreCase = true)
            } else {
                expectedPath == actualPath
            }
        }

        internal fun usesCpuOnly(arguments: Array<String>): Boolean =
            optionValue(arguments, "--n-gpu-layers", "-ngl") == "0"

        private fun optionValue(arguments: Array<String>, vararg names: String): String? {
            for (index in arguments.indices) {
                val argument = arguments[index]
                if (argument in names) return arguments.getOrNull(index + 1)
                for (name in names) {
                    if (argument.startsWith("$name=")) return argument.substringAfter('=')
                }
            }
            return null
        }

        /**
         * 不只检查端口或 /health；必须用严格协议完成一次真实 embedding，
         * 防止误复用同端口上的普通补全 server。
         */
        internal fun probeEmbeddingEndpoint(port: Int): Boolean {
            if (port !in 1..65_535) return false
            val request = try {
                HttpRequest.newBuilder()
                    .uri(URI.create("http://127.0.0.1:$port/embedding"))
                    .timeout(PROBE_TIMEOUT)
                    .header("Content-Type", "application/json")
                    .POST(
                        HttpRequest.BodyPublishers.ofString(
                            """{"content":"health","embd_normalize":2}"""
                        )
                    )
                    .build()
            } catch (_: Exception) {
                return false
            }
            return try {
                val response = PROBE_HTTP_CLIENT.send(
                    request,
                    HttpResponse.BodyHandlers.ofString()
                )
                response.statusCode() == 200 &&
                    EmbeddingClient.parseEmbeddingResponse(response.body()).isNotEmpty()
            } catch (_: Exception) {
                false
            }
        }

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

    override fun dispose() {
        stop()
    }
}
