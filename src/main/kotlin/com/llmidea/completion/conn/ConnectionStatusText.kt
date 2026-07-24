package com.llmidea.completion.conn

/**
 * 把 [ConnectionStatus] 映射为状态栏文本与 tooltip(纯函数,便于单测)。
 */
object ConnectionStatusText {

    fun describe(st: ConnectionStatus): Pair<String, String> = when (st.state) {
        ConnectionState.UNKNOWN -> "LLM …" to "代码补全:尚未检查服务,点击打开设置"
        ConnectionState.CONNECTING -> "LLM ⟳" to "代码补全:正在准备"
        ConnectionState.READY -> "LLM ✓" to "代码补全:可用"
        ConnectionState.OFFLINE -> "LLM ✗" to "代码补全:暂时不可用 — ${st.lastReason}${retrySuffix(st)}"
        ConnectionState.ERROR -> "LLM ⚠" to "代码补全:需要处理 — ${st.lastReason}${retrySuffix(st)}"
    }

    private fun retrySuffix(st: ConnectionStatus): String =
        if (st.circuitOpen && st.circuitRetryAtMillis > 0) " — 将自动重试" else ""
}
