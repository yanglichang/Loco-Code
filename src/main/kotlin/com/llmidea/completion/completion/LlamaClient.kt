package com.llmidea.completion.completion

import com.google.gson.Gson
import com.intellij.openapi.diagnostic.logger
import com.llmidea.completion.config.CompletionSettings
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.HttpTimeoutException
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.stream.Stream
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * llama.cpp server /completion 端点客户端。
 *
 * 非流式调用:一次 POST,等完整响应返回。
 * 适合 inline 补全(ghost text 一次到位,无需流式逐字浮现)。
 *
 * 关键实现:[complete] 是挂起函数,底层用 [HttpClient.sendAsync] 返回
 * [CompletableFuture],再用 [suspendCancellableCoroutine] 桥接到协程。
 * 协程取消时会同步 cancel Future,从而真正中止正在执行的 HTTP 请求,
 * 避免旧请求拖慢新请求或继续占用 llama.cpp 推理槽位。
 *
 * 调用结果用 [LlamaResponse] 区分:成功 / 空结果 / HTTP 错误 / 协议错误 / 连接错误,
 * 取消仍向上抛 [kotlinx.coroutines.CancellationException]。
 *
 * @param httpClient 可注入的 HTTP 客户端,便于测试替换;默认带 3s 连接超时。
 */
