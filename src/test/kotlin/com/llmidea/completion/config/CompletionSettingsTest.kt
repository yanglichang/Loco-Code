package com.llmidea.completion.config

import kotlin.test.Test
import kotlin.test.assertEquals

class CompletionSettingsTest {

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
}
