package com.llmidea.completion.completion

import com.llmidea.completion.rag.CodeChunk
import com.llmidea.completion.rag.ScoredChunk
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ProjectContextFormatterTest {

    @Test
    fun `formats graph code within budget`() {
        val result = ProjectContextFormatter.formatGraphChunks(
            listOf(chunk("Inventory.kt", "Inventory.reserve", "fun reserve() = true")),
            maxChars = 100
        )

        assertTrue(result.contains("Inventory.reserve"))
        assertTrue(result.contains("fun reserve()"))
        assertTrue(result.length <= 100)
    }

    @Test
    fun `removes chunks already present in rag context`() {
        val result = ProjectContextFormatter.formatGraphChunks(
            listOf(chunk("Inventory.kt", "Inventory.reserve", "fun reserve() = true")),
            maxChars = 500,
            existingContext = "// from Inventory.kt (Inventory.reserve):\nfun reserve() = true"
        )

        assertEquals("", result)
    }

    @Test
    fun `tiny budget never emits partial title`() {
        val result = ProjectContextFormatter.formatGraphChunks(
            listOf(chunk("Inventory.kt", "Inventory.reserve", "fun reserve() = true")),
            maxChars = 5
        )

        assertFalse(result.isNotEmpty())
    }

    @Test
    fun `combined ranking deduplicates and boosts graph rag overlap`() {
        val overlap = chunk("Inventory.kt", "Inventory.reserve", "fun reserve() = true")
        val semanticOnly = chunk("Similar.kt", "Similar.reserve", "fun reserve() = false")

        val result = ProjectContextFormatter.formatRankedProjectChunks(
            ragChunks = listOf(
                ScoredChunk(semanticOnly, 0.95f),
                ScoredChunk(overlap, 0.4f)
            ),
            graphChunks = listOf(overlap),
            maxChars = 1000
        )

        assertEquals(1, Regex("""Inventory\.reserve""").findAll(result).count())
        assertTrue(result.indexOf("Inventory.reserve") < result.indexOf("Similar.reserve"))
        assertTrue(result.contains("[graph+rag]"))
    }

    @Test
    fun `equal scores use stable file ordering independent of retrieval order`() {
        val alpha = chunk("Alpha.kt", "Alpha.run", "fun run() = 1")
        val beta = chunk("Beta.kt", "Beta.run", "fun run() = 2")

        val first = ProjectContextFormatter.formatRankedProjectChunks(
            ragChunks = listOf(ScoredChunk(beta, 0.8f), ScoredChunk(alpha, 0.8f)),
            graphChunks = emptyList(),
            maxChars = 1000
        )
        val second = ProjectContextFormatter.formatRankedProjectChunks(
            ragChunks = listOf(ScoredChunk(alpha, 0.8f), ScoredChunk(beta, 0.8f)),
            graphChunks = emptyList(),
            maxChars = 1000
        )

        assertEquals(first, second)
        assertTrue(first.indexOf("Alpha.run") < first.indexOf("Beta.run"))
    }

    private fun chunk(file: String, symbol: String, code: String) = CodeChunk(
        filePath = file,
        symbol = symbol,
        summary = null,
        code = code,
        lineStart = 0,
        lineEnd = 1,
        language = "kotlin"
    )
}
