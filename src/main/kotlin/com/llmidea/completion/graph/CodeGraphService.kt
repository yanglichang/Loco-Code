package com.llmidea.completion.graph

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.project.Project
import com.intellij.psi.PsiFile
import com.llmidea.completion.ast.TreeSitterParser
import java.util.concurrent.ConcurrentHashMap

/**
 * 代码知识图谱应用级服务(Phase 1)。
 *
 * 维护项目级 [CodeGraph],在补全时查询当前符号的相关上下文。
 *
 * 初始版本:文件打开/补全时按需解析单个文件构建局部图,缓存到内存。
 * 后续可扩展为:监听 VFS 变化增量更新、全量重建项目图。
 *
 * 在 `plugin.xml` 中注册为 `<applicationService>`。
 * 实现 [Disposable] 以在插件卸载时清理。
 */
class CodeGraphService : Disposable {

    private val log = logger<CodeGraphService>()

    /** 文件路径 → 该文件的 Code Graph(局部缓存)。 */
    private val fileGraphs = ConcurrentHashMap<String, CodeGraph>()
    private val fileGraphStamps = ConcurrentHashMap<String, Long>()
    private val fileGraphUpdatedAt = ConcurrentHashMap<String, Long>()

    /** 合并后的全局图(延迟计算,文件变化时失效)。 */
    @Volatile
    private var cachedGlobalGraph: CodeGraph? = null

    val graph: CodeGraph
        get() {
            cachedGlobalGraph?.let { return it }
            val merged = GraphBuilder.merge(fileGraphs.values.toList())
            cachedGlobalGraph = merged
            return merged
        }

    /**
     * 为指定文件构建(或刷新)局部 Code Graph。
     * 可从后台线程调用;内部只在复制 PSI 文件快照时持有读锁。
     *
     * @param psiFile    要解析的文件
     * @param languageId 语言 ID
     * @return 该文件的 Code Graph(可能为空图)
     */
    fun indexFile(psiFile: PsiFile, languageId: String): CodeGraph {
        val identity = ReadAction.compute<SourceIdentity?, RuntimeException> {
            if (!psiFile.isValid) return@compute null
            SourceIdentity(
                filePath = psiFile.virtualFile?.path ?: psiFile.name,
                modificationStamp = psiFile.viewProvider.document?.modificationStamp
                    ?: psiFile.virtualFile?.modificationStamp
                    ?: -1L
            )
        } ?: return CodeGraph()

        val cached = fileGraphs[identity.filePath]
        if (cached != null) {
            val unchanged = fileGraphStamps[identity.filePath] == identity.modificationStamp
            val recentlyParsed = System.currentTimeMillis() -
                (fileGraphUpdatedAt[identity.filePath] ?: 0L) < GRAPH_REFRESH_INTERVAL_MILLIS
            // 输入期间允许图上下文短暂滞后,避免每个字符都运行一次原生解析。
            if (unchanged || recentlyParsed) return cached
        }

        val source = ReadAction.compute<String?, RuntimeException> {
            if (psiFile.isValid) psiFile.text else null
        } ?: return cached ?: CodeGraph()

        // 原生解析可能较慢,必须在读锁外执行。
        val nodes = TreeSitterParser.parseSource(source, languageId)
        val fileGraph = GraphBuilder.build(nodes, identity.filePath)
        fileGraphs[identity.filePath] = fileGraph
        fileGraphStamps[identity.filePath] = identity.modificationStamp
        fileGraphUpdatedAt[identity.filePath] = System.currentTimeMillis()
        cachedGlobalGraph = null // 失效缓存
        return fileGraph
    }

    /**
     * 查询与当前光标位置相关的符号。
     *
     * 1. 解析当前文件,更新局部图;
     * 2. 根据光标行号找到包含的方法/类;
     * 3. 从该符号出发扩展相关符号(调用链/引用链)。
     *
     * @param psiFile    当前文件
     * @param offset     光标偏移
     * @param languageId 语言 ID
     * @param maxChars   格式化结果最大字符数
     * @return 格式化的符号图上下文文本;不可用或为空时返回空串
     */
    fun relatedSymbols(
        psiFile: PsiFile,
        offset: Int,
        languageId: String,
        maxChars: Int
    ): String {
        if (maxChars <= 0) return ""

        val fileGraph = indexFile(psiFile, languageId)
        if (fileGraph.isEmpty()) return ""

        // 根据 offset 估算当前行号
        val currentLine = ReadAction.compute<Int, RuntimeException> {
            if (!psiFile.isValid) return@compute 0
            val doc = psiFile.viewProvider.document
            if (doc != null && offset >= 0 && offset <= doc.textLength) doc.getLineNumber(offset) else 0
        }

        // 在当前文件图中找到包含当前行的方法或类
        val currentSymbol = findContainingSymbol(fileGraph, currentLine)
        if (currentSymbol == null) return ""

        // 在全局图中扩展
        val globalGraph = graph
        val related = globalGraph.expandFrom(currentSymbol, maxDepth = 1, maxResults = 5)
        if (related.isEmpty()) return ""

        return GraphBuilder.formatSymbols(related, maxChars)
    }

    /**
     * 在文件局部图中找到包含指定行号的符号(优先方法,其次类)。
     */
    private fun findContainingSymbol(fileGraph: CodeGraph, line: Int): String? {
        // 优先匹配方法(范围最窄)
        val method = fileGraph.symbols.values
            .filter { it.kind == "method" && line >= it.range.startLine && line <= it.range.endLine }
            .maxByOrNull { it.range.startLine }
        if (method != null) return method.name

        // 其次匹配类
        val cls = fileGraph.symbols.values
            .filter { it.kind == "class" && line >= it.range.startLine && line <= it.range.endLine }
            .maxByOrNull { it.range.startLine }
        return cls?.name
    }

    /**
     * 清除所有缓存(配置变更或手动重建时调用)。
     */
    fun clear() {
        fileGraphs.clear()
        fileGraphStamps.clear()
        fileGraphUpdatedAt.clear()
        cachedGlobalGraph = null
    }

    override fun dispose() {
        clear()
    }

    companion object {
        private const val GRAPH_REFRESH_INTERVAL_MILLIS = 5_000L

        fun getInstance(project: Project): CodeGraphService = project.getService(CodeGraphService::class.java)
    }

    private data class SourceIdentity(
        val filePath: String,
        val modificationStamp: Long
    )
}
