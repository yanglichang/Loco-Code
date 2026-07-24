package com.llmidea.completion.graph

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.project.Project
import com.intellij.psi.PsiFile
import com.intellij.util.concurrency.AppExecutorUtil
import com.llmidea.completion.rag.PersistentGraphFile
import com.llmidea.completion.rag.ProjectFileAnalyzer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import org.jetbrains.concurrency.CancellablePromise
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * 项目级 Code Graph 缓存。
 *
 * 补全热路径只调用 [relatedSymbolsCached] 读取已有缓存；文件快照、Tree-sitter
 * 解析和全局图合并全部由 [scheduleRefresh] 在后台完成。缓存首次尚未准备好时，
 * 当前补全直接降级为不携带 Graph 上下文，绝不等待整文件解析。
 */
class CodeGraphService : Disposable {

    private val log = logger<CodeGraphService>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val refreshLock = Any()
    private val graphLock = Any()

    /** SQLite 加载的磁盘基础图，以及未保存文档产生的内存覆盖图。 */
    private val persistentFileGraphs = ConcurrentHashMap<String, CodeGraph>()
    private val liveFileGraphs = ConcurrentHashMap<String, CodeGraph>()
    private val fileGraphStamps = ConcurrentHashMap<String, Long>()

    /** 文件路径 → 已调度但尚未完成的目标版本。 */
    private val scheduledStamps = ConcurrentHashMap<String, Long>()
    private val refreshJobs = ConcurrentHashMap<String, Job>()

    /** 在后台随局部图一起重建，补全线程不负责 merge。 */
    @Volatile
    private var cachedGlobalGraph: CodeGraph? = null

    /**
     * 只查询缓存，不读取 PSI、不运行 Tree-sitter。
     */
    fun relatedSymbolsCached(
        filePath: String,
        currentLine: Int,
        maxChars: Int
    ): GraphContextResult {
        if (filePath.isBlank() || maxChars <= 0) return GraphContextResult("", false)
        val fileGraph = liveFileGraphs[filePath] ?: persistentFileGraphs[filePath]
            ?: return GraphContextResult("", false)
        val currentSymbol = findContainingSymbol(fileGraph, currentLine)
            ?: return GraphContextResult("", true)
        val globalGraph = cachedGlobalGraph ?: fileGraph
        val related = globalGraph.expandFrom(
            currentSymbol,
            maxDepth = MAX_GRAPH_DEPTH,
            maxResults = MAX_GRAPH_CANDIDATES
        )
        if (related.isEmpty()) return GraphContextResult("", true)
        return GraphContextResult(
            GraphBuilder.formatSymbols(related, maxChars),
            true,
            related.map(GraphSymbol::name)
        )
    }

    /**
     * 用持久化项目缓存原子替换磁盘基础图。
     *
     * 持久化刷新通常意味着文件已保存或发生了外部批量变更，因此同时丢弃旧
     * live 覆盖层。仍在编辑的文件会在下一次补全调度中重新生成覆盖层，避免
     * 旧内存图永久遮住 Git 切换、移动或外部修改后的磁盘图。
     */
    fun loadPersistentGraphs(files: Map<String, PersistentGraphFile>) {
        synchronized(graphLock) {
            persistentFileGraphs.clear()
            persistentFileGraphs.putAll(files.mapValues { it.value.graph })
            liveFileGraphs.clear()
            fileGraphStamps.clear()
            rebuildGlobalGraph()
        }
    }

    /**
     * 合并调度当前文件的后台刷新。
     *
     * 同一版本已经缓存或已经调度时直接返回；新版本会取消旧任务，并在输入空闲
     * [GRAPH_REFRESH_DELAY_MILLIS] 后读取稳定快照。
     */
    fun scheduleRefresh(
        psiFile: PsiFile,
        languageId: String,
        filePath: String,
        modificationStamp: Long
    ) {
        if (filePath.isBlank() || modificationStamp < 0L) return
        if (fileGraphStamps[filePath] == modificationStamp) return

        synchronized(refreshLock) {
            if (scheduledStamps[filePath] == modificationStamp) return
            refreshJobs.remove(filePath)?.cancel()
            scheduledStamps[filePath] = modificationStamp
            val job = scope.launch {
                try {
                    delay(GRAPH_REFRESH_DELAY_MILLIS)
                    refreshFile(psiFile, languageId, filePath, modificationStamp)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // 相同文件版本负缓存，避免解析失败时每次补全都重新触发。
                    cacheGraph(filePath, modificationStamp, CodeGraph())
                    log.warn(
                        "graph.refresh outcome=error language=$languageId " +
                            "reason=${e::class.simpleName ?: "Exception"}"
                    )
                } finally {
                    synchronized(refreshLock) {
                        if (scheduledStamps[filePath] == modificationStamp) {
                            scheduledStamps.remove(filePath)
                            refreshJobs.remove(filePath)
                        }
                    }
                }
            }
            refreshJobs[filePath] = job
        }
    }

