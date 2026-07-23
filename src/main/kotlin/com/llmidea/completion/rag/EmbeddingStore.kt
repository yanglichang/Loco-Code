package com.llmidea.completion.rag

import com.intellij.openapi.Disposable
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.project.Project
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.sql.Connection
import java.sql.DriverManager
import java.sql.SQLException
import kotlin.math.sqrt

/**
 * 代码块数据模型,对应 SQLite 表 `code_chunks` 的一行。
 */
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

/**
 * 检索结果:代码块 + 相似度分数。
 */
data class ScoredChunk(
    val chunk: CodeChunk,
    val score: Float
)

/**
 * Embedding 向量存储服务(Phase 1:RAG)。
 *
 * 使用 sqlite-jdbc(自带各平台原生 SQLite)存储代码块和向量,
 * Kotlin 端做余弦相似度暴力搜索(代码索引<5万条性能足够)。
 *
 * 表结构:
 * ```sql
 * CREATE TABLE code_chunks(
 *   id INTEGER PRIMARY KEY,
 *   file_path TEXT NOT NULL,
 *   symbol TEXT,
 *   summary TEXT,
 *   code TEXT NOT NULL,
 *   embedding BLOB NOT NULL,  -- FloatArray 序列化为 little-endian float 字节
 *   dim INTEGER NOT NULL,
 *   line_start INTEGER,
 *   line_end INTEGER,
 *   language TEXT,
 *   indexed_at INTEGER
 * );
 * CREATE INDEX idx_file ON code_chunks(file_path);
 * ```
 *
 * 向量序列化:`FloatArray` → `ByteBuffer.allocate(dim * 4).order(LITTLE_ENDIAN).putFloat(...)`
 *
 * 在 `plugin.xml` 中注册为 `<applicationService>`。实现 [Disposable] 清理连接。
 */
class EmbeddingStore(private val project: Project) : Disposable {

    private val log = logger<EmbeddingStore>()

    private val dbPath: String by lazy {
        val dir = File(PathManager.getSystemPath(), "llmidea-rag/${project.locationHash}").apply { mkdirs() }
        File(dir, "index.db").absolutePath
    }

    @Volatile
    private var connection: Connection? = null

    /** 内存缓存:全部向量(首次搜索时加载,文件变化时失效)。 */
    @Volatile
    private var cache: List<CachedVector>? = null

    @Synchronized
    private fun conn(): Connection {
        connection?.let { if (!it.isClosed) return it }
        try {
            // DriverManager's service discovery does not cross IntelliJ plugin classloaders.
            Class.forName("org.sqlite.JDBC", true, javaClass.classLoader)
        } catch (e: ClassNotFoundException) {
            throw SQLException("SQLite JDBC driver is not available", e)
        }
        val conn = DriverManager.getConnection("jdbc:sqlite:$dbPath")
        initSchema(conn)
        connection = conn
        return conn
    }

    private fun initSchema(conn: Connection) {
        try {
            conn.createStatement().use { stmt ->
                stmt.execute("""
                    CREATE TABLE IF NOT EXISTS code_chunks(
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
                """.trimIndent())
                stmt.execute("CREATE INDEX IF NOT EXISTS idx_file ON code_chunks(file_path)")
            }
        } catch (e: SQLException) {
            log.warn("EmbeddingStore initSchema failed: ${e.message}")
        }
    }

    /**
     * 存储一个代码块及其向量。
     */
    @Synchronized
    fun store(chunk: CodeChunk, embedding: FloatArray) {
        try {
            val blob = floatArrayToBytes(embedding)
            conn().prepareStatement("""
                INSERT INTO code_chunks
                (file_path, symbol, summary, code, embedding, dim, line_start, line_end, language, indexed_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """.trimIndent()).use { ps ->
                ps.setString(1, chunk.filePath)
                ps.setString(2, chunk.symbol)
                ps.setString(3, chunk.summary)
                ps.setString(4, chunk.code)
                ps.setBytes(5, blob)
                ps.setInt(6, embedding.size)
                ps.setInt(7, chunk.lineStart)
                ps.setInt(8, chunk.lineEnd)
                ps.setString(9, chunk.language)
                ps.setLong(10, System.currentTimeMillis())
                ps.executeUpdate()
            }
            cache = null // 失效缓存
        } catch (e: SQLException) {
            log.warn("EmbeddingStore store failed: ${e.message}")
        }
    }

    /** Atomically replaces all indexed chunks for one file. */
    @Synchronized
    fun replaceFile(filePath: String, entries: List<Pair<CodeChunk, FloatArray>>) {
        if (entries.isEmpty()) return
        val connection = conn()
        val previousAutoCommit = connection.autoCommit
        try {
            connection.autoCommit = false
            connection.prepareStatement("DELETE FROM code_chunks WHERE file_path = ?").use { ps ->
                ps.setString(1, filePath)
                ps.executeUpdate()
            }
            connection.prepareStatement(
                """
                INSERT INTO code_chunks
                (file_path, symbol, summary, code, embedding, dim, line_start, line_end, language, indexed_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """.trimIndent()
            ).use { ps ->
                for ((chunk, embedding) in entries) {
                    ps.setString(1, chunk.filePath)
                    ps.setString(2, chunk.symbol)
                    ps.setString(3, chunk.summary)
                    ps.setString(4, chunk.code)
                    ps.setBytes(5, floatArrayToBytes(embedding))
                    ps.setInt(6, embedding.size)
                    ps.setInt(7, chunk.lineStart)
                    ps.setInt(8, chunk.lineEnd)
                    ps.setString(9, chunk.language)
                    ps.setLong(10, System.currentTimeMillis())
                    ps.addBatch()
                }
                ps.executeBatch()
            }
            connection.commit()
            cache = null
        } catch (e: SQLException) {
            try {
                connection.rollback()
            } catch (_: SQLException) { /* ignore */ }
            log.warn("EmbeddingStore replaceFile failed: ${e.message}")
        } finally {
            try {
                connection.autoCommit = previousAutoCommit
            } catch (_: SQLException) { /* ignore */ }
        }
    }

