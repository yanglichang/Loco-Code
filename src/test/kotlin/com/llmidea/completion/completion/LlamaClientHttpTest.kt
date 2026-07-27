package com.llmidea.completion.completion

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.assertIs

/**
 * LlamaClient HTTP 行为集成测试,使用 JDK 内置 [HttpServer] 桩服务,不依赖平台。
 *
 * 覆盖:HTTP 200/空响应/损坏 JSON/4xx/5xx/429,以及协程取消时正在执行的请求被迅速取消。
 */
class LlamaClientHttpTest {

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
        srv.createContext("/health") { ex ->
            val resp = "ok".toByteArray()
            ex.sendResponseHeaders(200, resp.size.toLong())
            ex.responseBody.use { it.write(resp) }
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

    private fun client() = LlamaClient()
    private fun params(url: String) = CompletionCallParams(url, 32, 0.0)

    @Test
    fun `200 with content returns Ok`() = runBlocking {
        val url = startServer(ok("""{"content":"println(\"hi\")","tokens_predicted":3,"tokens_evaluated":10}"""))
        val r = client().complete("prompt", params(url))
        assertIs<LlamaResponse.Ok>(r)
        assertEquals("""println("hi")""", r.content)
    }

    @Test
    fun `non streaming response exposes prompt cache metrics`() = runBlocking {
        val url = startServer(ok(
            """
            {
              "content":"result",
              "tokens_cached":159,
              "timings":{
                "cache_n":82,
                "prompt_n":1,
                "prompt_ms":68.792,
                "predicted_n":7,
                "predicted_ms":120.5,
                "draft_n":6,
                "draft_n_accepted":5
              }
            }
            """.trimIndent()
        ))

        val response = assertIs<LlamaResponse.Ok>(client().complete("prompt", params(url)))
        val metrics = assertNotNull(response.metrics)
        assertTrue(metrics.cacheHit)
        assertEquals(83, metrics.promptTokens)
        assertEquals(98, metrics.cacheHitPercent)
        assertEquals(82, metrics.cacheTokens)
        assertEquals(1, metrics.evaluatedTokens)
        assertEquals(159, metrics.serverCachedTokens)
    }

    @Test
    fun `200 with blank content returns Empty`() = runBlocking {
        val url = startServer(ok("""{"content":"   ","tokens_predicted":0,"tokens_evaluated":0}"""))
        assertIs<LlamaResponse.Empty>(client().complete("prompt", params(url)))
    }

    @Test
    fun `200 with missing content returns Empty`() = runBlocking {
        val url = startServer(ok("""{"tokens_predicted":0,"tokens_evaluated":0}"""))
        assertIs<LlamaResponse.Empty>(client().complete("prompt", params(url)))
    }

    @Test
    fun `200 with broken json returns ProtocolError`() = runBlocking {
        val url = startServer(ok("""{not valid json"""))
        val r = client().complete("prompt", params(url))
        assertIs<LlamaResponse.ProtocolError>(r)
    }

    @Test
    fun `400 returns HttpError 400`() = runBlocking {
        val url = startServer(status(400, "bad request"))
        val r = client().complete("prompt", params(url))
        assertIs<LlamaResponse.HttpError>(r)
        assertEquals(400, r.code)
    }

    @Test
    fun `500 returns HttpError 500`() = runBlocking {
        val url = startServer(status(500, "boom"))
        val r = client().complete("prompt", params(url))
        assertIs<LlamaResponse.HttpError>(r)
        assertEquals(500, r.code)
    }

    @Test
    fun `429 returns HttpError 429`() = runBlocking {
        val url = startServer(status(429, "too many"))
        val r = client().complete("prompt", params(url))
        assertIs<LlamaResponse.HttpError>(r)
        assertEquals(429, r.code)
    }

    @Test
    fun `unreachable server returns ConnectError`() = runBlocking {
        // 用一个几乎必然没人监听的端口:1
        val r = client().complete("prompt", CompletionCallParams("http://127.0.0.1:1", 32, 0.0))
        assertIs<LlamaResponse.ConnectError>(r)
    }

    @Test
    fun `cancelling coroutine aborts slow request quickly`() = runBlocking {
        // 服务端 sleep 5s 才返回,模拟慢请求
        val url = startServer { ex ->
            Thread.sleep(5000)
            val bytes = """{"content":"x"}""".toByteArray()
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
            ex.close()
        }
        val c = client()
        val started = System.currentTimeMillis()
        val job = this.async { c.complete("prompt", params(url)) }
        delay(150)
        job.cancel()
        var threw = false
        try {
            withTimeout(3000) { job.join() }
        } catch (_: CancellationException) {
            threw = true
        }
        val elapsed = System.currentTimeMillis() - started
        assertTrue(threw || job.isCancelled, "协程应被取消")
        assertTrue(elapsed < 2500, "取消应在 2.5s 内完成,实际 ${elapsed}ms")
    }

    // ===== 第四阶段:stop tokens 参数化 =====

    @Test
    fun `default stop tokens sends empty list in request body`() = runBlocking {
        var capturedBody: String? = null
        val url = startServer { ex ->
            capturedBody = String(ex.requestBody.readAllBytes(), Charsets.UTF_8)
            val bytes = """{"content":"x"}""".toByteArray()
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
            ex.close()
        }
        client().complete("prompt", params(url))
        assertNotNull(capturedBody)
        assertTrue(capturedBody!!.contains("\"stop\":[]"), "MULTI_LINE 默认应发送空 stop")
    }

    @Test
    fun `single line stop tokens sends single newline in request body`() = runBlocking {
        var capturedBody: String? = null
        val url = startServer { ex ->
            capturedBody = String(ex.requestBody.readAllBytes(), Charsets.UTF_8)
            val bytes = """{"content":"x"}""".toByteArray()
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
            ex.close()
        }
        val singleLineParams = CompletionCallParams(
            serverUrl = url,
            nPredict = 32,
            temperature = 0.0,
            stopTokens = listOf("\n")
        )
        client().complete("prompt", singleLineParams)
        assertNotNull(capturedBody)
        assertTrue(capturedBody!!.contains("\"stop\":[\"\\n\"]"), "SINGLE_LINE 应发送 stop=[\\n]")
    }

    // ===== 第四阶段:cache_prompt =====

    @Test
    fun `cache_prompt true sent in request body when cachePrompt enabled`() = runBlocking {
        var capturedBody: String? = null
        val url = startServer { ex ->
            capturedBody = String(ex.requestBody.readAllBytes(), Charsets.UTF_8)
            val bytes = """{"content":"x"}""".toByteArray()
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
            ex.close()
        }
        val cacheParams = CompletionCallParams(
            serverUrl = url,
            nPredict = 32,
            temperature = 0.0,
            cachePrompt = true
        )
        client().complete("prompt", cacheParams)
        assertNotNull(capturedBody)
        assertTrue(
            capturedBody!!.contains("\"cache_prompt\":true"),
            "cachePrompt=true 时请求体应包含 cache_prompt:true"
        )
    }

    @Test
    fun `cache_prompt false sent in request body when setting disabled`() = runBlocking {
        var capturedBody: String? = null
        val url = startServer { ex ->
            capturedBody = String(ex.requestBody.readAllBytes(), Charsets.UTF_8)
            val bytes = """{"content":"x"}""".toByteArray()
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
            ex.close()
        }
        // 默认 cachePrompt=false
        client().complete("prompt", params(url))
        assertNotNull(capturedBody)
        assertTrue(
            capturedBody!!.contains("\"cache_prompt\":false"),
            "cachePrompt=false 时请求体应包含 cache_prompt:false"
        )
    }

    // ===== 第四阶段:流式补全 =====

    /**
     * SSE 流式服务端:把所有 SSE 事件一次性写入(带 Content-Length),
     * 避免分块传输在测试 HttpServer 下导致 ofLines 永不结束的问题。
     */
    private fun sseChunks(chunks: List<String>, finalStop: Boolean = true): (HttpExchange) -> Unit = { ex ->
        val sb = StringBuilder()
        for (chunk in chunks) {
            sb.append("data: ").append(chunk).append("\n\n")
        }
        if (finalStop) {
            sb.append("data: {\"content\":\"\",\"stop\":true}\n\n")
        }
        val bytes = sb.toString().toByteArray(Charsets.UTF_8)
        ex.responseHeaders.set("Content-Type", "text/event-stream")
        ex.sendResponseHeaders(200, bytes.size.toLong())
        ex.responseBody.use { it.write(bytes) }
        ex.close()
    }

    @Test
    fun `streaming emits tokens in order then Done`() = runBlocking {
        val url = startServer(sseChunks(listOf(
            """{"content":"hel","stop":false}""",
            """{"content":"lo","stop":false}""",
            """{"content":" world","stop":false}"""
        )))
        val events = client().completeStreaming("prompt", params(url)).toList()
        // 应为:Token("hel"), Token("lo"), Token(" world"), Done
        assertEquals(4, events.size)
        assertIs<StreamingEvent.Token>(events[0])
        assertEquals("hel", (events[0] as StreamingEvent.Token).content)
        assertIs<StreamingEvent.Token>(events[1])
        assertEquals("lo", (events[1] as StreamingEvent.Token).content)
        assertIs<StreamingEvent.Token>(events[2])
        assertEquals(" world", (events[2] as StreamingEvent.Token).content)
        assertIs<StreamingEvent.Done>(events[3])
    }

    @Test
    fun `streaming empty content chunks skipped`() = runBlocking {
        val url = startServer(sseChunks(listOf(
            """{"content":"","stop":false}""",
            """{"content":"x","stop":false}""",
            """{"content":"","stop":false}"""
        )))
        val events = client().completeStreaming("prompt", params(url)).toList()
        // 空 content 不 emit Token,只应有:Token("x"), Done
        assertEquals(2, events.size)
        assertIs<StreamingEvent.Token>(events[0])
        assertEquals("x", (events[0] as StreamingEvent.Token).content)
        assertIs<StreamingEvent.Done>(events[1])
    }

    @Test
    fun `streaming immediately done with no tokens`() = runBlocking {
        val url = startServer(sseChunks(emptyList(), finalStop = true))
        val events = client().completeStreaming("prompt", params(url)).toList()
        assertEquals(1, events.size)
        assertIs<StreamingEvent.Done>(events[0])
    }

    @Test
    fun `streaming final chunk emits cache metrics before Done`() = runBlocking {
        val finalChunk =
            """{"content":"","stop":true,"tokens_cached":159,"timings":{"cache_n":82,"prompt_n":1,"prompt_ms":68.792,"predicted_n":7,"predicted_ms":120.5,"draft_n":6,"draft_n_accepted":5}}"""
        val url = startServer(sseChunks(listOf(
            """{"content":"x","stop":false}""",
            finalChunk
        ), finalStop = false))

        val events = client().completeStreaming("prompt", params(url)).toList()

        assertEquals(3, events.size)
        assertIs<StreamingEvent.Token>(events[0])
        val metrics = assertIs<StreamingEvent.Metrics>(events[1]).metrics
        assertTrue(metrics.cacheHit)
        assertEquals(82, metrics.cacheTokens)
        assertEquals(1, metrics.evaluatedTokens)
        assertEquals(98, metrics.cacheHitPercent)
        assertIs<StreamingEvent.Done>(events[2])
    }

    @Test
    fun `streaming non 200 returns HttpError`() = runBlocking {
        val url = startServer(status(500, "boom"))
        val events = client().completeStreaming("prompt", params(url)).toList()
        assertEquals(1, events.size)
        val err = assertIs<StreamingEvent.HttpError>(events[0])
        assertEquals(500, err.code)
    }

    @Test
    fun `streaming broken SSE line skipped not fatal`() = runBlocking {
        val url = startServer(sseChunks(listOf(
            """{"content":"ok","stop":false}""",
            "{not valid json",
            """{"content":"!","stop":false}"""
        )))
        val events = client().completeStreaming("prompt", params(url)).toList()
        // 损坏行被跳过,应得:Token("ok"), Token("!"), Done
        assertEquals(3, events.size)
        assertIs<StreamingEvent.Token>(events[0])
        assertEquals("ok", (events[0] as StreamingEvent.Token).content)
        assertIs<StreamingEvent.Token>(events[1])
        assertEquals("!", (events[1] as StreamingEvent.Token).content)
        assertIs<StreamingEvent.Done>(events[2])
    }

    @Test
    fun `streaming sends stream true in request body`() = runBlocking {
        var capturedBody: String? = null
        val url = startServer { ex ->
            capturedBody = String(ex.requestBody.readAllBytes(), Charsets.UTF_8)
            val bytes = "data: {\"content\":\"x\",\"stop\":true}\n\n".toByteArray(Charsets.UTF_8)
            ex.responseHeaders.set("Content-Type", "text/event-stream")
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
            ex.close()
        }
        client().completeStreaming("prompt", params(url)).toList()
        assertNotNull(capturedBody)
        assertTrue(capturedBody!!.contains("\"stream\":true"), "流式请求应发送 stream:true")
    }

    @Test
    fun `cancelling streaming closes body blocked on next line`() = runBlocking {
        val tokenSeen = CompletableDeferred<Unit>()
        val releaseServer = CountDownLatch(1)
        val url = startServer { ex ->
            ex.responseHeaders.set("Content-Type", "text/event-stream")
            ex.sendResponseHeaders(200, 0)
            ex.responseBody.write("data: {\"content\":\"x\",\"stop\":false}\n\n".toByteArray())
            ex.responseBody.flush()
            releaseServer.await(10, TimeUnit.SECONDS)
            ex.close()
        }

        val job = launch {
            client().completeStreaming("prompt", params(url)).collect { event ->
                if (event is StreamingEvent.Token) tokenSeen.complete(Unit)
            }
        }
        try {
            withTimeout(3000) { tokenSeen.await() }
            val started = System.currentTimeMillis()
            job.cancel()
            withTimeout(2000) { job.join() }
            assertTrue(System.currentTimeMillis() - started < 1500)
        } finally {
            releaseServer.countDown()
        }
    }
}
