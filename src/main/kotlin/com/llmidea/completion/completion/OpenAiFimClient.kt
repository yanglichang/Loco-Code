package com.llmidea.completion.completion

import com.google.gson.Gson
import com.intellij.openapi.diagnostic.logger
import kotlinx.coroutines.suspendCancellableCoroutine
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.HttpTimeoutException
import java.time.Duration
import java.util.concurrent.CompletableFuture
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * DeepSeek 官方 FIM API 客户端(第五阶段)。
 *
 * 走 OpenAI completions 兼容端点 `/beta/completions`,原生支持 FIM:
 *  - `prompt` = 光标前文本(含 metadata/crossFile 前缀)
 *  - `suffix` = 光标后文本
 *  - 认证: `Authorization: Bearer {apiKey}`
 *
 * 与 [LlamaClient] 返回相同的 [LlamaResponse] sealed interface,
 * 以复用 [com.llmidea.completion.conn.ErrorClassifier] 和连接状态机。
 *
 * API key 由调用方传入(从 [com.llmidea.completion.config.ApiKeyStore] 读取),
 * 不在此类持有,避免 key 泄漏到日志或异常信息。
 *
 * @param httpClient 可注入的 HTTP 客户端,便于测试替换;默认带 3s 连接超时。
 */
class OpenAiFimClient(
    private val httpClient: HttpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(3))
        .build()
) {

    private val log = logger<OpenAiFimClient>()
    private val gson = Gson()

    /**
     * 非流式 FIM 补全。
     *
     * @param prefix     光标前文本(可含 metadata/crossFile 前缀)
     * @param suffix     光标后文本
     * @param params     补全参数(nPredict/temperature/stopTokens)
     * @param apiKey     API key
     * @param apiBaseUrl API base URL(如 `https://api.deepseek.com`)
     * @param apiModel   模型名(如 `deepseek-v4-flash`)
     */
    suspend fun complete(
        prefix: String,
        suffix: String,
        params: CompletionCallParams,
        apiKey: String,
        apiBaseUrl: String,
        apiModel: String
    ): LlamaResponse {
        val url = apiBaseUrl.trimEnd('/') + "/beta/completions"

        val req = FimCompletionRequest(
            model = apiModel,
            prompt = prefix,
            suffix = suffix,
            max_tokens = params.nPredict,
            temperature = params.temperature,
            stop = params.stopTokens.ifEmpty { null },
            stream = false
        )
        val body = gson.toJson(req)

        val httpReq = try {
            HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(30))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer $apiKey")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build()
        } catch (e: Exception) {
            log.warn("DeepSeek FIM build request failed: ${e.message}")
            return LlamaResponse.ProtocolError("非法请求: ${e.message}")
        }

        val future: CompletableFuture<HttpResponse<String>> = try {
            httpClient.sendAsync(httpReq, HttpResponse.BodyHandlers.ofString())
        } catch (e: Exception) {
            log.warn("DeepSeek FIM send failed: ${e.message}")
            return LlamaResponse.ConnectError(e.message ?: "send failed")
        }

        val resp = try {
            awaitCancellable(future)
        } catch (e: kotlinx.coroutines.CancellationException) {
            future.cancel(true)
            throw e
        } catch (e: HttpTimeoutException) {
            return LlamaResponse.ConnectError("timeout: ${e.message}")
        } catch (e: java.net.ConnectException) {
            return LlamaResponse.ConnectError("connect: ${e.message}")
        } catch (e: Exception) {
            log.warn("DeepSeek FIM failed: ${e.message}")
            return LlamaResponse.ConnectError(e.message ?: "request failed")
        }

        if (resp.statusCode() != 200) {
            log.warn("DeepSeek FIM HTTP ${resp.statusCode()}")
            return LlamaResponse.HttpError(resp.statusCode(), resp.body())
        }

        val parsed = try {
            gson.fromJson(resp.body(), FimCompletionResponse::class.java)
        } catch (e: Exception) {
            log.warn("DeepSeek FIM parse failed: ${e.message}")
            return LlamaResponse.ProtocolError("解析失败: ${e.message}")
        }
        val content = parsed?.choices?.firstOrNull()?.text
        return if (content.isNullOrBlank()) LlamaResponse.Empty else LlamaResponse.Ok(content)
    }

    /**
     * 多候选 FIM 补全(Phase 2)。
     *
     * 利用 OpenAI completions API 的 `n` 参数,一次请求返回多个 choices,
     * 零额外延迟。适用于 DeepSeek API 后端的多候选生成。
     *
     * @param n 候选数量(>1)
     * @return 所有非空候选文本列表,可能为空(服务器返回空或全部 choices 空)
     */
    suspend fun completeMulti(
        prefix: String,
        suffix: String,
        params: CompletionCallParams,
        apiKey: String,
        apiBaseUrl: String,
        apiModel: String,
        n: Int
    ): List<LlamaResponse> {
        val url = apiBaseUrl.trimEnd('/') + "/beta/completions"

        val req = FimCompletionRequest(
            model = apiModel,
            prompt = prefix,
            suffix = suffix,
            max_tokens = params.nPredict,
            temperature = params.temperature,
            stop = params.stopTokens.ifEmpty { null },
            stream = false,
            n = n
        )
        val body = gson.toJson(req)

        val httpReq = try {
            HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(30))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer $apiKey")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build()
        } catch (e: Exception) {
            log.warn("DeepSeek FIM multi build request failed: ${e.message}")
            return listOf(LlamaResponse.ProtocolError("非法请求: ${e.message}"))
        }

        val future: CompletableFuture<HttpResponse<String>> = try {
            httpClient.sendAsync(httpReq, HttpResponse.BodyHandlers.ofString())
        } catch (e: Exception) {
            log.warn("DeepSeek FIM multi send failed: ${e.message}")
            return listOf(LlamaResponse.ConnectError(e.message ?: "send failed"))
        }

        val resp = try {
            awaitCancellable(future)
        } catch (e: kotlinx.coroutines.CancellationException) {
            future.cancel(true)
            throw e
        } catch (e: HttpTimeoutException) {
            log.warn("DeepSeek FIM multi timeout: ${e.message}")
            return listOf(LlamaResponse.ConnectError("timeout: ${e.message}"))
        } catch (e: java.net.ConnectException) {
            log.warn("DeepSeek FIM multi connect failed: ${e.message}")
            return listOf(LlamaResponse.ConnectError("connect: ${e.message}"))
        } catch (e: Exception) {
            log.warn("DeepSeek FIM multi failed: ${e.message}")
            return listOf(LlamaResponse.ConnectError(e.message ?: "request failed"))
        }

        if (resp.statusCode() != 200) {
            log.warn("DeepSeek FIM multi HTTP ${resp.statusCode()}")
            return listOf(LlamaResponse.HttpError(resp.statusCode(), resp.body()))
        }

        val parsed = try {
            gson.fromJson(resp.body(), FimCompletionResponse::class.java)
        } catch (e: Exception) {
            log.warn("DeepSeek FIM multi parse failed: ${e.message}")
            return listOf(LlamaResponse.ProtocolError("解析失败: ${e.message}"))
        }

        val results = parsed?.choices
            ?.mapNotNull { it.text?.takeIf(String::isNotBlank) }
            ?.map { LlamaResponse.Ok(it) }
            .orEmpty()
        return if (results.isEmpty()) listOf(LlamaResponse.Empty) else results
    }

    /**
     * 探活:GET `{apiBaseUrl}/models`,带 auth header,200 即健康。
     * @return true 表示服务可达且 API key 有效。
     */
    suspend fun ping(apiKey: String, apiBaseUrl: String): Boolean {
        val url = apiBaseUrl.trimEnd('/') + "/models"
        val httpReq = try {
            HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(5))
                .header("Authorization", "Bearer $apiKey")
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
            resp.statusCode() == 200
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

    /** OpenAI completions 兼容的 FIM 请求体。 */
    data class FimCompletionRequest(
        val model: String,
        val prompt: String,
        val suffix: String,
        val max_tokens: Int,
        val temperature: Double,
        val stop: List<String>?,
        val stream: Boolean,
        /** 候选数量(Phase 2):>1 时 API 返回 n 个 choices,用于多候选生成。 */
        val n: Int = 1,
        /** 返回每个 token 的 logprobs(Phase 2):null=不返回。 */
        val logprobs: Int? = null
    )

    /** OpenAI completions 兼容的响应体。 */
    data class FimCompletionResponse(
        val choices: List<Choice>? = null
    ) {
        data class Choice(
            val text: String? = null,
            val logprobs: ChoiceLogprobs? = null
        )
        data class ChoiceLogprobs(
            val tokens: List<String>? = null,
            val token_logprobs: List<Double>? = null
        )
    }

    // endregion
}
