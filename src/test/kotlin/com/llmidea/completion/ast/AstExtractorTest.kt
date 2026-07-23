package com.llmidea.completion.ast

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class AstExtractorTest {

    @Test
    fun `extractFromSource empty returns empty`() {
        val nodes = AstExtractor.extractFromSource("", "java")
        assertTrue(nodes.isEmpty())
    }

    @Test
    fun `extractFromSource blank returns empty`() {
        val nodes = AstExtractor.extractFromSource("   \n  ", "java")
        assertTrue(nodes.isEmpty())
    }

    @Test
    fun `extractFromSource Kotlin class detected`() {
        val source = """
            package com.example
            import java.util.List
            class Player(val name: String) : Entity {
                val hp: Int = 100
                fun attack(target: String): Int {
                    return damage
                }
            }
        """.trimIndent()
        val nodes = AstExtractor.extractFromSource(source, "kotlin")
        val classes = nodes.filterIsInstance<AstNode.ClassNode>()
        assertTrue(classes.isNotEmpty())
        assertEquals("Player", classes[0].name)
        assertEquals("Entity", classes[0].superclass)
    }

    @Test
    fun `extractFromSource Kotlin import detected`() {
        val source = "import java.util.List"
        val nodes = AstExtractor.extractFromSource(source, "kotlin")
        val imports = nodes.filterIsInstance<AstNode.ImportNode>()
        assertTrue(imports.isNotEmpty())
        assertEquals("java.util.List", imports[0].module)
    }

    @Test
    fun `extractFromSource Kotlin method detected`() {
        val source = """
            class Foo {
                fun bar(x: Int, y: String) {}
            }
        """.trimIndent()
        val nodes = AstExtractor.extractFromSource(source, "kotlin")
        val methods = nodes.filterIsInstance<AstNode.MethodNode>()
        assertTrue(methods.isNotEmpty())
        assertEquals("bar", methods[0].name)
        assertEquals("Foo", methods[0].className)
        assertEquals(2, methods[0].params.size)
    }

    @Test
    fun `extractFromSource Python method detected`() {
        val source = """
            def calculate(x, y):
                return x + y
        """.trimIndent()
        val nodes = AstExtractor.extractFromSource(source, "python")
        val methods = nodes.filterIsInstance<AstNode.MethodNode>()
        assertTrue(methods.isNotEmpty())
        assertEquals("calculate", methods[0].name)
    }

    @Test
    fun `extractFromSource Java method detected`() {
        val source = """
            public class Calculator {
                public int add(int a, int b) {
                    return a + b;
                }
            }
        """.trimIndent()
        val nodes = AstExtractor.extractFromSource(source, "java")
        val classes = nodes.filterIsInstance<AstNode.ClassNode>()
        assertTrue(classes.isNotEmpty())
        assertEquals("Calculator", classes[0].name)
        val methods = nodes.filterIsInstance<AstNode.MethodNode>()
        assertTrue(methods.isNotEmpty())
        assertEquals("add", methods[0].name)
        assertEquals("Calculator", methods[0].className)
    }

    @Test
    fun `extractFromSource include detected`() {
        val source = "#include <stdio.h>"
        val nodes = AstExtractor.extractFromSource(source, "c")
        val imports = nodes.filterIsInstance<AstNode.ImportNode>()
        assertTrue(imports.isNotEmpty())
        assertEquals("stdio.h", imports[0].module)
    }

    @Test
    fun `extractFromSExpr empty returns empty`() {
        val nodes = AstExtractor.extractFromSExpr("", "java")
        assertTrue(nodes.isEmpty())
    }

    @Test
    fun `extractFromSExpr class definition extracted`() {
        val sExpr = "(class_definition name: (identifier) \"MyClass\")"
        val nodes = AstExtractor.extractFromSExpr(sExpr, "java")
        val classes = nodes.filterIsInstance<AstNode.ClassNode>()
        assertTrue(classes.isNotEmpty())
        assertEquals("MyClass", classes[0].name)
    }

    @Test
    fun `extractCalls filters only CallNodes`() {
        val nodes = listOf(
            AstNode.CallNode("foo", SourceRange(0, 0)),
            AstNode.ClassNode("Bar", null, emptyList(), SourceRange(1, 1)),
            AstNode.CallNode("baz", SourceRange(2, 2))
        )
        val calls = AstExtractor.extractCalls(nodes)
        assertEquals(2, calls.size)
    }

    @Test
    fun `extractClasses returns map by name`() {
        val nodes = listOf(
            AstNode.ClassNode("Foo", null, emptyList(), SourceRange(0, 0)),
            AstNode.ClassNode("Bar", "Foo", emptyList(), SourceRange(1, 1))
        )
        val classes = AstExtractor.extractClasses(nodes)
        assertEquals(2, classes.size)
        assertNotNull(classes["Foo"])
        assertNotNull(classes["Bar"])
    }
}
