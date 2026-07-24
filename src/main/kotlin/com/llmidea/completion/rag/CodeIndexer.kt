package com.llmidea.completion.rag

import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiManager
import com.llmidea.completion.conn.LlamaConnectionService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive

/**
 * 代码索引器(Phase 1:RAG)。
 *
 * 遍历项目源文件,按 AST 方法/类边界分块,逐块生成 embedding 存入 [EmbeddingStore]。
 *
 * 分块策略:
 *  - 优先按 [AstNode.MethodNode] 边界切分(含签名 + 方法体);
 *  - 无方法的文件按行数分块(每 50 行一块);
 *  - 跳过 >100KB 的文件;每文件最多索引 50 个块。
 *
 * 增量索引:按文件元数据和内容哈希跳过未变化文件,并复用未变化代码块的向量。
 *
 * 通过 `Task.Backgroundable` 在后台执行,可取消,带进度指示。
 * PSI 入口不写 JUnit(通过 runIde 验证)。
 */
object CodeIndexer {

    private val log = logger<CodeIndexer>()

    /** 跳过超过此字节数的文件。 */
    private const val MAX_FILE_BYTES = 100 * 1024

    /** 每文件最多索引的块数。 */
    private const val MAX_CHUNKS_PER_FILE = 50

    private const val EMBEDDING_READY_ATTEMPTS = 20
    private const val EMBEDDING_READY_RETRY_MILLIS = 500L

    /** 支持索引的文件扩展名 → 语言 ID 映射(覆盖所有 tree-sitter 支持的语言)。 */
    private val SUPPORTED_EXTENSIONS = mapOf(
        ".java" to "java",
        ".kt" to "kotlin",
        ".kts" to "kotlin",
        ".py" to "python",
        ".js" to "javascript",
        ".jsx" to "javascript",
        ".ts" to "typescript",
        ".tsx" to "tsx",
        ".c" to "c",
        ".h" to "c",
        ".cpp" to "cpp",
        ".cc" to "cpp",
        ".cxx" to "cpp",
        ".hpp" to "cpp",
        ".cs" to "c_sharp",
        ".go" to "go",
        ".rs" to "rust",
        ".rb" to "ruby",
        ".php" to "php",
        ".swift" to "swift",
        ".scala" to "scala",
        ".hs" to "haskell",
        ".sh" to "bash",
        ".bash" to "bash",
        ".html" to "html",
        ".htm" to "html",
        ".css" to "css",
        ".json" to "json",
        ".toml" to "toml",
        ".ml" to "ocaml",
        ".mli" to "ocaml_interface",
        ".v" to "verilog",
        ".sv" to "verilog",
        ".jl" to "julia",
        ".ql" to "ql",
        ".agda" to "agda"
    )

    /**
     * 索引整个项目的源文件。
     *
     * @param project   当前项目
     * @param indicator 进度指示器(可取消)
     * @param embeddingClient embedding 客户端
     * @param store     向量存储
     */
    suspend fun indexProject(
        project: Project,
        indicator: ProgressIndicator,
        embeddingClient: EmbeddingClient,
        store: EmbeddingStore,
        includeEmbeddings: Boolean = true,
        force: Boolean = false
    ): Boolean {
        val startedAt = System.nanoTime()
        indicator.isIndeterminate = false
        indicator.text = "加载代码索引…"
        if (!store.isWarmedUp()) {
            val warmUp = store.warmUp(RagIndexProfile.current())
            if (!warmUp.success) {
                log.warn("跳过代码索引:索引存储加载失败(${warmUp.reason})")
                return false
            }
        }

        val files = collectSourceFiles(project)
        log.info(
            "project_cache.build phase=start files=${files.size} force=$force " +
                "embeddings=$includeEmbeddings"
        )
        currentCoroutineContext().ensureActive()
        if (indicator.isCanceled) return false
        store.deleteFilesNotIn(files.mapTo(mutableSetOf()) { it.path })
        val success = indexFiles(
            project,
            files,
            indicator,
            embeddingClient,
            store,
            includeEmbeddings,
            force
        )
        log.info(
            "project_cache.build phase=done outcome=${if (success) "success" else "partial"} " +
                "files=${files.size} graphFiles=${store.graphFiles().size} " +
                "chunks=${store.chunkCount()} totalMs=${elapsedMillis(startedAt)}"
        )
        return success
    }

