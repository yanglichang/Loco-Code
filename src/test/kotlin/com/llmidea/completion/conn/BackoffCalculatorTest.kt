package com.llmidea.completion.conn

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class BackoffCalculatorTest {

    @Test
    fun `below threshold does not open circuit`() {
        assertFalse(BackoffCalculator.shouldOpenCircuit(0))
        assertFalse(BackoffCalculator.shouldOpenCircuit(1))
        assertFalse(BackoffCalculator.shouldOpenCircuit(2))
    }

    @Test
    fun `at threshold opens circuit`() {
        assertTrue(BackoffCalculator.shouldOpenCircuit(3))
        assertTrue(BackoffCalculator.shouldOpenCircuit(5))
    }

    @Test
    fun `backoff zero below threshold`() {
        assertEquals(0L, BackoffCalculator.backoffSeconds(0))
        assertEquals(0L, BackoffCalculator.backoffSeconds(2))
    }

    @Test
    fun `backoff grows exponentially and caps`() {
        // threshold=3 -> 2^0 * 2 = 2s
        assertEquals(2L, BackoffCalculator.backoffSeconds(3))
        // n=4 -> 2 * 2 = 4s
        assertEquals(4L, BackoffCalculator.backoffSeconds(4))
        // n=5 -> 8s
        assertEquals(8L, BackoffCalculator.backoffSeconds(5))
        // 封顶 60s
        assertTrue(BackoffCalculator.backoffSeconds(20) <= 60L)
        assertEquals(60L, BackoffCalculator.backoffSeconds(30))
    }

    @Test
    fun `negative failures coerced`() {
        assertEquals(0L, BackoffCalculator.backoffSeconds(-5))
        assertFalse(BackoffCalculator.shouldOpenCircuit(-1))
    }
}
