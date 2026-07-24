package com.llmidea.completion.rag

import com.intellij.openapi.Disposable
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.progress.EmptyProgressIndicator
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.openapi.vfs.newvfs.BulkFileListener
import com.intellij.openapi.vfs.newvfs.events.VFileDeleteEvent
import com.intellij.openapi.vfs.newvfs.events.VFileEvent
import com.intellij.openapi.vfs.newvfs.events.VFileMoveEvent
import com.intellij.openapi.vfs.newvfs.events.VFilePropertyChangeEvent
import com.llmidea.completion.config.CompletionSettings
import com.llmidea.completion.conn.LlamaConnectionService
import com.llmidea.completion.graph.CodeGraphService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

enum class RagIndexPhase {
    IDLE,
    WARMING,
    READY,
    INDEXING,
    ERROR
}

data class RagIndexStatus(
    val phase: RagIndexPhase,
    val fileCount: Int = 0,
    val chunkCount: Int = 0,
    val graphFileCount: Int = 0,
    val symbolCount: Int = 0,
    val edgeCount: Int = 0,
    val reason: String = ""
)

/** Coordinates persistent warm-up and incremental indexing for one project. */
class RagProjectIndexService(private val project: Project) : Disposable {

    private val log = logger<RagProjectIndexService>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val indexMutex = Mutex()
    private val started = AtomicBoolean(false)
    private val pendingPaths = ConcurrentHashMap.newKeySet<String>()
    private val fullReconcileRequested = AtomicBoolean(false)

    @Volatile
    private var pendingJob: Job? = null

    private val _status = MutableStateFlow(RagIndexStatus(RagIndexPhase.IDLE))
    val status: StateFlow<RagIndexStatus> = _status.asStateFlow()

    private val store get() = EmbeddingStore.getInstance(project)

    fun start() {
        if (!started.compareAndSet(false, true)) return
        subscribeToFileChanges()
        scope.launch {
            indexMutex.withLock {
                warmUp()
                if (CompletionSettings.instance.autoIndex && store.isWarmedUp()) {
                    reconcile(force = false)
                }
            }
        }
    }

    fun rebuild() {
        start()
        scope.launch {
            rebuildNow()
        }
    }

    suspend fun rebuildNow(
        includeEmbeddings: Boolean = CompletionSettings.instance.ragEnabled
    ): Boolean = indexMutex.withLock {
        start()
        if (!store.isWarmedUp()) warmUp()
        if (!store.isWarmedUp()) return@withLock false
        reconcile(force = true, includeEmbeddings = includeEmbeddings)
    }

    fun refreshSettings() {
        start()
        scope.launch {
            indexMutex.withLock {
                warmUp()
                if (CompletionSettings.instance.autoIndex && store.isWarmedUp()) {
                    reconcile(force = false)
                }
            }
        }
    }

    fun requestReconcile() {
        fullReconcileRequested.set(true)
        schedulePendingWork()
    }

    fun prefetchRag(query: String, filePath: String, maxChars: Int) {
        if (!RagRetriever.reservePrefetch(project, filePath)) return
        scope.launch {
            delay(RAG_PREFETCH_DELAY_MILLIS)
            if (project.isDisposed || !LlamaConnectionService.instance.ensureEmbeddingServer()) {
                RagRetriever.releasePrefetch(project, filePath)
                return@launch
            }
            RagRetriever.prefetch(project, query, filePath, maxChars)
        }
    }

    private fun warmUp() {
        _status.value = RagIndexStatus(RagIndexPhase.WARMING)
        val result = store.warmUp(RagIndexProfile.current())
        if (result.success) refreshGraphSnapshot()
        _status.value = if (result.success) {
            RagIndexStatus(
                RagIndexPhase.READY,
                result.fileCount,
                result.chunkCount,
                result.graphFileCount,
                result.symbolCount,
                result.edgeCount
            )
        } else {
            RagIndexStatus(RagIndexPhase.ERROR, reason = result.reason)
        }
    }

    private suspend fun reconcile(
        force: Boolean,
        includeEmbeddings: Boolean = CompletionSettings.instance.ragEnabled
    ): Boolean {
        _status.value = RagIndexStatus(
            RagIndexPhase.INDEXING,
            store.fileStates().size,
            store.chunkCount()
        )
        val success = CodeIndexer.indexProject(
            project = project,
            indicator = EmptyProgressIndicator(),
            embeddingClient = EmbeddingClient(),
            store = store,
            includeEmbeddings = includeEmbeddings,
            force = force
        )
        refreshGraphSnapshot()
        RagRetriever.clearProject(project)
        _status.value = if (success) {
            currentStatus(RagIndexPhase.READY)
        } else {
            currentStatus(RagIndexPhase.ERROR, "部分文件缓存失败,可用部分已保留")
        }
        return success
    }

