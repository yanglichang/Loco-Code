package com.llmidea.completion.conn

import com.llmidea.completion.completion.LlamaResponse
import kotlin.math.min
import kotlin.math.pow

/**
 * 连接状态机。路线图第二阶段:connecting / ready / offline / error。
 * [UNKNOWN] 为服务初始未知状态,首次探活或请求后转入其它状态。
 */
enum class ConnectionState { UNKNOWN, CONNECTING, READY, OFFLINE, ERROR }

/**
 * 失败类别,用于区分"服务器不可用"的具体原因,驱动退避与用户提示。
 */
enum class ErrorCategory { OFFLINE, TIMEOUT, HTTP_4XX, HTTP_429, HTTP_5XX, PROTOCOL_ERROR }

/**
 * 连接状态的完整快照,供状态栏 widget 与 UI 订阅。
 */
data class ConnectionStatus(
    val state: ConnectionState,
    val lastErrorCategory: ErrorCategory? = null,
    val lastReason: String = "",
    val circuitOpen: Boolean = false,
    /** 熔断冷却到期时间(epoch ms);0 表示未熔断。 */
    val circuitRetryAtMillis: Long = 0L
)

/**
 * 把 [LlamaResponse] 映射为失败类别;成功/空结果返回 null。
 */
object ErrorClassifier {
    fun categoryOf(resp: LlamaResponse): ErrorCategory? = when (resp) {
        is LlamaResponse.Ok, LlamaResponse.Empty -> null
        is LlamaResponse.ConnectError -> {
            // 超时与连不上都归 OFFLINE 类别;消息里区分 timeout/connect
            if (resp.message.contains("timeout", ignoreCase = true)) ErrorCategory.TIMEOUT
            else ErrorCategory.OFFLINE
        }
        is LlamaResponse.HttpError -> when (resp.code) {
            429 -> ErrorCategory.HTTP_429
            in 400..499 -> ErrorCategory.HTTP_4XX
            in 500..599 -> ErrorCategory.HTTP_5XX
            else -> ErrorCategory.PROTOCOL_ERROR
        }
        is LlamaResponse.ProtocolError -> ErrorCategory.PROTOCOL_ERROR
    }
}

/**
 * 失败退避计算器(纯函数,便于单测)。
 *
 * 连续失败次数从 1 起算:第 n 次失败后熔断时长 = base * 2^(n-1),封顶 [maxSeconds]。
 * 失败计数达到 [threshold] 后开始熔断;低于阈值时不熔断(快速重试)。
 */
object BackoffCalculator {
    private const val THRESHOLD = 3
    private const val BASE_SECONDS = 2.0
    private const val MAX_SECONDS = 60.0

    /** 连续失败次数 >= 阈值时是否进入熔断。 */
    fun shouldOpenCircuit(consecutiveFailures: Int): Boolean = consecutiveFailures >= THRESHOLD

    /** 给定连续失败次数(从 1 起),计算熔断冷却秒数。 */
    fun backoffSeconds(consecutiveFailures: Int): Long {
        val n = consecutiveFailures.coerceAtLeast(0)
        if (n < THRESHOLD) return 0L
        val exp = (n - THRESHOLD + 1).toDouble()
        val secs = BASE_SECONDS * 2.0.pow(exp - 1)
        return min(secs, MAX_SECONDS).toLong().coerceAtLeast(1L)
    }
}
