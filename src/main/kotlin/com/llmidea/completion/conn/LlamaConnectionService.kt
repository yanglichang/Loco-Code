package com.llmidea.completion.conn

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.llmidea.completion.completion.Candidate
import com.llmidea.completion.completion.CandidateSource
import com.llmidea.completion.completion.CompletionCallParams
import com.llmidea.completion.completion.CompletionSanitizer
import com.llmidea.completion.completion.ContextTruncator
import com.llmidea.completion.completion.FimPromptBuilder
import com.llmidea.completion.completion.LlamaClient
import com.llmidea.completion.completion.LlamaResponse
import com.llmidea.completion.completion.LogprobsClient
import com.llmidea.completion.completion.OpenAiFimClient
import com.llmidea.completion.completion.Ranker
import com.llmidea.completion.completion.StreamingEvent
import com.llmidea.completion.config.ApiKeyStore
import com.llmidea.completion.config.CompletionSettings
import com.llmidea.completion.rag.EmbeddingServerRunner
import com.llmidea.completion.rag.RagRetriever
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flow
import com.intellij.openapi.project.Project
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.random.Random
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
    val allowMetadataOnly: Boolean = false,
    val ragContext: CharSequence? = null,
    val graphContext: CharSequence? = null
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
    private val logprobsClient = LogprobsClient()
    private val scope = CoroutineScope(SupervisorJob() + kotlinx.coroutines.Dispatchers.Default)

    private val _status = MutableStateFlow(ConnectionStatus(ConnectionState.UNKNOWN))
    val status: StateFlow<ConnectionStatus> = _status.asStateFlow()

    private val consecutiveFailures = AtomicInteger(0)
    private val circuitOpenUntil = AtomicLong(0L)

    val llamaClient: LlamaClient get() = client

    /**
     * Phase 1:后台预计算 RAG 上下文(不阻塞补全路径)。
     * 在 [scope] 协程中执行,结果存入 [RagRetriever] 缓存。
     * 如果 embedding server 未运行且配置了自动启动,先启动它。
     */
    fun prefetchRag(project: Project, query: String, filePath: String, maxChars: Int) {
        scope.launch {
            if (!ensureEmbeddingServer()) return@launch
            RagRetriever.prefetch(project, query, filePath, maxChars)
        }
    }

    suspend fun retrieveRag(
        project: Project,
        query: String,
        filePath: String,
        maxChars: Int
    ): String {
        if (!ensureEmbeddingServer()) return ""
        return RagRetriever.retrieve(project, query, filePath, maxChars)
    }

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
                            val context = ApiContextBuilder.build(data)
                            if (context == null) {
                                LlamaResponse.Empty
                            } else {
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
     * 多候选补全(Phase 2):生成 N 个候选 → 清洗 → 评分 → 排序 → 取最优。
     *
     * 候选生成策略按 backend 自动选择:
     *  - **DEEPSEEK_API**:一次请求带 `n=N` 参数,返回 N 个 choices(零额外延迟);
     *  - **LLAMA_CPP**:N 次并行请求,每次用不同 `seed`(延迟 = 最慢的一个)。
     *
     * 评分策略:
     *  - `rankerEnabled=true`:对每个候选调 [LogprobsClient.score] 获取主模型 logprobs 评分;
     *  - `rankerEnabled=false` 或评分失败:退化为 [Ranker.heuristicScore] 启发式兜底。
     *
     * 降级:
     *  - 仅 1 个有效候选 → 直接返回,跳过排序;
     *  - 0 个候选 → 返回 [CompletionOutcome.Empty];
     *  - 全部请求失败 → 记一次失败(不 N 倍放大熔断计数),返回 [Unavailable]。
     *
     * @param data FIM 请求数据(与 [requestCompletion] 同构)
     * @param n    候选数量(≥2)
     * @return 最优候选的 [CompletionOutcome]
     */
    suspend fun requestMultiCandidate(data: FimRequestData, n: Int): CompletionOutcome {
        val log = com.intellij.openapi.diagnostic.logger<LlamaConnectionService>()
        // 熔断冷却期内直接拒绝。
        if (isCircuitOpen()) {
            val until = circuitOpenUntil.get()
            val secs = ((until - System.currentTimeMillis()) / 1000).coerceAtLeast(0)
            return CompletionOutcome.Unavailable(
                ErrorCategory.OFFLINE,
                "服务器离线,${secs}s 后自动重试(或点击状态栏重试)"
            )
        }

        val settings = CompletionSettings.instance
        val reqId = UUID.randomUUID().toString().substring(0, 8)

        log.info("Phase2 multi req=$reqId START backend=${settings.backend} n=$n rankerEnabled=${settings.rankerEnabled} rankerByLogprobs=${settings.rankerByLogprobs}")

        // 1. 生成候选
        val responses: List<LlamaResponse> = try {
            when (settings.backend) {
                CompletionSettings.DEEPSEEK_API_BACKEND -> {
                    val apiKey = ApiKeyStore.instance.load()
                    if (apiKey.isNullOrBlank()) {
                        log.warn("multi req=$reqId DeepSeek API key 未配置")
                        recordFailure(ErrorCategory.PROTOCOL_ERROR, "DeepSeek API key 未配置")
                        return CompletionOutcome.Unavailable(
                            ErrorCategory.PROTOCOL_ERROR,
                            "DeepSeek API key 未配置"
                        )
                    }
                    val context = ApiContextBuilder.build(data) ?: return CompletionOutcome.Empty
                    val results = openAiClient.completeMulti(
                        context.prefix, context.suffix,
                        data.params, apiKey, settings.apiBaseUrl, settings.apiModel, n
                    )
                    results
                }
                else -> {
                    // llama.cpp: N 次并行请求,不同 seed
                    val fimPrompt = FimPromptBuilder.build(
                        data.prefix, data.suffix, data.effPrefix, data.effSuffix,
                        metadata = data.metadata,
                        allowMetadataOnly = data.allowMetadataOnly,
                        crossFileContext = data.crossFileContext,
                        ragContext = data.ragContext,
                        graphContext = data.graphContext
                    )
                    if (fimPrompt == null) {
                        return CompletionOutcome.Empty
                    }
                    coroutineScope {
                        val deferreds = (1..n).map {
                            async {
                                val seedParam = Random.nextLong()
                                try {
                                    val r = client.complete(
                                        fimPrompt,
                                        data.params.copy(seed = seedParam)
                                    )
                                    r
                                } catch (_: kotlinx.coroutines.CancellationException) {
                                    throw kotlinx.coroutines.CancellationException()
                                } catch (e: Exception) {
                                    LlamaResponse.ConnectError(e.message ?: "request failed")
                                }
                            }
                        }
                        deferreds.awaitAll()
                    }
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            log.warn("multi req=$reqId candidate generation failed: ${e.message}")
            recordFailure(ErrorCategory.OFFLINE, "多候选生成异常: ${e.message}")
            return CompletionOutcome.Unavailable(
                ErrorCategory.OFFLINE,
                "多候选生成失败: ${e.message}"
            )
        }

        val rawCandidates = responses.filterIsInstance<LlamaResponse.Ok>().map { it.content }
        if (rawCandidates.isEmpty()) {
            val failure = responses.firstOrNull { it !is LlamaResponse.Empty }
            if (failure != null) {
                return multiFailureOutcome(failure, reqId)
            }
            recordSuccess()
            return CompletionOutcome.Empty
        }

        // 2. 只为去重和排序生成清洗视图；最终返回原文，由 Provider 统一清洗一次。
        val boundedSuffix = ContextTruncator.takeSuffixHead(data.suffix, data.effSuffix).toString()
        val prepared = rawCandidates
            .map { raw -> raw to CompletionSanitizer.sanitize(raw, boundedSuffix, maxLines = settings.maxNewLines) }
            .filter { it.second.isNotBlank() }
            .distinctBy { it.second }
        val cleaned = prepared.map { it.second }

        log.info("Phase2 multi req=$reqId raw=${rawCandidates.size} cleaned=${cleaned.size} (after sanitize+dedup)")

        if (cleaned.isEmpty()) {
            recordSuccess()
            return CompletionOutcome.Empty
        }

        if (cleaned.size == 1) {
            // 只有一个有效候选 → 直接返回,跳过排序
            log.info("Phase2 multi req=$reqId only 1 unique candidate, skipping ranker")
            recordSuccess()
            return CompletionOutcome.Content(prepared.first().first)
        }

        // 3. 评分
        val useLogprobs = settings.rankerEnabled && settings.rankerByLogprobs
        val candidates: List<Candidate> = if (useLogprobs) {
            val serverUrl = if (settings.backend == CompletionSettings.DEEPSEEK_API_BACKEND) {
                settings.serverUrl // DeepSeek 模式下 logprobs 评分仍用主模型 server(如有)
            } else {
                settings.serverUrl
            }
            cleaned.map { text ->
                val score = try {
                    logprobsClient.score(
                        ContextTruncator.takePrefixTail(data.prefix, data.effPrefix).toString(),
                        text,
                        ContextTruncator.takeSuffixHead(data.suffix, data.effSuffix).toString(),
                        serverUrl
                    )
                } catch (_: Exception) {
                    Double.NEGATIVE_INFINITY
                }
                // logprobs 评分失败 → 启发式兜底
                val finalScore = if (score == Double.NEGATIVE_INFINITY) {
                    log.debug("Phase2 multi req=$reqId candidate logprobs failed, fallback to heuristic")
                    Ranker.heuristicScore(
                        text,
                        ContextTruncator.takeSuffixHead(data.suffix, data.effSuffix).toString()
                    )
                } else {
                    score
                }
                val source = if (settings.backend == CompletionSettings.DEEPSEEK_API_BACKEND) {
                    CandidateSource.DEEPSEEK_N
                } else {
                    CandidateSource.LLAMA_CPP_PARALLEL
                }
                Candidate(text, finalScore, source)
            }
        } else {
            // 启发式评分
            cleaned.map { text ->
                val source = if (settings.backend == CompletionSettings.DEEPSEEK_API_BACKEND) {
                    CandidateSource.DEEPSEEK_N
                } else {
                    CandidateSource.LLAMA_CPP_PARALLEL
                }
                Candidate(
                    text,
                    Ranker.heuristicScore(
                        text,
                        ContextTruncator.takeSuffixHead(data.suffix, data.effSuffix).toString()
                    ),
                    source
                )
            }
        }

        // 4. 排序取最优
        val best = Ranker.pickBest(candidates)
        recordSuccess()

        if (best != null) {
            val scoreSummary = candidates.sortedByDescending { it.score }.mapIndexed { index, candidate ->
                "#$index=${String.format("%.4f", candidate.score)}"
            }
            log.info(
                "Phase2 multi req=$reqId RANKER ${if (useLogprobs) "logprobs" else "heuristic"} " +
                    "scores=$scoreSummary"
            )
            val rawBest = prepared.first { it.second == best.text }.first
            return CompletionOutcome.Content(rawBest)
        } else {
            return CompletionOutcome.Empty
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
        val startedAt = System.currentTimeMillis()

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
                        emit(StreamingEvent.Token(resp.content))
                    }
                    emit(StreamingEvent.Done)
                }
                LlamaResponse.Empty -> {
                    recordSuccess()
                    emit(StreamingEvent.Done)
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
                            recordSuccess()
                        }
                        emit(event)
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
                val cmdStr = "chcp 65001 >nul & call \"$normalized\""
                listOf("cmd", "/d", "/s", "/c", cmdStr) to "cmd /d /s /c $cmdStr"
            }
            lower.endsWith(".ps1") ->
                listOf("powershell", "-ExecutionPolicy", "Bypass", "-File", normalized) to "powershell -File $normalized"
            lower.endsWith(".sh") ->
                listOf("bash", normalized) to "bash $normalized"
            isWindows -> {
                listOf(normalized) to normalized
            }
            else ->
                listOf(normalized) to normalized
        }
    }

    private fun log() = com.intellij.openapi.diagnostic.logger<LlamaConnectionService>()

    private fun multiFailureOutcome(response: LlamaResponse, reqId: String): CompletionOutcome {
        return when (response) {
            is LlamaResponse.HttpError -> {
                val category = ErrorClassifier.categoryOf(response) ?: ErrorCategory.PROTOCOL_ERROR
                log().warn("multi req=$reqId HTTP ${response.code}")
                recordFailure(category, "HTTP ${response.code}")
                CompletionOutcome.Unavailable(category, "服务器返回 HTTP ${response.code}")
            }
            is LlamaResponse.ProtocolError -> {
                recordFailure(ErrorCategory.PROTOCOL_ERROR, "协议错误: ${response.message}")
                CompletionOutcome.Unavailable(ErrorCategory.PROTOCOL_ERROR, "响应解析失败")
            }
            is LlamaResponse.ConnectError -> {
                val category = ErrorClassifier.categoryOf(response) ?: ErrorCategory.OFFLINE
                recordFailure(category, "连接失败: ${response.message}")
                CompletionOutcome.Unavailable(category, "无法连接服务器")
            }
            is LlamaResponse.Ok -> CompletionOutcome.Content(response.content)
            LlamaResponse.Empty -> CompletionOutcome.Empty
        }
    }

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