class LlamaClient(
    private val httpClient: HttpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(3))
        .build()
) {

    private val log = logger<LlamaClient>()
    private val gson = Gson()

    /**
     * 运行期入口:从 [CompletionSettings] 读取地址与参数。
     */
    suspend fun complete(fimPrompt: String): LlamaResponse {
        val s = CompletionSettings.instance
        return complete(fimPrompt, CompletionCallParams(s.serverUrl, s.nPredict, s.temperature))
    }

    /**
     * 显式传入参数的纯函数式入口,便于单测,不依赖平台服务。
     */
    suspend fun complete(
        fimPrompt: String,
        params: CompletionCallParams,
        requestId: String = ""
    ): LlamaResponse {
        val requestStartedAt = System.nanoTime()
        trace(requestId, "phase=http_start streaming=false")
        val url = params.serverUrl.trimEnd('/') + "/completion"

        val req = CompletionRequest(
            prompt = fimPrompt,
            n_predict = params.nPredict,
            temperature = params.temperature,
            samplers = listOf("top_k", "top_p", "temperature"),
            top_k = 40,
            stream = false,
            stop = params.stopTokens,
            cache_prompt = params.cachePrompt,
            seed = params.seed,
            n_probs = params.nProbs
        )
        val body = gson.toJson(req)

        val httpReq = try {
            HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(30))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build()
        } catch (e: Exception) {
            // URL 非法等构造失败,视为配置/协议错误。
            log.warn("llama /completion build request failed: ${e.message}")
            return LlamaResponse.ProtocolError("非法请求: ${e.message}")
        }

        val future: CompletableFuture<HttpResponse<String>> = try {
            httpClient.sendAsync(httpReq, HttpResponse.BodyHandlers.ofString())
        } catch (e: Exception) {
            log.warn("llama /completion send failed: ${e.message}")
            return LlamaResponse.ConnectError(e.message ?: "send failed")
        }

        val resp = try {
            awaitCancellable(future)
        } catch (e: kotlinx.coroutines.CancellationException) {
            // 取消必须向上传播,不能吞掉。
            future.cancel(true)
            trace(
                requestId,
                "phase=http_cancelled streaming=false httpMs=${elapsedMillis(requestStartedAt)}"
            )
            throw e
        } catch (e: HttpTimeoutException) {
            return LlamaResponse.ConnectError("timeout: ${e.message}")
        } catch (e: java.net.ConnectException) {
            return LlamaResponse.ConnectError("connect: ${e.message}")
        } catch (e: Exception) {
            log.warn("llama /completion failed: ${e.message}")
            return LlamaResponse.ConnectError(e.message ?: "request failed")
        }

        trace(
            requestId,
            "phase=http_response streaming=false status=${resp.statusCode()} " +
                "httpMs=${elapsedMillis(requestStartedAt)}"
        )
        if (resp.statusCode() != 200) {
            log.warn("llama /completion HTTP ${resp.statusCode()}")
            return LlamaResponse.HttpError(resp.statusCode(), resp.body())
        }

        val parsed = try {
            gson.fromJson(resp.body(), CompletionResponse::class.java)
        } catch (e: Exception) {
            log.warn("llama /completion parse failed: ${e.message}")
            return LlamaResponse.ProtocolError("解析失败: ${e.message}")
        }
        val content = parsed?.content
        return if (content.isNullOrBlank()) {
            LlamaResponse.Empty
        } else {
            LlamaResponse.Ok(content, parsed.toModelMetrics())
        }
    }

    /**
     * 流式调用 `/completion`(第四阶段):用 SSE 逐 token 返回 [StreamingEvent]。
     *
     * llama.cpp SSE 格式:`data: {"content":"...","stop":false}\n\n`。
     * 收到 `stop=true` 后 emit [StreamingEvent.Done] 结束。
     *
     * 实现:
     *  - 用 [HttpClient.sendAsync] + [HttpResponse.BodyHandlers.ofLines] 拿到
     *    `HttpResponse<Stream<String>>`,头部由 [awaitCancellable] 可取消地等待;
     *  - body 的 `Stream<String>` 逐行迭代,每行按 SSE 解析;
     *  - 协程取消时通过 [invokeOnCancellation] 关闭 Stream 以解除阻塞读。
     *
     * 注意:JDK HTTP 客户端的 body Stream 在阻塞读 `hasNext()` 时不能直接被
     * 协程取消唤醒,需要显式 `close()` 以取消内部 subscription。配合
     * [ensureActive] 在行间做协作式取消检查。
     */
    fun completeStreaming(
        fimPrompt: String,
        params: CompletionCallParams,
        requestId: String = ""
    ): Flow<StreamingEvent> = flow {
        val requestStartedAt = System.nanoTime()
        trace(requestId, "phase=http_start streaming=true")
        val url = params.serverUrl.trimEnd('/') + "/completion"
        val req = CompletionRequest(
            prompt = fimPrompt,
            n_predict = params.nPredict,
            temperature = params.temperature,
            samplers = listOf("top_k", "top_p", "temperature"),
            top_k = 40,
            stream = true,
            stop = params.stopTokens,
            cache_prompt = params.cachePrompt,
            seed = params.seed,
            n_probs = params.nProbs
        )
        val body = gson.toJson(req)

        val httpReq = try {
            HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(30))
                .header("Content-Type", "application/json")
                .header("Accept", "text/event-stream")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build()
        } catch (e: Exception) {
            log.warn("llama /completion (stream) build request failed: ${e.message}")
            emit(StreamingEvent.ProtocolError("非法请求: ${e.message}"))
            return@flow
        }

        val future: CompletableFuture<HttpResponse<Stream<String>>> = try {
            httpClient.sendAsync(httpReq, HttpResponse.BodyHandlers.ofLines())
        } catch (e: Exception) {
            log.warn("llama /completion (stream) send failed: ${e.message}")
            emit(StreamingEvent.ConnectError(e.message ?: "send failed"))
            return@flow
        }

        val resp = try {
            awaitCancellable(future)
        } catch (e: kotlinx.coroutines.CancellationException) {
            future.cancel(true)
            trace(
                requestId,
                "phase=http_cancelled streaming=true httpMs=${elapsedMillis(requestStartedAt)}"
            )
            throw e
        } catch (e: HttpTimeoutException) {
            emit(StreamingEvent.ConnectError("timeout: ${e.message}"))
            return@flow
        } catch (e: java.net.ConnectException) {
            emit(StreamingEvent.ConnectError("connect: ${e.message}"))
            return@flow
        } catch (e: Exception) {
            log.warn("llama /completion (stream) failed: ${e.message}")
            emit(StreamingEvent.ConnectError(e.message ?: "request failed"))
            return@flow
        }

        trace(
            requestId,
            "phase=http_headers streaming=true status=${resp.statusCode()} " +
                "httpMs=${elapsedMillis(requestStartedAt)}"
        )
        if (resp.statusCode() != 200) {
            log.warn("llama /completion (stream) HTTP ${resp.statusCode()}")
            resp.body().close()
            emit(StreamingEvent.HttpError(resp.statusCode()))
            return@flow
        }

        val lineStream: Stream<String> = resp.body()
        val cancellationCloser = CoroutineScope(currentCoroutineContext()).launch(
            start = CoroutineStart.UNDISPATCHED
        ) {
            try {
                awaitCancellation()
            } finally {
                lineStream.close()
            }
        }
        try {
            for (line in lineStream) {
                // 行间做协作式取消检查(若上一行处理完后协程已被取消)
                currentCoroutineContext().ensureActive()
                // SSE 事件以 `data: ` 开头,空行/注释行跳过
                if (!line.startsWith("data:")) continue
                val json = line.removePrefix("data:").trim()
                if (json.isEmpty()) continue
                if (json == "[DONE]") {
                    emit(StreamingEvent.Done)
                    return@flow
                }
                val chunk = try {
                    gson.fromJson(json, StreamingChunk::class.java)
                } catch (_: Exception) {
                    // 单行解析失败跳过,不中断整条流
                    continue
                }
                val content = chunk?.content
                if (!content.isNullOrEmpty()) {
                    emit(StreamingEvent.Token(content))
                }
                chunk?.toModelMetrics()?.let { metrics ->
                    emit(StreamingEvent.Metrics(metrics))
                }
                if (chunk?.stop == true) {
                    emit(StreamingEvent.Done)
                    return@flow
                }
            }
            // 流自然结束且没收到 stop=true:也认为完成
            emit(StreamingEvent.Done)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: java.io.UncheckedIOException) {
            currentCoroutineContext().ensureActive()
            log.warn("llama /completion (stream) read failed: ${e.message}")
            emit(StreamingEvent.ConnectError("stream read: ${e.message}"))
        } catch (e: java.io.IOException) {
            // 流读中途断开:可能是 server 关闭或网络异常
            log.warn("llama /completion (stream) read failed: ${e.message}")
            emit(StreamingEvent.ConnectError("stream read: ${e.message}"))
        } finally {
            cancellationCloser.cancel()
            lineStream.close()
        }
    }.flowOn(Dispatchers.IO)

    private fun trace(requestId: String, details: String) {
        if (requestId.isNotBlank()) {
            log.info("completion.trace req=$requestId $details")
        }
    }

    private fun elapsedMillis(startedAtNanos: Long): Long =
        (System.nanoTime() - startedAtNanos) / 1_000_000

    /**
     * 探活:GET /health。true 表示服务器可达且健康。
     */
    suspend fun ping(serverUrl: String = CompletionSettings.instance.serverUrl): Boolean {
        val url = serverUrl.trimEnd('/') + "/health"
        val httpReq = try {
            HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(2))
                .GET()
                .build()
        } catch (e: Exception) {
            return false
        }
        val future = try {
            httpClient.sendAsync(httpReq, HttpResponse.BodyHandlers.ofString())
        } catch (e: Exception) {
            return false
        }
        return try {
            val resp = awaitCancellable(future)
            resp.statusCode() == 200 && resp.body().contains("ok")
        } catch (e: kotlinx.coroutines.CancellationException) {
            future.cancel(true)
            throw e
        } catch (_: Exception) {
            false
        }
    }

    /**
     * 把 [CompletableFuture] 桥接到可取消的协程:协程被取消时同步 cancel Future。
     */
    private suspend fun <T> awaitCancellable(future: CompletableFuture<T>): T =
        suspendCancellableCoroutine { cont ->
            future.whenComplete { result, error ->
                if (cont.isCancelled) return@whenComplete
                if (error != null) {
                    cont.resumeWithException(error)
                } else {
                    cont.resume(result)
                }
            }
            cont.invokeOnCancellation { future.cancel(true) }
        }

    // region 请求/响应 data class

    data class CompletionRequest(
        val prompt: String,
        val n_predict: Int,
        val temperature: Double,
        val samplers: List<String>,
        val top_k: Int,
        val top_p: Double = 0.9,
        val stream: Boolean,
        val stop: List<String>,
        val cache_prompt: Boolean = false,
        /** 采样种子(Phase 2 多候选):非 null 时发送给 server,固定随机采样。 */
        val seed: Long? = null,
        /** 返回每个生成 token 的前 N 个候选概率(Phase 2 logprobs 评分):0=不返回。 */
        val n_probs: Int = 0
    )

    data class CompletionResponse(
        val content: String? = null,
        val tokens_predicted: Int = 0,
        val tokens_evaluated: Int = 0,
        val tokens_cached: Int = 0,
        val timings: CompletionTimings? = null,
        /** 每个生成 token 的候选概率列表(Phase 2:n_probs>0 时返回)。 */
        val completion_probabilities: List<List<TokenProb>>? = null
    ) {
        fun toModelMetrics(): CompletionModelMetrics? =
            timings?.toModelMetrics(tokens_cached)
    }

    /** llama.cpp /completion 返回的单个 token 的概率条目。 */
    data class TokenProb(
        val tok_str: String? = null,
        val prob: Double = 0.0
    )

    /** llama.cpp 流式响应中的单个 SSE data 块。 */
    data class StreamingChunk(
        val content: String? = null,
        val stop: Boolean? = null,
        val tokens_cached: Int = 0,
        val timings: CompletionTimings? = null
    ) {
        fun toModelMetrics(): CompletionModelMetrics? =
            timings?.toModelMetrics(tokens_cached)
    }

    /**
     * llama.cpp 响应中的模型计时。字段名保持服务端 snake_case，
     * 仅用于生成不含代码正文的缓存/推理诊断日志。
     */
    data class CompletionTimings(
        val cache_n: Int = 0,
        val prompt_n: Int = 0,
        val prompt_ms: Double = 0.0,
        val predicted_n: Int = 0,
        val predicted_ms: Double = 0.0,
        val draft_n: Int = 0,
        val draft_n_accepted: Int = 0
    ) {
        fun toModelMetrics(tokensCached: Int): CompletionModelMetrics =
            CompletionModelMetrics(
                cacheTokens = cache_n.coerceAtLeast(0),
                evaluatedTokens = prompt_n.coerceAtLeast(0),
                promptEvalMs = prompt_ms.coerceAtLeast(0.0),
                predictedTokens = predicted_n.coerceAtLeast(0),
                predictedMs = predicted_ms.coerceAtLeast(0.0),
                draftTokens = draft_n.coerceAtLeast(0),
                draftAcceptedTokens = draft_n_accepted.coerceAtLeast(0),
                serverCachedTokens = tokensCached.coerceAtLeast(0)
            )
    }

    // endregion
}

