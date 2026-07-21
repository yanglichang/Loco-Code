package com.llmidea.completion.conn

/**
 * 连接状态机的纯函数转换(不依赖平台,便于单测)。
 *
 * 输入当前连续失败次数与失败类别,输出:
 *  - 新的 [ConnectionStatus];
 *  - 熔断到期时间(epoch ms,0 表示未熔断)。
 *
 * 服务侧用原子计数器持有失败次数,调用本函数后再写回状态流与熔断时间。
 */
object ConnectionStateTransition {

    /** 成功后状态:READY,清空错误与熔断。 */
    fun onSuccess(): ConnectionStatus =
        ConnectionStatus(ConnectionState.READY, lastErrorCategory = null, lastReason = "")

    /**
     * 失败后状态。
     *
     * @param consecutiveFailures 本次失败"后"的累计失败次数(从 1 起)
     * @param category 失败类别
     * @param reason 失败原因摘要
     * @param nowMillis 当前 epoch 毫秒
     */
    fun onFailure(
        consecutiveFailures: Int,
        category: ErrorCategory,
        reason: String,
        nowMillis: Long
    ): FailureResult {
        val open = BackoffCalculator.shouldOpenCircuit(consecutiveFailures)
        val cooldownMs = if (open) BackoffCalculator.backoffSeconds(consecutiveFailures) * 1000L else 0L
        val retryAt = if (open) nowMillis + cooldownMs else 0L
        val state = when (category) {
            ErrorCategory.OFFLINE, ErrorCategory.TIMEOUT -> ConnectionState.OFFLINE
            else -> ConnectionState.ERROR
        }
        return FailureResult(
            status = ConnectionStatus(
                state = state,
                lastErrorCategory = category,
                lastReason = reason,
                circuitOpen = open,
                circuitRetryAtMillis = retryAt
            ),
            circuitOpenUntilMillis = retryAt
        )
    }

    data class FailureResult(
        val status: ConnectionStatus,
        val circuitOpenUntilMillis: Long
    )
}
