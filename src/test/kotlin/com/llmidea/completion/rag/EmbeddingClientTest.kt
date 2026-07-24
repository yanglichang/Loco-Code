package com.llmidea.completion.rag

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import java.net.InetSocketAddress
import java.sql.DriverManager
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.assertIs

/**
 * EmbeddingClient HTTP 行为集成测试,使用 JDK 内置 [HttpServer] 桩服务,不依赖平台。
 *
 * 覆盖 llama.cpp 当前二维数组协议、损坏响应、4xx/5xx,以及向量解析正确性。
 */
class EmbeddingClientTest {

    private var server: HttpServer? = null
    private val handlerRef = AtomicReference<(HttpExchange) -> Unit> { }

    private fun startServer(handler: (HttpExchange) -> Unit): String {
        val srv = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        handlerRef.set(handler)
        srv.createContext("/embedding") { ex ->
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

    private fun client() = EmbeddingClient()

    @Test
    fun `200 with embedding returns Ok`() = runBlocking {
        val url = startServer(ok(
            """[{"index":0,"embedding":[[0.1,0.2,0.3,0.4]]}]"""
        ))
        val r = client().embed("test code", url)
        assertIs<EmbeddingResponse.Ok>(r)
        assertEquals(4, r.embedding.size)
        assertEquals(0.1f, r.embedding[0])
        assertEquals(0.4f, r.embedding[3])
    }

    @Test
    fun `200 with empty top level array returns ProtocolError`() = runBlocking {
        val url = startServer(ok("""[]"""))
        val result = assertIs<EmbeddingResponse.ProtocolError>(client().embed("test", url))
        assertTrue(result.message.contains("empty_result_array"))
    }

    @Test
    fun `200 without index zero returns ProtocolError`() = runBlocking {
        val url = startServer(ok("""[{"index":1,"embedding":[[0.1]]}]"""))
        val result = assertIs<EmbeddingResponse.ProtocolError>(client().embed("test", url))
        assertTrue(result.message.contains("missing_index_0"))
    }

    @Test
    fun `200 with empty embedding array returns ProtocolError`() = runBlocking {
        val url = startServer(ok("""[{"index":0,"embedding":[]}]"""))
        val result = assertIs<EmbeddingResponse.ProtocolError>(client().embed("test", url))
        assertTrue(result.message.contains("empty_embedding_array"))
    }

    @Test
    fun `200 with empty embedding vector returns ProtocolError`() = runBlocking {
        val url = startServer(ok("""[{"index":0,"embedding":[[]]}]"""))
        val result = assertIs<EmbeddingResponse.ProtocolError>(client().embed("test", url))
        assertTrue(result.message.contains("empty_embedding_vector"))
    }

    @Test
    fun `legacy object response is rejected`() = runBlocking {
        val url = startServer(ok("""{"embedding":[0.1,0.2]}"""))
        val result = assertIs<EmbeddingResponse.ProtocolError>(client().embed("test", url))
        assertTrue(result.message.contains("top_level_not_array"))
    }

    @Test
    fun `200 with non finite vector value returns ProtocolError`() = runBlocking {
        val url = startServer(ok("""[{"index":0,"embedding":[[0.1,NaN]]}]"""))
        val result = assertIs<EmbeddingResponse.ProtocolError>(client().embed("test", url))
        assertTrue(result.message.contains("embedding_value"))
    }

    @Test
    fun `200 with broken json returns ProtocolError`() = runBlocking {
        val url = startServer(ok("""{not valid json"""))
        val r = client().embed("test", url)
        assertIs<EmbeddingResponse.ProtocolError>(r)
    }

    @Test
    fun `400 returns HttpError`() = runBlocking {
        val url = startServer(status(400, "bad request"))
        val r = client().embed("test", url)
        assertIs<EmbeddingResponse.HttpError>(r)
        assertEquals(400, r.code)
    }

    @Test
    fun `500 returns HttpError`() = runBlocking {
        val url = startServer(status(500, "internal error"))
        val r = client().embed("test", url)
        assertIs<EmbeddingResponse.HttpError>(r)
        assertEquals(500, r.code)
    }

    @Test
    fun `connection refused returns ConnectError`() = runBlocking {
        // Use a port that's almost certainly not listening
        val r = client().embed("test", "http://127.0.0.1:1")
        assertIs<EmbeddingResponse.ConnectError>(r)
    }

    @Test
    fun `cosine similarity identical vectors returns 1`() {
        val a = floatArrayOf(0.1f, 0.2f, 0.3f)
        val b = floatArrayOf(0.1f, 0.2f, 0.3f)
        val sim = EmbeddingStore.cosineSimilarity(a, b)
        assertEquals(1.0f, sim, 0.0001f)
    }

    @Test
    fun `cosine similarity orthogonal vectors returns 0`() {
        val a = floatArrayOf(1f, 0f)
        val b = floatArrayOf(0f, 1f)
        val sim = EmbeddingStore.cosineSimilarity(a, b)
        assertEquals(0.0f, sim, 0.0001f)
    }

    @Test
    fun `cosine similarity different size returns 0`() {
        val a = floatArrayOf(1f, 2f, 3f)
        val b = floatArrayOf(1f, 2f)
        val sim = EmbeddingStore.cosineSimilarity(a, b)
        assertEquals(0.0f, sim)
    }

    @Test
    fun `floatArrayToBytes and bytesToFloatArray roundtrip`() {
        val original = floatArrayOf(0.1f, -0.2f, 0.3f, 0.0f)
        val bytes = EmbeddingStore.floatArrayToBytes(original)
        val restored = EmbeddingStore.bytesToFloatArray(bytes, original.size)
        assertEquals(original.size, restored.size)
        for (i in original.indices) {
            assertEquals(original[i], restored[i], 0.0001f)
        }
    }

    @Test
    fun `bytesToFloatArray null or short returns empty`() {
        assertTrue(EmbeddingStore.bytesToFloatArray(null, 4).isEmpty())
        assertTrue(EmbeddingStore.bytesToFloatArray(byteArrayOf(1, 2), 4).isEmpty())
    }

    @Test
    fun `sqlite driver can be loaded explicitly from plugin classpath`() {
        Class.forName("org.sqlite.JDBC")
        DriverManager.getConnection("jdbc:sqlite::memory:").use { connection ->
            assertTrue(connection.isValid(1))
        }
    }
}
