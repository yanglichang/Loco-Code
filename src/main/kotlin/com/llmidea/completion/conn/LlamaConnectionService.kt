package com.llmidea.completion.conn

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.llmidea.completion.completion.CompletionCallParams
import com.llmidea.completion.completion.FimPromptBuilder
import com.llmidea.completion.completion.LlamaClient
import com.llmidea.completion.completion.LlamaResponse
import com.llmidea.completion.completion.OpenAiFimClient
import com.llmidea.completion.completion.StreamingEvent
import com.llmidea.completion.config.ApiKeyStore
import com.llmidea.completion.config.CompletionSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flow
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.system.measureTimeMillis

/**
 * 补全结果:区分"模型返回空"和"服务器不可用",供 Provider 决定是否提示用户。
 * 取消仍由底层向上抛 [kotlinx.coroutines.CancellationException]。
 */
sealed interface CompletionOutcome {
    data class Content(val text: String) : CompletionOutcome
    object Empty : CompletionOutcome
    data class Unavailable(val category: ErrorCategory, val reason: String) : CompletionOutcome
}

/**
 * 一次 FIM 补全请求所需的完整数据(第五阶段)。
 *
 * 由 [LlamaCompletionProvider] 构造,交给 [LlamaConnectionService] 按 backend 路由:
 *  - `LLAMA_CPP`:把 prefix/suffix/metadata/crossFile 拼成 Qwen FIM prompt 后发 llama.cpp;
 *  - `DEEPSEEK_API`:把 metadata/crossFile prepend 到 prefix 前,把 prefix/suffix 分开发 DeepSeek。
 *
 * @param prefix           截断后的光标前文本
 * @param suffix           截断后的光标后文本
 * @param effPrefix        prefix 有效截断上限(仅 llama.cpp backend 用)
 * @param effSuffix        suffix 有效截断上限(仅 llama.cpp backend 用,也用于 sanitizer 去重)
 * @param metadata         文件元信息(可为空)
 * @param crossFileContext  跨文件上下文(可为空)
 * @param params           补全参数(nPredict/temperature/stopTokens/cachePrompt)
 * @param allowMetadataOnly 当 prefix 与 suffix 都为空时是否允许只发 metadata(llama.cpp)
 */
data class FimRequestData(
    val prefix: CharSequence,
    val suffix: CharSequence,
    val effPrefix: Int,
    val effSuffix: Int,
    val metadata: CharSequence? = null,
    val crossFileContext: CharSequence? = null,
    val params: CompletionCallParams,
    val allowMetadataOnly: Boolean = false
)

/**
 * 应用级连接服务。统一持有 [LlamaClient]、连接状态机和协程生命周期。
 *
 * 职责:
 *  - 维护 [ConnectionStatus](state + 失败类别 + 熔断冷却),供状态栏与 UI 订阅;
 *  - 在连续失败后短期熔断,阻止自动触发在离线状态下持续发请求;
 *  - 配置变更、测试连接或手动重试时解除熔断;
 *  - 区分取消 / 超时 / 离线 / HTTP 4xx/429/5xx / 协议错误,并记录限频日志
 *    (只记状态码、耗时和请求 id,不记补全文本或响应正文)。
 */
class LlamaConnectionService : Disposable {

    private val client = LlamaClient()
    private val openAiClient = OpenAiFimClient()
    private val scope = CoroutineScope(SupervisorJob() + kotlinx.coroutines.Dispatchers.Default)

    private val _status = MutableStateFlow(ConnectionStatus(ConnectionState.UNKNOWN))
    val status: StateFlow<ConnectionStatus> = _status.asStateFlow()

    private val consecutiveFailures = AtomicInteger(0)
    private val circuitOpenUntil = AtomicLong(0L)

    val llamaClient: LlamaClient get() = client

    companion object {
        val instance: LlamaConnectionService
            get() = ApplicationManager.getApplication().getService(LlamaConnectionService::class.java)
    }

