package com.llmidea.completion.rag

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

class InMemoryVectorIndexTest {

    @Test
    fun `replace remove and empty replacement update index`() {
        val index = InMemoryVectorIndex()
        assertTrue(index.isEmpty())

        index.replaceFile(
            "A.kt",
            listOf(entry("A.kt", "a1", 1f, 0f), entry("A.kt", "a2", 0f, 1f))
        )
        assertFalse(index.isEmpty())
        assertEquals(2, index.chunkCount())
        assertEquals(listOf("a1", "a2"), index.fileEntries("A.kt").map { it.first.symbol })

        index.replaceFile("A.kt", listOf(entry("A.kt", "a3", 1f, 1f)))
        assertEquals(1, index.chunkCount())
        assertEquals("a3", index.fileEntries("A.kt").single().first.symbol)

        index.removeFile("A.kt")
        assertTrue(index.isEmpty())

        index.replaceFile("A.kt", listOf(entry("A.kt", "a4", 1f, 0f)))
        index.replaceFile("A.kt", emptyList())
        assertTrue(index.isEmpty())
        assertTrue(index.fileEntries("A.kt").isEmpty())
    }

    @Test
    fun `clear removes all files`() {
        val index = InMemoryVectorIndex()
        index.replaceFile("A.kt", listOf(entry("A.kt", "a", 1f, 0f)))
        index.replaceFile("B.kt", listOf(entry("B.kt", "b", 0f, 1f)))

        index.clear()

        assertTrue(index.isEmpty())
        assertEquals(0, index.chunkCount())
    }

    @Test
    fun `search returns stable topK in descending cosine order`() {
        val index = InMemoryVectorIndex()
        index.replaceFile(
            "A.kt",
            listOf(
                entry("A.kt", "best-first", 10f, 0f),
                entry("A.kt", "best-second", 2f, 0f),
                entry("A.kt", "middle", 1f, 1f),
                entry("A.kt", "low", 0f, 4f)
            )
        )

        val result = index.search(floatArrayOf(2f, 0f), topK = 3)

        assertEquals(listOf("best-first", "best-second", "middle"), result.map { it.chunk.symbol })
        assertEquals(1f, result[0].score, 0.0001f)
        assertEquals(1f, result[1].score, 0.0001f)
        assertEquals(0.7071f, result[2].score, 0.0001f)
        assertTrue(index.search(floatArrayOf(1f, 0f), topK = 0).isEmpty())
    }

    @Test
    fun `search ignores dimension mismatch and invalid stored vectors`() {
        val index = InMemoryVectorIndex()
        index.replaceFile(
            "A.kt",
            listOf(
                entry("A.kt", "valid", 1f, 0f),
                entry("A.kt", "wrong-dimension", 1f, 0f, 0f),
                entry("A.kt", "zero", 0f, 0f),
                entry("A.kt", "nan", Float.NaN, 0f),
                entry("A.kt", "infinite", Float.POSITIVE_INFINITY, 0f)
            )
        )

        val result = index.search(floatArrayOf(1f, 0f), topK = 10)

        assertEquals(listOf("valid"), result.map { it.chunk.symbol })
    }

    @Test
    fun `invalid query returns empty`() {
        val index = InMemoryVectorIndex()
        index.replaceFile("A.kt", listOf(entry("A.kt", "valid", 1f, 0f)))

        assertTrue(index.search(floatArrayOf(), topK = 1).isEmpty())
        assertTrue(index.search(floatArrayOf(0f, 0f), topK = 1).isEmpty())
        assertTrue(index.search(floatArrayOf(Float.NaN, 0f), topK = 1).isEmpty())
        assertTrue(index.search(floatArrayOf(Float.NEGATIVE_INFINITY, 0f), topK = 1).isEmpty())
    }

    @Test
    fun `search excludes requested file`() {
        val index = InMemoryVectorIndex()
        index.replaceFile("A.kt", listOf(entry("A.kt", "excluded", 1f, 0f)))
        index.replaceFile("B.kt", listOf(entry("B.kt", "included", 1f, 1f)))

        val result = index.search(floatArrayOf(1f, 0f), topK = 5, excludeFilePath = "A.kt")

        assertEquals(listOf("included"), result.map { it.chunk.symbol })
    }

    @Test
    fun `updating one file preserves another file segment`() {
        val index = InMemoryVectorIndex()
        index.replaceFile("A.kt", listOf(entry("A.kt", "old-a", 1f, 0f)))
        index.replaceFile("B.kt", listOf(entry("B.kt", "b", 0f, 1f)))
        val bEntries = index.fileEntries("B.kt")

        index.replaceFile("A.kt", listOf(entry("A.kt", "new-a", 1f, 1f)))

        assertSame(bEntries, index.fileEntries("B.kt"))
        assertEquals("b", index.fileEntries("B.kt").single().first.symbol)
        assertEquals(2, index.chunkCount())
    }

    private fun entry(
        filePath: String,
        symbol: String,
        vararg vector: Float
    ): Pair<CodeChunk, FloatArray> {
        return CodeChunk(
            filePath = filePath,
            symbol = symbol,
            summary = null,
            code = symbol,
            lineStart = 1,
            lineEnd = 1,
            language = "kotlin"
        ) to vector
    }
}
