package com.llmidea.completion.rag

import java.util.Collections
import java.util.LinkedHashMap
import java.util.PriorityQueue
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.sqrt

class InMemoryVectorIndex {

    private val files = AtomicReference<Map<String, List<Pair<CodeChunk, FloatArray>>>>(emptyMap())

    fun replaceFile(filePath: String, entries: List<Pair<CodeChunk, FloatArray>>) {
        if (entries.isEmpty()) {
            removeFile(filePath)
            return
        }

        val replacement = Collections.unmodifiableList(ArrayList(entries))
        while (true) {
            val current = files.get()
            val updated = LinkedHashMap(current)
            updated[filePath] = replacement
            if (files.compareAndSet(current, Collections.unmodifiableMap(updated))) return
        }
    }

    fun removeFile(filePath: String) {
        while (true) {
            val current = files.get()
            if (filePath !in current) return

            val updated = LinkedHashMap(current)
            updated.remove(filePath)
            if (files.compareAndSet(current, Collections.unmodifiableMap(updated))) return
        }
    }

    fun clear() {
        files.set(emptyMap())
    }

    fun isEmpty(): Boolean = files.get().isEmpty()

    fun chunkCount(): Int = files.get().values.sumOf { it.size }

    fun fileEntries(filePath: String): List<Pair<CodeChunk, FloatArray>> =
        files.get()[filePath].orEmpty()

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

        for ((filePath, entries) in files.get()) {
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
