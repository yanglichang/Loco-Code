package com.llmidea.completion.completion

import com.llmidea.completion.config.CompletionSettings
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class CompletionScopeClassifierTest {

    @Test
    fun `assignment resolves to single line`() {
        assertMode(
            ResolvedCompletionMode.SINGLE_LINE,
            input(before = "val result = service.")
        )
    }

    @Test
    fun `method arguments resolve to single line`() {
        val decision = classify(input(before = "render(user, "))
        assertEquals(ResolvedCompletionMode.SINGLE_LINE, decision.mode)
        assertEquals("inside_arguments", decision.reason)
    }

    @Test
    fun `return and imports resolve to single line`() {
        assertMode(ResolvedCompletionMode.SINGLE_LINE, input(before = "return user."))
        assertMode(ResolvedCompletionMode.SINGLE_LINE, input(before = "import java.util."))
    }

    @Test
    fun `cursor before existing code resolves to single line`() {
        val decision = classify(input(before = "val name = ", after = "user.name"))
        assertEquals(ResolvedCompletionMode.SINGLE_LINE, decision.mode)
        assertEquals("same_line_suffix", decision.reason)
    }

    @Test
    fun `brace block resolves to multi line`() {
        val decision = classify(input(before = "if (ready) {"))
        assertEquals(ResolvedCompletionMode.MULTI_LINE, decision.mode)
        assertEquals("after_block_start", decision.reason)
    }

    @Test
    fun `blank line before closing brace resolves to multi line after block start`() {
        val decision = classify(input(before = "    ", after = "}", previous = "if (ready) {"))
        assertEquals(ResolvedCompletionMode.MULTI_LINE, decision.mode)
        assertEquals("indented_block_line", decision.reason)
    }

    @Test
    fun `python colon block resolves to multi line`() {
        val decision = classify(input(language = "Python", before = "def render(user):"))
        assertEquals(ResolvedCompletionMode.MULTI_LINE, decision.mode)
        assertEquals("language_block_header", decision.reason)
    }

    @Test
    fun `typed method declaration resolves to multi line`() {
        val decision = classify(input(language = "JAVA", before = "public String render(User user)"))
        assertEquals(ResolvedCompletionMode.MULTI_LINE, decision.mode)
        assertEquals("declaration_header", decision.reason)
    }

    @Test
    fun `kotlin type colon is not treated as a block`() {
        val decision = classify(input(language = "kotlin", before = "val user: "))
        assertEquals(ResolvedCompletionMode.SINGLE_LINE, decision.mode)
    }

    @Test
    fun `strings and line comments stay single line`() {
        assertMode(ResolvedCompletionMode.SINGLE_LINE, input(before = "val name = \"use"))
        assertMode(ResolvedCompletionMode.SINGLE_LINE, input(before = "// explain "))
    }

    @Test
    fun `manual completion in empty file can generate multiple lines`() {
        val decision = classify(input(manual = true))
        assertEquals(ResolvedCompletionMode.MULTI_LINE, decision.mode)
        assertEquals("empty_file_manual", decision.reason)
    }

    @Test
    fun `uncertain input falls back to single line`() {
        val decision = classify(input(before = "user"))
        assertEquals(ResolvedCompletionMode.SINGLE_LINE, decision.mode)
        assertEquals(ScopeConfidence.LOW, decision.confidence)
    }

    @Test
    fun `forced strategies override classifier`() {
        val blockInput = input(before = "if (ready) {")
        val single = CompletionScopeClassifier.classify(CompletionSettings.SINGLE_LINE_MODE, blockInput)
        assertEquals(ResolvedCompletionMode.SINGLE_LINE, single.mode)
        assertEquals("forced_single", single.reason)

        val expressionInput = input(before = "val result = ")
        val multi = CompletionScopeClassifier.classify(CompletionSettings.MULTI_LINE_MODE, expressionInput)
        assertEquals(ResolvedCompletionMode.MULTI_LINE, multi.mode)
        assertEquals("forced_multi", multi.reason)
    }

    @Test
    fun `single line policy caps generation and output lines`() {
        val decision = classify(input(before = "return user."))
        val policy = CompletionExecutionPolicy.create(decision, configuredNPredict = 256, configuredMaxLines = 64)
        assertEquals(96, policy.nPredict)
        assertEquals(1, policy.maxLines)
        assertEquals(listOf("\n"), policy.stopTokens)
    }

    @Test
    fun `multi line policy preserves configured limits`() {
        val decision = classify(input(before = "fun render() {"))
        val policy = CompletionExecutionPolicy.create(decision, configuredNPredict = 256, configuredMaxLines = 64)
        assertEquals(256, policy.nPredict)
        assertEquals(64, policy.maxLines)
        assertTrue(policy.stopTokens.isEmpty())
    }

    private fun assertMode(expected: ResolvedCompletionMode, input: CompletionScopeInput) {
        assertEquals(expected, classify(input).mode)
    }

    private fun classify(input: CompletionScopeInput): CompletionScopeDecision =
        CompletionScopeClassifier.classify(CompletionSettings.SMART_MODE, input)

    private fun input(
        language: String = "kotlin",
        before: String = "",
        after: String = "",
        previous: String = "",
        manual: Boolean = false
    ) = CompletionScopeInput(language, before, after, previous, manual)
}