    /**
     * 探活:按 backend 调对应 client 的 ping()。更新状态与熔断。可在协程中调用,不阻塞 EDT。
     *  - LLAMA_CPP: GET /health;
     *  - DEEPSEEK_API: GET /models(带 auth header)。
     */
    suspend fun probe(): ConnectionStatus {
        publish(state = ConnectionState.CONNECTING)
        val settings = CompletionSettings.instance
        val ok = try {
            when (settings.backend) {
                CompletionSettings.DEEPSEEK_API_BACKEND -> {
                    val apiKey = ApiKeyStore.instance.load()
                    if (apiKey.isNullOrBlank()) {
                        log().warn("probe: DeepSeek API key not configured")
                        false
                    } else {
                        openAiClient.ping(apiKey, settings.apiBaseUrl)
                    }
                }
                else -> client.ping()
            }
        } catch (_: kotlinx.coroutines.CancellationException) {
            throw kotlinx.coroutines.CancellationException()
        } catch (_: Exception) {
            false
        }
        return if (ok) {
            recordSuccess()
        } else {
            recordFailure(ErrorCategory.OFFLINE, "health check failed")
        }
    }

    /**
     * 发起一次补全请求。熔断开启时直接返回 [Unavailable],不真正发请求。
     * 按 backend 路由:llama.cpp 拼 FIM prompt 后发 /completion;
     * DeepSeek API 把 prefix/suffix 分开发 /beta/completions。
     */
    suspend fun requestCompletion(data: FimRequestData): CompletionOutcome {
        // 熔断冷却期内直接拒绝,避免每次文档变化都发请求。
        if (isCircuitOpen()) {
            val until = circuitOpenUntil.get()
            val secs = ((until - System.currentTimeMillis()) / 1000).coerceAtLeast(0)
            return CompletionOutcome.Unavailable(
                ErrorCategory.OFFLINE,
                "服务器离线,${secs}s 后自动重试(或点击状态栏重试)"
            )
        }

        val reqId = UUID.randomUUID().toString().substring(0, 8)
        val settings = CompletionSettings.instance

        // 按 backend 构造请求并发出。
        val resp: LlamaResponse
        val elapsed = measureTimeMillis {
            resp = try {
                when (settings.backend) {
                    CompletionSettings.DEEPSEEK_API_BACKEND -> {
                        val apiKey = ApiKeyStore.instance.load()
                        if (apiKey.isNullOrBlank()) {
                            LlamaResponse.ProtocolError("DeepSeek API key 未配置")
                        } else {
                            // 把 metadata/crossFile prepend 到 prefix 前。
                            val fullPrefix = buildApiPrefix(
                                data.prefix, data.metadata, data.crossFileContext
                            )
                            openAiClient.complete(
                                fullPrefix, data.suffix.toString(),
                                data.params, apiKey, settings.apiBaseUrl, settings.apiModel
                            )
                        }
                    }
                    else -> {
                        // llama.cpp:拼 Qwen FIM prompt。
                        val fimPrompt = FimPromptBuilder.build(
                            data.prefix, data.suffix, data.effPrefix, data.effSuffix,
                            metadata = data.metadata,
                            allowMetadataOnly = data.allowMetadataOnly,
                            crossFileContext = data.crossFileContext
                        )
                        if (fimPrompt == null) {
                            LlamaResponse.Empty
                        } else {
                            client.complete(fimPrompt, data.params)
                        }
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                // 取消不视为失败,不更新熔断计数。
                throw e
            } catch (e: Exception) {
                // 不应发生(client 内部已捕获),兜底归为连接错误。
                recordFailure(ErrorCategory.OFFLINE, "client threw: ${e.message}")
                return CompletionOutcome.Unavailable(ErrorCategory.OFFLINE, "客户端异常: ${e.message}")
            }
        }

        return when (resp) {
            is LlamaResponse.Ok -> {
                recordSuccess()
                CompletionOutcome.Content(resp.content)
            }
            LlamaResponse.Empty -> {
                // 可达但空结果:不视为失败,但状态保持 READY(若此前未知则置 READY)。
                if (_status.value.state != ConnectionState.READY) {
                    publish(ConnectionState.READY, lastErrorCategory = null, lastReason = "")
                }
                CompletionOutcome.Empty
            }
            is LlamaResponse.HttpError -> {
                val cat = ErrorClassifier.categoryOf(resp) ?: ErrorCategory.PROTOCOL_ERROR
                com.intellij.openapi.diagnostic.logger<LlamaConnectionService>()
                    .warn("llama req=$reqId HTTP ${resp.code} in ${elapsed}ms")
                recordFailure(cat, "HTTP ${resp.code}")
                CompletionOutcome.Unavailable(cat, "服务器返回 HTTP ${resp.code}")
            }
            is LlamaResponse.ProtocolError -> {
                com.intellij.openapi.diagnostic.logger<LlamaConnectionService>()
                    .warn("llama req=$reqId protocol error in ${elapsed}ms: ${resp.message}")
                recordFailure(ErrorCategory.PROTOCOL_ERROR, "协议错误: ${resp.message}")
                CompletionOutcome.Unavailable(ErrorCategory.PROTOCOL_ERROR, "响应解析失败")
            }
            is LlamaResponse.ConnectError -> {
                val cat = ErrorClassifier.categoryOf(resp) ?: ErrorCategory.OFFLINE
                com.intellij.openapi.diagnostic.logger<LlamaConnectionService>()
                    .warn("llama req=$reqId connect error in ${elapsed}ms: ${resp.message}")
                recordFailure(cat, "连接失败: ${resp.message}")
                CompletionOutcome.Unavailable(cat, "无法连接服务器")
            }
        }
    }

    /**
     * 发起一次流式补全请求。返回 [Flow] 逐 token 推送。
     *
     * 按 backend 路由:
     *  - LLAMA_CPP:走 llama.cpp SSE 流式,逐 token 推送;
     *  - DEEPSEEK_API:**不支持流式**(首期),回退为非流式一次性请求,
     *    把结果包装成单个 Token + Done 事件,对上层透明。
     *
     * 与 [requestCompletion] 的区别:
     *  - 熔断开启时,Flow 仅 emit 一次 [StreamingEvent.ConnectError] 后结束;
     *  - 连接/HTTP/协议错误转成对应 [StreamingEvent] 事件,不中断协程;
     *  - 收到第一个 token 视为成功(recordSuccess);收到 [StreamingEvent.Done]
     *    无 token 视为"可达但空"(状态置 READY,不计失败);
     *  - 取消仍由底层向上抛 [kotlinx.coroutines.CancellationException]。
     */
    fun requestStreamingCompletion(
        data: FimRequestData
    ): Flow<StreamingEvent> = flow {
        if (isCircuitOpen()) {
            val until = circuitOpenUntil.get()
            val secs = ((until - System.currentTimeMillis()) / 1000).coerceAtLeast(0)
            emit(
                StreamingEvent.ConnectError("服务器离线,${secs}s 后自动重试(或点击状态栏重试)")
            )
            return@flow
        }
        val reqId = UUID.randomUUID().toString().substring(0, 8)
        val settings = CompletionSettings.instance
        var sawToken = false
        val elapsed = measureTimeMillis { }

        // DeepSeek API 回退非流式:一次性请求 → 包装成 Token + Done。
        if (settings.backend == CompletionSettings.DEEPSEEK_API_BACKEND) {
            val apiKey = ApiKeyStore.instance.load()
            if (apiKey.isNullOrBlank()) {
                emit(StreamingEvent.ProtocolError("DeepSeek API key 未配置"))
                return@flow
            }
            val fullPrefix = buildApiPrefix(data.prefix, data.metadata, data.crossFileContext)
            val resp = try {
                openAiClient.complete(
                    fullPrefix, data.suffix.toString(),
                    data.params, apiKey, settings.apiBaseUrl, settings.apiModel
                )
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                log().warn("deepseek req=$reqId unexpected: ${e.message}")
                recordFailure(ErrorCategory.OFFLINE, "client threw: ${e.message}")
                emit(StreamingEvent.ConnectError(e.message ?: "请求异常"))
                return@flow
            }
            when (resp) {
                is LlamaResponse.Ok -> {
                    recordSuccess()
                    if (resp.content.isNotEmpty()) {
                        sawToken = true
                        emit(StreamingEvent.Token(resp.content))
                    }
                    emit(StreamingEvent.Done)
                }
                LlamaResponse.Empty -> {
                    if (_status.value.state != ConnectionState.READY) {
                        publish(ConnectionState.READY, lastErrorCategory = null, lastReason = "")
                    }
                    emit(StreamingEvent.Done)
                }
                is LlamaResponse.HttpError -> {
                    val cat = ErrorClassifier.categoryOf(resp) ?: ErrorCategory.PROTOCOL_ERROR
                    log().warn("deepseek req=$reqId HTTP ${resp.code} in ${elapsed}ms")
                    recordFailure(cat, "HTTP ${resp.code}")
                    emit(StreamingEvent.HttpError(resp.code))
                }
                is LlamaResponse.ProtocolError -> {
                    log().warn("deepseek req=$reqId protocol error: ${resp.message}")
                    recordFailure(ErrorCategory.PROTOCOL_ERROR, "协议错误: ${resp.message}")
                    emit(StreamingEvent.ProtocolError(resp.message))
                }
                is LlamaResponse.ConnectError -> {
                    val cat = ErrorClassifier.categoryOf(resp) ?: ErrorCategory.OFFLINE
                    log().warn("deepseek req=$reqId connect error in ${elapsed}ms: ${resp.message}")
                    recordFailure(cat, "连接失败: ${resp.message}")
                    emit(StreamingEvent.ConnectError(resp.message))
                }
            }
            return@flow
        }

        // llama.cpp 流式路径。
        val fimPrompt = FimPromptBuilder.build(
            data.prefix, data.suffix, data.effPrefix, data.effSuffix,
            metadata = data.metadata,
            allowMetadataOnly = data.allowMetadataOnly,
            crossFileContext = data.crossFileContext
        )
        if (fimPrompt == null) {
            emit(StreamingEvent.Done)
            return@flow
        }
        try {
            client.completeStreaming(fimPrompt, data.params).collect { event ->
                when (event) {
                    is StreamingEvent.Token -> {
                        if (!sawToken) {
                            sawToken = true
                            recordSuccess()
                        }
                        emit(event)
                    }
                    StreamingEvent.Done -> {
                        if (!sawToken) {
                            // 可达但无 token:等价于 Empty,不计失败
                            if (_status.value.state != ConnectionState.READY) {
                                publish(ConnectionState.READY, lastErrorCategory = null, lastReason = "")
                            }
                        }
                        emit(event)
                    }
                    is StreamingEvent.HttpError -> {
                        com.intellij.openapi.diagnostic.logger<LlamaConnectionService>()
                            .warn("llama stream req=$reqId HTTP ${event.code} in ${elapsed}ms")
                        val cat = ErrorClassifier.categoryOf(LlamaResponse.HttpError(event.code, "")) ?: ErrorCategory.PROTOCOL_ERROR
                        recordFailure(cat, "HTTP ${event.code}")
                        emit(event)
                    }
                    is StreamingEvent.ProtocolError -> {
                        com.intellij.openapi.diagnostic.logger<LlamaConnectionService>()
                            .warn("llama stream req=$reqId protocol error: ${event.message}")
                        recordFailure(ErrorCategory.PROTOCOL_ERROR, "协议错误: ${event.message}")
                        emit(event)
                    }
                    is StreamingEvent.ConnectError -> {
                        com.intellij.openapi.diagnostic.logger<LlamaConnectionService>()
                            .warn("llama stream req=$reqId connect error: ${event.message}")
                        val cat = if (event.message.contains("timeout")) ErrorCategory.TIMEOUT else ErrorCategory.OFFLINE
                        recordFailure(cat, "连接失败: ${event.message}")
                        emit(event)
                    }
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            com.intellij.openapi.diagnostic.logger<LlamaConnectionService>()
                .warn("llama stream req=$reqId unexpected: ${e.message}")
            recordFailure(ErrorCategory.OFFLINE, "client threw: ${e.message}")
            emit(StreamingEvent.ConnectError(e.message ?: "流式请求异常"))
        }
    }

    /**
     * 解除熔断并重置失败计数。配置变更、测试连接或手动重试时调用。
     */
    fun resetCircuit() {
        consecutiveFailures.set(0)
        circuitOpenUntil.set(0L)
        publish(ConnectionState.UNKNOWN, lastErrorCategory = null, lastReason = "")
    }

    /**
     * 启动大模型:执行用户配置的启动脚本。
     *
     * 执行策略:
     *  - 根据 OS / 扩展名选择执行方式(.bat/.cmd → cmd /c,.ps1 → powershell,.sh → bash);
     *  - 后台异步执行,**不等待进程结束**(服务器脚本会长期运行);
     *  - 关闭脚本进程的 stdin,防止 bat 中的 pause 阻塞;
     *  - 脚本启动后等待 3 秒(给模型加载留时间),然后探活;
     *  - 探活成功置 READY,失败置 OFFLINE。
     *
     * @return 启动后的连接状态描述(供 UI 反馈)
     */
    suspend fun startModel(): String {
        val settings = CompletionSettings.instance
        val scriptPath = settings.startScriptPath.trim()
        if (scriptPath.isEmpty()) {
            return "未配置启动脚本路径(请在设置页填写)"
        }
        val result = executeScript(scriptPath, "启动", waitForExit = false)
        if (!result.success) return result.message
        // 等待模型加载,然后探活
        publish(ConnectionState.CONNECTING, lastReason = "启动中…")
        try { kotlinx.coroutines.delay(3000) } catch (_: kotlinx.coroutines.CancellationException) { return "启动被取消" }
        val status = probe()
        return when (status.state) {
            ConnectionState.READY -> "大模型已启动,连接正常"
            else -> "脚本已执行,但服务器未就绪:${status.lastReason}"
        }
    }

    /**
     * 停止大模型:执行用户配置的停止脚本。
     *
     * 停止脚本应快速退出(杀进程后返回),所以**等待进程结束**(带超时)。
     *
     * @return 结果描述(供 UI 反馈)
     */
    suspend fun stopModel(): String {
        val settings = CompletionSettings.instance
        val scriptPath = settings.stopScriptPath.trim()
        if (scriptPath.isEmpty()) {
            return "未配置停止脚本路径(请在设置页填写)"
        }
        val result = executeScript(scriptPath, "停止", waitForExit = true)
        if (!result.success) return result.message
        // 停止后置 OFFLINE,重置熔断
        resetCircuit()
        publish(ConnectionState.OFFLINE, lastErrorCategory = ErrorCategory.OFFLINE, lastReason = "用户已停止")
        return "大模型已停止"
    }

    /**
     * 执行脚本:根据扩展名选择执行方式。
     *
     * @param waitForExit true=等待进程结束(停止脚本);false=启动后立即返回(启动脚本,服务器长期运行)
     * 返回 [ScriptResult],失败时只记录原因,不抛异常。
     */
    private fun executeScript(path: String, action: String, waitForExit: Boolean): ScriptResult {
        val file = java.io.File(path)
        if (!file.exists()) {
            return ScriptResult(false, "${action}失败:脚本文件不存在 $path")
        }

        // Windows .bat/.cmd:UTF-8 + LF 行尾会导致中文注释被 OEM 编码误解析。
        // 读 UTF-8 → 去非 ASCII(只在注释里)→ 转 CRLF → 写临时 bat → 执行。
        val (cmd, display) = if (path.lowercase().endsWith(".bat") || path.lowercase().endsWith(".cmd")) {
            val tempBat = createAsciiTempBat(file)
            val normalized = tempBat.absolutePath.replace('/', '\\')
            val cmdStr = "\"$normalized\""
            listOf("cmd", "/c", cmdStr) to "cmd /c $cmdStr"
        } else {
            buildCommand(path)
        }
        log().info("${action}大模型:执行 $display")
        return try {
            val pb = ProcessBuilder(cmd)
            pb.redirectErrorStream(true)
            pb.directory(file.parentFile)
            val process = pb.start()
            // 关闭进程 stdin,防止 bat 中的 pause 阻塞等待输入
            process.outputStream.close()

            if (!waitForExit) {
                // 启动脚本:服务器进程会长期运行,不等待
                Thread.sleep(500)
                if (!process.isAlive) {
                    val output = try {
                        process.inputStream.bufferedReader().use { it.readText().take(500) }
                    } catch (_: Exception) { "" }
                    return ScriptResult(false, "${action}失败:进程立即退出${if (output.isNotEmpty()) ", 输出: $output" else ""}")
                }
                return ScriptResult(true, "${action}脚本已启动(后台运行)")
            }

            // 停止脚本:等待退出,带 10 秒超时
            val output = try {
                process.inputStream.bufferedReader().use { it.readText().take(500) }
            } catch (_: Exception) { "" }
            val finished = process.waitFor(10, java.util.concurrent.TimeUnit.SECONDS)
            if (!finished) {
                process.destroyForcibly()
                return ScriptResult(false, "${action}超时:脚本执行超过 10 秒,已强制终止")
            }
            val exitCode = process.exitValue()
            if (exitCode == 0) {
                if (output.isNotEmpty()) log().info("${action}脚本输出: $output")
                ScriptResult(true, "${action}脚本执行成功")
            } else {
                ScriptResult(false, "${action}失败:退出码 $exitCode${if (output.isNotEmpty()) ", 输出: $output" else ""}")
            }
        } catch (e: Exception) {
            log().warn("${action}脚本执行异常: ${e.message}")
            ScriptResult(false, "${action}失败:${e.message}")
        }
    }

    /**
     * 读取 UTF-8 编码的 bat 文件,去掉非 ASCII 字符(只在注释里),
     * 将 LF 转成 CRLF,写入临时 .bat 文件返回。
     *
     * 解决:cmd.exe 用 OEM 编码读 bat,UTF-8 中文/特殊符号(如 —)被误解析为命令。
     */
    private fun createAsciiTempBat(original: java.io.File): java.io.File {
        val content = original.readText(Charsets.UTF_8)
        // 保留 ASCII(0x00-0x7F),其余字符替换为空格;LF → CRLF
        val cleaned = StringBuilder(content.length + 16)
        for (c in content) {
            if (c.code <= 0x7F) {
                cleaned.append(c)
            } else {
                cleaned.append(' ')
            }
        }
        // 统一 CRLF
        val crlf = cleaned.toString().replace("\r\n", "\n").replace("\r", "\n").replace("\n", "\r\n")
        val temp = java.io.File.createTempFile("llama-idea-", ".bat")
        temp.writeText(crlf, Charsets.US_ASCII)
        temp.deleteOnExit()
        return temp
    }

    /**
     * 根据扩展名构造命令:
     *  - .bat / .cmd → `cmd /c chcp 65001 >nul & "path"`(Windows)
     *    先切 UTF-8 编码,防止 bat 中的中文注释/路径被 OEM 编码误解析
     *  - .ps1 → `powershell -ExecutionPolicy Bypass -File <path>`
     *  - .sh → `bash <path>`
     *  - 其他 → 直接执行 `<path>`
     */
    private fun buildCommand(path: String): Pair<List<String>, String> {
        val lower = path.lowercase()
        val isWindows = System.getProperty("os.name").lowercase().contains("win")
        // Windows 下统一用反斜杠
        val normalized = if (isWindows) path.replace('/', '\\') else path
        return when {
            lower.endsWith(".bat") || lower.endsWith(".cmd") -> {
                val cmdStr = "chcp 65001 >nul & \"$normalized\""
                listOf("cmd", "/c", cmdStr) to "cmd /c $cmdStr"
            }
            lower.endsWith(".ps1") ->
                listOf("powershell", "-ExecutionPolicy", "Bypass", "-File", normalized) to "powershell -File $normalized"
            lower.endsWith(".sh") ->
                listOf("bash", normalized) to "bash $normalized"
            isWindows -> {
                val cmdStr = "chcp 65001 >nul & \"$normalized\""
                listOf("cmd", "/c", cmdStr) to "cmd /c $cmdStr"
            }
            else ->
                listOf(normalized) to normalized
        }
    }

    private fun log() = com.intellij.openapi.diagnostic.logger<LlamaConnectionService>()

    /**
     * 把 metadata 和 crossFileContext 拼到 prefix 前面(第五阶段)。
     * 仅 DeepSeek API backend 使用 —— llama.cpp 的 FIM prompt 拼装由 FimPromptBuilder 处理。
     */
    private fun buildApiPrefix(
        prefix: CharSequence,
        metadata: CharSequence?,
        crossFileContext: CharSequence?
    ): String {
        if (metadata == null && crossFileContext == null) return prefix.toString()
        val sb = StringBuilder(prefix.length + (metadata?.length ?: 0) + (crossFileContext?.length ?: 0) + 8)
        if (metadata != null && metadata.isNotBlank()) {
            sb.append(metadata).append('\n')
        }
        if (crossFileContext != null && crossFileContext.isNotBlank()) {
            sb.append(crossFileContext).append('\n')
        }
        sb.append(prefix)
        return sb.toString()
    }

    /** 脚本执行结果。 */
    private data class ScriptResult(val success: Boolean, val message: String)

    fun isCircuitOpen(): Boolean {
        val until = circuitOpenUntil.get()
        if (until == 0L) return false
        if (System.currentTimeMillis() >= until) {
            // 冷却到期,自动解除熔断,允许下一次请求尝试。
            circuitOpenUntil.set(0L)
            consecutiveFailures.set(0)
            return false
        }
        return true
    }

    private fun recordSuccess(): ConnectionStatus {
        consecutiveFailures.set(0)
        circuitOpenUntil.set(0L)
        val s = ConnectionStateTransition.onSuccess()
        publishRaw(s)
        return s
    }

    private fun recordFailure(category: ErrorCategory, reason: String): ConnectionStatus {
        val n = consecutiveFailures.incrementAndGet()
        val result = ConnectionStateTransition.onFailure(n, category, reason, System.currentTimeMillis())
        circuitOpenUntil.set(result.circuitOpenUntilMillis)
        publishRaw(result.status)
        return result.status
    }

    private fun publish(
        state: ConnectionState,
        lastErrorCategory: ErrorCategory? = _status.value.lastErrorCategory,
        lastReason: String = _status.value.lastReason,
        circuitOpen: Boolean = isCircuitOpen(),
        circuitRetryAtMillis: Long = circuitOpenUntil.get()
    ): ConnectionStatus {
        val s = ConnectionStatus(state, lastErrorCategory, lastReason, circuitOpen, circuitRetryAtMillis)
        _status.value = s
        return s
    }

    /** 直接写入一个已经计算好的状态快照。 */
    private fun publishRaw(s: ConnectionStatus) {
        _status.value = s
    }

    override fun dispose() {
        scope.cancel()
    }
}
