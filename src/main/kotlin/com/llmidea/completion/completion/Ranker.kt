package com.llmidea.completion.completion

import kotlin.math.ln
import kotlin.math.max

/**
 * 多候选排序器(Phase 2)— 纯函数,不依赖平台,便于单测。
 *
 * 评分方式:
 * 1. **logprobs 评分**:主模型对每个候选返回 token 级 log-prob,取均分(对数域)。
 *    评分越高表示模型对该候选越确信。
 * 2. **启发式兜底**:当 logprobs 不可用时,用多维特征打分:
 *    suffix 重叠度、长度合理性、重复退化惩罚。
 */
object Ranker {

    /**
     * 从 token 级 log-prob 列表计算候选评分(对数域均分)。
     *
     * llama.cpp `completion_probabilities` 中的 `prob` 是线性概率 [0,1],
     * 取 `log(prob)` 转对数域后求均分,避免连乘下溢。
     *
     * @param probs 每个 token 的线性概率(prob ∈ [0,1])
     * @return 对数域均分,越高越好;空列表返回 [Double.NEGATIVE_INFINITY]
     */
    fun computeScoreFromProbs(probs: List<Double>): Double {
        if (probs.isEmpty()) return Double.NEGATIVE_INFINITY
        var sum = 0.0
        for (p in probs) {
            sum += ln(p.coerceIn(1e-10, 1.0))
        }
        return sum / probs.size
    }

    /**
     * 从 token 级 log-prob 列表直接计算均分。
     * 当 API 已返回 log-prob(如 OpenAI 格式的 token_logprobs)时使用。
     *
     * @param tokenLogprobs 每个 token 的 log-prob
     * @return 均分,越高越好;空列表返回 [Double.NEGATIVE_INFINITY]
     */
    fun computeScore(tokenLogprobs: List<Double>): Double {
        if (tokenLogprobs.isEmpty()) return Double.NEGATIVE_INFINITY
        return tokenLogprobs.sum() / tokenLogprobs.size
    }

    /**
     * 启发式评分(logprobs 不可用时的兜底)。
     *
     * 维度:
     * 1. **suffix 重叠度**(0~0.4):候选文本尾部与 suffix 头部的重叠比例越高越好
     *    (说明候选与现有代码衔接更自然)。
     * 2. **长度合理性**(0~0.3):太短(<5 字符)或太长(>200 字符)扣分,
     *    适中长度得分高。
     * 3. **重复退化惩罚**(0~-0.5):检测到重复模式时大幅扣分。
     *
     * @param candidate 候选文本
     * @param suffix 光标后文本(用于重叠度计算)
     * @return 启发式评分,通常 ∈ [-0.5, 0.7]
     */
    fun heuristicScore(candidate: String, suffix: String): Double {
        var score = 0.0

        // 1. suffix 重叠度
        score += suffixOverlapScore(candidate, suffix) * 0.4

        // 2. 长度合理性
        score += lengthScore(candidate) * 0.3

        // 3. 重复退化惩罚
        score += repetitionPenalty(candidate)

        return score
    }

    /**
     * 纯函数:对候选列表按评分降序排序。
     *
     * @param candidates 已带 score 的候选
     * @return 排序后的候选(最佳在前)
     */
    fun rank(candidates: List<Candidate>): List<Candidate> =
        candidates.sortedByDescending { it.score }

    /**
     * 纯函数:从多个候选中选最优。
     *
     * @return 评分最高的候选,或 null(候选为空)
     */
    fun pickBest(candidates: List<Candidate>): Candidate? =
        candidates.maxByOrNull { it.score }

    // ---- 启发式子函数 ----

    /**
     * 计算候选尾部与 suffix 头部的重叠比例。
     * 候选以 suffix 的开头结尾时,说明衔接自然。
     */
    internal fun suffixOverlapScore(candidate: String, suffix: String): Double {
        if (candidate.isEmpty() || suffix.isEmpty()) return 0.0
        val maxOverlap = minOf(candidate.length, suffix.length, 64)
        var bestLen = 0
        for (len in maxOverlap downTo 1) {
            if (candidate.endsWith(suffix.substring(0, len))) {
                bestLen = len
                break
            }
        }
        return bestLen.toDouble() / maxOverlap.coerceAtLeast(1)
    }

    /**
     * 长度合理性评分:太短或太长都扣分。
     * 最优区间 10~80 字符。
     */
    internal fun lengthScore(candidate: String): Double {
        val len = candidate.length
        return when {
            len < 3 -> 0.0
            len < 10 -> len / 10.0 * 0.5
            len <= 80 -> 1.0
            len <= 200 -> 1.0 - (len - 80) / 120.0 * 0.5
            else -> 0.0
        }
    }

    /**
     * 重复退化惩罚:检测候选是否陷入重复模式。
     * 复用 [CompletionSanitizer] 的退化检测思路。
     */
    internal fun repetitionPenalty(candidate: String): Double {
        val lines = candidate.split('\n')
        val trimmed = lines.map { it.trim() }.filter { it.isNotEmpty() }
        if (trimmed.size >= 3) {
            // 逐行重复检测:3 行以上完全相同 → 重度惩罚
            val groups = trimmed.groupBy { it }
            if (groups.any { it.value.size >= 3 }) return -0.5
        }
        // 行内字符级退化:单行长度 ≥ 80 且有重复子串
        for (line in lines) {
            if (line.length >= 80 && hasInlineRepetition(line)) return -0.3
        }
        return 0.0
    }

    private fun hasInlineRepetition(line: String): Boolean {
        val len = line.length
        val minRepeat = 4
        val maxCheck = minOf(len / 2, 40)
        for (unitLen in minRepeat..maxCheck) {
            val unit = line.substring(0, unitLen)
            var count = 1
            var pos = unitLen
            while (pos + unitLen <= len && line.substring(pos, pos + unitLen) == unit) {
                count++
                pos += unitLen
            }
            if (count >= 3) return true
        }
        return false
    }
}
