package com.llmidea.completion.rag

import com.llmidea.completion.ast.SourceRange
import com.llmidea.completion.graph.CodeGraph
import com.llmidea.completion.graph.EdgeKind
import com.llmidea.completion.graph.GraphEdge
import com.llmidea.completion.graph.GraphSymbol
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class EmbeddingStorePersistenceTest {

    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `replaceFile is searchable and survives restart`() {
        val databasePath = tempDir.resolve("round-trip.db")
        val state = fileState("src/Main.kt", contentHash = "hash-v1")
        val chunk = chunk(state.filePath, "main", "fun main() = println(\"hello\")")
        val vector = floatArrayOf(1f, 0.25f, -0.5f)

        val initialStore = EmbeddingStore(databasePath.toString())
        try {
            val fresh = initialStore.warmUp("profile-a")
            assertTrue(fresh.success)
            assertEquals(0, fresh.fileCount)
            assertEquals(0, fresh.chunkCount)
            assertTrue(initialStore.replaceFile(state, listOf(chunk to vector)))

            assertEquals(state, initialStore.fileState(state.filePath))
            assertEquals("main", initialStore.search(vector, topK = 1).single().chunk.symbol)
        } finally {
            initialStore.dispose()
        }

        val restoredStore = EmbeddingStore(databasePath.toString())
        try {
            val restored = restoredStore.warmUp("profile-a")
            assertTrue(restored.success)
            assertFalse(restored.resetForProfileChange)
            assertEquals(1, restored.fileCount)
            assertEquals(1, restored.chunkCount)
            assertEquals(state, restoredStore.fileState(state.filePath))
            assertEntryEquals(chunk, vector, restoredStore.fileEntries(state.filePath).single())
            assertEquals("main", restoredStore.search(vector, topK = 1).single().chunk.symbol)
        } finally {
            restoredStore.dispose()
        }
    }

    @Test
    fun `updateFileState preserves vectors in memory and database`() {
        val databasePath = tempDir.resolve("state-update.db")
        val originalState = fileState("src/Updated.kt", contentHash = "before")
        val updatedState = originalState.copy(
            fileSize = 512L,
            modifiedAt = 2_000L,
            contentHash = "after",
            indexedAt = 3_000L
        )
        val chunk = chunk(originalState.filePath, "updated", "fun updated() = Unit")
        val vector = floatArrayOf(0.5f, 1f)

        val store = EmbeddingStore(databasePath.toString())
        try {
            assertTrue(store.warmUp("profile-a").success)
            assertTrue(store.replaceFile(originalState, listOf(chunk to vector)))

            assertTrue(store.updateFileState(updatedState))

            assertEquals(updatedState, store.fileState(updatedState.filePath))
            assertEntryEquals(chunk, vector, store.fileEntries(updatedState.filePath).single())
            assertEquals("updated", store.search(vector, topK = 1).single().chunk.symbol)
        } finally {
            store.dispose()
        }

        val restoredStore = EmbeddingStore(databasePath.toString())
        try {
            val restored = restoredStore.warmUp("profile-a")
            assertTrue(restored.success)
            assertEquals(1, restored.chunkCount)
            assertEquals(updatedState, restoredStore.fileState(updatedState.filePath))
            assertEntryEquals(chunk, vector, restoredStore.fileEntries(updatedState.filePath).single())
        } finally {
            restoredStore.dispose()
        }
    }

    @Test
    fun `deleteByFile removes memory and persistent data`() {
        val databasePath = tempDir.resolve("delete.db")
        val state = fileState("src/DeleteMe.kt", contentHash = "delete-me")
        val chunk = chunk(state.filePath, "deleteMe", "fun deleteMe() = Unit")
        val vector = floatArrayOf(1f, 1f)

        val store = EmbeddingStore(databasePath.toString())
        try {
            assertTrue(store.warmUp("profile-a").success)
            assertTrue(store.replaceFile(state, listOf(chunk to vector)))

            assertTrue(store.deleteByFile(state.filePath))

            assertNull(store.fileState(state.filePath))
            assertTrue(store.fileEntries(state.filePath).isEmpty())
            assertTrue(store.search(vector, topK = 1).isEmpty())
            assertEquals(0, store.chunkCount())
        } finally {
            store.dispose()
        }

        val restoredStore = EmbeddingStore(databasePath.toString())
        try {
            val restored = restoredStore.warmUp("profile-a")
            assertTrue(restored.success)
            assertEquals(0, restored.fileCount)
            assertEquals(0, restored.chunkCount)
            assertNull(restoredStore.fileState(state.filePath))
            assertTrue(restoredStore.fileEntries(state.filePath).isEmpty())
        } finally {
            restoredStore.dispose()
        }
    }

    @Test
    fun `profile fingerprint change clears active v2 data`() {
        val databasePath = tempDir.resolve("profile-change.db")
        val state = fileState("src/Profile.kt", contentHash = "profile-data")
        val chunk = chunk(state.filePath, "profile", "fun profile() = Unit")
        val vector = floatArrayOf(0f, 1f)

        val oldProfileStore = EmbeddingStore(databasePath.toString())
        try {
            assertTrue(oldProfileStore.warmUp("profile-old").success)
            assertTrue(oldProfileStore.replaceFile(state, listOf(chunk to vector)))
        } finally {
            oldProfileStore.dispose()
        }

        val newProfileStore = EmbeddingStore(databasePath.toString())
        try {
            val reset = newProfileStore.warmUp("profile-new")

            assertTrue(reset.success)
            assertTrue(reset.resetForProfileChange)
            assertEquals(0, reset.fileCount)
            assertEquals(0, reset.chunkCount)
            assertTrue(newProfileStore.fileStates().isEmpty())
            assertTrue(newProfileStore.fileEntries(state.filePath).isEmpty())
            assertTrue(newProfileStore.search(vector, topK = 1).isEmpty())
        } finally {
            newProfileStore.dispose()
        }

        connect(databasePath).use { database ->
            assertEquals(0, rowCount(database, "indexed_files"))
            assertEquals(0, rowCount(database, "code_chunks"))
        }
    }

    @Test
    fun `graph survives restart and embedding profile reset`() {
        val databasePath = tempDir.resolve("graph-round-trip.db")
        val filePath = "src/OrderService.kt"
        val graph = CodeGraph(
            symbols = mapOf(
                "OrderService.create" to GraphSymbol(
                    "OrderService.create",
                    "method",
                    filePath,
                    SourceRange(3, 8)
                ),
                "OrderRepository.save" to GraphSymbol(
                    "OrderRepository.save",
                    "method",
                    filePath,
                    SourceRange(10, 12)
                )
            ),
            edges = listOf(
                GraphEdge("OrderService.create", "OrderRepository.save", EdgeKind.CALL)
            )
        )

        EmbeddingStore(databasePath.toString()).also { store ->
            try {
                assertTrue(store.warmUp("profile-a").success)
                assertTrue(store.replaceGraphFile(filePath, "graph-hash", graph))
            } finally {
                store.dispose()
            }
        }

        EmbeddingStore(databasePath.toString()).also { store ->
            try {
                val warmed = store.warmUp("profile-b")
                assertTrue(warmed.success)
                assertTrue(warmed.resetForProfileChange)
                assertEquals(1, warmed.graphFileCount)
                assertEquals(2, warmed.symbolCount)
                assertEquals(1, warmed.edgeCount)
                assertEquals(graph, store.graphFile(filePath)?.graph)
            } finally {
                store.dispose()
            }
        }
    }

    @Test
    fun `deleteByFile removes graph and rag together`() {
        val databasePath = tempDir.resolve("delete-project-cache.db")
        val state = fileState("src/DeleteCache.kt", contentHash = "delete-cache")
        val chunk = chunk(state.filePath, "DeleteCache.run", "fun run() = Unit")
        val graph = CodeGraph(
            symbols = mapOf(
                "DeleteCache.run" to GraphSymbol(
                    "DeleteCache.run",
                    "method",
                    state.filePath,
                    SourceRange(0, 0)
                )
            )
        )
        val store = EmbeddingStore(databasePath.toString())
        try {
            assertTrue(store.warmUp("profile-a").success)
            assertTrue(store.replaceFile(state, listOf(chunk to floatArrayOf(1f, 0f))))
            assertTrue(store.replaceGraphFile(state.filePath, state.contentHash, graph))

            assertTrue(store.deleteByFile(state.filePath))

            assertNull(store.fileState(state.filePath))
            assertNull(store.graphFile(state.filePath))
        } finally {
            store.dispose()
        }
    }

    @Test
    fun `legacy code_chunks table is preserved without loading unknown vectors`() {
        val databasePath = tempDir.resolve("legacy.db")
        val legacyChunk = chunk("src/Legacy.kt", "legacy", "fun legacy() = Unit")
        val legacyVector = floatArrayOf(1f, 0f)
        createLegacyDatabase(databasePath, legacyChunk, legacyVector)

        val store = EmbeddingStore(databasePath.toString())
        try {
            val warmed = store.warmUp("current-profile")

            assertTrue(warmed.success)
            assertFalse(warmed.resetForProfileChange)
            assertEquals(0, warmed.fileCount)
            assertEquals(0, warmed.chunkCount)
            assertTrue(store.fileStates().isEmpty())
            assertTrue(store.fileEntries(legacyChunk.filePath).isEmpty())
            assertTrue(store.search(legacyVector, topK = 1).isEmpty())
        } finally {
            store.dispose()
        }

        connect(databasePath).use { database ->
            val legacyTables = database.prepareStatement(
                "SELECT name FROM sqlite_master " +
                    "WHERE type = 'table' AND name LIKE 'code_chunks_legacy_v1_%' ORDER BY name"
            ).use { statement ->
                statement.executeQuery().use { rows ->
                    buildList {
                        while (rows.next()) add(rows.getString(1))
                    }
                }
            }

            assertEquals(listOf("code_chunks_legacy_v1_1"), legacyTables)
            assertEquals(1, rowCount(database, legacyTables.single()))
            assertEquals(0, rowCount(database, "code_chunks"))
        }
    }

    private fun fileState(filePath: String, contentHash: String): IndexedFileState {
        return IndexedFileState(
            filePath = filePath,
            fileSize = 128L,
            modifiedAt = 1_000L,
            contentHash = contentHash,
            language = "kotlin",
            indexedAt = 1_500L
        )
    }

    private fun chunk(filePath: String, symbol: String, code: String): CodeChunk {
        return CodeChunk(
            filePath = filePath,
            symbol = symbol,
            summary = "Summary for $symbol",
            code = code,
            lineStart = 2,
            lineEnd = 4,
            language = "kotlin"
        )
    }

    private fun assertEntryEquals(
        expectedChunk: CodeChunk,
        expectedVector: FloatArray,
        actual: Pair<CodeChunk, FloatArray>
    ) {
        assertEquals(expectedChunk.copy(id = actual.first.id), actual.first)
        assertContentEquals(expectedVector, actual.second)
    }

    private fun createLegacyDatabase(
        databasePath: Path,
        chunk: CodeChunk,
        vector: FloatArray
    ) {
        connect(databasePath).use { database ->
            database.createStatement().use { statement ->
                statement.execute(
                    """
                    CREATE TABLE code_chunks(
                        id INTEGER PRIMARY KEY,
                        file_path TEXT NOT NULL,
                        symbol TEXT,
                        summary TEXT,
                        code TEXT NOT NULL,
                        embedding BLOB NOT NULL,
                        dim INTEGER NOT NULL,
                        line_start INTEGER,
                        line_end INTEGER,
                        language TEXT,
                        indexed_at INTEGER
                    )
                    """.trimIndent()
                )
            }
            database.prepareStatement(
                """
                INSERT INTO code_chunks
                (file_path, symbol, summary, code, embedding, dim, line_start, line_end, language, indexed_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """.trimIndent()
            ).use { statement ->
                statement.setString(1, chunk.filePath)
                statement.setString(2, chunk.symbol)
                statement.setString(3, chunk.summary)
                statement.setString(4, chunk.code)
                statement.setBytes(5, EmbeddingStore.floatArrayToBytes(vector))
                statement.setInt(6, vector.size)
                statement.setInt(7, chunk.lineStart)
                statement.setInt(8, chunk.lineEnd)
                statement.setString(9, chunk.language)
                statement.setLong(10, 500L)
                statement.executeUpdate()
            }
        }
    }

    private fun connect(databasePath: Path): Connection {
        Class.forName("org.sqlite.JDBC")
        return DriverManager.getConnection("jdbc:sqlite:${databasePath.toAbsolutePath()}")
    }

    private fun rowCount(database: Connection, tableName: String): Int {
        return database.createStatement().use { statement ->
            statement.executeQuery("SELECT COUNT(*) FROM $tableName").use { rows ->
                rows.next()
                rows.getInt(1)
            }
        }
    }
}