    private fun subscribeToFileChanges() {
        project.messageBus.connect(this).subscribe(
            VirtualFileManager.VFS_CHANGES,
            object : BulkFileListener {
                override fun after(events: List<VFileEvent>) {
                    val settings = CompletionSettings.instance
                    if ((!settings.ragEnabled && !settings.graphEnabled) || !settings.autoIndex) return
                    for (event in events) {
                        if (!belongsToProject(event.path)) continue
                        pendingPaths.add(event.path)
                        if (event is VFileDeleteEvent || event is VFileMoveEvent ||
                            event is VFilePropertyChangeEvent) {
                            fullReconcileRequested.set(true)
                        }
                    }
                    if (pendingPaths.isNotEmpty() || fullReconcileRequested.get()) schedulePendingWork()
                }
            }
        )
    }

    private fun schedulePendingWork() {
        pendingJob?.cancel()
        pendingJob = scope.launch {
            delay(FILE_EVENT_DEBOUNCE_MILLIS)
            indexMutex.withLock { processPendingWork() }
        }
    }

    private suspend fun processPendingWork() {
        val settings = CompletionSettings.instance
        if ((!settings.ragEnabled && !settings.graphEnabled) || !settings.autoIndex) return
        if (!store.isWarmedUp()) warmUp()
        if (!store.isWarmedUp()) return

        if (fullReconcileRequested.getAndSet(false)) {
            pendingPaths.clear()
            reconcile(force = false)
            return
        }

        val paths = pendingPaths.toList()
        pendingPaths.removeAll(paths.toSet())
        val existingFiles = ArrayList<VirtualFile>(paths.size)
        for (path in paths) {
            val file = LocalFileSystem.getInstance().findFileByPath(path)
            if (file == null || !file.exists() || file.isDirectory) {
                store.deleteByFile(path)
                RagRetriever.clearProject(project)
            } else {
                existingFiles.add(file)
            }
        }
        if (paths.isNotEmpty()) refreshGraphSnapshot()
        if (existingFiles.isNotEmpty()) {
            _status.value = RagIndexStatus(
                RagIndexPhase.INDEXING,
                store.fileStates().size,
                store.chunkCount()
            )
            val success = CodeIndexer.indexFiles(
                project,
                existingFiles,
                EmptyProgressIndicator(),
                EmbeddingClient(),
                store,
                includeEmbeddings = settings.ragEnabled
            )
            refreshGraphSnapshot()
            RagRetriever.clearProject(project)
            _status.value = if (success) {
                currentStatus(RagIndexPhase.READY)
            } else {
                currentStatus(RagIndexPhase.ERROR, "部分文件缓存失败,可用部分已保留")
            }
        } else if (paths.isNotEmpty()) {
            _status.value = currentStatus(RagIndexPhase.READY)
        }
    }

    private fun refreshGraphSnapshot() {
        CodeGraphService.getInstance(project).loadPersistentGraphs(store.graphFiles())
    }

    private fun currentStatus(phase: RagIndexPhase, reason: String = ""): RagIndexStatus {
        val graphs = store.graphFiles()
        return RagIndexStatus(
            phase = phase,
            fileCount = store.fileStates().size,
            chunkCount = store.chunkCount(),
            graphFileCount = graphs.size,
            symbolCount = graphs.values.sumOf { it.graph.symbols.size },
            edgeCount = graphs.values.sumOf { it.graph.edges.size },
            reason = reason
        )
    }

    private fun belongsToProject(path: String): Boolean {
        val root = project.basePath?.replace('\\', '/')?.trimEnd('/') ?: return false
        val normalized = path.replace('\\', '/')
        return normalized == root || normalized.startsWith("$root/")
    }

    override fun dispose() {
        scope.cancel()
        pendingPaths.clear()
        RagRetriever.clearProject(project)
    }

    companion object {
        private const val FILE_EVENT_DEBOUNCE_MILLIS = 750L
        private const val RAG_PREFETCH_DELAY_MILLIS = 500L

        fun getInstance(project: Project): RagProjectIndexService =
            project.getService(RagProjectIndexService::class.java)
    }
}
