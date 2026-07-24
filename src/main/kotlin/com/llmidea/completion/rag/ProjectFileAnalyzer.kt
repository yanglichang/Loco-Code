package com.llmidea.completion.rag

import com.llmidea.completion.ast.AstNode
import com.llmidea.completion.ast.TreeSitterParser
import com.llmidea.completion.graph.CodeGraph
import com.llmidea.completion.graph.GraphBuilder

/**
 * 单文件统一分析入口。
 *
 * 同一份源码只执行一次 AST 解析，同时生成 RAG 代码块和 Code Graph。
 * 后台索引、增量更新和内存覆盖层都应复用这个入口，避免两套索引重复解析。
 */
internal object ProjectFileAnalyzer {

    private const val FALLBACK_CHUNK_LINES = 50

    fun analyze(source: String, filePath: String, languageId: String): ParsedFileArtifact {
        if (source.isBlank()) return ParsedFileArtifact(emptyList(), CodeGraph())
        val nodes = TreeSitterParser.parseSource(source, languageId)
        return ParsedFileArtifact(
            chunks = buildChunks(source, filePath, languageId, nodes),
            graph = GraphBuilder.build(nodes, filePath)
        )
    }

    private fun buildChunks(
        source: String,
        filePath: String,
        languageId: String,
        nodes: List<AstNode>
    ): List<CodeChunk> {
        val methodNodes = nodes.filterIsInstance<AstNode.MethodNode>()
            .sortedBy { it.range.startLine }
        if (methodNodes.isNotEmpty()) {
            return methodNodes.map { method ->
                CodeChunk(
                    filePath = filePath,
                    symbol = if (method.className != null) {
                        "${method.className}.${method.name}"
                    } else {
                        method.name
                    },
                    summary = null,
                    code = extractLines(source, method.range.startLine, method.range.endLine),
                    lineStart = method.range.startLine,
                    lineEnd = method.range.endLine,
                    language = languageId
                )
            }
        }

        val lines = source.lines()
        return buildList {
            var start = 0
            while (start < lines.size) {
                val end = minOf(start + FALLBACK_CHUNK_LINES - 1, lines.lastIndex)
                val code = lines.subList(start, end + 1).joinToString("\n")
                if (code.isNotBlank()) {
                    add(
                        CodeChunk(
                            filePath = filePath,
                            symbol = null,
                            summary = null,
                            code = code,
                            lineStart = start,
                            lineEnd = end,
                            language = languageId
                        )
                    )
                }
                start = end + 1
            }
        }
    }

    private fun extractLines(source: String, startLine: Int, endLine: Int): String {
        val lines = source.lines()
        val start = startLine.coerceIn(0, lines.lastIndex)
        val end = endLine.coerceIn(start, lines.lastIndex)
        return lines.subList(start, end + 1).joinToString("\n")
    }
}

internal data class ParsedFileArtifact(
    val chunks: List<CodeChunk>,
    val graph: CodeGraph
)
