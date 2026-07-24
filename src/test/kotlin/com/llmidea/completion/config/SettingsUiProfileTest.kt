package com.llmidea.completion.config

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SettingsUiProfileTest {

    @Test
    fun `default settings map to balanced profile`() {
        assertEquals(ResponseProfile.BALANCED, ResponseProfile.infer(CompletionSettings()))
    }

    @Test
    fun `custom tuning is preserved as custom profile`() {
        val settings = CompletionSettings().apply { nPredict = 96 }
        assertEquals(ResponseProfile.CUSTOM, ResponseProfile.infer(settings))
    }

    @Test
    fun `friendly labels map to persisted backend values`() {
        assertEquals(
            CompletionSettings.LLAMA_CPP_BACKEND,
            SettingsUiLabels.backendValue(SettingsUiLabels.LOCAL_BACKEND)
        )
        assertEquals(
            CompletionSettings.DEEPSEEK_API_BACKEND,
            SettingsUiLabels.backendValue(SettingsUiLabels.DEEPSEEK_BACKEND)
        )
    }

    @Test
    fun `friendly labels map to completion strategies`() {
        assertEquals(
            CompletionSettings.SMART_MODE,
            SettingsUiLabels.completionStrategyValue(SettingsUiLabels.SMART_STRATEGY)
        )
        assertEquals(
            CompletionSettings.SINGLE_LINE_MODE,
            SettingsUiLabels.completionStrategyValue(SettingsUiLabels.FORCE_SINGLE_LINE)
        )
        assertEquals(
            CompletionSettings.MULTI_LINE_MODE,
            SettingsUiLabels.completionStrategyValue(SettingsUiLabels.FORCE_MULTI_LINE)
        )
    }

    @Test
    fun `enabling project context activates managed capabilities`() {
        val profile = projectContextProfile(true)
        assertTrue(profile.ragEnabled)
        assertTrue(profile.graphEnabled)
        assertTrue(profile.autoIndex)
        assertTrue(profile.autoStartEmbedding)
        assertEquals(CompletionSettings.IMPORTS_CROSS_FILE_MODE, profile.crossFileContext)
    }

    @Test
    fun `disabling project context turns managed capabilities off`() {
        val profile = projectContextProfile(false)
        assertFalse(profile.ragEnabled)
        assertFalse(profile.graphEnabled)
        assertFalse(profile.autoIndex)
        assertFalse(profile.autoStartEmbedding)
        assertEquals(CompletionSettings.NONE_CROSS_FILE_MODE, profile.crossFileContext)
    }
}