/** 一次 /completion 调用所需的可注入参数。 */
data class CompletionCallParams(
    val serverUrl: String,
    val nPredict: Int,
    val temperature: Double,
    /**
     * 停止序列(第四阶段):
     *  - `SINGLE_LINE` 模式传 `["\n"]`;
     *  - `MULTI_LINE` 模式传空列表,依赖 FIM 自然结束和 maxNewLines 限制。
     */
    val stopTokens: List<String> = emptyList(),
    /**
     * 是否启用 llama.cpp prompt 缓存(第四阶段)。
     * 开启后在请求中发送 `cache_prompt: true`,server 复用上一次
     * prompt 前缀的 KV cache,只算新增 token,降低连续相似请求延迟。
     * 默认 `false`:多文件共享 server 时命中率低。
     */
    val cachePrompt: Boolean = false,
    /**
     * 采样种子(Phase 2 多候选):非 null 时发送给 llama.cpp server,
     * 用于多候选并行请求中固定不同的采样路径。默认 null(不发送)。
     */
    val seed: Long? = null,
    /**
     * 返回每个生成 token 的前 N 个候选概率(Phase 2 logprobs 评分)。
     * 0=不请求(默认);>0 时 llama.cpp 在响应中附带 `completion_probabilities`。
     */
    val nProbs: Int = 0
)

