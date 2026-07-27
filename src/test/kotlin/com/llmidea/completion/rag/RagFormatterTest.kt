package com.llmidea.completion.rag

import com.llmidea.completion.ast.SourceRange
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class RagFormatterTest {

    private fun chunk(
        file: String,
        code: String,
        symbol: String? = null,
        lineStart: Int = 0,
        lineEnd: Int = 0
    ): ScoredChunk {
        return ScoredChunk(
            CodeChunk(
                filePath = file,
                symbol = symbol,
                summary = null,
                code = code,
                lineStart = lineStart,
                lineEnd = lineEnd,
                language = "kotlin"
            ),
            score = 0.85f
        )
    }

    @Test
    fun `format empty chunks returns empty`() {
        val result = RagFormatter.format(emptyList(), 1000)
        assertEquals("", result)
    }

    @Test
    fun `format zero maxChars returns empty`() {
        val result = RagFormatter.format(listOf(chunk("A.kt", "val x = 1")), 0)
        assertEquals("", result)
    }

    @Test
    fun `format tiny maxChars returns empty`() {
        assertEquals("", RagFormatter.format(listOf(chunk("A.kt", "val x = 1")), 1))
    }

    @Test
    fun `format single chunk includes file and symbol`() {
        val chunks = listOf(chunk("Player.kt", "fun attack() {}", "Player.attack"))
        val result = RagFormatter.format(chunks, 1000)
        assertTrue(result.contains("// related code:"))
        assertTrue(result.contains("Player.kt"))
        assertTrue(result.contains("Player.attack"))
        assertTrue(result.contains("fun attack() {}"))
        assertTrue(result.contains("// end"))
    }

    @Test
    fun `format multiple chunks respects maxChars`() {
        val chunks = listOf(
            chunk("A.kt", "val a = 1"),
            chunk("B.kt", "val b = 2"),
            chunk("C.kt", "val c = 3")
        )
        // Very small budget: only first chunk or partial fits
        val result = RagFormatter.format(chunks, 60)
        assertTrue(result.length <= 60)
    }

    @Test
    fun `format includes score`() {
        val chunks = listOf(chunk("A.kt", "val a = 1"))
        val result = RagFormatter.format(chunks, 1000)
        assertTrue(result.contains("score="))
    }

    @Test
    fun `format null symbol omits parenthetical`() {
        val chunks = listOf(chunk("A.kt", "val a = 1", symbol = null))
        val result = RagFormatter.format(chunks, 1000)
        assertTrue(result.contains("A.kt"))
        // No "(symbol)" part
        assertTrue(!result.contains("(null)"))
    }
}