    /**
     * 删除指定文件的所有代码块(重新索引前清理旧数据)。
     */
    @Synchronized
    fun deleteByFile(filePath: String) {
        try {
            conn().prepareStatement("DELETE FROM code_chunks WHERE file_path = ?").use { ps ->
                ps.setString(1, filePath)
                ps.executeUpdate()
            }
            cache = null
        } catch (e: SQLException) {
            log.warn("EmbeddingStore deleteByFile failed: ${e.message}")
        }
    }

    @Synchronized
    fun deleteFilesNotIn(filePaths: Set<String>) {
        val stale = mutableListOf<String>()
        try {
            conn().createStatement().use { statement ->
                statement.executeQuery("SELECT DISTINCT file_path FROM code_chunks").use { result ->
                    while (result.next()) {
                        val path = result.getString(1)
                        if (path !in filePaths) stale.add(path)
                    }
                }
            }
            for (path in stale) deleteByFile(path)
        } catch (e: SQLException) {
            log.warn("EmbeddingStore stale-file cleanup failed: ${e.message}")
        }
    }

    /**
     * 检索与查询向量最相似的 top-k 代码块。
     *
     * 暴力搜索:加载全部向量到内存,Kotlin 端计算余弦相似度。
     * 首次搜索时加载,后续搜索复用内存缓存,文件变化时失效。
     */
    @Synchronized
    fun search(query: FloatArray, topK: Int): List<ScoredChunk> {
        if (query.isEmpty() || topK <= 0) return emptyList()

        val vectors = cache ?: loadAllVectors().also { cache = it }
        if (vectors.isEmpty()) return emptyList()

        val scored = vectors.map { cv ->
            ScoredChunk(cv.chunk, cosineSimilarity(query, cv.vector))
        }
        return scored.sortedByDescending { it.score }.take(topK)
    }

    /**
     * 加载全部代码块和向量到内存缓存。
     */
    private fun loadAllVectors(): List<CachedVector> {
        val result = mutableListOf<CachedVector>()
        try {
            conn().createStatement().use { stmt ->
                stmt.executeQuery("""
                    SELECT id, file_path, symbol, summary, code, embedding, dim,
                           line_start, line_end, language
                    FROM code_chunks
                """.trimIndent()).use { rs ->
                    while (rs.next()) {
                        val blob = rs.getBytes("embedding")
                        val dim = rs.getInt("dim")
                        val vec = bytesToFloatArray(blob, dim)
                        if (vec.isEmpty()) continue
                        val chunk = CodeChunk(
                            id = rs.getLong("id"),
                            filePath = rs.getString("file_path"),
                            symbol = rs.getString("symbol"),
                            summary = rs.getString("summary"),
                            code = rs.getString("code"),
                            lineStart = rs.getInt("line_start"),
                            lineEnd = rs.getInt("line_end"),
                            language = rs.getString("language")
                        )
                        result.add(CachedVector(chunk, vec))
                    }
                }
            }
        } catch (e: SQLException) {
            log.warn("EmbeddingStore loadAllVectors failed: ${e.message}")
        }
        return result
    }

    /**
     * 索引中是否已有数据。
     */
    @Synchronized
    fun hasData(): Boolean {
        return try {
            conn().createStatement().use { stmt ->
                stmt.executeQuery("SELECT COUNT(*) FROM code_chunks").use { rs ->
                    rs.next() && rs.getInt(1) > 0
                }
            }
        } catch (e: SQLException) {
            false
        }
    }

    /**
     * 清空全部索引。
     */
    @Synchronized
    fun clear() {
        try {
            conn().createStatement().use { it.execute("DELETE FROM code_chunks") }
            cache = null
        } catch (e: SQLException) {
            log.warn("EmbeddingStore clear failed: ${e.message}")
        }
    }

    @Synchronized
    override fun dispose() {
        try {
            connection?.close()
        } catch (_: SQLException) { /* ignore */ }
        cache = null
    }

    companion object {
        fun getInstance(project: Project): EmbeddingStore = project.getService(EmbeddingStore::class.java)

        /**
         * 计算两个向量的余弦相似度。
         * 假设向量已 L2 归一化(llama.cpp embd_normalize=2)。
         */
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
            val denom = sqrt(normA) * sqrt(normB)
            return if (denom == 0f) 0f else dot / denom
        }

        /** FloatArray → little-endian byte[]。 */
        internal fun floatArrayToBytes(arr: FloatArray): ByteArray {
            val buf = ByteBuffer.allocate(arr.size * 4).order(ByteOrder.LITTLE_ENDIAN)
            for (f in arr) buf.putFloat(f)
            return buf.array()
        }

        /** little-endian byte[] → FloatArray。 */
        internal fun bytesToFloatArray(bytes: ByteArray?, dim: Int): FloatArray {
            if (bytes == null || bytes.size < dim * 4) return FloatArray(0)
            val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            val arr = FloatArray(dim)
            for (i in 0 until dim) arr[i] = buf.getFloat()
            return arr
        }
    }

    private data class CachedVector(val chunk: CodeChunk, val vector: FloatArray)
}
