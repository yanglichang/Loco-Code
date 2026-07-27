package com.llmidea.completion.config

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class CompletionSettingsTest {

    @Test
    fun `prompt cache defaults to enabled for local completion`() {
        assertTrue(CompletionSettings().cachePrompt)
    }

    @Test
    fun `normalize caps externally edited large values`() {
        val settings = CompletionSettings().apply {
            contextChars = Int.MAX_VALUE
            maxFileChars = Int.MAX_VALUE
        }

        settings.normalize()

        assertEquals(CompletionSettings.MAX_CONTEXT_CHARS, settings.contextChars)
        assertEquals(CompletionSettings.MAX_MAX_FILE_CHARS, settings.maxFileChars)
    }

    @Test
    fun `normalize repairs invalid api base url`() {
        val settings = CompletionSettings().apply { apiBaseUrl = "not-a-url" }

        settings.normalize()

        assertEquals(CompletionSettings.DEFAULT_API_BASE_URL, settings.apiBaseUrl)
    }

    @Test
    fun `new settings default to smart completion strategy`() {
        assertEquals(CompletionSettings.SMART_MODE, CompletionSettings().completionStrategy)
    }

    @Test
    fun `normalize repairs invalid completion strategy`() {
        val settings = CompletionSettings().apply { completionStrategy = "UNKNOWN" }

        settings.normalize()

        assertEquals(CompletionSettings.SMART_MODE, settings.completionStrategy)
    }

    @Test
    fun `normalize migrates legacy symbols mode to graph and imports`() {
        val settings = CompletionSettings().apply {
            crossFileContext = CompletionSettings.SYMBOLS_CROSS_FILE_MODE
            graphEnabled = false
        }

        settings.normalize()

        assertEquals(CompletionSettings.IMPORTS_CROSS_FILE_MODE, settings.crossFileContext)
        assertTrue(settings.graphEnabled)
    }
}
