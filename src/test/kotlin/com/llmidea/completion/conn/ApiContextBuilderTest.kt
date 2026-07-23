package com.llmidea.completion.conn

import com.llmidea.completion.completion.CompletionCallParams
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ApiContextBuilderTest {

    @Test
    fun `deepseek context uses bounded prefix and suffix`() {
        val data = FimRequestData(
            prefix = "discard-this-keep5",
            suffix = "head-tail-to-discard",
            effPrefix = 5,
            effSuffix = 4,
            metadata = "# Main.kt",
            params = CompletionCallParams("http://localhost", 16, 0.0)
        )

        val context = assertNotNull(ApiContextBuilder.build(data))

        assertTrue(context.prefix.endsWith("keep5"))
        assertFalse(context.prefix.contains("discard-this"))
        assertEquals("head", context.suffix)
    }

    @Test
    fun `automatic empty request is skipped but manual metadata request is allowed`() {
        val automatic = FimRequestData(
            prefix = "",
            suffix = "",
            effPrefix = 0,
            effSuffix = 0,
            metadata = "# Empty.kt",
            params = CompletionCallParams("http://localhost", 16, 0.0)
        )
        assertNull(ApiContextBuilder.build(automatic))
        assertNotNull(ApiContextBuilder.build(automatic.copy(allowMetadataOnly = true)))
    }
}
