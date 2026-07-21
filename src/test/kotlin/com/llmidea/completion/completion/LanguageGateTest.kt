package com.llmidea.completion.completion

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LanguageGateTest {

    @Test
    fun `parses comma list case-insensitively`() {
        val list = LanguageGate.parseDisabledList("Markdown, TEXT , ,kotlin")
        assertEquals(listOf("markdown", "text", "kotlin"), list)
    }

    @Test
    fun `disabled language matches case-insensitively`() {
        assertTrue(LanguageGate.isDisabled("Markdown", "markdown,text"))
        assertTrue(LanguageGate.isDisabled("TEXT", "markdown,text"))
    }

    @Test
    fun `non-listed language not disabled`() {
        assertFalse(LanguageGate.isDisabled("python", "markdown,text"))
    }

    @Test
    fun `empty list disables nothing`() {
        assertFalse(LanguageGate.isDisabled("markdown", ""))
        assertFalse(LanguageGate.isDisabled("markdown", "  , "))
    }
}
