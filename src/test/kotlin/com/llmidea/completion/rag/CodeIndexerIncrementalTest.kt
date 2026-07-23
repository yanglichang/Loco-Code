package com.llmidea.completion.rag

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CodeIndexerIncrementalTest {

    @Test
    fun `unchanged file metadata skips source read`() {
        val state = IndexedFileState(
            filePath = "src/Sample.kt",
            fileSize = 100,
            modifiedAt = 200,
            contentHash = "hash",
            language = "kotlin"
        )

        assertFalse(CodeIndexer.shouldReadFile(state, 100, 200, force = false))
        assertTrue(CodeIndexer.shouldReadFile(state, 101, 200, force = false))
        assertTrue(CodeIndexer.shouldReadFile(state, 100, 201, force = false))
        assertTrue(CodeIndexer.shouldReadFile(state, 100, 200, force = true))
        assertTrue(CodeIndexer.shouldReadFile(null, 100, 200, force = false))
    }

    @Test
    fun `selectReusableChunkVectors reuses vectors by code hash`() {
        val reusedCode = "fun reused() = 1"
        val firstVector = floatArrayOf(1f, 0f)
        val duplicateVector = floatArrayOf(0f, 1f)
        val previousEntries = listOf(
            chunk("Old.reused", reusedCode) to firstVector,
            chunk("Old.duplicate", reusedCode) to duplicateVector,
            chunk("Old.removed", "fun removed() = 2") to floatArrayOf(0.5f, 0.5f)
        )
        val newChunks = listOf(
            chunk("New.reused", reusedCode),
            chunk("New.added", "fun added() = 3"),
            chunk("New.duplicate", reusedCode)
        )

        val selected = CodeIndexer.selectReusableChunkVectors(newChunks, previousEntries)

        assertSame(firstVector, selected[0])
        assertNull(selected[1])
        assertSame(firstVector, selected[2])
    }

    @Test
    fun `assembleCompleteFileEntries rejects every partial result`() {
        val chunks = listOf(
            chunk("one", "fun one() = 1"),
            chunk("two", "fun two() = 2")
        )
        val firstVector = floatArrayOf(1f)
        val secondVector = floatArrayOf(2f)

        assertNull(CodeIndexer.assembleCompleteFileEntries(chunks, listOf(firstVector, null)))
        assertNull(CodeIndexer.assembleCompleteFileEntries(chunks, listOf(firstVector)))

        val complete = CodeIndexer.assembleCompleteFileEntries(
            chunks,
            listOf(firstVector, secondVector)
        )!!
        assertEquals(chunks, complete.map { it.first })
        assertSame(firstVector, complete[0].second)
        assertSame(secondVector, complete[1].second)
    }

    private fun chunk(symbol: String, code: String): CodeChunk {
        return CodeChunk(
            filePath = "src/Sample.kt",
            symbol = symbol,
            summary = null,
            code = code,
            lineStart = 0,
            lineEnd = 0,
            language = "kotlin"
        )
    }
}
