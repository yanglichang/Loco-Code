package com.llmidea.completion.conn

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.llmidea.completion.completion.CompletionCallParams
import com.llmidea.completion.completion.LlamaClient
import com.llmidea.completion.completion.LlamaResponse
import com.llmidea.completion.config.CompletionSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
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
     * 探活:GET /health。更新状态与熔断。可在协程中调用,不阻塞 EDT。
     */
    suspend fun probe(): ConnectionStatus {
        publish(state = ConnectionState.CONNECTING)
        val ok = try {
            client.ping()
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
     */
    suspend fun requestCompletion(prompt: String, params: CompletionCallParams): CompletionOutcome {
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
        val resp: LlamaResponse
        val elapsed = measureTimeMillis {
            resp = try {
                client.complete(prompt, params)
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
     * 解除熔断并重置失败计数。配置变更、测试连接或手动重试时调用。
     */
    fun resetCircuit() {
        consecutiveFailures.set(0)
        circuitOpenUntil.set(0L)
        publish(ConnectionState.UNKNOWN, lastErrorCategory = null, lastReason = "")
    }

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
