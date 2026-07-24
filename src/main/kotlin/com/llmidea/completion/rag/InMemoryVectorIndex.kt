package com.llmidea.completion.rag

import java.util.Collections
import java.util.LinkedHashMap
import java.util.PriorityQueue
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.sqrt

class InMemoryVectorIndex {

    private val snapshot = AtomicReference(IndexSnapshot())

    fun replaceFile(filePath: String, entries: List<Pair<CodeChunk, FloatArray>>) {
        if (entries.isEmpty()) {
            removeFile(filePath)
            return
        }

        val replacement = Collections.unmodifiableList(ArrayList(entries))
        while (true) {
            val current = snapshot.get()
            val updated = LinkedHashMap(current.files)
            updated[filePath] = replacement
            val immutableFiles = Collections.unmodifiableMap(updated)
            val next = IndexSnapshot(immutableFiles, buildSymbolIndex(immutableFiles))
            if (snapshot.compareAndSet(current, next)) return
        }
    }

    fun removeFile(filePath: String) {
        while (true) {
            val current = snapshot.get()
            if (filePath !in current.files) return

            val updated = LinkedHashMap(current.files)
            updated.remove(filePath)
            val immutableFiles = Collections.unmodifiableMap(updated)
            val next = IndexSnapshot(immutableFiles, buildSymbolIndex(immutableFiles))
            if (snapshot.compareAndSet(current, next)) return
        }
    }

    fun clear() {
        snapshot.set(IndexSnapshot())
    }

    fun isEmpty(): Boolean = snapshot.get().files.isEmpty()

    fun chunkCount(): Int = snapshot.get().files.values.sumOf { it.size }

    fun fileEntries(filePath: String): List<Pair<CodeChunk, FloatArray>> =
        snapshot.get().files[filePath].orEmpty()

    /**
     * Graph 查询根据预先构建的符号倒排表取得代码块，不访问 SQLite，也不扫描
     * 全部向量。支持完整名与短名称后缀匹配。
     */
    fun chunksForSymbols(
        symbolNames: Collection<String>,
        excludeFilePath: String? = null,
        maxResults: Int = 8
    ): List<CodeChunk> {
        if (symbolNames.isEmpty() || maxResults <= 0) return emptyList()
        val result = ArrayList<CodeChunk>(minOf(maxResults, 8))
        val seen = HashSet<String>()
        val symbolIndex = snapshot.get().symbols
        for (wanted in symbolNames) {
            val candidates = buildList {
                addAll(symbolIndex[wanted].orEmpty())
                addAll(symbolIndex[shortSymbolKey(wanted.substringAfterLast('.'))].orEmpty())
            }
            for (chunk in candidates) {
                if (chunk.filePath == excludeFilePath) continue
                val key = "${chunk.filePath}:${chunk.lineStart}:${chunk.lineEnd}"
                if (seen.add(key)) result.add(chunk)
                if (result.size >= maxResults) return result
            }
        }
        return result
    }

    fun search(
        query: FloatArray,
        topK: Int,
        excludeFilePath: String? = null
    ): List<ScoredChunk> {
        if (topK <= 0 || query.isEmpty()) return emptyList()
        val queryNorm = squaredNorm(query) ?: return emptyList()
        val queryMagnitude = sqrt(queryNorm)
        val best = PriorityQueue(WORST_FIRST)
        var order = 0L

        for ((filePath, entries) in snapshot.get().files) {
            if (filePath == excludeFilePath) continue
            for ((chunk, vector) in entries) {
                val score = cosineSimilarity(query, queryMagnitude, vector) ?: continue
                val candidate = RankedChunk(ScoredChunk(chunk, score), order++)
                if (best.size < topK) {
                    best.add(candidate)
                } else if (WORST_FIRST.compare(candidate, best.peek()) > 0) {
                    best.poll()
                    best.add(candidate)
                }
            }
        }

        return best.sortedWith(
            compareByDescending<RankedChunk> { it.scored.score }
                .thenBy { it.order }
        ).map { it.scored }
    }

    private fun squaredNorm(vector: FloatArray): Double? {
        var norm = 0.0
        for (value in vector) {
            if (!value.isFinite()) return null
            val asDouble = value.toDouble()
            norm += asDouble * asDouble
        }
        return norm.takeIf { it > 0.0 && it.isFinite() }
    }

    private fun cosineSimilarity(
        query: FloatArray,
        queryMagnitude: Double,
        vector: FloatArray
    ): Float? {
        if (vector.size != query.size) return null

        var dot = 0.0
        var vectorNorm = 0.0
        for (i in vector.indices) {
            val value = vector[i]
            if (!value.isFinite()) return null
            val asDouble = value.toDouble()
            dot += query[i].toDouble() * asDouble
            vectorNorm += asDouble * asDouble
        }
        if (vectorNorm <= 0.0 || !vectorNorm.isFinite()) return null

        val score = dot / (queryMagnitude * sqrt(vectorNorm))
        if (!score.isFinite()) return null
        return score.coerceIn(-1.0, 1.0).toFloat()
    }

    private data class RankedChunk(
        val scored: ScoredChunk,
        val order: Long
    )

    private companion object {
        private data class IndexSnapshot(
            val files: Map<String, List<Pair<CodeChunk, FloatArray>>> = emptyMap(),
            val symbols: Map<String, List<CodeChunk>> = emptyMap()
        )

        private fun buildSymbolIndex(
            files: Map<String, List<Pair<CodeChunk, FloatArray>>>
        ): Map<String, List<CodeChunk>> {
            val mutable = LinkedHashMap<String, MutableList<CodeChunk>>()
            for (entries in files.values) {
                for ((chunk, _) in entries) {
                    val symbol = chunk.symbol ?: continue
                    mutable.getOrPut(symbol, ::ArrayList).add(chunk)
                    mutable.getOrPut(shortSymbolKey(symbol.substringAfterLast('.')), ::ArrayList)
                        .add(chunk)
                }
            }
            return Collections.unmodifiableMap(
                mutable.mapValues { Collections.unmodifiableList(it.value) }
            )
        }

        private fun shortSymbolKey(shortName: String): String = "\u0000$shortName"

        val WORST_FIRST = Comparator<RankedChunk> { left, right ->
            val scoreComparison = left.scored.score.compareTo(right.scored.score)
            if (scoreComparison != 0) {
                scoreComparison
            } else {
                right.order.compareTo(left.order)
            }
        }
    }
}
