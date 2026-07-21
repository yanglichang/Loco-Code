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
}
