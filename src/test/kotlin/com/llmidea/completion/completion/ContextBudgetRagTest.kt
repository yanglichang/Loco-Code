package com.llmidea.completion.completion

import kotlin.test.Test
import kotlin.test.assertEquals

// ===== Phase 1:allocateWithRagAndCrossFile =====

class ContextBudgetRagTest {

    @Test
    fun `zero budget returns all zeros`() {
        val r = ContextBudget.allocateWithRagAndCrossFile(100, 100, 100, 100, 0)
        assertEquals(BudgetAllocation(0, 0, 0, 0), r)
    }

    @Test
    fun `rag first then crossFile then prefix then suffix`() {
        // budget=10000, ragWant=2000, crossWant=1000, prefixWant=6000, suffixWant=2000
        val r = ContextBudget.allocateWithRagAndCrossFile(2000, 1000, 6000, 2000, 10000)
        assertEquals(2000, r.rag)
        assertEquals(1000, r.crossFile)
        assertEquals(6000, r.prefix)
        assertEquals(1000, r.suffix) // 10000-2000-1000-6000=1000
    }

    @Test
    fun `rag exceeds budget leaves nothing for others`() {
        val r = ContextBudget.allocateWithRagAndCrossFile(5000, 1000, 6000, 2000, 3000)
        assertEquals(3000, r.rag)
        assertEquals(0, r.crossFile)
        assertEquals(0, r.prefix)
        assertEquals(0, r.suffix)
    }

    @Test
    fun `rag zero falls back to crossFile then prefix suffix`() {
        val r = ContextBudget.allocateWithRagAndCrossFile(0, 1000, 6000, 2000, 8000)
        assertEquals(0, r.rag)
        assertEquals(1000, r.crossFile)
        assertEquals(6000, r.prefix)
        assertEquals(1000, r.suffix)
    }

    @Test
    fun `sum never exceeds budget`() {
        val r = ContextBudget.allocateWithRagAndCrossFile(500, 500, 500, 500, 1000)
        assertEquals(500, r.rag)
        assertEquals(500, r.crossFile)
        assertEquals(0, r.prefix)
        assertEquals(0, r.suffix)
        assert(r.rag + r.crossFile + r.prefix + r.suffix <= 1000)
    }

    @Test
    fun `disabled optional contexts reserve no budget`() {
        val r = ContextBudget.allocateWithOptionalContexts(
            ragWant = 0,
            graphWant = 0,
            crossFileWant = 1000,
            prefixWant = 6000,
            suffixWant = 2000,
            budget = 8000
        )
        assertEquals(OptionalContextBudgetAllocation(0, 0, 1000, 6000, 1000), r)
    }

    @Test
    fun `graph only receives its own budget`() {
        val r = ContextBudget.allocateWithOptionalContexts(0, 1000, 0, 6000, 2000, 8000)
        assertEquals(OptionalContextBudgetAllocation(0, 1000, 0, 6000, 1000), r)
    }

    @Test
    fun `rag and graph are charged separately`() {
        val r = ContextBudget.allocateWithOptionalContexts(2000, 1000, 500, 6000, 2000, 9000)
        assertEquals(9000, r.rag + r.graph + r.crossFile + r.prefix + r.suffix)
        assertEquals(1000, r.graph)
    }
}
