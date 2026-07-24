package com.llmidea.completion.conn

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ConnectionStatusTextTest {

    @Test
    fun `ready shows check`() {
        val (text, _) = ConnectionStatusText.describe(ConnectionStatus(ConnectionState.READY))
        assertEquals("LLM ✓", text)
    }

    @Test
    fun `connecting shows spinner`() {
        val (text, _) = ConnectionStatusText.describe(ConnectionStatus(ConnectionState.CONNECTING))
        assertEquals("LLM ⟳", text)
    }

    @Test
    fun `offline shows cross and reason`() {
        val st = ConnectionStatus(ConnectionState.OFFLINE, lastErrorCategory = ErrorCategory.OFFLINE, lastReason = "connect refused")
        val (text, tip) = ConnectionStatusText.describe(st)
        assertEquals("LLM ✗", text)
        assertTrue(tip.contains("connect refused"))
    }

    @Test
    fun `circuit open shows automatic retry`() {
        val st = ConnectionStatus(
            ConnectionState.OFFLINE,
            lastErrorCategory = ErrorCategory.OFFLINE,
            lastReason = "no server",
            circuitOpen = true,
            circuitRetryAtMillis = System.currentTimeMillis() + 10_000
        )
        val (_, tip) = ConnectionStatusText.describe(st)
        assertTrue(tip.contains("将自动重试"))
    }

    @Test
    fun `error state shows warning`() {
        val (text, _) = ConnectionStatusText.describe(
            ConnectionStatus(ConnectionState.ERROR, lastReason = "协议错误")
        )
        assertEquals("LLM ⚠", text)
    }
}
