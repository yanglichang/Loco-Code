package com.llmidea.completion.conn

import com.llmidea.completion.completion.LlamaResponse
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ErrorClassifierTest {

    @Test
    fun `ok and empty are not errors`() {
        assertNull(ErrorClassifier.categoryOf(LlamaResponse.Ok("x")))
        assertNull(ErrorClassifier.categoryOf(LlamaResponse.Empty))
    }

    @Test
    fun `connect error maps to offline`() {
        assertEquals(ErrorCategory.OFFLINE, ErrorClassifier.categoryOf(LlamaResponse.ConnectError("refused")))
    }

    @Test
    fun `timeout maps to timeout category`() {
        assertEquals(
            ErrorCategory.TIMEOUT,
            ErrorClassifier.categoryOf(LlamaResponse.ConnectError("timeout: request timed out"))
        )
    }

    @Test
    fun `http 4xx maps to HTTP_4XX`() {
        assertEquals(ErrorCategory.HTTP_4XX, ErrorClassifier.categoryOf(LlamaResponse.HttpError(400, "bad")))
    }

    @Test
    fun `http 429 maps to HTTP_429`() {
        assertEquals(ErrorCategory.HTTP_429, ErrorClassifier.categoryOf(LlamaResponse.HttpError(429, "rate")))
    }

    @Test
    fun `http 5xx maps to HTTP_5XX`() {
        assertEquals(ErrorCategory.HTTP_5XX, ErrorClassifier.categoryOf(LlamaResponse.HttpError(503, "down")))
    }

    @Test
    fun `protocol error maps`() {
        assertEquals(ErrorCategory.PROTOCOL_ERROR, ErrorClassifier.categoryOf(LlamaResponse.ProtocolError("parse fail")))
    }
}
