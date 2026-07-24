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

    private const val MAX_CHUNK_LINES = 50
    private const val MAX_CHUNK_CHARS = 1_000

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
        val lines = source.lines()
        val methodNodes = nodes.filterIsInstance<AstNode.MethodNode>()
            .sortedBy { it.range.startLine }
        if (methodNodes.isNotEmpty()) {
            return methodNodes.flatMap { method ->
                chunkRange(
                    lines = lines,
                    filePath = filePath,
                    languageId = languageId,
                    symbol = if (method.className != null) {
                        "${method.className}.${method.name}"
                    } else {
                        method.name
                    },
                    requestedStart = method.range.startLine,
                    requestedEnd = method.range.endLine
                )
            }
        }

        return chunkRange(
            lines = lines,
            filePath = filePath,
            languageId = languageId,
            symbol = null,
            requestedStart = 0,
            requestedEnd = lines.lastIndex
        )
    }

    /**
     * Embedding 模型的上下文窗口远小于补全模型。除了限制行数，还必须限制字符数；
     * 否则压缩后的单行源码或超长方法会让本地 embedding 服务直接返回 HTTP 500。
     */
    private fun chunkRange(
        lines: List<String>,
        filePath: String,
        languageId: String,
        symbol: String?,
        requestedStart: Int,
        requestedEnd: Int
    ): List<CodeChunk> {
        if (lines.isEmpty()) return emptyList()
        val start = requestedStart.coerceIn(0, lines.lastIndex)
        val end = requestedEnd.coerceIn(start, lines.lastIndex)
        val chunks = mutableListOf<CodeChunk>()
        val buffer = StringBuilder()
        var chunkStart = start
        var chunkEnd = start

        fun addChunk(code: String, lineStart: Int, lineEnd: Int) {
            if (code.isBlank()) return
            chunks += CodeChunk(
                filePath = filePath,
                symbol = symbol,
                summary = null,
                code = code,
                lineStart = lineStart,
                lineEnd = lineEnd,
                language = languageId
            )
        }

        fun flush() {
            addChunk(buffer.toString(), chunkStart, chunkEnd)
            buffer.setLength(0)
        }

        for (lineIndex in start..end) {
            val line = lines[lineIndex]
            if (line.length > MAX_CHUNK_CHARS) {
                flush()
                line.chunked(MAX_CHUNK_CHARS).forEach { part ->
                    addChunk(part, lineIndex, lineIndex)
                }
                chunkStart = lineIndex + 1
                continue
            }

            val addedChars = line.length + if (buffer.isEmpty()) 0 else 1
            val lineCount = if (buffer.isEmpty()) 1 else lineIndex - chunkStart + 1
            if (buffer.isNotEmpty() &&
                (buffer.length + addedChars > MAX_CHUNK_CHARS || lineCount > MAX_CHUNK_LINES)
            ) {
                flush()
                chunkStart = lineIndex
            }
            if (buffer.isEmpty()) chunkStart = lineIndex
            if (buffer.isNotEmpty()) buffer.append('\n')
            buffer.append(line)
            chunkEnd = lineIndex
        }
        flush()
        return chunks
    }
}

internal data class ParsedFileArtifact(
    val chunks: List<CodeChunk>,
    val graph: CodeGraph
)
