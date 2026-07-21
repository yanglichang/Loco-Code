package com.llmidea.completion.conn

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ConnectionStateTransitionTest {

    private val now = 1_000_000L

    @Test
    fun `onSuccess yields READY with no error`() {
        val s = ConnectionStateTransition.onSuccess()
        assertEquals(ConnectionState.READY, s.state)
        assertNull(s.lastErrorCategory)
        assertEquals("", s.lastReason)
        assertFalse(s.circuitOpen)
        assertEquals(0L, s.circuitRetryAtMillis)
    }

    @Test
    fun `first few failures do not open circuit`() {
        repeat(2) { i ->
            val n = i + 1
            val r = ConnectionStateTransition.onFailure(n, ErrorCategory.OFFLINE, "nope", now)
            assertFalse(r.status.circuitOpen, "n=$n 不应熔断")
            assertEquals(0L, r.circuitOpenUntilMillis)
            assertEquals(ConnectionState.OFFLINE, r.status.state)
        }
    }

    @Test
    fun `third failure opens circuit with backoff`() {
        val r = ConnectionStateTransition.onFailure(3, ErrorCategory.OFFLINE, "down", now)
        assertTrue(r.status.circuitOpen)
        assertEquals(now + 2_000L, r.circuitOpenUntilMillis)
        assertEquals(ConnectionState.OFFLINE, r.status.state)
        assertEquals(ErrorCategory.OFFLINE, r.status.lastErrorCategory)
    }

    @Test
    fun `circuit backoff grows with failures`() {
        val r3 = ConnectionStateTransition.onFailure(3, ErrorCategory.OFFLINE, "", now)
        val r4 = ConnectionStateTransition.onFailure(4, ErrorCategory.OFFLINE, "", now)
        val r5 = ConnectionStateTransition.onFailure(5, ErrorCategory.OFFLINE, "", now)
        assertTrue(r4.circuitOpenUntilMillis > r3.circuitOpenUntilMillis)
        assertTrue(r5.circuitOpenUntilMillis > r4.circuitOpenUntilMillis)
    }

    @Test
    fun `non-offline category maps to ERROR state`() {
        val r = ConnectionStateTransition.onFailure(3, ErrorCategory.PROTOCOL_ERROR, "parse", now)
        assertEquals(ConnectionState.ERROR, r.status.state)
    }

    @Test
    fun `timeout maps to OFFLINE state`() {
        val r = ConnectionStateTransition.onFailure(3, ErrorCategory.TIMEOUT, "slow", now)
        assertEquals(ConnectionState.OFFLINE, r.status.state)
    }

    @Test
    fun `http 5xx maps to ERROR state`() {
        val r = ConnectionStateTransition.onFailure(3, ErrorCategory.HTTP_5XX, "500", now)
        assertEquals(ConnectionState.ERROR, r.status.state)
    }
}