/**
 * /completion 调用的区分性结果。
 * - [Ok]:服务返回了非空补全文本
 * - [Empty]:服务可达但模型返回空内容
 * - [HttpError]:HTTP 非 200,带状态码与正文(仅用于日志,不进文档)
 * - [ProtocolError]:200 但响应体损坏/JSON 解析失败/请求构造非法
 * - [ConnectError]:连不上或超时
 */
sealed interface LlamaResponse {
    data class Ok(
        val content: String,
        val metrics: CompletionModelMetrics? = null
    ) : LlamaResponse
    object Empty : LlamaResponse
    data class HttpError(val code: Int, val body: String) : LlamaResponse
    data class ProtocolError(val message: String) : LlamaResponse
    data class ConnectError(val message: String) : LlamaResponse
}

/**
 * 流式补全事件(第四阶段)。由 [LlamaClient.completeStreaming] 发出,
 * 逐 token 推送到 inline completion ghost text。
 *
 * 顺序约定:
 *  - 正常流:`Token* → Metrics? → Done`;
 *  - 空结果:直接 `Done`(无 Token);
 *  - 错误:`HttpError` / `ConnectError` / `ProtocolError` 之一,之后不再 emit。
 *
 * 取消仍由底层向上抛 [kotlinx.coroutines.CancellationException],
 * 不被包装成 [Error] 事件。
 */
sealed interface StreamingEvent {
    /** 一个 token 增量。 */
    data class Token(val content: String) : StreamingEvent
    /** llama.cpp 最终 SSE 块携带的缓存命中与模型计时，不包含代码正文。 */
    data class Metrics(val metrics: CompletionModelMetrics) : StreamingEvent
    /** 流正常结束(server 发出 stop=true 或 SSE 结束)。 */
    object Done : StreamingEvent
    /** HTTP 非 200。 */
    data class HttpError(val code: Int) : StreamingEvent
    /** 协议错误:请求构造非法、SSE 数据损坏等。 */
    data class ProtocolError(val message: String) : StreamingEvent
    /** 连不上或读流中途断开。 */
    data class ConnectError(val message: String) : StreamingEvent
}

/**
 * llama.cpp 单次补全的缓存和推理统计。所有数值均来自服务端响应，
 * 可安全写入诊断日志，不包含 prompt 或补全文本。
 */
data class CompletionModelMetrics(
    val cacheTokens: Int,
    val evaluatedTokens: Int,
    val promptEvalMs: Double,
    val predictedTokens: Int,
    val predictedMs: Double,
    val draftTokens: Int,
    val draftAcceptedTokens: Int,
    val serverCachedTokens: Int
) {
    val promptTokens: Int get() = cacheTokens + evaluatedTokens
    val cacheHit: Boolean get() = cacheTokens > 0
    val cacheHitPercent: Int
        get() = if (promptTokens <= 0) 0 else (cacheTokens * 100L / promptTokens).toInt()
}
