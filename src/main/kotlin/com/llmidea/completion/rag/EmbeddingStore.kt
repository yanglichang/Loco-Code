package com.llmidea.completion.rag

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.project.Project
import com.llmidea.completion.ast.SourceRange
import com.llmidea.completion.graph.CodeGraph
import com.llmidea.completion.graph.EdgeKind
import com.llmidea.completion.graph.GraphEdge
import com.llmidea.completion.graph.GraphSymbol
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.sql.Connection
import java.sql.DriverManager
import java.sql.SQLException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.sqrt

data class CodeChunk(
    val id: Long? = null,
    val filePath: String,
    val symbol: String?,
    val summary: String?,
    val code: String,
    val lineStart: Int,
    val lineEnd: Int,
    val language: String
)

data class ScoredChunk(val chunk: CodeChunk, val score: Float)

data class IndexedFileState(
    val filePath: String,
    val fileSize: Long,
    val modifiedAt: Long,
    val contentHash: String,
    val language: String,
    val indexedAt: Long = System.currentTimeMillis()
)

data class IndexWarmUpResult(
    val success: Boolean,
    val fileCount: Int = 0,
    val chunkCount: Int = 0,
    val graphFileCount: Int = 0,
    val symbolCount: Int = 0,
    val edgeCount: Int = 0,
    val resetForProfileChange: Boolean = false,
    val reason: String = ""
)

data class PersistentGraphFile(
    val contentHash: String,
    val graph: CodeGraph
)

/**
 * Project-level persistent RAG store.
 *
 * SQLite is only used for startup warm-up and background index writes. Completion
 * queries use [memoryIndex] directly and never fall back to database reads.
 */
