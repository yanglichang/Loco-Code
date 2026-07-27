package com.llmidea.completion.conn

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.llmidea.completion.completion.CompletionCallParams
import com.llmidea.completion.completion.CompletionModelMetrics
import com.llmidea.completion.completion.FimPromptBuilder
import com.llmidea.completion.completion.LlamaClient
import com.llmidea.completion.completion.LlamaResponse
import com.llmidea.completion.completion.OpenAiFimClient
import com.llmidea.completion.completion.StreamingEvent
import com.llmidea.completion.config.ApiKeyStore
import com.llmidea.completion.config.CompletionSettings
import com.llmidea.completion.rag.EmbeddingServerRunner
import com.llmidea.completion.rag.EmbeddingScheduler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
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
 * @param requestId         Provider 生成的端到端追踪 ID；其他调用可留空
 */
data class FimRequestData(
    val prefix: CharSequence,
    val suffix: CharSequence,
    val effPrefix: Int,
    val effSuffix: Int,
    val metadata: CharSequence? = null,
    val crossFileContext: CharSequence? = null,
    val params: CompletionCallParams,
    val allowMetadataOnly: Boolean = false,
    val ragContext: CharSequence? = null,
    val graphContext: CharSequence? = null,
    /** Provider 生成的端到端请求 ID；测试或非 Provider 调用可留空。 */
    val requestId: String = ""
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

    /**
     * Phase 1:确保 embedding server 已启动。
     * 如果 RAG 已启用、配置了自动启动且 server 未运行,则启动它。
     */
    fun ensureEmbeddingServer(): Boolean {
        val settings = CompletionSettings.instance
        if (!settings.autoStartEmbedding) return true
        val runner = EmbeddingServerRunner.instance
        if (runner.isRunning()) return true
        log().info("auto-starting embedding server for RAG")
        val result = runner.start()
        log().info("embedding server: $result")
        return runner.isRunning()
    }

    companion object {
        val instance: LlamaConnectionService
            get() = ApplicationManager.getApplication().getService(LlamaConnectionService::class.java)
    }

    /**
     * 探活:按 backend 调对应 client 的 ping()。更新状态与熔断。可在协程中调用,不阻塞 EDT。
     *  - LLAMA_CPP: GET /health;
     *  - DEEPSEEK_API: GET /models(带 auth header)。
     */
    suspend fun probe(
        backend: String = CompletionSettings.instance.backend,
        serverUrl: String = CompletionSettings.instance.serverUrl,
        apiKey: String? = null,
        apiBaseUrl: String = CompletionSettings.instance.apiBaseUrl,
        updateStatus: Boolean = true
    ): ConnectionStatus {
        if (updateStatus) publish(state = ConnectionState.CONNECTING)
        val ok = try {
            when (backend) {
                CompletionSettings.DEEPSEEK_API_BACKEND -> {
                    val resolvedApiKey = apiKey ?: ApiKeyStore.instance.load()
                    if (resolvedApiKey.isNullOrBlank()) {
                        log().warn("probe: DeepSeek API key not configured")
                        false
                    } else {
                        openAiClient.ping(resolvedApiKey, apiBaseUrl)
                    }
                }
                else -> client.ping(serverUrl)
            }
        } catch (_: kotlinx.coroutines.CancellationException) {
            throw kotlinx.coroutines.CancellationException()
        } catch (_: Exception) {
            false
        }
        return if (!updateStatus) {
            if (ok) ConnectionStatus(ConnectionState.READY)
            else ConnectionStatus(ConnectionState.OFFLINE, ErrorCategory.OFFLINE, "health check failed")
        } else if (ok) {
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

        val reqId = data.requestId.ifBlank { UUID.randomUUID().toString().substring(0, 8) }
        val settings = CompletionSettings.instance
        log().info(
            "completion.trace req=$reqId phase=request_start " +
                "backend=${settings.backend} streaming=false cachePrompt=${data.params.cachePrompt}"
        )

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
                            val context = ApiContextBuilder.build(data)
                            if (context == null) {
                                LlamaResponse.Empty
                            } else {
                                logPromptShape(
                                    reqId = reqId,
                                    backend = settings.backend,
                                    promptChars = context.prefix.length + context.suffix.length,
                                    data = data
                                )
                                openAiClient.complete(
                                    context.prefix, context.suffix,
                                    data.params, apiKey, settings.apiBaseUrl, settings.apiModel
                                )
                            }
                        }
                    }
                    else -> {
                        // llama.cpp:拼 Qwen FIM prompt。
                        val fimPrompt = FimPromptBuilder.build(
                            data.prefix, data.suffix, data.effPrefix, data.effSuffix,
                            metadata = data.metadata,
                            allowMetadataOnly = data.allowMetadataOnly,
                            crossFileContext = data.crossFileContext,
                            ragContext = data.ragContext,
                            graphContext = data.graphContext
                        )
                        if (fimPrompt == null) {
                            LlamaResponse.Empty
                        } else {
                            logPromptShape(
                                reqId = reqId,
                                backend = settings.backend,
                                promptChars = fimPrompt.length,
                                data = data
                            )
                            EmbeddingScheduler.instance.withCompletion {
                                client.complete(fimPrompt, data.params, reqId)
                            }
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

        val outcomeName = when (resp) {
            is LlamaResponse.Ok -> "content"
            LlamaResponse.Empty -> "empty"
            is LlamaResponse.HttpError -> "http_error"
            is LlamaResponse.ProtocolError -> "protocol_error"
            is LlamaResponse.ConnectError -> "connect_error"
        }
        val responseChars = (resp as? LlamaResponse.Ok)?.content?.length ?: 0
        log().info(
            "completion.trace req=$reqId phase=response outcome=$outcomeName " +
                "serviceMs=$elapsed responseChars=$responseChars"
        )
        (resp as? LlamaResponse.Ok)?.metrics?.let { logModelMetrics(reqId, it) }

        return when (resp) {
            is LlamaResponse.Ok -> {
                recordSuccess()
                CompletionOutcome.Content(resp.content)
            }
            LlamaResponse.Empty -> {
                recordSuccess()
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
        val reqId = data.requestId.ifBlank { UUID.randomUUID().toString().substring(0, 8) }
        val settings = CompletionSettings.instance
        var sawToken = false
        val startedAt = System.currentTimeMillis()
        var rawChunks = 0
        var rawChars = 0
        log().info(
            "completion.trace req=$reqId phase=request_start " +
                "backend=${settings.backend} streaming=true cachePrompt=${data.params.cachePrompt}"
        )

        // DeepSeek API 回退非流式:一次性请求 → 包装成 Token + Done。
        if (settings.backend == CompletionSettings.DEEPSEEK_API_BACKEND) {
            val apiKey = ApiKeyStore.instance.load()
            if (apiKey.isNullOrBlank()) {
                recordFailure(ErrorCategory.PROTOCOL_ERROR, "DeepSeek API key 未配置")
                emit(StreamingEvent.ProtocolError("DeepSeek API key 未配置"))
                return@flow
            }
            val context = ApiContextBuilder.build(data)
            if (context == null) {
                emit(StreamingEvent.Done)
                return@flow
            }
            logPromptShape(
                reqId = reqId,
                backend = settings.backend,
                promptChars = context.prefix.length + context.suffix.length,
                data = data
            )
            val resp = try {
                openAiClient.complete(
                    context.prefix, context.suffix,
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
                        rawChunks = 1
                        rawChars = resp.content.length
                        log().info(
                            "completion.trace req=$reqId phase=first_token " +
                                "ttftMs=${System.currentTimeMillis() - startedAt}"
                        )
                        emit(StreamingEvent.Token(resp.content))
                    }
                    emit(StreamingEvent.Done)
                    log().info(
                        "completion.trace req=$reqId phase=stream_done " +
                            "generationMs=${System.currentTimeMillis() - startedAt} " +
                            "rawChunks=$rawChunks rawChars=$rawChars"
                    )
                }
                LlamaResponse.Empty -> {
                    recordSuccess()
                    emit(StreamingEvent.Done)
                    log().info(
                        "completion.trace req=$reqId phase=stream_done outcome=empty " +
                            "generationMs=${System.currentTimeMillis() - startedAt} rawChunks=0 rawChars=0"
                    )
                }
                is LlamaResponse.HttpError -> {
                    val cat = ErrorClassifier.categoryOf(resp) ?: ErrorCategory.PROTOCOL_ERROR
                    log().warn("deepseek req=$reqId HTTP ${resp.code} in ${System.currentTimeMillis() - startedAt}ms")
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
                    log().warn("deepseek req=$reqId connect error in ${System.currentTimeMillis() - startedAt}ms: ${resp.message}")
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
            crossFileContext = data.crossFileContext,
            ragContext = data.ragContext,
            graphContext = data.graphContext
        )
        if (fimPrompt == null) {
            emit(StreamingEvent.Done)
            return@flow
        }
        logPromptShape(
            reqId = reqId,
            backend = settings.backend,
            promptChars = fimPrompt.length,
            data = data
        )
        try {
            EmbeddingScheduler.instance.withCompletion {
                client.completeStreaming(fimPrompt, data.params, reqId).collect { event ->
                    when (event) {
                    is StreamingEvent.Token -> {
                        if (!sawToken) {
                            sawToken = true
                            recordSuccess()
                            log().info(
                                "completion.trace req=$reqId phase=first_token " +
                                    "ttftMs=${System.currentTimeMillis() - startedAt}"
                            )
                        }
                        rawChunks++
                        rawChars += event.content.length
                        emit(event)
                    }
                    is StreamingEvent.Metrics -> {
                        logModelMetrics(reqId, event.metrics)
                    }
                    StreamingEvent.Done -> {
                        if (!sawToken) {
                            recordSuccess()
                        }
                        emit(event)
                        log().info(
                            "completion.trace req=$reqId phase=stream_done " +
                                "generationMs=${System.currentTimeMillis() - startedAt} " +
                                "rawChunks=$rawChunks rawChars=$rawChars"
                        )
                    }
                    is StreamingEvent.HttpError -> {
                        com.intellij.openapi.diagnostic.logger<LlamaConnectionService>()
                            .warn("llama stream req=$reqId HTTP ${event.code} in ${System.currentTimeMillis() - startedAt}ms")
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

    private fun logPromptShape(
        reqId: String,
        backend: String,
        promptChars: Int,
        data: FimRequestData
    ) {
        log().info(
            "completion.trace req=$reqId phase=prompt backend=$backend " +
                "promptChars=$promptChars prefixSourceChars=${data.prefix.length} " +
                "suffixSourceChars=${data.suffix.length} metadataChars=${data.metadata.lengthOrZero()} " +
                "crossFileChars=${data.crossFileContext.lengthOrZero()} " +
                "ragChars=${data.ragContext.lengthOrZero()} graphChars=${data.graphContext.lengthOrZero()} " +
                "nPredict=${data.params.nPredict} cachePrompt=${data.params.cachePrompt}"
        )
    }

    private fun logModelMetrics(reqId: String, metrics: CompletionModelMetrics) {
        val draftAcceptancePercent = if (metrics.draftTokens <= 0) {
            0
        } else {
            (metrics.draftAcceptedTokens * 100L / metrics.draftTokens).toInt()
        }
        log().info(
            "completion.trace req=$reqId phase=model_timing cacheHit=${metrics.cacheHit} " +
                "cacheTokens=${metrics.cacheTokens} evaluatedTokens=${metrics.evaluatedTokens} " +
                "promptTokens=${metrics.promptTokens} cacheHitPct=${metrics.cacheHitPercent} " +
                "promptEvalMs=${metrics.promptEvalMs} predictedTokens=${metrics.predictedTokens} " +
                "predictedMs=${metrics.predictedMs} draftTokens=${metrics.draftTokens} " +
                "draftAccepted=${metrics.draftAcceptedTokens} draftAcceptancePct=$draftAcceptancePercent " +
                "serverCachedTokens=${metrics.serverCachedTokens}"
        )
    }

    private fun CharSequence?.lengthOrZero(): Int = this?.length ?: 0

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
        val ready = kotlinx.coroutines.withTimeoutOrNull(30_000) {
            var connected = false
            while (!connected) {
                kotlinx.coroutines.delay(1_000)
                connected = probe().state == ConnectionState.READY
            }
            connected
        } ?: false
        if (ready) return "大模型已启动,连接正常"
        return "脚本已执行,但服务器在 30 秒内未就绪"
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
        if (client.ping(settings.serverUrl)) {
            return "停止脚本已执行,但服务器仍可连接"
        }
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
    private suspend fun executeScript(
        path: String,
        action: String,
        waitForExit: Boolean
    ): ScriptResult = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        val file = java.io.File(path)
        if (!file.exists()) {
            return@withContext ScriptResult(false, "${action}失败:脚本文件不存在 $path")
        }

        val (cmd, display) = buildCommand(path)
        log().info("${action}大模型:执行 $display")
        try {
            val pb = ProcessBuilder(cmd)
            pb.redirectErrorStream(true)
            pb.redirectOutput(ProcessBuilder.Redirect.DISCARD)
            pb.directory(file.parentFile)
            val process = pb.start()
            // 关闭进程 stdin,防止 bat 中的 pause 阻塞等待输入
            process.outputStream.close()

            if (!waitForExit) {
                // 启动脚本:服务器进程会长期运行,不等待
                Thread.sleep(500)
                if (process.isAlive) {
                    ScriptResult(true, "${action}脚本已启动(后台运行)")
                } else if (process.exitValue() == 0) {
                    ScriptResult(true, "${action}脚本已执行")
                } else {
                    ScriptResult(false, "${action}失败:退出码 ${process.exitValue()}")
                }
            } else {
                val finished = process.waitFor(10, java.util.concurrent.TimeUnit.SECONDS)
                if (!finished) {
                    process.destroyForcibly()
                    process.waitFor(2, java.util.concurrent.TimeUnit.SECONDS)
                    ScriptResult(false, "${action}超时:脚本执行超过 10 秒,已强制终止")
                } else if (process.exitValue() == 0) {
                    ScriptResult(true, "${action}脚本执行成功")
                } else {
                    ScriptResult(false, "${action}失败:退出码 ${process.exitValue()}")
                }
            }
        } catch (e: Exception) {
            log().warn("${action}脚本执行异常: ${e.message}")
            ScriptResult(false, "${action}失败:${e.message}")
        }
    }

    /**
     * 根据扩展名构造命令:
     *  - .bat / .cmd → 经 [createAsciiTempBat] 规范化后 `cmd /c call "<temp>"`(仅 Windows)
     *  - .ps1 → `powershell -ExecutionPolicy Bypass -File <path>`
     *  - .sh → `bash <path>`
     *  - 其他 → 直接执行 `<path>`
     *
     * @return (命令列表, 用于日志的可读字符串);返回的路径已做 Windows 反斜杠规范化
     */
    private fun buildCommand(path: String): Pair<List<String>, String> {
        val lower = path.lowercase()
        val isWindows = System.getProperty("os.name").lowercase().contains("win")
        // Windows 下统一用反斜杠
        val normalized = if (isWindows) path.replace('/', '\\') else path
        return when {
            lower.endsWith(".bat") || lower.endsWith(".cmd") -> {
                // cmd.exe 解析 bat 依赖 CRLF 分行,且 OEM 代码页下非 ASCII 字符(如中文注释)
                // 会让命令行被截断,表现为 'xxx' is not recognized / 退出码 9009。
                // 先规范化成 ASCII + CRLF 的临时 bat 再执行。
                val target = createAsciiTempBat(java.io.File(path))?.absolutePath ?: normalized
                val cmdStr = "call \"$target\""
                listOf("cmd", "/d", "/s", "/c", cmdStr) to "cmd /d /s /c $cmdStr"
            }
            lower.endsWith(".ps1") ->
                listOf("powershell", "-ExecutionPolicy", "Bypass", "-File", normalized) to "powershell -File $normalized"
            lower.endsWith(".sh") ->
                listOf("bash", normalized) to "bash $normalized"
            isWindows ->
                listOf(normalized) to normalized
            else ->
                listOf(normalized) to normalized
        }
    }

    /**
     * 把 bat/cmd 脚本规范化为 cmd.exe 能可靠解析的临时文件:
     *  - 行尾统一为 CRLF(纯 LF 会让 cmd 把下一行拼进当前命令,导致路径被截断、退出码 9009);
     *  - 非 ASCII 字符替换为空格(避免 OEM 代码页下中文注释/路径被误解析)。
     *
     * 失败时返回 null,调用方回退到直接执行原路径。
     */
    private fun createAsciiTempBat(source: java.io.File): java.io.File? = try {
        val raw = source.readBytes()
        // 先按任意行尾切行,再统一用 CRLF 拼回;同时把每个字节的非 ASCII(<0x20 且非 TAB/LF/CR 控制符也一并清理)
        val text = String(raw, Charsets.UTF_8)
        val normalized = buildString(text.length + 16) {
            text.split("\r\n", "\n").forEachIndexed { idx, line ->
                if (idx > 0) append("\r\n")
                // 逐字符过滤:保留 ASCII 可见字符与 TAB,其余替换为空格
                for (ch in line) {
                    val c = ch.code
                    append(if (c == 0x09 || (c >= 0x20 && c < 0x7F)) ch else ' ')
                }
            }
        }
        val temp = java.io.File.createTempFile("llmidea-script-", ".bat").apply {
            // 进程退出时清理;启动脚本不等进程结束,不能在执行后立刻删
            deleteOnExit()
        }
        java.nio.file.Files.write(temp.toPath(), normalized.toByteArray(Charsets.UTF_8))
        temp
    } catch (e: Exception) {
        log().warn("规范化 bat 临时文件失败,回退原路径: ${e.message}")
        null
    }

    private fun log() = com.intellij.openapi.diagnostic.logger<LlamaConnectionService>()

    /** 脚本执行结果。 */
    private data class ScriptResult(val success: Boolean, val message: String)

    fun isCircuitOpen(): Boolean {
        val until = circuitOpenUntil.get()
        if (until == 0L) return false
        if (System.currentTimeMillis() >= until) {
            // 冷却到期,自动解除熔断,允许下一次请求尝试。
            circuitOpenUntil.set(0L)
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
        // Phase 1:停止 embedding server
        try {
            EmbeddingServerRunner.instance.stop()
        } catch (_: Exception) { /* ignore */ }
    }
}
