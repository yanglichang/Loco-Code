package com.llmidea.completion.completion

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.assertIs

/**
 * [OpenAiFimClient] HTTP 行为集成测试,使用 JDK 内置 [HttpServer] 桩服务,不依赖平台。
 *
 * 覆盖:正常补全、空响应、损坏 JSON、4xx/5xx、连接错误、
 * 请求体含 prompt/suffix/model 字段、Authorization header 正确发送。
 */
class OpenAiFimClientTest {

    private var server: HttpServer? = null
    private val handlerRef = AtomicReference<(HttpExchange) -> Unit> { }

    private fun startServer(handler: (HttpExchange) -> Unit): String {
        val srv = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        handlerRef.set(handler)
        srv.createContext("/beta/completions") { ex ->
            try {
                handlerRef.get()(ex)
            } catch (_: Throwable) {
                ex.sendResponseHeaders(500, 0)
                ex.close()
            }
        }
        srv.createContext("/models") { ex ->
            ex.sendResponseHeaders(200, 2)
            ex.responseBody.use { it.write("[]".toByteArray()) }
            ex.close()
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

    private fun client() = OpenAiFimClient()
    private fun params(url: String) = CompletionCallParams(url, 32, 0.2)

    private val TEST_KEY = "sk-test-key-123"
    private val TEST_MODEL = "deepseek-v4-flash"

    @Test
    fun `200 with content returns Ok`() = runBlocking {
        val url = startServer(ok("""{"choices":[{"text":"UserId(id);"}]}"""))
        val r = client().complete("prefix", "suffix", params(url), TEST_KEY, url, TEST_MODEL)
        assertIs<LlamaResponse.Ok>(r)
        assertEquals("UserId(id);", r.content)
    }

    @Test
    fun `200 with blank text returns Empty`() = runBlocking {
        val url = startServer(ok("""{"choices":[{"text":"   "}]}"""))
        assertIs<LlamaResponse.Empty>(
            client().complete("prefix", "suffix", params(url), TEST_KEY, url, TEST_MODEL)
        )
    }

    @Test
    fun `200 with empty choices returns Empty`() = runBlocking {
        val url = startServer(ok("""{"choices":[]}"""))
        assertIs<LlamaResponse.Empty>(
            client().complete("prefix", "suffix", params(url), TEST_KEY, url, TEST_MODEL)
        )
    }

    @Test
    fun `200 with broken json returns ProtocolError`() = runBlocking {
        val url = startServer(ok("""{not valid json"""))
        val r = client().complete("prefix", "suffix", params(url), TEST_KEY, url, TEST_MODEL)
        assertIs<LlamaResponse.ProtocolError>(r)
    }

    @Test
    fun `400 returns HttpError 400`() = runBlocking {
        val url = startServer(status(400, "bad request"))
        val r = client().complete("prefix", "suffix", params(url), TEST_KEY, url, TEST_MODEL)
        assertIs<LlamaResponse.HttpError>(r)
        assertEquals(400, r.code)
    }

    @Test
    fun `500 returns HttpError 500`() = runBlocking {
        val url = startServer(status(500, "boom"))
        val r = client().complete("prefix", "suffix", params(url), TEST_KEY, url, TEST_MODEL)
        assertIs<LlamaResponse.HttpError>(r)
        assertEquals(500, r.code)
    }

    @Test
    fun `429 returns HttpError 429`() = runBlocking {
        val url = startServer(status(429, "too many"))
        val r = client().complete("prefix", "suffix", params(url), TEST_KEY, url, TEST_MODEL)
        assertIs<LlamaResponse.HttpError>(r)
        assertEquals(429, r.code)
    }

    @Test
    fun `unreachable server returns ConnectError`() = runBlocking {
        val r = client().complete(
            "prefix", "suffix", params("http://127.0.0.1:1"),
            TEST_KEY, "http://127.0.0.1:1", TEST_MODEL
        )
        assertIs<LlamaResponse.ConnectError>(r)
    }

    @Test
    fun `request body contains prompt suffix and model`() = runBlocking {
        var capturedBody: String? = null
        var capturedAuth: String? = null
        val url = startServer { ex ->
            capturedBody = String(ex.requestBody.readAllBytes(), Charsets.UTF_8)
            capturedAuth = ex.requestHeaders.getFirst("Authorization")
            val bytes = """{"choices":[{"text":"x"}]}""".toByteArray()
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
            ex.close()
        }
        client().complete("myPrefix", "mySuffix", params(url), "sk-secret-42", url, "deepseek-v4-flash")
        assertNotNull(capturedBody)
        assertTrue(capturedBody!!.contains("\"prompt\":\"myPrefix\""), "请求体应含 prompt 字段")
        assertTrue(capturedBody!!.contains("\"suffix\":\"mySuffix\""), "请求体应含 suffix 字段")
        assertTrue(capturedBody!!.contains("\"model\":\"deepseek-v4-flash\""), "请求体应含 model 字段")
        assertEquals("Bearer sk-secret-42", capturedAuth, "应发送 Authorization: Bearer header")
    }

    @Test
    fun `ping returns true on healthy server`() = runBlocking {
        val url = startServer { ex ->
            ex.sendResponseHeaders(200, 2)
            ex.responseBody.use { it.write("[]".toByteArray()) }
            ex.close()
        }
        assertTrue(client().ping(TEST_KEY, url))
    }

    @Test
    fun `ping returns false on unreachable server`() = runBlocking {
        assertFalse(client().ping(TEST_KEY, "http://127.0.0.1:1"))
    }

    // ===== Phase 2:completeMulti 多候选测试 =====

    @Test
    fun `completeMulti returns multiple candidates`() = runBlocking {
        val url = startServer(ok("""{"choices":[{"text":"val a = 1"},{"text":"val b = 2"},{"text":"val c = 3"}]}"""))
        val results = client().completeMulti(
            "prefix", "suffix", params(url), TEST_KEY, url, TEST_MODEL, 3
        )
        assertEquals(3, results.size)
        assertEquals("val a = 1", assertIs<LlamaResponse.Ok>(results[0]).content)
        assertEquals("val b = 2", assertIs<LlamaResponse.Ok>(results[1]).content)
        assertEquals("val c = 3", assertIs<LlamaResponse.Ok>(results[2]).content)
    }

    @Test
    fun `completeMulti filters out blank candidates`() = runBlocking {
        val url = startServer(ok("""{"choices":[{"text":"val x = 1"},{"text":"   "},{"text":"val y = 2"}]}"""))
        val results = client().completeMulti(
            "prefix", "suffix", params(url), TEST_KEY, url, TEST_MODEL, 3
        )
        assertEquals(2, results.size)
        assertEquals("val x = 1", assertIs<LlamaResponse.Ok>(results[0]).content)
        assertEquals("val y = 2", assertIs<LlamaResponse.Ok>(results[1]).content)
    }

    @Test
    fun `completeMulti empty choices preserves Empty response`() = runBlocking {
        val url = startServer(ok("""{"choices":[]}"""))
        val results = client().completeMulti(
            "prefix", "suffix", params(url), TEST_KEY, url, TEST_MODEL, 3
        )
        assertEquals(1, results.size)
        assertIs<LlamaResponse.Empty>(results.single())
    }

    @Test
    fun `completeMulti HTTP error preserves status`() = runBlocking {
        val url = startServer(status(500, "boom"))
        val results = client().completeMulti(
            "prefix", "suffix", params(url), TEST_KEY, url, TEST_MODEL, 3
        )
        val error = assertIs<LlamaResponse.HttpError>(results.single())
        assertEquals(500, error.code)
    }

    @Test
    fun `completeMulti unreachable server preserves connection error`() = runBlocking {
        val results = client().completeMulti(
            "prefix", "suffix", params("http://127.0.0.1:1"),
            TEST_KEY, "http://127.0.0.1:1", TEST_MODEL, 3
        )
        assertIs<LlamaResponse.ConnectError>(results.single())
    }

    @Test
    fun `completeMulti request body contains n parameter`() = runBlocking {
        var capturedBody: String? = null
        val url = startServer { ex ->
            capturedBody = String(ex.requestBody.readAllBytes(), Charsets.UTF_8)
            val bytes = """{"choices":[{"text":"x"}]}""".toByteArray()
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
            ex.close()
        }
        client().completeMulti("prefix", "suffix", params(url), TEST_KEY, url, TEST_MODEL, 4)
        assertNotNull(capturedBody)
        assertTrue(capturedBody!!.contains("\"n\":4"), "请求体应含 n 参数")
    }
}
