package com.llmidea.completion.rag

import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals

class EmbeddingServerRunnerTest {

    @TempDir
    lateinit var tempDir: Path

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
}
