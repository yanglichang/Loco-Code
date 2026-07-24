package com.llmidea.completion.rag

import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class EmbeddingServerRunnerTest {

    @TempDir
    lateinit var tempDir: Path
    private var httpServer: HttpServer? = null

    @AfterTest
    fun tearDown() {
        httpServer?.stop(0)
    }

    @Test
    fun `finds llama server in batch working directory`() {
        val serverDir = Files.createDirectories(tempDir.resolve("llama-bin"))
        val server = Files.createFile(serverDir.resolve("llama-server.exe")).toFile()
        server.setExecutable(true)
        val script = tempDir.resolve("start-server.bat").toFile().apply {
            writeText(
                """
                @echo off
                cd /d "${serverDir.toAbsolutePath()}"
                llama-server.exe --port 8080
                """.trimIndent()
            )
        }

        val found = EmbeddingServerRunner.findLlamaServerFromBatchScript(
            script,
            listOf("llama-server.exe")
        )

        assertEquals(server.canonicalFile, found?.canonicalFile)
    }

    @Test
    fun `resolves batch script directory variable`() {
        val serverDir = Files.createDirectories(tempDir.resolve("runtime"))
        val server = Files.createFile(serverDir.resolve("llama-server.exe")).toFile()
        server.setExecutable(true)
        val script = tempDir.resolve("start-server.cmd").toFile().apply {
            writeText("pushd \"%~dp0runtime\"\nllama-server.exe --port 8080")
        }

        val found = EmbeddingServerRunner.findLlamaServerFromBatchScript(
            script,
            listOf("llama-server.exe")
        )

        assertEquals(server.canonicalFile, found?.canonicalFile)
    }

    @Test
    fun `embedding command keeps the model off the gpu`() {
        val model = File("bge-small.gguf")
        val command = EmbeddingServerRunner.buildCommand(
            "llama-server",
            model,
            8089
        )

        val gpuLayers = command.indexOf("--n-gpu-layers")
        assertTrue(gpuLayers >= 0)
        assertEquals("0", command[gpuLayers + 1])
        assertEquals("8089", command[command.indexOf("--port") + 1])
        assertTrue(
            EmbeddingServerRunner.matchesPluginEmbeddingProcess(
                command.drop(1).toTypedArray(),
                model,
                8089
            )
        )
        assertTrue(EmbeddingServerRunner.usesCpuOnly(command.toTypedArray()))
    }

    @Test
    fun `process matcher does not select completion or unrelated model servers`() {
        val model = File("bge-small.gguf")
        val completion = arrayOf(
            "--model", model.absolutePath,
            "--port", "8080"
        )
        val otherEmbedding = arrayOf(
            "--model", File("other.gguf").absolutePath,
            "--embedding",
            "--port", "8089"
        )

        assertFalse(
            EmbeddingServerRunner.matchesPluginEmbeddingProcess(completion, model, 8089)
        )
        assertFalse(
            EmbeddingServerRunner.matchesPluginEmbeddingProcess(otherEmbedding, model, 8089)
        )
    }

    @Test
    fun `probe accepts a strict llama cpp embedding endpoint`() {
        val port = startEmbeddingStub(
            """[{"index":0,"embedding":[[0.1,0.2,0.3]]}]"""
        )

        assertTrue(EmbeddingServerRunner.probeEmbeddingEndpoint(port))
    }

    @Test
    fun `probe rejects a legacy or non embedding endpoint`() {
        val port = startEmbeddingStub("""{"embedding":[0.1,0.2]}""")

        assertFalse(EmbeddingServerRunner.probeEmbeddingEndpoint(port))
    }

    private fun startEmbeddingStub(body: String): Int {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/embedding") { exchange ->
            exchange.requestBody.use { it.readAllBytes() }
            val bytes = body.toByteArray(Charsets.UTF_8)
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        httpServer = server
        return server.address.port
    }
}
