package com.llmidea.completion.rag

import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.project.Project
import com.llmidea.completion.config.CompletionSettings
import java.util.concurrent.ConcurrentHashMap

/**
 * RAG 检索入口(Phase 1)。
 *
 * 补全时调用:获取缓存的 RAG 上下文(后台预计算),不阻塞补全。
 *
 * 查询文本构造:当前文件名 + 光标附近代码片段。
 * 如果 embedding 服务不可用或索引为空,返回空串(降级,不影响补全)。
 *
 * 缓存策略:
 *  - [prefetch] 在后台协程中预计算 RAG 上下文,结果缓存到 [ConcurrentHashMap];
 *  - [retrieveCached] 补全时直接取缓存,不做 HTTP 调用,零延迟;
 *  - 缓存 key = 文件路径,缓存 value = RAG 上下文文本;
 *  - 文件变化时缓存自动失效([invalidate]);
 *  - [retrieve] 是同步阻塞版本(仅供显式诊断使用)。
 */
object RagRetriever {

    private val log = logger<RagRetriever>()
    private val embeddingClient = EmbeddingClient()

    /** 文件路径 → 已排序代码块与格式化文本；补全热路径不再重新做向量检索。 */
    private val cache = ConcurrentHashMap<String, CachedRagResult>()

    /** 当前正在预计算的文件(避免重复预取)。 */
    private val prefetching = ConcurrentHashMap.newKeySet<String>()
    private val lastPrefetchAt = ConcurrentHashMap<String, Long>()

    /**
     * 后台预计算 RAG 上下文(异步,不阻塞调用方)。
     *
     * 在补全防抖期间或文件保存时调用:
     *  1. 生成查询 embedding → 向量搜索 → 格式化;
     *  2. 结果存入缓存,供下次 [retrieveCached] 取用;
     *  3. 如果已经在预计算中,直接返回;
     *  4. 如果索引为空或 embedding 不可用,缓存空串(避免反复尝试)。
     *
     * @param query    查询文本(当前文件名 + 光标附近代码)
     * @param filePath 当前文件路径(缓存 key)
     * @param maxChars 格式化结果最大字符数
     * @param topK     检索的 top-k 数量
     */
    suspend fun prefetch(project: Project, query: String, filePath: String, maxChars: Int, topK: Int = 5) {
        if (query.isBlank() || filePath.isBlank() || maxChars <= 0) return
        val key = cacheKey(project, filePath)
        if (!prefetching.contains(key) && !prefetching.add(key)) return
        lastPrefetchAt.putIfAbsent(key, System.currentTimeMillis())

        try {
            val result = doRetrieve(project, query, filePath, maxChars, topK)
            cache[key] = result
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            log.warn("RAG prefetch failed for $filePath: ${e.message}")
        } finally {
            prefetching.remove(key)
        }
    }

    /**
     * 补全时取缓存的 RAG 上下文(零延迟,不做 HTTP 调用)。
     *
     * @param filePath 当前文件路径(缓存 key)
     * @return 缓存的 RAG 上下文文本;无缓存时返回空串(本次补全不含 RAG,下次 prefetch 后生效)
     */
    fun retrieveCached(project: Project, filePath: String): String {
        return retrieveCachedResult(project, filePath).context
    }

    fun retrieveCachedResult(project: Project, filePath: String): CachedRagResult =
        cache[cacheKey(project, filePath)] ?: CachedRagResult.EMPTY

    fun hasCached(project: Project, filePath: String): Boolean =
        cache.containsKey(cacheKey(project, filePath))

    /**
     * 同步阻塞检索(仅供显式诊断使用,不在补全路径上调用)。
     *
     * @param query    查询文本
     * @param maxChars 格式化结果最大字符数
     * @param topK     检索的 top-k 数量
     * @return 格式化的 RAG 上下文文本;不可用或为空时返回空串
     */
    suspend fun retrieve(
        project: Project,
        query: String,
        filePath: String,
        maxChars: Int,
        topK: Int = 5
    ): String {
        val result = doRetrieve(project, query, filePath, maxChars, topK)
        if (filePath.isNotBlank()) cache[cacheKey(project, filePath)] = result
        return result.context
    }

