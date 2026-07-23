package com.llmidea.completion.completion

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.assertIs

/**
 * LogprobsClient HTTP 行为测试,使用 JDK 内置 [HttpServer] 桩服务,不依赖平台。
 *
 * 覆盖:200 + logprobs / 200 无 logprobs / HTTP 错误 / 连接失败。
 */
class LogprobsClientTest {

    private var server: HttpServer? = null
    private val handlerRef = AtomicReference<(HttpExchange) -> Unit> { }

    private fun startServer(handler: (HttpExchange) -> Unit): String {
        val srv = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        handlerRef.set(handler)
        srv.createContext("/completion") { ex ->
            try {
                handlerRef.get()(ex)
            } catch (_: Throwable) {
                ex.sendResponseHeaders(500, 0)
                ex.close()
            }
        }
        srv.executor = java.util.concurrent.Executors.newCachedThreadPool()
        srv.start()
        server = srv
        return "http://127.0.0.1:${srv.address.port}"
    }

    @AfterTest
    fun tearDown() {
        server?.stop(0)
    }

    private fun ok(body: String): (HttpExchange) -> Unit = { ex ->
        val bytes = body.toByteArray(Charsets.UTF_8)
        ex.sendResponseHeaders(200, bytes.size.toLong())
        ex.responseBody.use { it.write(bytes) }
        ex.close()
    }

    private fun status(code: Int, body: String = ""): (HttpExchange) -> Unit = { ex ->
        val bytes = body.toByteArray(Charsets.UTF_8)
        ex.sendResponseHeaders(code, bytes.size.toLong())
        ex.responseBody.use { it.write(bytes) }
        ex.close()
    }

    private fun client() = LogprobsClient()

    @Test
    fun `200 with logprobs returns score`() = runBlocking {
        // llama.cpp 返回 completion_probabilities:每个位置是 List<TokenProb>
        val body = """{
            "content":"",
            "tokens_predicted":0,
            "tokens_evaluated":10,
            "completion_probabilities":[
                [{"tok_str":"val","prob":0.8}],
                [{"tok_str":" x","prob":0.6}],
                [{"tok_str":" =","prob":0.9}]
            ]
        }""".trimIndent()
        val url = startServer(ok(body))
        val score = client().score("prefix", "val x = compute()", "suffix", url)
        assertTrue(score > Double.NEGATIVE_INFINITY)
        // ln(0.8) + ln(0.6) + ln(0.9) / 3
        val expected = (kotlin.math.ln(0.8) + kotlin.math.ln(0.6) + kotlin.math.ln(0.9)) / 3
        assertEquals(expected, score, 0.001)
    }

    @Test
    fun `200 without logprobs returns negative infinity`() = runBlocking {
        val body = """{"content":"","tokens_predicted":0,"tokens_evaluated":10}"""
        val url = startServer(ok(body))
        val score = client().score("prefix", "val x = 1", "suffix", url)
        assertEquals(Double.NEGATIVE_INFINITY, score)
    }

    @Test
    fun `200 with empty completion_probabilities returns negative infinity`() = runBlocking {
        val body = """{"content":"","tokens_predicted":0,"tokens_evaluated":10,"completion_probabilities":[]}"""
        val url = startServer(ok(body))
        val score = client().score("prefix", "val x", "suffix", url)
        assertEquals(Double.NEGATIVE_INFINITY, score)
    }

    @Test
    fun `HTTP 500 returns negative infinity`() = runBlocking {
        val url = startServer(status(500, "internal error"))
        val score = client().score("prefix", "val x = 1", "suffix", url)
        assertEquals(Double.NEGATIVE_INFINITY, score)
    }

    @Test
    fun `HTTP 400 returns negative infinity`() = runBlocking {
        val url = startServer(status(400, "bad request"))
        val score = client().score("prefix", "val x = 1", "suffix", url)
        assertEquals(Double.NEGATIVE_INFINITY, score)
    }

    @Test
    fun `connection failure returns negative infinity`() = runBlocking {
        // 使用一个不可能连上的端口
        val score = client().score("prefix", "val x = 1", "suffix", "http://127.0.0.1:1")
        assertEquals(Double.NEGATIVE_INFINITY, score)
    }

    @Test
    fun `blank candidate returns negative infinity`() = runBlocking {
        val url = startServer(ok("""{}"""))
        val score = client().score("prefix", "", "suffix", url)
        assertEquals(Double.NEGATIVE_INFINITY, score)
    }

    // ---- extractScore 纯函数测试 ----

    @Test
    fun `extractScore with valid probabilities returns average`() {
        val client = LogprobsClient()
        val response = LlamaClient.CompletionResponse(
            content = "",
            completion_probabilities = listOf(
                listOf(LlamaClient.TokenProb("a", 0.5)),
                listOf(LlamaClient.TokenProb("b", 0.8))
            )
        )
        // candidate "abcdefgh" → 2 tokens → takeLast(2)
        val score = client.extractScore(response, "abcdefgh")
        val expected = (kotlin.math.ln(0.5) + kotlin.math.ln(0.8)) / 2
        assertEquals(expected, score, 0.001)
    }

    @Test
    fun `extractScore with null probabilities returns negative infinity`() {
        val client = LogprobsClient()
        val response = LlamaClient.CompletionResponse(
            content = "",
            completion_probabilities = null
        )
        val score = client.extractScore(response, "val x = 1")
        assertEquals(Double.NEGATIVE_INFINITY, score)
    }

    @Test
    fun `extractScore with empty probabilities returns negative infinity`() {
        val client = LogprobsClient()
        val response = LlamaClient.CompletionResponse(
            content = "",
            completion_probabilities = emptyList()
        )
        val score = client.extractScore(response, "val x = 1")
        assertEquals(Double.NEGATIVE_INFINITY, score)
    }
}
