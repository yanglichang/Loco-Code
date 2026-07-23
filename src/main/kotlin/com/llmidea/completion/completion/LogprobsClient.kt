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
 * 主模型 logprobs 评分客户端(Phase 2)。
 *
 * 对每个候选补全,用主模型(prefix+candidate+suffix)做一次 `n_predict=0` + `n_probs=1`
 * 的请求,获取候选 token 序列的概率,计算均分作为评分依据。
 *
 * 与 [LlamaClient] 共享 [LlamaClient.CompletionRequest] / [LlamaClient.CompletionResponse]
 * 数据结构和 [LlamaResponse] 返回类型,但走独立的评分路径:
 *  - `n_predict=0`:不生成新 token,只评估已有 token 的概率
 *  - `n_probs=1`:每个位置返回概率最高的 1 个候选 token
 *
 * 评分结果交给 [Ranker] 排序。
 *
 * @param httpClient 可注入的 HTTP 客户端,便于测试替换;默认带 3s 连接超时。
 */
class LogprobsClient(
    private val httpClient: HttpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(3))
        .build()
) {

    private val log = logger<LogprobsClient>()
    private val gson = Gson()

    /**
     * 对候选文本评分:把 prefix+candidate+suffix 送主模型,
     * 请求 `n_predict=0` + `n_probs=1`,取候选 token 区间的均分 log-prob。
     *
     * 简化定位策略:llama.cpp 的 `completion_probabilities` 按 prompt 中每个 token 位置返回,
     * 候选 token 位于序列尾部(最后 N 个位置,N ≈ candidate 字符数 / 4)。
     * 取尾部对应数量的概率条目计算均分。
     *
     * @param prefix    光标前文本
     * @param candidate 候选补全文本
     * @param suffix    光标后文本
     * @param serverUrl 主模型 server URL
     * @return 对数域均分,越高越好;失败返回 [Double.NEGATIVE_INFINITY]
     */
    suspend fun score(
        prefix: String,
        candidate: String,
        suffix: String,
        serverUrl: String
    ): Double {
        if (candidate.isBlank()) return Double.NEGATIVE_INFINITY

        val url = serverUrl.trimEnd('/') + "/completion"
        val fullPrompt = buildString(prefix.length + suffix.length + candidate.length + 48) {
            append("<|fim_prefix|>")
            append(prefix)
            append("<|fim_suffix|>")
            append(suffix)
            append("<|fim_middle|>")
            append(candidate)
        }

        val req = LlamaClient.CompletionRequest(
            prompt = fullPrompt,
            n_predict = 0,
            temperature = 1.0,
            samplers = listOf("top_k", "top_p", "temperature"),
            top_k = 40,
            stream = false,
            stop = emptyList(),
            cache_prompt = false,
            seed = null,
            n_probs = 1
        )
        val body = gson.toJson(req)

        val httpReq = try {
            HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build()
        } catch (e: Exception) {
            log.warn("logprobs build request failed: ${e.message}")
            return Double.NEGATIVE_INFINITY
        }

        val future: CompletableFuture<HttpResponse<String>> = try {
            httpClient.sendAsync(httpReq, HttpResponse.BodyHandlers.ofString())
        } catch (e: Exception) {
            log.warn("logprobs send failed: ${e.message}")
            return Double.NEGATIVE_INFINITY
        }

        val resp = try {
            awaitCancellable(future)
        } catch (e: kotlinx.coroutines.CancellationException) {
            future.cancel(true)
            throw e
        } catch (e: HttpTimeoutException) {
            log.warn("logprobs timeout: ${e.message}")
            return Double.NEGATIVE_INFINITY
        } catch (e: Exception) {
            log.warn("logprobs request failed: ${e.message}")
            return Double.NEGATIVE_INFINITY
        }

        if (resp.statusCode() != 200) {
            log.warn("logprobs HTTP ${resp.statusCode()}")
            return Double.NEGATIVE_INFINITY
        }

        val parsed = try {
            gson.fromJson(resp.body(), LlamaClient.CompletionResponse::class.java)
        } catch (e: Exception) {
            log.warn("logprobs parse failed: ${e.message}")
            return Double.NEGATIVE_INFINITY
        }

        return extractScore(parsed, candidate)
    }

    /**
     * 纯函数:从 llama.cpp 响应中提取候选 token 区间的均分 log-prob。
     *
     * `completion_probabilities` 列表按 prompt 中每个 token 位置排列,
     * 候选 token 位于序列尾部。每个位置是 `List<TokenProb>`,取第一个(概率最高)。
     *
     * 定位策略:用 4 字符/token 近似计算候选 token 数,从概率列表尾部取相应数量。
     *
     * @param response llama.cpp /completion 响应
     * @param candidate 候选文本
     * @return 对数域均分;无法提取时返回 [Double.NEGATIVE_INFINITY]
     */
    internal fun extractScore(
        response: LlamaClient.CompletionResponse,
        candidate: String
    ): Double {
        val probs = response.completion_probabilities ?: return Double.NEGATIVE_INFINITY
        if (probs.isEmpty()) return Double.NEGATIVE_INFINITY

        // 近似候选 token 数:4 字符/token,至少 1 个
        val candidateTokenCount = maxOf(1, candidate.length / 4)
        // 从尾部取候选区间(token 序列最后生成的是候选部分)
        val candidateProbs = probs.takeLast(candidateTokenCount)
        if (candidateProbs.isEmpty()) return Double.NEGATIVE_INFINITY

        // 每个位置取概率最高的 token(列表第一个),提取其线性概率
        val linearProbs = candidateProbs.mapNotNull { positionList ->
            positionList.firstOrNull()?.prob?.takeIf { it > 0.0 }
        }
        if (linearProbs.isEmpty()) return Double.NEGATIVE_INFINITY

        return Ranker.computeScoreFromProbs(linearProbs)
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
}
