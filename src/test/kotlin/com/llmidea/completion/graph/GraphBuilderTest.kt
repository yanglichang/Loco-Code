package com.llmidea.completion.graph

import com.llmidea.completion.ast.AstNode
import com.llmidea.completion.ast.SourceRange
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import java.time.Duration
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class GraphBuilderTest {

    @Test
    fun `build empty nodes returns empty graph`() {
        val graph = GraphBuilder.build(emptyList(), "Test.kt")
        assertTrue(graph.isEmpty())
    }

    @Test
    fun `build class and method symbols`() {
        val nodes = listOf(
            AstNode.ClassNode("Player", "Entity", emptyList(), SourceRange(0, 10)),
            AstNode.MethodNode("attack", "Player", listOf("target"), SourceRange(2, 5))
        )
        val graph = GraphBuilder.build(nodes, "Player.kt")
        assertEquals(2, graph.symbols.size)
        assertEquals("class", graph.symbols["Player"]?.kind)
        assertEquals("method", graph.symbols["Player.attack"]?.kind)
    }

    @Test
    fun `build inheritance edge`() {
        val nodes = listOf(
            AstNode.ClassNode("Player", "Entity", listOf("Runnable"), SourceRange(0, 10))
        )
        val graph = GraphBuilder.build(nodes, "Player.kt")
        val inheritEdges = graph.edges.filter { it.kind == EdgeKind.INHERIT }
        assertEquals(2, inheritEdges.size)
        assertEquals("Player", inheritEdges[0].from)
        assertEquals("Entity", inheritEdges[0].to)
    }

    @Test
    fun `build call edges from method body`() {
        val nodes = listOf(
            AstNode.ClassNode("Player", null, emptyList(), SourceRange(0, 10)),
            AstNode.MethodNode("attack", "Player", emptyList(), SourceRange(2, 5)),
            AstNode.CallNode("damage", SourceRange(3, 3)),
            AstNode.CallNode("notify", SourceRange(4, 4))
        )
        val graph = GraphBuilder.build(nodes, "Player.kt")
        val callEdges = graph.edges.filter { it.kind == EdgeKind.CALL }
        assertEquals(2, callEdges.size)
        assertEquals("Player.attack", callEdges[0].from)
        assertEquals("damage", callEdges[0].to)
    }

    @Test
    fun `merge combines graphs`() {
        val g1 = GraphBuilder.build(
            listOf(AstNode.ClassNode("A", null, emptyList(), SourceRange(0, 0))), "A.kt"
        )
        val g2 = GraphBuilder.build(
            listOf(AstNode.ClassNode("B", null, emptyList(), SourceRange(0, 0))), "B.kt"
        )
        val merged = GraphBuilder.merge(listOf(g1, g2))
        assertEquals(2, merged.symbols.size)
    }

    @Test
    fun `formatSymbols empty returns empty`() {
        val result = GraphBuilder.formatSymbols(emptyList(), 1000)
        assertEquals("", result)
    }

    @Test
    fun `formatSymbols respects maxChars`() {
        val symbols = listOf(
            GraphSymbol("Player.attack", "method", "Player.kt", SourceRange(0, 10)),
            GraphSymbol("DamageCalculator.calculate", "method", "Dmg.kt", SourceRange(0, 20))
        )
        val result = GraphBuilder.formatSymbols(symbols, 50)
        assertTrue(result.length <= 50)
    }

    @Test
    fun `expandFrom finds related symbols`() {
        // Player.attack calls damage.calculate; DamageCalculator.calculate is a defined symbol
        val nodes = listOf(
            AstNode.ClassNode("Player", null, emptyList(), SourceRange(0, 10)),
            AstNode.ClassNode("DamageCalculator", null, emptyList(), SourceRange(12, 20)),
            AstNode.MethodNode("attack", "Player", emptyList(), SourceRange(2, 5)),
            AstNode.MethodNode("calculate", "DamageCalculator", emptyList(), SourceRange(14, 18)),
            AstNode.CallNode("calculate", SourceRange(3, 3))
        )
        val graph = GraphBuilder.build(nodes, "Player.kt")
        // Player.attack has CALL edge to "calculate"
        // "calculate" is not in symbols (only "DamageCalculator.calculate" is)
        // So expandFrom should traverse via suffix matching
        val related = graph.expandFrom("Player.attack", maxDepth = 1, maxResults = 5)
        // The call edge targets "calculate", which doesn't exactly match "DamageCalculator.calculate"
        // but the graph should still have the edge
        val callEdges = graph.edges.filter { it.kind == EdgeKind.CALL }
        assertEquals(1, callEdges.size)
        assertEquals("Player.attack", callEdges[0].from)
        assertEquals("calculate", callEdges[0].to)
        assertEquals(listOf("DamageCalculator.calculate"), related.map { it.name })
    }

    @Test
    fun `expandFrom traverses at most five layers`() {
        val names = (0..6).map { "Service$it.step$it" }
        val symbols = names.associateWith { name ->
            GraphSymbol(name, "method", "$name.kt", SourceRange(0, 2))
        }
        val edges = names.zipWithNext { from, to ->
            GraphEdge(from, to, EdgeKind.CALL)
        }
        val graph = CodeGraph(symbols, edges)

        val related = graph.expandFrom(names[0], maxDepth = 5, maxResults = 50)

        assertEquals(names.subList(1, 6), related.map { it.name })
        assertTrue(names[6] !in related.map { it.name })
    }

    @Test
    fun `expandFrom terminates cycles without duplicate symbols`() {
        val names = (0..2).map { "Cycle$it.step" }
        val graph = CodeGraph(
            symbols = names.associateWith { name ->
                GraphSymbol(name, "method", "$name.kt", SourceRange(0, 2))
            },
            edges = listOf(
                GraphEdge(names[0], names[1], EdgeKind.CALL),
                GraphEdge(names[1], names[2], EdgeKind.CALL),
                GraphEdge(names[2], names[0], EdgeKind.CALL)
            )
        )

        val related = graph.expandFrom(names[0], maxDepth = 5, maxResults = 50)

        assertEquals(2, related.size)
        assertEquals(related.map { it.name }.toSet().size, related.size)
    }

    @Test
    fun `large graph lookup uses prepared adjacency index`() {
        val nodeCount = 10_000
        val names = (0 until nodeCount).map { "LargeService$it.step" }
        val graph = CodeGraph(
            symbols = names.associateWith { name ->
                GraphSymbol(name, "method", "$name.kt", SourceRange(0, 2))
            },
            edges = names.zipWithNext { from, to ->
                GraphEdge(from, to, EdgeKind.CALL)
            }
        )

        assertTimeoutPreemptively(Duration.ofSeconds(2)) {
            graph.prepareTraversal()
            val related = graph.expandFrom(names[0], maxDepth = 5, maxResults = 50)
            assertEquals(names.subList(1, 6), related.map { it.name })
        }
    }
}
