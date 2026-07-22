package com.llmidea.completion.completion

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class ContextBudgetTest {

    @Test
    fun `total budget subtracts reserve`() {
        assertEquals(7000, ContextBudget.totalBudget(8000, 1000))
    }

    @Test
    fun `total budget clamps to zero when reserve exceeds`() {
        assertEquals(0, ContextBudget.totalBudget(500, 1000))
    }

    @Test
    fun `zero reserve returns full context`() {
        assertEquals(8000, ContextBudget.totalBudget(8000, 0))
    }

    @Test
    fun `negative rejected`() {
        assertFailsWith<IllegalArgumentException> { ContextBudget.totalBudget(-1, 0) }
        assertFailsWith<IllegalArgumentException> { ContextBudget.totalBudget(0, -1) }
    }

    @Test
    fun `allocate prefix first then suffix from remainder`() {
        val (p, s) = ContextBudget.allocate(6000, 2000, 7000)
        assertEquals(6000, p)
        assertEquals(1000, s)
    }

    @Test
    fun `allocate prefix clamped to budget`() {
        val (p, s) = ContextBudget.allocate(6000, 2000, 5000)
        assertEquals(5000, p)
        assertEquals(0, s)
    }

    @Test
    fun `allocate zero budget yields zeros`() {
        val (p, s) = ContextBudget.allocate(100, 100, 0)
        assertEquals(0, p)
        assertEquals(0, s)
    }

    // ===== 第四阶段:allocateWithCrossFile =====

    @Test
    fun `allocateWithCrossFile crossFile first then prefix then suffix`() {
        val (cf, p, s) = ContextBudget.allocateWithCrossFile(2000, 6000, 2000, 9000)
        assertEquals(2000, cf)
        assertEquals(6000, p)
        assertEquals(1000, s)
    }

    @Test
    fun `allocateWithCrossFile crossFile clamped to budget`() {
        val (cf, p, s) = ContextBudget.allocateWithCrossFile(10000, 6000, 2000, 5000)
        assertEquals(5000, cf)
        assertEquals(0, p)
        assertEquals(0, s)
    }

    @Test
    fun `allocateWithCrossFile prefix clamped to remainder`() {
        val (cf, p, s) = ContextBudget.allocateWithCrossFile(2000, 6000, 2000, 7000)
        assertEquals(2000, cf)
        assertEquals(5000, p)
        assertEquals(0, s)
    }

    @Test
    fun `allocateWithCrossFile zero budget yields zeros`() {
        val (cf, p, s) = ContextBudget.allocateWithCrossFile(100, 100, 100, 0)
        assertEquals(0, cf)
        assertEquals(0, p)
        assertEquals(0, s)
    }

    @Test
    fun `allocateWithCrossFile zero crossFile falls back to prefix first`() {
        val (cf, p, s) = ContextBudget.allocateWithCrossFile(0, 6000, 2000, 7000)
        assertEquals(0, cf)
        assertEquals(6000, p)
        assertEquals(1000, s)
    }

    @Test
    fun `allocateWithCrossFile negative rejected`() {
        assertFailsWith<IllegalArgumentException> {
            ContextBudget.allocateWithCrossFile(-1, 100, 100, 100)
        }
        assertFailsWith<IllegalArgumentException> {
            ContextBudget.allocateWithCrossFile(100, -1, 100, 100)
        }
        assertFailsWith<IllegalArgumentException> {
            ContextBudget.allocateWithCrossFile(100, 100, 100, -1)
        }
    }
}
