package com.llmidea.completion.completion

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
    suspend fun complete(fimPrompt: String, params: CompletionCallParams): LlamaResponse {
        val url = params.serverUrl.trimEnd('/') + "/completion"

        val req = CompletionRequest(
            prompt = fimPrompt,
            n_predict = params.nPredict,
            temperature = params.temperature,
            samplers = listOf("top_k"),
            top_k = 1,
            stream = false,
            stop = listOf("\n\n")  // FIM 单行/单块补全,双换行停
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
            throw e
        } catch (e: HttpTimeoutException) {
            return LlamaResponse.ConnectError("timeout: ${e.message}")
        } catch (e: java.net.ConnectException) {
            return LlamaResponse.ConnectError("connect: ${e.message}")
        } catch (e: Exception) {
            log.warn("llama /completion failed: ${e.message}")
            return LlamaResponse.ConnectError(e.message ?: "request failed")
        }

        if (resp.statusCode() != 200) {
            log.warn("llama /completion HTTP ${resp.statusCode()}: ${resp.body().take(200)}")
            return LlamaResponse.HttpError(resp.statusCode(), resp.body())
        }

        val parsed = try {
            gson.fromJson(resp.body(), CompletionResponse::class.java)
        } catch (e: Exception) {
            log.warn("llama /completion parse failed: ${e.message}")
            return LlamaResponse.ProtocolError("解析失败: ${e.message}")
        }
        val content = parsed?.content
        return if (content.isNullOrBlank()) LlamaResponse.Empty else LlamaResponse.Ok(content)
    }

    /**
     * 探活:GET /health。true 表示服务器可达且健康。
     */
    suspend fun ping(): Boolean {
        val settings = CompletionSettings.instance
        val url = settings.serverUrl.trimEnd('/') + "/health"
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
        val stream: Boolean,
        val stop: List<String>
    )

    data class CompletionResponse(
        val content: String? = null,
        val tokens_predicted: Int = 0,
        val tokens_evaluated: Int = 0
    )

    // endregion
}

/** 一次 /completion 调用所需的可注入参数。 */
data class CompletionCallParams(
    val serverUrl: String,
    val nPredict: Int,
    val temperature: Double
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
    data class Ok(val content: String) : LlamaResponse
    object Empty : LlamaResponse
    data class HttpError(val code: Int, val body: String) : LlamaResponse
    data class ProtocolError(val message: String) : LlamaResponse
    data class ConnectError(val message: String) : LlamaResponse
}