class EmbeddingStore private constructor(
    private val project: Project?,
    private val databasePathOverride: String?
) : Disposable {

    constructor(project: Project) : this(project, null)

    internal constructor(databasePath: String) : this(null, databasePath)

    private val log = logger<EmbeddingStore>()
    private val dbLock = Any()
    private val memoryIndex = InMemoryVectorIndex()
    private val fileStates = AtomicReference<Map<String, IndexedFileState>>(emptyMap())
    private val graphFiles = AtomicReference<Map<String, PersistentGraphFile>>(emptyMap())
    private val warmedUp = AtomicBoolean(false)

    @Volatile
    private var connection: Connection? = null

    private val dbPath: String by lazy {
        databasePathOverride ?: run {
            val currentProject = requireNotNull(project)
            val dir = File(PathManager.getSystemPath(), "llmidea-rag/${currentProject.locationHash}")
                .apply { mkdirs() }
            File(dir, "index.db").absolutePath
        }
    }

    fun warmUp(profileFingerprint: String): IndexWarmUpResult = synchronized(dbLock) {
        try {
            val db = conn()
            val storedProfile = readMeta(db, PROFILE_KEY)
            val resetForProfileChange = storedProfile != null && storedProfile != profileFingerprint
            if (resetForProfileChange) {
                db.createStatement().use { it.executeUpdate("DELETE FROM indexed_files") }
                deleteMeta(db, DIMENSION_KEY)
            }
            if (storedProfile != profileFingerprint) writeMeta(db, PROFILE_KEY, profileFingerprint)

            val states = loadFileStates(db)
            val expectedDimension = readMeta(db, DIMENSION_KEY)?.toIntOrNull()
            val loadedVectors = loadVectors(db, expectedDimension)
            if (expectedDimension == null && loadedVectors.dimension != null) {
                writeMeta(db, DIMENSION_KEY, loadedVectors.dimension.toString())
            }
            val entriesByFile = loadedVectors.entriesByFile
            val invalidFiles = (states.keys - entriesByFile.keys) + loadedVectors.invalidFiles
            for (filePath in invalidFiles) {
                db.prepareStatement("DELETE FROM indexed_files WHERE file_path = ?").use { statement ->
                    statement.setString(1, filePath)
                    statement.executeUpdate()
                }
            }
            val validStates = states.filterKeys(entriesByFile::containsKey)
            val loadedGraphs = loadGraphFiles(db)
            memoryIndex.clear()
            for ((filePath, entries) in entriesByFile) memoryIndex.replaceFile(filePath, entries)
            fileStates.set(validStates)
            graphFiles.set(loadedGraphs)
            warmedUp.set(true)
            log.info(
                "RAG index warmed: files=${validStates.size}, chunks=${memoryIndex.chunkCount()}, " +
                    "graphFiles=${loadedGraphs.size}, symbols=${loadedGraphs.values.sumOf { it.graph.symbols.size }}, " +
                    "edges=${loadedGraphs.values.sumOf { it.graph.edges.size }}, profileReset=$resetForProfileChange"
            )
            IndexWarmUpResult(
                success = true,
                fileCount = validStates.size,
                chunkCount = memoryIndex.chunkCount(),
                graphFileCount = loadedGraphs.size,
                symbolCount = loadedGraphs.values.sumOf { it.graph.symbols.size },
                edgeCount = loadedGraphs.values.sumOf { it.graph.edges.size },
                resetForProfileChange = resetForProfileChange
            )
        } catch (e: Exception) {
            memoryIndex.clear()
            fileStates.set(emptyMap())
            graphFiles.set(emptyMap())
            warmedUp.set(false)
            log.warn("RAG index warm-up failed: ${e.message}")
            IndexWarmUpResult(success = false, reason = e.message ?: "unknown error")
        }
    }

    fun isWarmedUp(): Boolean = warmedUp.get()

    fun hasData(): Boolean = warmedUp.get() && !memoryIndex.isEmpty()

    fun chunkCount(): Int = memoryIndex.chunkCount()

    fun fileStates(): Map<String, IndexedFileState> = fileStates.get()

    fun fileState(filePath: String): IndexedFileState? = fileStates.get()[filePath]

    fun fileEntries(filePath: String): List<Pair<CodeChunk, FloatArray>> =
        memoryIndex.fileEntries(filePath)

    fun graphFiles(): Map<String, PersistentGraphFile> = graphFiles.get()

    fun graphFile(filePath: String): PersistentGraphFile? = graphFiles.get()[filePath]

    fun chunksForSymbols(
        symbolNames: Collection<String>,
        excludeFilePath: String? = null,
        maxResults: Int = 8
    ): List<CodeChunk> = memoryIndex.chunksForSymbols(symbolNames, excludeFilePath, maxResults)

    fun search(
        query: FloatArray,
        topK: Int,
        excludeFilePath: String? = null
    ): List<ScoredChunk> = memoryIndex.search(query, topK, excludeFilePath)

    fun replaceFile(
        state: IndexedFileState,
        entries: List<Pair<CodeChunk, FloatArray>>
    ): Boolean {
        if (entries.isEmpty()) return deleteByFile(state.filePath)
        val vectorDimension = validatedDimension(entries) ?: run {
            log.warn("EmbeddingStore rejected invalid vectors for ${state.filePath}")
            return false
        }
        val committed = synchronized(dbLock) {
            val db = try {
                conn()
            } catch (e: SQLException) {
                log.warn("EmbeddingStore open failed: ${e.message}")
                return@synchronized false
            }
            val storedDimension = readMeta(db, DIMENSION_KEY)?.toIntOrNull()
            if (storedDimension != null && storedDimension != vectorDimension) {
                log.warn(
                    "EmbeddingStore rejected dimension $vectorDimension for ${state.filePath}; " +
                        "active index dimension is $storedDimension"
                )
                return@synchronized false
            }
            if (storedDimension == null) writeMeta(db, DIMENSION_KEY, vectorDimension.toString())
            val previousAutoCommit = db.autoCommit
            try {
                db.autoCommit = false
                upsertFileState(db, state)
                db.prepareStatement("DELETE FROM code_chunks WHERE file_path = ?").use { statement ->
                    statement.setString(1, state.filePath)
                    statement.executeUpdate()
                }
                db.prepareStatement(
                    """
                    INSERT INTO code_chunks
                    (file_path, ordinal, symbol, summary, code, code_hash, embedding, dim,
                     line_start, line_end, language)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """.trimIndent()
                ).use { statement ->
                    entries.forEachIndexed { ordinal, (chunk, vector) ->
                        statement.setString(1, state.filePath)
                        statement.setInt(2, ordinal)
                        statement.setString(3, chunk.symbol)
                        statement.setString(4, chunk.summary)
                        statement.setString(5, chunk.code)
                        statement.setString(6, sha256(chunk.code))
                        statement.setBytes(7, floatArrayToBytes(vector))
                        statement.setInt(8, vector.size)
                        statement.setInt(9, chunk.lineStart)
                        statement.setInt(10, chunk.lineEnd)
                        statement.setString(11, chunk.language)
                        statement.addBatch()
                    }
                    statement.executeBatch()
                }
                db.commit()
                true
            } catch (e: SQLException) {
                try {
                    db.rollback()
                } catch (_: SQLException) {
                    // Ignore rollback failure; the original error is more useful.
                }
                log.warn("EmbeddingStore replaceFile failed: ${e.message}")
                false
            } finally {
                try {
                    db.autoCommit = previousAutoCommit
                } catch (_: SQLException) {
                    // Connection will be recreated if it became unusable.
                }
            }
        }
        if (!committed) return false

        memoryIndex.replaceFile(state.filePath, entries)
        updateFileStateSnapshot(state)
        return true
    }

    /** Compatibility entry point for callers that have not supplied a file fingerprint yet. */
    fun replaceFile(filePath: String, entries: List<Pair<CodeChunk, FloatArray>>): Boolean {
        val existing = fileState(filePath)
        val state = existing ?: IndexedFileState(
            filePath = filePath,
            fileSize = entries.sumOf { it.first.code.length }.toLong(),
            modifiedAt = 0L,
            contentHash = sha256(entries.joinToString("\n") { it.first.code }),
            language = entries.firstOrNull()?.first?.language.orEmpty()
        )
        return replaceFile(state, entries)
    }

    /**
     * 原子替换一个文件的持久化图谱。Graph 与 embedding 独立提交：
     * embedding 服务不可用时，调用关系仍然可以立即进入项目缓存。
     */
    fun replaceGraphFile(filePath: String, contentHash: String, graph: CodeGraph): Boolean {
        if (filePath.isBlank()) return false
        val committed = synchronized(dbLock) {
            val db = try {
                conn()
            } catch (e: SQLException) {
                log.warn("Graph store open failed: ${e.message}")
                return@synchronized false
            }
            val previousAutoCommit = db.autoCommit
            try {
                db.autoCommit = false
                db.prepareStatement(
                    """
                    INSERT INTO graph_files(file_path, content_hash, updated_at)
                    VALUES (?, ?, ?)
                    ON CONFLICT(file_path) DO UPDATE SET
                        content_hash = excluded.content_hash,
                        updated_at = excluded.updated_at
                    """.trimIndent()
                ).use { statement ->
                    statement.setString(1, filePath)
                    statement.setString(2, contentHash)
                    statement.setLong(3, System.currentTimeMillis())
                    statement.executeUpdate()
                }
                db.prepareStatement("DELETE FROM graph_edges WHERE source_file = ?").use { statement ->
                    statement.setString(1, filePath)
                    statement.executeUpdate()
                }
                db.prepareStatement("DELETE FROM graph_symbols WHERE file_path = ?").use { statement ->
                    statement.setString(1, filePath)
                    statement.executeUpdate()
                }
                db.prepareStatement(
                    """
                    INSERT INTO graph_symbols
                    (file_path, symbol_key, name, kind, start_line, end_line)
                    VALUES (?, ?, ?, ?, ?, ?)
                    """.trimIndent()
                ).use { statement ->
                    for ((key, symbol) in graph.symbols) {
                        statement.setString(1, filePath)
                        statement.setString(2, key)
                        statement.setString(3, symbol.name)
                        statement.setString(4, symbol.kind)
                        statement.setInt(5, symbol.range.startLine)
                        statement.setInt(6, symbol.range.endLine)
                        statement.addBatch()
                    }
                    statement.executeBatch()
                }
                db.prepareStatement(
                    """
                    INSERT INTO graph_edges
                    (source_file, from_symbol, to_symbol, kind)
                    VALUES (?, ?, ?, ?)
                    """.trimIndent()
                ).use { statement ->
                    for (edge in graph.edges) {
                        statement.setString(1, filePath)
                        statement.setString(2, edge.from)
                        statement.setString(3, edge.to)
                        statement.setString(4, edge.kind.name)
                        statement.addBatch()
                    }
                    statement.executeBatch()
                }
                db.commit()
                true
            } catch (e: SQLException) {
                try {
                    db.rollback()
                } catch (_: SQLException) {
                    // Keep the original failure.
                }
                log.warn("Graph replace failed for $filePath: ${e.message}")
                false
            } finally {
                try {
                    db.autoCommit = previousAutoCommit
                } catch (_: SQLException) {
                    // Connection will be recreated if needed.
                }
            }
        }
        if (!committed) return false
        updateGraphSnapshot(filePath, PersistentGraphFile(contentHash, graph))
        return true
    }

    /** 只删除 RAG 数据，保留同一文件已经可用的 Graph。 */
    fun deleteRagByFile(filePath: String): Boolean {
        val deleted = synchronized(dbLock) {
            try {
                conn().prepareStatement("DELETE FROM indexed_files WHERE file_path = ?").use { statement ->
                    statement.setString(1, filePath)
                    statement.executeUpdate()
                }
                true
            } catch (e: SQLException) {
                log.warn("EmbeddingStore delete RAG file failed: ${e.message}")
                false
            }
        }
        if (deleted) {
            memoryIndex.removeFile(filePath)
            removeFileStateSnapshot(filePath)
        }
        return deleted
    }

    fun updateFileState(state: IndexedFileState): Boolean {
        val updated = synchronized(dbLock) {
            try {
                upsertFileState(conn(), state)
                true
            } catch (e: SQLException) {
                log.warn("EmbeddingStore updateFileState failed: ${e.message}")
                false
            }
        }
        if (updated) updateFileStateSnapshot(state)
        return updated
    }

    fun deleteByFile(filePath: String): Boolean {
        val deleted = synchronized(dbLock) {
            try {
                val db = conn()
                val previousAutoCommit = db.autoCommit
                try {
                    db.autoCommit = false
                    db.prepareStatement("DELETE FROM indexed_files WHERE file_path = ?").use { statement ->
                        statement.setString(1, filePath)
                        statement.executeUpdate()
                    }
                    db.prepareStatement("DELETE FROM graph_files WHERE file_path = ?").use { statement ->
                        statement.setString(1, filePath)
                        statement.executeUpdate()
                    }
                    db.commit()
                } catch (e: SQLException) {
                    try {
                        db.rollback()
                    } catch (_: SQLException) {
                        // Keep the original failure.
                    }
                    throw e
                } finally {
                    db.autoCommit = previousAutoCommit
                }
                true
            } catch (e: SQLException) {
                log.warn("EmbeddingStore deleteByFile failed: ${e.message}")
                false
            }
        }
        if (deleted) {
            memoryIndex.removeFile(filePath)
            removeFileStateSnapshot(filePath)
            removeGraphSnapshot(filePath)
        }
        return deleted
    }

    fun deleteFilesNotIn(filePaths: Set<String>) {
        val stale = (fileStates.get().keys + graphFiles.get().keys)
            .filterNot(filePaths::contains)
            .distinct()
        for (path in stale) deleteByFile(path)
    }

    fun clear() {
        val cleared = synchronized(dbLock) {
            try {
                conn().createStatement().use {
                    it.executeUpdate("DELETE FROM indexed_files")
                    it.executeUpdate("DELETE FROM graph_files")
                }
                true
            } catch (e: SQLException) {
                log.warn("EmbeddingStore clear failed: ${e.message}")
                false
            }
        }
        if (cleared) {
            memoryIndex.clear()
            fileStates.set(emptyMap())
            graphFiles.set(emptyMap())
            synchronized(dbLock) {
                try {
                    deleteMeta(conn(), DIMENSION_KEY)
                } catch (e: SQLException) {
                    log.warn("EmbeddingStore dimension reset failed: ${e.message}")
                }
            }
        }
    }

    private fun conn(): Connection {
        connection?.let { if (!it.isClosed) return it }
        try {
            Class.forName("org.sqlite.JDBC", true, javaClass.classLoader)
        } catch (e: ClassNotFoundException) {
            throw SQLException("SQLite JDBC driver is not available", e)
        }
        return DriverManager.getConnection("jdbc:sqlite:$dbPath").also { db ->
            configure(db)
            migrate(db)
            connection = db
        }
    }

    private fun configure(db: Connection) {
        db.createStatement().use { statement ->
            statement.execute("PRAGMA foreign_keys = ON")
            statement.execute("PRAGMA journal_mode = WAL")
            statement.execute("PRAGMA synchronous = NORMAL")
            statement.execute("PRAGMA busy_timeout = 5000")
        }
    }

    private fun migrate(db: Connection) {
        val version = db.createStatement().use { statement ->
            statement.executeQuery("PRAGMA user_version").use { result ->
                if (result.next()) result.getInt(1) else 0
            }
        }
        if (version > SCHEMA_VERSION) {
            throw SQLException("RAG index schema $version is newer than supported $SCHEMA_VERSION")
        }

        val previousAutoCommit = db.autoCommit
        try {
            db.autoCommit = false
            if (tableExists(db, "code_chunks") && !columnExists(db, "code_chunks", "ordinal")) {
                val legacyName = nextLegacyTableName(db)
                db.createStatement().use {
                    it.execute("ALTER TABLE code_chunks RENAME TO $legacyName")
                }
                log.info("Legacy RAG table preserved as $legacyName")
            }
            createSchema(db)
            db.createStatement().use { it.execute("PRAGMA user_version = $SCHEMA_VERSION") }
            db.commit()
        } catch (e: SQLException) {
            try {
                db.rollback()
            } catch (_: SQLException) {
                // Ignore rollback failure.
            }
            throw e
        } finally {
            db.autoCommit = previousAutoCommit
        }
    }

    private fun createSchema(db: Connection) {
        db.createStatement().use { statement ->
            statement.execute(
                """
                CREATE TABLE IF NOT EXISTS rag_meta(
                    meta_key TEXT PRIMARY KEY,
                    meta_value TEXT NOT NULL
                )
                """.trimIndent()
            )
            statement.execute(
                """
                CREATE TABLE IF NOT EXISTS indexed_files(
                    file_path TEXT PRIMARY KEY,
                    file_size INTEGER NOT NULL,
                    modified_at INTEGER NOT NULL,
                    content_hash TEXT NOT NULL,
                    language TEXT NOT NULL,
                    indexed_at INTEGER NOT NULL
                )
                """.trimIndent()
            )
            statement.execute(
                """
                CREATE TABLE IF NOT EXISTS code_chunks(
                    id INTEGER PRIMARY KEY,
                    file_path TEXT NOT NULL,
                    ordinal INTEGER NOT NULL,
                    symbol TEXT,
                    summary TEXT,
                    code TEXT NOT NULL,
                    code_hash TEXT NOT NULL,
                    embedding BLOB NOT NULL,
                    dim INTEGER NOT NULL CHECK(dim > 0),
                    line_start INTEGER NOT NULL,
                    line_end INTEGER NOT NULL,
                    language TEXT NOT NULL,
                    UNIQUE(file_path, ordinal),
                    FOREIGN KEY(file_path) REFERENCES indexed_files(file_path) ON DELETE CASCADE
                )
                """.trimIndent()
            )
            statement.execute(
                """
                CREATE TABLE IF NOT EXISTS graph_files(
                    file_path TEXT PRIMARY KEY,
                    content_hash TEXT NOT NULL,
                    updated_at INTEGER NOT NULL
                )
                """.trimIndent()
            )
            statement.execute(
                """
                CREATE TABLE IF NOT EXISTS graph_symbols(
                    id INTEGER PRIMARY KEY,
                    file_path TEXT NOT NULL,
                    symbol_key TEXT NOT NULL,
                    name TEXT NOT NULL,
                    kind TEXT NOT NULL,
                    start_line INTEGER NOT NULL,
                    end_line INTEGER NOT NULL,
                    UNIQUE(file_path, symbol_key),
                    FOREIGN KEY(file_path) REFERENCES graph_files(file_path) ON DELETE CASCADE
                )
                """.trimIndent()
            )
            statement.execute(
                """
                CREATE TABLE IF NOT EXISTS graph_edges(
                    id INTEGER PRIMARY KEY,
                    source_file TEXT NOT NULL,
                    from_symbol TEXT NOT NULL,
                    to_symbol TEXT NOT NULL,
                    kind TEXT NOT NULL,
                    FOREIGN KEY(source_file) REFERENCES graph_files(file_path) ON DELETE CASCADE
                )
                """.trimIndent()
            )
            statement.execute("CREATE INDEX IF NOT EXISTS idx_chunks_file ON code_chunks(file_path)")
            statement.execute("CREATE INDEX IF NOT EXISTS idx_chunks_hash ON code_chunks(code_hash)")
            statement.execute("CREATE INDEX IF NOT EXISTS idx_graph_symbols_file ON graph_symbols(file_path)")
            statement.execute("CREATE INDEX IF NOT EXISTS idx_graph_symbols_name ON graph_symbols(name)")
            statement.execute("CREATE INDEX IF NOT EXISTS idx_graph_edges_source ON graph_edges(source_file)")
            statement.execute("CREATE INDEX IF NOT EXISTS idx_graph_edges_from ON graph_edges(from_symbol)")
            statement.execute("CREATE INDEX IF NOT EXISTS idx_graph_edges_to ON graph_edges(to_symbol)")
        }
    }

    private fun loadGraphFiles(db: Connection): Map<String, PersistentGraphFile> {
        val hashes = LinkedHashMap<String, String>()
        db.createStatement().use { statement ->
            statement.executeQuery(
                "SELECT file_path, content_hash FROM graph_files ORDER BY file_path"
            ).use { rows ->
                while (rows.next()) hashes[rows.getString(1)] = rows.getString(2)
            }
        }

        val symbolsByFile = LinkedHashMap<String, MutableMap<String, GraphSymbol>>()
        db.createStatement().use { statement ->
            statement.executeQuery(
                """
                SELECT file_path, symbol_key, name, kind, start_line, end_line
                FROM graph_symbols
                ORDER BY file_path, id
                """.trimIndent()
            ).use { rows ->
                while (rows.next()) {
                    val filePath = rows.getString("file_path")
                    val key = rows.getString("symbol_key")
                    symbolsByFile.getOrPut(filePath, ::LinkedHashMap)[key] = GraphSymbol(
                        name = rows.getString("name"),
                        kind = rows.getString("kind"),
                        file = filePath,
                        range = SourceRange(rows.getInt("start_line"), rows.getInt("end_line"))
                    )
                }
            }
        }

        val edgesByFile = LinkedHashMap<String, MutableList<GraphEdge>>()
        db.createStatement().use { statement ->
            statement.executeQuery(
                """
                SELECT source_file, from_symbol, to_symbol, kind
                FROM graph_edges
                ORDER BY source_file, id
                """.trimIndent()
            ).use { rows ->
                while (rows.next()) {
                    val filePath = rows.getString("source_file")
                    val kind = runCatching { EdgeKind.valueOf(rows.getString("kind")) }
                        .getOrDefault(EdgeKind.REFERENCE)
                    edgesByFile.getOrPut(filePath, ::mutableListOf).add(
                        GraphEdge(rows.getString("from_symbol"), rows.getString("to_symbol"), kind)
                    )
                }
            }
        }

        return hashes.mapValues { (filePath, contentHash) ->
            PersistentGraphFile(
                contentHash = contentHash,
                graph = CodeGraph(
                    symbols = symbolsByFile[filePath]?.toMap().orEmpty(),
                    edges = edgesByFile[filePath]?.toList().orEmpty()
                )
            )
        }
    }

    private fun loadFileStates(db: Connection): Map<String, IndexedFileState> {
        val result = LinkedHashMap<String, IndexedFileState>()
        db.createStatement().use { statement ->
            statement.executeQuery(
                "SELECT file_path, file_size, modified_at, content_hash, language, indexed_at FROM indexed_files"
            ).use { rows ->
                while (rows.next()) {
                    val state = IndexedFileState(
                        filePath = rows.getString("file_path"),
                        fileSize = rows.getLong("file_size"),
                        modifiedAt = rows.getLong("modified_at"),
                        contentHash = rows.getString("content_hash"),
                        language = rows.getString("language"),
                        indexedAt = rows.getLong("indexed_at")
                    )
                    result[state.filePath] = state
                }
            }
        }
        return result.toMap()
    }

    private fun loadVectors(db: Connection, expectedDimension: Int?): LoadedVectors {
        val result = LinkedHashMap<String, MutableList<Pair<CodeChunk, FloatArray>>>()
        val invalidFiles = mutableSetOf<String>()
        var activeDimension = expectedDimension
        db.createStatement().use { statement ->
            statement.executeQuery(
                """
                SELECT id, file_path, symbol, summary, code, embedding, dim,
                       line_start, line_end, language
                FROM code_chunks
                ORDER BY file_path, ordinal
                """.trimIndent()
            ).use { rows ->
                while (rows.next()) {
                    val filePath = rows.getString("file_path")
                    val dimension = rows.getInt("dim")
                    val vector = bytesToFloatArray(rows.getBytes("embedding"), dimension)
                    if (activeDimension == null && vector.isNotEmpty()) activeDimension = dimension
                    if (vector.isEmpty() || vector.any { !it.isFinite() } ||
                        dimension != activeDimension || vector.all { it == 0f }) {
                        invalidFiles.add(filePath)
                        continue
                    }
                    val chunk = CodeChunk(
                        id = rows.getLong("id"),
                        filePath = filePath,
                        symbol = rows.getString("symbol"),
                        summary = rows.getString("summary"),
                        code = rows.getString("code"),
                        lineStart = rows.getInt("line_start"),
                        lineEnd = rows.getInt("line_end"),
                        language = rows.getString("language")
                    )
                    result.getOrPut(chunk.filePath, ::mutableListOf).add(chunk to vector)
                }
            }
        }
        for (filePath in invalidFiles) result.remove(filePath)
        return LoadedVectors(result, invalidFiles, activeDimension)
    }

    private fun upsertFileState(db: Connection, state: IndexedFileState) {
        db.prepareStatement(
            """
            INSERT INTO indexed_files
            (file_path, file_size, modified_at, content_hash, language, indexed_at)
            VALUES (?, ?, ?, ?, ?, ?)
            ON CONFLICT(file_path) DO UPDATE SET
                file_size = excluded.file_size,
                modified_at = excluded.modified_at,
                content_hash = excluded.content_hash,
                language = excluded.language,
                indexed_at = excluded.indexed_at
            """.trimIndent()
        ).use { statement ->
            statement.setString(1, state.filePath)
            statement.setLong(2, state.fileSize)
            statement.setLong(3, state.modifiedAt)
            statement.setString(4, state.contentHash)
            statement.setString(5, state.language)
            statement.setLong(6, state.indexedAt)
            statement.executeUpdate()
        }
    }

    private fun readMeta(db: Connection, key: String): String? {
        return db.prepareStatement("SELECT meta_value FROM rag_meta WHERE meta_key = ?").use { statement ->
            statement.setString(1, key)
            statement.executeQuery().use { rows -> if (rows.next()) rows.getString(1) else null }
        }
    }

    private fun writeMeta(db: Connection, key: String, value: String) {
        db.prepareStatement(
            """
            INSERT INTO rag_meta(meta_key, meta_value) VALUES (?, ?)
            ON CONFLICT(meta_key) DO UPDATE SET meta_value = excluded.meta_value
            """.trimIndent()
        ).use { statement ->
            statement.setString(1, key)
            statement.setString(2, value)
            statement.executeUpdate()
        }
    }

    private fun deleteMeta(db: Connection, key: String) {
        db.prepareStatement("DELETE FROM rag_meta WHERE meta_key = ?").use { statement ->
            statement.setString(1, key)
            statement.executeUpdate()
        }
    }

    private fun validatedDimension(entries: List<Pair<CodeChunk, FloatArray>>): Int? {
        val dimension = entries.firstOrNull()?.second?.size ?: return null
        if (dimension <= 0) return null
        for ((_, vector) in entries) {
            if (vector.size != dimension || vector.any { !it.isFinite() } || vector.all { it == 0f }) {
                return null
            }
        }
        return dimension
    }

    private fun tableExists(db: Connection, table: String): Boolean {
        return db.prepareStatement(
            "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = ?"
        ).use { statement ->
            statement.setString(1, table)
            statement.executeQuery().use { it.next() }
        }
    }

    private fun columnExists(db: Connection, table: String, column: String): Boolean {
        db.createStatement().use { statement ->
            statement.executeQuery("PRAGMA table_info($table)").use { rows ->
                while (rows.next()) if (rows.getString("name") == column) return true
            }
        }
        return false
    }

    private fun nextLegacyTableName(db: Connection): String {
        var suffix = 1
        while (tableExists(db, "code_chunks_legacy_v1_$suffix")) suffix++
        return "code_chunks_legacy_v1_$suffix"
    }

    private fun updateFileStateSnapshot(state: IndexedFileState) {
        while (true) {
            val current = fileStates.get()
            val updated = LinkedHashMap(current)
            updated[state.filePath] = state
            if (fileStates.compareAndSet(current, updated.toMap())) return
        }
    }

    private fun removeFileStateSnapshot(filePath: String) {
        while (true) {
            val current = fileStates.get()
            if (filePath !in current) return
            val updated = LinkedHashMap(current)
            updated.remove(filePath)
            if (fileStates.compareAndSet(current, updated.toMap())) return
        }
    }

    private fun updateGraphSnapshot(filePath: String, graphFile: PersistentGraphFile) {
        while (true) {
            val current = graphFiles.get()
            val updated = LinkedHashMap(current)
            updated[filePath] = graphFile
            if (graphFiles.compareAndSet(current, updated.toMap())) return
        }
    }

    private fun removeGraphSnapshot(filePath: String) {
        while (true) {
            val current = graphFiles.get()
            if (filePath !in current) return
            val updated = LinkedHashMap(current)
            updated.remove(filePath)
            if (graphFiles.compareAndSet(current, updated.toMap())) return
        }
    }

    override fun dispose() {
        synchronized(dbLock) {
            try {
                connection?.close()
            } catch (_: SQLException) {
                // Ignore close failure during project disposal.
            }
            connection = null
        }
        memoryIndex.clear()
        fileStates.set(emptyMap())
        graphFiles.set(emptyMap())
        warmedUp.set(false)
    }

    companion object {
        private const val SCHEMA_VERSION = 3
        private const val PROFILE_KEY = "embedding_profile"
        private const val DIMENSION_KEY = "embedding_dimension"

        fun getInstance(project: Project): EmbeddingStore = project.getService(EmbeddingStore::class.java)

        fun cosineSimilarity(a: FloatArray, b: FloatArray): Float {
            if (a.size != b.size || a.isEmpty()) return 0f
            var dot = 0f
            var normA = 0f
            var normB = 0f
            for (i in a.indices) {
                dot += a[i] * b[i]
                normA += a[i] * a[i]
                normB += b[i] * b[i]
            }
            val denominator = sqrt(normA) * sqrt(normB)
            return if (denominator == 0f) 0f else dot / denominator
        }

        internal fun floatArrayToBytes(values: FloatArray): ByteArray {
            val buffer = ByteBuffer.allocate(values.size * Float.SIZE_BYTES).order(ByteOrder.LITTLE_ENDIAN)
            for (value in values) buffer.putFloat(value)
            return buffer.array()
        }

        internal fun bytesToFloatArray(bytes: ByteArray?, dimension: Int): FloatArray {
            if (bytes == null || dimension <= 0 || dimension > Int.MAX_VALUE / Float.SIZE_BYTES) {
                return FloatArray(0)
            }
            if (bytes.size != dimension * Float.SIZE_BYTES) return FloatArray(0)
            val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            return FloatArray(dimension) { buffer.getFloat() }
        }

        internal fun sha256(text: String): String {
            val digest = java.security.MessageDigest.getInstance("SHA-256")
                .digest(text.toByteArray(Charsets.UTF_8))
            return digest.joinToString("") { "%02x".format(it) }
        }
    }

    private data class LoadedVectors(
        val entriesByFile: Map<String, List<Pair<CodeChunk, FloatArray>>>,
        val invalidFiles: Set<String>,
        val dimension: Int?
    )
}