    /**
     * 索引指定文件集合,不清理集合之外的索引,供 VFS 增量更新复用。
     */
    suspend fun indexFiles(
        project: Project,
        files: Collection<VirtualFile>,
        indicator: ProgressIndicator,
        embeddingClient: EmbeddingClient,
        store: EmbeddingStore,
        includeEmbeddings: Boolean = true,
        force: Boolean = false
    ): Boolean {
        indicator.isIndeterminate = false
        indicator.text = "索引代码文件(${files.size} 个)…"
        indicator.fraction = 0.0

        var succeeded = 0
        var allSucceeded = true
        for ((index, vfile) in files.withIndex()) {
            currentCoroutineContext().ensureActive()
            if (indicator.isCanceled) return false
            indicator.fraction = index.toDouble() / files.size.coerceAtLeast(1)
            indicator.text2 = vfile.path

            try {
                if (indexFile(
                        project,
                        vfile,
                        indicator,
                        embeddingClient,
                        store,
                        includeEmbeddings,
                        force
                    )
                ) {
                    succeeded++
                } else {
                    if (indicator.isCanceled) return false
                    allSucceeded = false
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.warn("索引失败 ${vfile.path}: ${e.message}")
                allSucceeded = false
            }
        }
        indicator.fraction = 1.0
        log.info("代码索引完成:$succeeded/${files.size} 个文件")
        return allSucceeded
    }

    /**
     * 索引单个文件。只有全部新代码块都取得向量后才原子替换旧索引。
     */
    private suspend fun indexFile(
        project: Project,
        vfile: VirtualFile,
        indicator: ProgressIndicator,
        embeddingClient: EmbeddingClient,
        store: EmbeddingStore,
        includeEmbeddings: Boolean,
        force: Boolean
    ): Boolean {
        val startedAt = System.nanoTime()
        val languageId = languageIdFor(vfile) ?: return true
        val filePath = vfile.path
        if (vfile.length > MAX_FILE_BYTES) {
            return store.deleteByFile(filePath)
        }

        val fileSize = vfile.length
        val modifiedAt = vfile.timeStamp
        val previousState = store.fileState(filePath)
        val previousGraph = store.graphFile(filePath)
        if (!shouldReadFile(previousState, fileSize, modifiedAt, force) && previousGraph != null) {
            log.debug("project_cache.file outcome=unchanged path=$filePath")
            return true
        }

        val source = com.intellij.openapi.application.ReadAction.compute<String?, Throwable> {
            PsiManager.getInstance(project).findFile(vfile)?.text
        } ?: return false
        if (source.isBlank()) {
            return store.deleteByFile(filePath)
        }

        val contentHash = EmbeddingStore.sha256(source)
        val state = IndexedFileState(
            filePath = filePath,
            fileSize = fileSize,
            modifiedAt = modifiedAt,
            contentHash = contentHash,
            language = languageId
        )
        if (!force && previousGraph?.contentHash == contentHash && !includeEmbeddings) {
            return true
        }
        if (!force && previousState?.contentHash == contentHash) {
            if (previousGraph?.contentHash != contentHash) {
                val artifact = ProjectFileAnalyzer.analyze(source, filePath, languageId)
                if (!store.replaceGraphFile(filePath, contentHash, artifact.graph)) return false
            }
            currentCoroutineContext().ensureActive()
            if (indicator.isCanceled) return false
            return store.updateFileState(state)
        }

        currentCoroutineContext().ensureActive()
        if (indicator.isCanceled) return false
        val artifact = ProjectFileAnalyzer.analyze(source, filePath, languageId)
        val graphStored = store.replaceGraphFile(filePath, contentHash, artifact.graph)
        val chunks = artifact.chunks.take(MAX_CHUNKS_PER_FILE)
        if (!includeEmbeddings) {
            val ragCleared = store.deleteRagByFile(filePath)
            log.info(
                "project_cache.file outcome=${if (graphStored && ragCleared) "graph_updated" else "error"} " +
                    "language=$languageId symbols=${artifact.graph.symbols.size} " +
                    "edges=${artifact.graph.edges.size} embeddings=false totalMs=${elapsedMillis(startedAt)}"
            )
            return graphStored && ragCleared
        }
        if (chunks.isEmpty()) {
            return store.deleteRagByFile(filePath) && graphStored
        }

        val vectors = if (force) {
            MutableList<FloatArray?>(chunks.size) { null }
        } else {
            selectReusableChunkVectors(chunks, store.fileEntries(filePath)).toMutableList()
        }
        if (vectors.any { it == null } && !LlamaConnectionService.instance.ensureEmbeddingServer()) {
            log.warn("$filePath:embedding server 不可用,保留旧索引")
            return false
        }
        for (index in chunks.indices) {
            currentCoroutineContext().ensureActive()
            if (indicator.isCanceled) return false
            if (vectors[index] != null) continue

            when (val response = embedForIndex(embeddingClient, chunks[index].code)) {
                is EmbeddingResponse.Ok -> vectors[index] = response.embedding
                is EmbeddingResponse.Empty, is EmbeddingResponse.HttpError,
                is EmbeddingResponse.ProtocolError, is EmbeddingResponse.ConnectError -> {
                    log.warn("$filePath:代码块 $index embedding 失败(${response::class.simpleName})")
                    return false
                }
            }
        }

        val entries = assembleCompleteFileEntries(chunks, vectors) ?: return false
        currentCoroutineContext().ensureActive()
        if (indicator.isCanceled) return false
        val stored = store.replaceFile(state, entries) && graphStored
        log.info(
            "project_cache.file outcome=${if (stored) "updated" else "error"} language=$languageId " +
                "symbols=${artifact.graph.symbols.size} edges=${artifact.graph.edges.size} " +
                "chunks=${entries.size} embeddings=true totalMs=${elapsedMillis(startedAt)}"
        )
        return stored
    }

    private suspend fun embedForIndex(client: EmbeddingClient, text: String): EmbeddingResponse {
        var response: EmbeddingResponse = EmbeddingResponse.ConnectError("not attempted")
        repeat(EMBEDDING_READY_ATTEMPTS) { attempt ->
            currentCoroutineContext().ensureActive()
            val currentResponse = EmbeddingScheduler.instance.runIndex { client.embed(text) }
            response = currentResponse
            val retryable = currentResponse is EmbeddingResponse.ConnectError ||
                currentResponse is EmbeddingResponse.HttpError && currentResponse.code == 503
            if (!retryable || attempt == EMBEDDING_READY_ATTEMPTS - 1) return currentResponse
            delay(EMBEDDING_READY_RETRY_MILLIS)
        }
        return response
    }

    /** 按代码哈希为新块选择可复用的旧向量,未命中的位置为 null。 */
    internal fun selectReusableChunkVectors(
        chunks: List<CodeChunk>,
        previousEntries: List<Pair<CodeChunk, FloatArray>>
    ): List<FloatArray?> {
        val vectorsByHash = HashMap<String, FloatArray>(previousEntries.size)
        for ((chunk, vector) in previousEntries) {
            vectorsByHash.putIfAbsent(EmbeddingStore.sha256(chunk.code), vector)
        }
        return chunks.map { vectorsByHash[EmbeddingStore.sha256(it.code)] }
    }

    /** 仅在每个代码块都有向量时组装最终结果,防止提交部分文件。 */
    internal fun assembleCompleteFileEntries(
        chunks: List<CodeChunk>,
        vectors: List<FloatArray?>
    ): List<Pair<CodeChunk, FloatArray>>? {
        if (chunks.size != vectors.size || vectors.any { it == null }) return null
        return chunks.indices.map { index -> chunks[index] to requireNotNull(vectors[index]) }
    }

    internal fun shouldReadFile(
        previousState: IndexedFileState?,
        fileSize: Long,
        modifiedAt: Long,
        force: Boolean
    ): Boolean {
        if (force || previousState == null) return true
        return previousState.fileSize != fileSize || previousState.modifiedAt != modifiedAt
    }

    /**
     * 收集项目中所有可索引的源文件。
     * ProjectFileIndex 只遍历 content roots,自动跳过 excluded/build/library 目录。
     */
    private fun collectSourceFiles(project: Project): List<VirtualFile> {
        val result = mutableListOf<VirtualFile>()
        val fileIndex = ProjectFileIndex.getInstance(project)

        com.intellij.openapi.application.ReadAction.run<Throwable> {
            fileIndex.iterateContent { file ->
                if (!file.isDirectory && languageIdFor(file) != null) result.add(file)
                true
            }
        }
        return result
    }

    private fun languageIdFor(vfile: VirtualFile): String? {
        val fileName = vfile.name.lowercase()
        val ext = SUPPORTED_EXTENSIONS.entries.find { fileName.endsWith(it.key) }
        return ext?.value
    }

    private fun elapsedMillis(startedAtNanos: Long): Long =
        (System.nanoTime() - startedAtNanos) / 1_000_000
}