    /**
     * 实际的检索逻辑:生成查询 embedding → 向量搜索 → 格式化。
     */
    private suspend fun doRetrieve(
        project: Project,
        query: String,
        filePath: String,
        maxChars: Int,
        topK: Int
    ): CachedRagResult {
        if (query.isBlank() || maxChars <= 0) return CachedRagResult.EMPTY

        val store = EmbeddingStore.getInstance(project)
        if (!store.hasData()) return CachedRagResult.EMPTY

        // EmbeddingClient.embed() 会自动选择 embedding server 或回退到补全 server
        val resp = EmbeddingScheduler.instance.runQuery { embeddingClient.embed(query) }
        val queryVec = when (resp) {
            is EmbeddingResponse.Ok -> resp.embedding
            else -> {
                log.debug("RAG retrieve: embedding 不可用,降级")
                return CachedRagResult.EMPTY
            }
        }

        val scored = store.search(queryVec, topK, excludeFilePath = filePath)
        if (scored.isEmpty()) return CachedRagResult.EMPTY

        return CachedRagResult(
            context = RagFormatter.format(scored, maxChars),
            scoredChunks = scored
        )
    }

    /**
     * 检查 SQLite 向量索引是否有数据(用户是否已构建项目缓存)。
     * 无数据时跳过 RAG,避免无意义的 embedding 调用。
     */
    fun hasIndex(project: Project): Boolean {
        return EmbeddingStore.getInstance(project).hasData()
    }

    /**
     * 判断是否应该触发预计算(避免每次打字都预取)。
     * 条件:不在预计算中,且索引有数据。
     */
    fun shouldPrefetch(project: Project, filePath: String): Boolean {
        return reservePrefetch(project, filePath)
    }

    fun reservePrefetch(project: Project, filePath: String): Boolean {
        if (filePath.isBlank()) return false
        val key = cacheKey(project, filePath)
        if (System.currentTimeMillis() - (lastPrefetchAt[key] ?: 0L) < PREFETCH_INTERVAL_MILLIS) return false
        if (!EmbeddingStore.getInstance(project).hasData()) return false
        if (!prefetching.add(key)) return false
        lastPrefetchAt[key] = System.currentTimeMillis()
        return true
    }

    fun releasePrefetch(project: Project, filePath: String) {
        prefetching.remove(cacheKey(project, filePath))
    }

    /**
     * 失效指定文件的 RAG 缓存(文件变化时调用)。
     */
    fun invalidate(project: Project, filePath: String) {
        val key = cacheKey(project, filePath)
        cache.remove(key)
        lastPrefetchAt.remove(key)
    }

    /**
     * 清空全部缓存。
     */
    fun clearCache() {
        cache.clear()
        lastPrefetchAt.clear()
    }

    fun clearProject(project: Project) {
        val prefix = projectPrefix(project)
        cache.keys.filter { it.startsWith(prefix) }.forEach(cache::remove)
        prefetching.filter { it.startsWith(prefix) }.forEach(prefetching::remove)
        lastPrefetchAt.keys.filter { it.startsWith(prefix) }.forEach(lastPrefetchAt::remove)
    }

    private fun cacheKey(project: Project, filePath: String): String =
        "${projectPrefix(project)}$filePath"

    private fun projectPrefix(project: Project): String = "${project.locationHash}:"

    private const val PREFETCH_INTERVAL_MILLIS = 5_000L

    /**
     * 构造查询文本:文件名 + 光标附近代码片段。
     *
     * @param fileName   当前文件名
     * @param nearCursor 光标附近的代码片段(前缀尾部若干行)
     * @return 查询文本
     */
    fun buildQuery(fileName: String, nearCursor: String): String {
        val sb = StringBuilder()
        if (fileName.isNotBlank()) {
            sb.append("file: ").append(fileName).append('\n')
        }
        sb.append(nearCursor)
        return sb.toString()
    }
}

data class CachedRagResult(
    val context: String,
    val scoredChunks: List<ScoredChunk>
) {
    companion object {
        val EMPTY = CachedRagResult("", emptyList())
    }
}
