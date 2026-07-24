package com.llmidea.completion.rag

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ProjectFileAnalyzerTest {

    @Test
    fun `one analysis produces graph and rag chunks`() {
        val source = """
            class OrderService {
                fun createOrder() {
                    reserve()
                }

                fun reserve() = Unit
            }
        """.trimIndent()

        val artifact = ProjectFileAnalyzer.analyze(source, "OrderService.kt", "kotlin")

        assertTrue(artifact.graph.symbols.containsKey("OrderService"))
        assertTrue(
            artifact.graph.symbols.containsKey("OrderService.createOrder"),
            "symbols=${artifact.graph.symbols.keys}"
        )
        assertTrue(artifact.graph.edges.any {
            it.from == "OrderService.createOrder" && it.to == "reserve"
        })
        assertTrue(artifact.chunks.any { it.symbol == "OrderService.createOrder" })
    }

    @Test
    fun `files without methods fall back to bounded line chunks`() {
        val source = (1..120).joinToString("\n") { "value$it = $it" }

        val artifact = ProjectFileAnalyzer.analyze(source, "values.txt", "text")

        assertEquals(3, artifact.chunks.size)
        assertTrue(artifact.graph.symbols.isEmpty())
    }

    @Test
    fun `minified source is split to embedding safe chunks`() {
        val source = "x".repeat(3_500)

        val artifact = ProjectFileAnalyzer.analyze(source, "bundle.txt", "text")

        assertEquals(4, artifact.chunks.size)
        assertTrue(artifact.chunks.all { it.code.length <= 1_000 })
        assertEquals(source, artifact.chunks.joinToString("") { it.code })
    }
}
