package com.llmidea.completion.completion

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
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
}
