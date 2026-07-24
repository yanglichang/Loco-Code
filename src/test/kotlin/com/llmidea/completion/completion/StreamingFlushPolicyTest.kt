package com.llmidea.completion.completion

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class StreamingFlushPolicyTest {

    @Test
    fun `first safe chunk is processed immediately`() {
        val policy = StreamingFlushPolicy(charThreshold = 8, intervalNanos = 30)
        assertTrue(policy.onChunk(1, nowNanos = 0))
        policy.markProcessed(nowNanos = 0, emittedToUi = true)
        assertFalse(policy.hasPending)
    }

    @Test
    fun `subsequent chunks wait for character threshold`() {
        val policy = StreamingFlushPolicy(charThreshold = 8, intervalNanos = 100)
        assertTrue(policy.onChunk(1, nowNanos = 0))
        policy.markProcessed(nowNanos = 0, emittedToUi = true)

        assertFalse(policy.onChunk(3, nowNanos = 10))
        assertTrue(policy.onChunk(5, nowNanos = 20))
    }

    @Test
    fun `timer flushes pending content`() {
        val policy = StreamingFlushPolicy(
            charThreshold = 100,
            intervalNanos = 30_000_000
        )
        assertTrue(policy.onChunk(1, nowNanos = 0))
        policy.markProcessed(nowNanos = 0, emittedToUi = true)

        assertFalse(policy.onChunk(2, nowNanos = 10_000_000))
        assertFalse(policy.shouldFlushOnTimer(nowNanos = 29_000_000))
        assertTrue(policy.shouldFlushOnTimer(nowNanos = 30_000_000))
        assertTrue(policy.millisUntilTimerFlush(nowNanos = 10_000_000) == 20L)
    }

    @Test
    fun `empty cleaned first chunk keeps immediate mode`() {
        val policy = StreamingFlushPolicy(charThreshold = 8, intervalNanos = 30)
        assertTrue(policy.onChunk(2, nowNanos = 0))
        policy.markProcessed(nowNanos = 0, emittedToUi = false)

        assertTrue(policy.onChunk(1, nowNanos = 1))
    }
}
