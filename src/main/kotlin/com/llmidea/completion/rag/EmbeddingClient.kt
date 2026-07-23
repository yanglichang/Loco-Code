package com.llmidea.completion.rag

import com.google.gson.Gson
import com.intellij.openapi.diagnostic.logger
import com.llmidea.completion.config.CompletionSettings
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
 * llama.cpp `/embedding` 端点客户端(Phase 1:RAG 代码索引)。
 *
 * 复用本地 llama.cpp server,POST `{serverUrl}/embedding` 生成文本向量。
 * 请求体:`{"content":"...","embd_normalize":2}`(L2 归一化)。
 * 响应体:`{"embedding":[0.01,-0.02,...]}`(归一化浮点向量)。
 *
 * 实现模式与 [com.llmidea.completion.completion.LlamaClient] 一致:
 *  - `HttpClient.sendAsync` + `suspendCancellableCoroutine` 桥接可取消协程;
 *  - 协程取消时同步 cancel Future;
 *  - 返回区分性 [EmbeddingResponse](Ok/Empty/HttpError/ProtocolError/ConnectError)。
 *
 * @param httpClient 可注入的 HTTP 客户端,便于测试替换;默认带 3s 连接超时。
 */
class EmbeddingClient(
    private val httpClient: HttpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(3))
        .build()
) {

    private val log = logger<EmbeddingClient>()
    private val gson = Gson()

    /**
     * 生成文本的 embedding 向量。
     *
     * @param text      要 embedding 的文本(代码片段)
     * @param serverUrl llama.cpp server 地址(如 `http://127.0.0.1:8080`)
     * @return [EmbeddingResponse];成功时 [EmbeddingResponse.Ok] 含归一化 [FloatArray]
     */
    suspend fun embed(text: String, serverUrl: String): EmbeddingResponse {
        val url = serverUrl.trimEnd('/') + "/embedding"

        val req = EmbeddingRequest(content = text, embd_normalize = 2)
        val body = gson.toJson(req)

        val httpReq = try {
            HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(15))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build()
        } catch (e: Exception) {
            log.warn("embedding build request failed: ${e.message}")
            return EmbeddingResponse.ProtocolError("非法请求: ${e.message}")
        }

        val future: CompletableFuture<HttpResponse<String>> = try {
            httpClient.sendAsync(httpReq, HttpResponse.BodyHandlers.ofString())
        } catch (e: Exception) {
            log.warn("embedding send failed: ${e.message}")
            return EmbeddingResponse.ConnectError(e.message ?: "send failed")
        }

        val resp = try {
            awaitCancellable(future)
        } catch (e: kotlinx.coroutines.CancellationException) {
            future.cancel(true)
            throw e
        } catch (e: HttpTimeoutException) {
            return EmbeddingResponse.ConnectError("timeout: ${e.message}")
        } catch (e: java.net.ConnectException) {
            return EmbeddingResponse.ConnectError("connect: ${e.message}")
        } catch (e: Exception) {
            log.warn("embedding failed: ${e.message}")
            return EmbeddingResponse.ConnectError(e.message ?: "request failed")
        }

        if (resp.statusCode() != 200) {
            log.warn("embedding HTTP ${resp.statusCode()}")
            return EmbeddingResponse.HttpError(resp.statusCode(), resp.body())
        }

        val parsed = try {
            gson.fromJson(resp.body(), EmbeddingResponseBody::class.java)
        } catch (e: Exception) {
            log.warn("embedding parse failed: ${e.message}")
            return EmbeddingResponse.ProtocolError("解析失败: ${e.message}")
        }
        val embedding = parsed?.embedding
        return if (embedding == null || embedding.isEmpty()) {
            EmbeddingResponse.Empty
        } else {
            EmbeddingResponse.Ok(embedding)
        }
    }

    /**
     * 便捷入口:指向插件自动管理的 embedding server。
     * 优先用 [EmbeddingServerRunner.serverUrl];若 embedding server 未运行,
     * 回退到补全 server 地址(用户可能把 embedding 模型加载在同一个 server 上)。
     */
    suspend fun embed(text: String): EmbeddingResponse {
        val runner = EmbeddingServerRunner.instance
        val serverUrl = if (runner.isRunning()) {
            runner.serverUrl()
        } else {
            // 回退到补全 server(用户可能在同一个 llama-server 上加载了 embedding 模型)
            CompletionSettings.instance.serverUrl
        }
        return embed(text, serverUrl)
    }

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

    data class EmbeddingRequest(
        val content: String,
        val embd_normalize: Int
    )

    // 注意:Gson 反序列化时,字段名必须与 JSON 一致。
    // llama.cpp /embedding 返回 {"embedding": [float, ...]}
    data class EmbeddingResponseBody(
        val embedding: FloatArray? = null
    )

    // endregion
}

/**
 * Embedding 调用的区分性结果(与 [com.llmidea.completion.completion.LlamaResponse] 同构)。
 */
sealed interface EmbeddingResponse {
    /** 成功,含归一化向量。 */
    data class Ok(val embedding: FloatArray) : EmbeddingResponse
    /** 服务可达但返回空向量。 */
    object Empty : EmbeddingResponse
    /** HTTP 非 200。 */
    data class HttpError(val code: Int, val body: String) : EmbeddingResponse
    /** 响应体损坏/JSON 解析失败。 */
    data class ProtocolError(val message: String) : EmbeddingResponse
    /** 连不上或超时。 */
    data class ConnectError(val message: String) : EmbeddingResponse
}
