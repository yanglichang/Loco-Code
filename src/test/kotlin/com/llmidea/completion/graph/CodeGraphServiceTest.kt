package com.llmidea.completion.graph

import com.llmidea.completion.ast.SourceRange
import com.llmidea.completion.rag.PersistentGraphFile
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CodeGraphServiceTest {

    @Test
    fun `cache miss returns immediately without context`() {
        val service = CodeGraphService()
        try {
            val result = service.relatedSymbolsCached("Missing.kt", 4, 1000)
            assertFalse(result.cacheHit)
            assertTrue(result.context.isEmpty())
        } finally {
            service.dispose()
        }
    }

    @Test
    fun `cached graph returns related symbols`() {
        val service = CodeGraphService()
        try {
            val graph = CodeGraph(
                symbols = mapOf(
                    "Player.attack" to GraphSymbol(
                        "Player.attack", "method", "Player.kt", SourceRange(2, 8)
                    ),
                    "Damage.calculate" to GraphSymbol(
                        "Damage.calculate", "method", "Damage.kt", SourceRange(1, 6)
                    )
                ),
                edges = listOf(
                    GraphEdge("Player.attack", "Damage.calculate", EdgeKind.CALL)
                )
            )
            service.cacheGraph("Player.kt", 7L, graph)

            val result = service.relatedSymbolsCached("Player.kt", 4, 1000)

            assertTrue(result.cacheHit)
            assertTrue(result.context.contains("Damage.calculate"))
        } finally {
            service.dispose()
        }
    }

    @Test
    fun `persistent refresh replaces stale live overlay`() {
        val service = CodeGraphService()
        try {
            val stale = graphWithRelation("Current.old", "Old.target")
            val current = graphWithRelation("Current.new", "New.target")
            service.cacheGraph("Current.kt", 1L, stale)

            service.loadPersistentGraphs(
                mapOf("Current.kt" to PersistentGraphFile("new-hash", current))
            )
            val result = service.relatedSymbolsCached("Current.kt", 1, 1000)

            assertTrue(result.context.contains("New.target"))
            assertFalse(result.context.contains("Old.target"))
        } finally {
            service.dispose()
        }
    }

    private fun graphWithRelation(from: String, to: String): CodeGraph = CodeGraph(
        symbols = mapOf(
            from to GraphSymbol(from, "method", "Current.kt", SourceRange(0, 4)),
            to to GraphSymbol(to, "method", "${to.substringBefore('.')}.kt", SourceRange(0, 4))
        ),
        edges = listOf(GraphEdge(from, to, EdgeKind.CALL))
    )
}
