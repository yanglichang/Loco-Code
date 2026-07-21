package com.llmidea.completion.conn

/**
 * 把 [ConnectionStatus] 映射为状态栏文本与 tooltip(纯函数,便于单测)。
 */
object ConnectionStatusText {

    fun describe(st: ConnectionStatus): Pair<String, String> = when (st.state) {
        ConnectionState.UNKNOWN -> "Llama …" to "LLM 补全:尚未检测服务器,点击打开设置"
        ConnectionState.CONNECTING -> "Llama ⟳" to "LLM 补全:正在连接服务器"
        ConnectionState.READY -> "Llama ✓" to "LLM 补全:服务器就绪"
        ConnectionState.OFFLINE -> "Llama ✗" to "LLM 补全:无法连接服务器 — ${st.lastReason}${retrySuffix(st)}(点击重试)"
        ConnectionState.ERROR -> "Llama ⚠" to "LLM 补全:${st.lastReason}${retrySuffix(st)}(点击重试)"
    }

    private fun retrySuffix(st: ConnectionStatus): String =
        if (st.circuitOpen && st.circuitRetryAtMillis > 0) " — 熔断中,自动重试" else " — "
}
