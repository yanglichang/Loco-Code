package com.llmidea.completion.completion

import com.llmidea.completion.rag.CodeChunk
import com.llmidea.completion.rag.ScoredChunk

/** 把 Graph 命中的内存代码块压缩为严格有界的 Prompt 片段。 */
internal object ProjectContextFormatter {

    /**
     * 将语义相似度和 Graph 距离合成一个顺序，再按文件与行范围去重。
     * Graph 命中按 BFS 顺序给 boost；同一块同时被 RAG 与 Graph 命中时分数相加。
     */
    fun formatRankedProjectChunks(
        ragChunks: List<ScoredChunk>,
        graphChunks: List<CodeChunk>,
        maxChars: Int
    ): String {
        if (maxChars <= 0 || ragChunks.isEmpty() && graphChunks.isEmpty()) return ""
        val candidates = LinkedHashMap<String, RankedCandidate>()
        ragChunks.forEachIndexed { index, scored ->
            val key = key(scored.chunk)
            candidates[key] = RankedCandidate(
                chunk = scored.chunk,
                score = scored.score.coerceIn(-1f, 1f).toDouble(),
                rag = true,
                graph = false,
                order = index
            )
        }
        graphChunks.forEachIndexed { index, chunk ->
            val key = key(chunk)
            val boost = (GRAPH_BASE_BOOST - index * GRAPH_ORDER_PENALTY).coerceAtLeast(0.2)
            val previous = candidates[key]
            candidates[key] = if (previous == null) {
                RankedCandidate(chunk, boost, rag = false, graph = true, order = ragChunks.size + index)
            } else {
                previous.copy(score = previous.score + boost, graph = true)
            }
        }
        val ranked = candidates.values.sortedWith(
            compareByDescending<RankedCandidate> { it.score }
                .thenBy { it.chunk.filePath }
                .thenBy { it.chunk.lineStart }
                .thenBy { it.chunk.lineEnd }
                .thenBy { it.order }
        )
        val title = "// project context (ranked by graph + similarity):\n"
        if (title.length >= maxChars) return ""
        return buildString(maxChars) {
            append(title)
            for (candidate in ranked) {
                val source = when {
                    candidate.graph && candidate.rag -> "graph+rag"
                    candidate.graph -> "graph"
                    else -> "rag"
                }
                val chunk = candidate.chunk
                val header = "// [$source] ${chunk.filePath}" +
                    (chunk.symbol?.let { " ($it)" } ?: "") + ":\n"
                val entry = header + chunk.code.trimEnd() + "\n// end\n"
                val remaining = maxChars - length
                if (remaining <= 0) break
                if (entry.length <= remaining) {
                    append(entry)
                } else {
                    append(entry, 0, remaining)
                    break
                }
            }
        }.trimEnd()
    }

    fun formatGraphChunks(
        chunks: List<CodeChunk>,
        maxChars: Int,
        existingContext: String = ""
    ): String {
        if (chunks.isEmpty() || maxChars <= 0) return ""
        val uniqueChunks = chunks.filterNot { chunk ->
            existingContext.contains(chunk.filePath) &&
                (chunk.symbol == null || existingContext.contains("(${chunk.symbol})"))
        }
        if (uniqueChunks.isEmpty()) return ""
        val title = "// related code by call graph:\n"
        if (title.length >= maxChars) return ""
        return buildString(maxChars) {
            append(title)
            for (chunk in uniqueChunks) {
                val header = "// from ${chunk.filePath}" +
                    (chunk.symbol?.let { " ($it)" } ?: "") + ":\n"
                val entry = header + chunk.code.trimEnd() + "\n// end\n"
                val remaining = maxChars - length
                if (remaining <= 0) break
                if (entry.length <= remaining) {
                    append(entry)
                } else {
                    append(entry, 0, remaining)
                    break
                }
            }
        }.trimEnd()
    }

    private fun key(chunk: CodeChunk): String =
        "${chunk.filePath}:${chunk.lineStart}:${chunk.lineEnd}"

    private data class RankedCandidate(
        val chunk: CodeChunk,
        val score: Double,
        val rag: Boolean,
        val graph: Boolean,
        val order: Int
    )

    private const val GRAPH_BASE_BOOST = 1.25
    private const val GRAPH_ORDER_PENALTY = 0.05
}
