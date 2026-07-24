package com.llmidea.completion.completion

/**
 * 流式 ghost text 的刷新决策状态。
 *
 * 第一段安全内容立即处理；后续按字符数或时间阈值合并。该类不依赖协程和平台，
 * 便于用虚拟时间验证边界，实际定时接收由 Provider 负责。
 */
internal class StreamingFlushPolicy(
    private val charThreshold: Int = DEFAULT_CHAR_THRESHOLD,
    private val intervalNanos: Long = DEFAULT_INTERVAL_NANOS
) {
    private var hasUiEmission = false
    private var pendingChars = 0
    private var lastProcessedAtNanos = 0L

    init {
        require(charThreshold > 0)
        require(intervalNanos > 0)
    }

    val hasPending: Boolean
        get() = pendingChars > 0

    fun onChunk(charCount: Int, nowNanos: Long): Boolean {
        if (charCount <= 0) return false
        pendingChars += charCount
        if (!hasUiEmission) return true
        if (pendingChars >= charThreshold) return true
        return nowNanos - lastProcessedAtNanos >= intervalNanos
    }

    fun shouldFlushOnTimer(nowNanos: Long): Boolean =
        pendingChars > 0 &&
            hasUiEmission &&
            nowNanos - lastProcessedAtNanos >= intervalNanos

    fun millisUntilTimerFlush(nowNanos: Long): Long {
        if (pendingChars <= 0 || !hasUiEmission) return DEFAULT_INTERVAL_MILLIS
        val remainingNanos =
            (intervalNanos - (nowNanos - lastProcessedAtNanos)).coerceAtLeast(0L)
        return (remainingNanos + NANOS_PER_MILLISECOND - 1L) / NANOS_PER_MILLISECOND
    }

    /**
     * 一批已经完成清洗。只有真正 emit 到 UI 后才结束“首段立即处理”阶段。
     */
    fun markProcessed(nowNanos: Long, emittedToUi: Boolean) {
        pendingChars = 0
        lastProcessedAtNanos = nowNanos
        if (emittedToUi) hasUiEmission = true
    }

    companion object {
        const val DEFAULT_CHAR_THRESHOLD = 16
        const val DEFAULT_INTERVAL_MILLIS = 30L
        private const val NANOS_PER_MILLISECOND = 1_000_000L
        private const val DEFAULT_INTERVAL_NANOS =
            DEFAULT_INTERVAL_MILLIS * NANOS_PER_MILLISECOND
    }
}