    private suspend fun refreshFile(
        psiFile: PsiFile,
        languageId: String,
        filePath: String,
        expectedStamp: Long
    ) {
        val refreshStartedAt = System.nanoTime()
        val snapshot = readSourceSnapshot(psiFile, filePath, expectedStamp) ?: return
        val parseStartedAt = System.nanoTime()
        val fileGraph = ProjectFileAnalyzer
            .analyze(snapshot.source, filePath, languageId)
            .graph
        val parseMs = elapsedMillis(parseStartedAt)

        val currentStamp = readCurrentStamp(psiFile)
        if (currentStamp != expectedStamp) {
            log.info(
                "graph.refresh outcome=stale_discarded language=$languageId " +
                    "parseMs=$parseMs sourceChars=${snapshot.source.length}"
            )
            return
        }

        cacheGraph(filePath, expectedStamp, fileGraph)
        log.info(
            "graph.refresh outcome=success language=$languageId parseMs=$parseMs " +
                "totalMs=${elapsedMillis(refreshStartedAt)} sourceChars=${snapshot.source.length} " +
                "symbols=${fileGraph.symbols.size}"
        )
    }

    private suspend fun readSourceSnapshot(
        psiFile: PsiFile,
        filePath: String,
        expectedStamp: Long
    ): SourceSnapshot? {
        val promise = ReadAction.nonBlocking(Callable<SourceSnapshot?> {
            if (!psiFile.isValid) return@Callable null
            val document = psiFile.viewProvider.document
            val currentStamp = document?.modificationStamp
                ?: psiFile.virtualFile?.modificationStamp
                ?: -1L
            if (currentStamp != expectedStamp) return@Callable null
            SourceSnapshot(filePath, currentStamp, psiFile.text)
        })
            .expireWith(this)
            .coalesceBy(this, filePath)
            .submit(AppExecutorUtil.getAppExecutorService())
        return awaitPromise(promise)
    }

    private suspend fun readCurrentStamp(psiFile: PsiFile): Long? {
        val promise = ReadAction.nonBlocking(Callable<Long?> {
            if (!psiFile.isValid) return@Callable null
            psiFile.viewProvider.document?.modificationStamp
                ?: psiFile.virtualFile?.modificationStamp
        })
            .expireWith(this)
            .submit(AppExecutorUtil.getAppExecutorService())
        return awaitPromise(promise)
    }

    private suspend fun <T> awaitPromise(promise: CancellablePromise<T>): T =
        suspendCancellableCoroutine { continuation ->
            promise.onSuccess { value ->
                if (continuation.isActive) continuation.resume(value)
            }
            promise.onError { error ->
                if (continuation.isActive) continuation.resumeWithException(error)
            }
            continuation.invokeOnCancellation { promise.cancel() }
        }

    private fun findContainingSymbol(fileGraph: CodeGraph, line: Int): String? {
        val method = fileGraph.symbols.values
            .filter { it.kind == "method" && line >= it.range.startLine && line <= it.range.endLine }
            .maxByOrNull { it.range.startLine }
        if (method != null) return method.name

        val cls = fileGraph.symbols.values
            .filter { it.kind == "class" && line >= it.range.startLine && line <= it.range.endLine }
            .maxByOrNull { it.range.startLine }
        return cls?.name
    }

    /** 集中更新局部图与全局快照；internal 便于验证缓存热路径。 */
    internal fun cacheGraph(filePath: String, modificationStamp: Long, fileGraph: CodeGraph) {
        synchronized(graphLock) {
            liveFileGraphs[filePath] = fileGraph
            fileGraphStamps[filePath] = modificationStamp
            // merge 也留在后台刷新任务中，补全热路径只读 volatile 快照。
            rebuildGlobalGraph()
        }
    }

    private fun rebuildGlobalGraph() {
        val merged = LinkedHashMap<String, CodeGraph>(persistentFileGraphs.size + liveFileGraphs.size)
        merged.putAll(persistentFileGraphs)
        merged.putAll(liveFileGraphs)
        cachedGlobalGraph = GraphBuilder.merge(merged.values.toList()).also(CodeGraph::prepareTraversal)
    }

    fun clear() {
        synchronized(refreshLock) {
            refreshJobs.values.forEach(Job::cancel)
            refreshJobs.clear()
            scheduledStamps.clear()
        }
        synchronized(graphLock) {
            persistentFileGraphs.clear()
            liveFileGraphs.clear()
            fileGraphStamps.clear()
            cachedGlobalGraph = null
        }
    }

    override fun dispose() {
        scope.cancel()
        clear()
    }

    private fun elapsedMillis(startedAtNanos: Long): Long =
        (System.nanoTime() - startedAtNanos) / 1_000_000

    companion object {
        private const val GRAPH_REFRESH_DELAY_MILLIS = 1_000L
        private const val MAX_GRAPH_DEPTH = 5
        private const val MAX_GRAPH_CANDIDATES = 50

        fun getInstance(project: Project): CodeGraphService = project.getService(CodeGraphService::class.java)
    }

    private data class SourceSnapshot(
        val filePath: String,
        val modificationStamp: Long,
        val source: String
    )
}

data class GraphContextResult(
    val context: String,
    val cacheHit: Boolean,
    val relatedSymbols: List<String> = emptyList()
)
