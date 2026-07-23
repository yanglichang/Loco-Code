package com.llmidea.completion.rag

import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiManager
import com.llmidea.completion.ast.AstNode
import com.llmidea.completion.ast.TreeSitterParser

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
 * 增量索引:文件变化时删除旧记录 → 重新索引。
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

    /** 无方法时按行分块的行数。 */
    private const val FALLBACK_CHUNK_LINES = 50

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
        store: EmbeddingStore
    ): Boolean {
        indicator.isIndeterminate = false
        indicator.text = "检查 embedding 服务…"
        when (val probe = embeddingClient.embed("code index availability probe")) {
            is EmbeddingResponse.Ok -> Unit
            else -> {
                log.warn("跳过代码索引:embedding 服务不可用(${probe::class.simpleName})")
                return false
            }
        }

        val files = collectSourceFiles(project)
        indicator.text = "索引代码文件(${files.size} 个)…"
        indicator.fraction = 0.0

        var indexed = 0
        for ((index, vfile) in files.withIndex()) {
            if (indicator.isCanceled) break
            indicator.fraction = index.toDouble() / files.size.coerceAtLeast(1)
            indicator.text2 = vfile.path

            try {
                indexFile(project, vfile, embeddingClient, store)
                indexed++
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                log.warn("索引失败 ${vfile.path}: ${e.message}")
            }
        }
        if (!indicator.isCanceled) {
            store.deleteFilesNotIn(files.mapTo(mutableSetOf()) { it.path })
        }
        indicator.fraction = 1.0
        log.info("代码索引完成:$indexed/${files.size} 个文件")
        return !indicator.isCanceled
    }

    /**
     * 索引单个文件:分块 → embedding → 存储。
     * 先删除该文件的旧索引,再重新索引。
     */
    private suspend fun indexFile(
        project: Project,
        vfile: VirtualFile,
        embeddingClient: EmbeddingClient,
        store: EmbeddingStore
    ) {
        val languageId = languageIdFor(vfile) ?: return
        if (vfile.length > MAX_FILE_BYTES) {
            store.deleteByFile(vfile.path)
            return
        }

        val psiFile = com.intellij.openapi.application.ReadAction.compute<PsiFile?, Throwable> {
            PsiManager.getInstance(project).findFile(vfile)
        } ?: return
        val source = com.intellij.openapi.application.ReadAction.compute<String, Throwable> {
            psiFile.text
        } ?: return
        if (source.isBlank()) {
            store.deleteByFile(vfile.path)
            return
        }

        // 分块
        val chunks = chunkFile(source, vfile.path, languageId)
        if (chunks.isEmpty()) {
            store.deleteByFile(vfile.path)
            return
        }

        // 逐块 embedding + 存储(最多 MAX_CHUNKS_PER_FILE 个块)
        val embedded = mutableListOf<Pair<CodeChunk, FloatArray>>()
        var failedChunks = 0
        for (chunk in chunks.take(MAX_CHUNKS_PER_FILE)) {
            val resp = embeddingClient.embed(chunk.code)
            when (resp) {
                is EmbeddingResponse.Ok -> embedded.add(chunk to resp.embedding)
                is EmbeddingResponse.Empty, is EmbeddingResponse.HttpError,
                is EmbeddingResponse.ProtocolError, is EmbeddingResponse.ConnectError -> {
                    failedChunks++
                    continue
                }
            }
        }
        if (failedChunks > 0) {
            log.warn("${vfile.path}: $failedChunks 个代码块 embedding 失败")
        }
        // Embedding 服务暂时不可用时保留旧索引，避免一次失败清空可用数据。
        if (embedded.isNotEmpty()) store.replaceFile(vfile.path, embedded)
    }

    /**
     * 对文件文本分块。
     * 优先按 AST 方法/类边界切分;无方法时按行数分块。
     */
    private fun chunkFile(source: String, filePath: String, languageId: String): List<CodeChunk> {
        val nodes = TreeSitterParser.parseSource(source, languageId)

        // 提取方法和类节点,按行范围分块
        val methodNodes = nodes.filterIsInstance<AstNode.MethodNode>().sortedBy { it.range.startLine }
        if (methodNodes.isNotEmpty()) {
            return methodNodes.mapIndexed { _, m ->
                val code = extractLines(source, m.range.startLine, m.range.endLine)
                CodeChunk(
                    filePath = filePath,
                    symbol = if (m.className != null) "${m.className}.${m.name}" else m.name,
                    summary = null,
                    code = code,
                    lineStart = m.range.startLine,
                    lineEnd = m.range.endLine,
                    language = languageId
                )
            }
        }

        // 退化:按行数分块
        val lines = source.lines()
        val chunks = mutableListOf<CodeChunk>()
        var start = 0
        while (start < lines.size) {
            val end = minOf(start + FALLBACK_CHUNK_LINES - 1, lines.size - 1)
            val code = lines.subList(start, end + 1).joinToString("\n")
            if (code.isNotBlank()) {
                chunks.add(CodeChunk(
                    filePath = filePath,
                    symbol = null,
                    summary = null,
                    code = code,
                    lineStart = start,
                    lineEnd = end,
                    language = languageId
                ))
            }
            start = end + 1
        }
        return chunks
    }

    /**
     * 从源码文本中提取 [startLine, endLine] 行(0-based)。
     */
    private fun extractLines(source: String, startLine: Int, endLine: Int): String {
        val lines = source.lines()
        val s = startLine.coerceIn(0, lines.lastIndex)
        val e = endLine.coerceIn(s, lines.lastIndex)
        return lines.subList(s, e + 1).joinToString("\n")
    }

    /**
     * 收集项目中所有可索引的源文件。
     * 在读锁内遍历 VFS(ProjectFileIndex.isExcluded 需要读锁)。
     * 排除库文件和 .class 文件。
     */
    private fun collectSourceFiles(project: Project): List<VirtualFile> {
        val result = mutableListOf<VirtualFile>()
        val baseDir = project.baseDir ?: return result
        val fileIndex = ProjectFileIndex.getInstance(project)

        // 在读锁内遍历 VFS(ProjectFileIndex 的 isExcluded 需要读锁)
        com.intellij.openapi.application.ReadAction.run<Throwable> {
            com.intellij.openapi.vfs.VfsUtilCore.iterateChildrenRecursively(
                baseDir,
                { file ->
                    // 过滤器:目录或支持的源文件扩展名
                    file.isDirectory || SUPPORTED_EXTENSIONS.keys.any { file.name.endsWith(it) }
                }
            ) { file ->
                if (!file.isDirectory && !file.name.endsWith(".class")) {
                    // 跳过 excluded 文件(如 build/、.gradle/ 等)
                    val excluded = try {
                        fileIndex.isExcluded(file)
                    } catch (_: Exception) {
                        false // isExcluded 出错时不排除,保守处理
                    }
                    val ext = SUPPORTED_EXTENSIONS.keys.find { file.name.endsWith(it) }
                    if (ext != null && !excluded) {
                        result.add(file)
                    }
                }
                true // 继续遍历
            }
        }
        return result
    }

    private fun languageIdFor(vfile: VirtualFile): String? {
        val ext = SUPPORTED_EXTENSIONS.entries.find { vfile.name.endsWith(it.key) }
        return ext?.value
    }
}
