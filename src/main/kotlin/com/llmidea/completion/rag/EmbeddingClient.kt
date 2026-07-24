package com.llmidea.completion.rag

import com.google.gson.Gson
import com.google.gson.JsonParser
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
 * llama.cpp `/embedding` 端点客户端(Phase 1:RAG 代码索引)。
 *
 * 复用本地 llama.cpp server,POST `{serverUrl}/embedding` 生成文本向量。
 * 请求体:`{"content":"...","embd_normalize":2}`(L2 归一化)。
 * 响应体:`[{"index":0,"embedding":[[0.01,-0.02,...]]}]`(归一化浮点向量)。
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

        val embedding = try {
            parseEmbeddingResponse(resp.body())
        } catch (e: Exception) {
            val reason = e.message ?: "unknown response shape"
            log.warn("embedding.parse outcome=protocol_error reason=$reason")
            return EmbeddingResponse.ProtocolError("解析失败:$reason")
        }
        log.debug("embedding.parse outcome=success dimension=${embedding.size}")
        return EmbeddingResponse.Ok(embedding)
    }

    /**
     * 便捷入口:始终指向专用 embedding server。
     * 索引和查询必须使用同一个向量模型,不能在服务离线时偷偷回退到代码补全模型。
     */
    suspend fun embed(text: String): EmbeddingResponse {
        return embed(text, EmbeddingServerRunner.instance.serverUrl())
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

    // endregion

    companion object {
        /**
         * 严格解析当前 llama.cpp embedding 协议：
         * `[{"index":0,"embedding":[[float, ...]]}]`。
         *
         * 不兼容历史对象/一维数组格式。runner 复用已有端口前也调用这里，
         * 避免把普通补全 server 误认为 embedding server。
         */
        internal fun parseEmbeddingResponse(body: String): FloatArray {
            val root = try {
                JsonParser.parseString(body)
            } catch (_: Exception) {
                throw IllegalArgumentException("invalid_json")
            }
            require(root.isJsonArray) { "top_level_not_array" }
            val results = root.asJsonArray
            require(results.size() > 0) { "empty_result_array" }

            val indexedResult = results.firstOrNull { element ->
                if (!element.isJsonObject) return@firstOrNull false
                val index = element.asJsonObject.get("index") ?: return@firstOrNull false
                index.isJsonPrimitive && index.asJsonPrimitive.isNumber && index.asInt == 0
            } ?: throw IllegalArgumentException("missing_index_0")

            val embeddingElement = indexedResult.asJsonObject.get("embedding")
                ?: throw IllegalArgumentException("missing_embedding")
            require(embeddingElement.isJsonArray) { "embedding_not_array" }
            val embeddings = embeddingElement.asJsonArray
            require(embeddings.size() > 0) { "empty_embedding_array" }

            val vectorElement = embeddings[0]
            require(vectorElement.isJsonArray) { "embedding_vector_not_array" }
            val values = vectorElement.asJsonArray
            require(values.size() > 0) { "empty_embedding_vector" }

            return FloatArray(values.size()) { index ->
                val value = values[index]
                require(value.isJsonPrimitive && value.asJsonPrimitive.isNumber) {
                    "embedding_value_not_number_at_$index"
                }
                val number = value.asDouble
                require(number.isFinite()) { "embedding_value_not_finite_at_$index" }
                val floatValue = number.toFloat()
                require(floatValue.isFinite()) { "embedding_value_out_of_float_range_at_$index" }
                floatValue
            }
        }
    }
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
