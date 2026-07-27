package com.llmidea.completion.completion

/**
 * 上下文预算计算(纯函数,不依赖平台)。
 *
 * 由于没有真实 tokenizer,所有量都按"字符"计算(路线图第三阶段明确以 chars 而非
 * 近似 token 为 UI 单位)。这里近似保证:
 *   prefixChars + suffixChars <= contextChars - nPredict 预留
 * 即"prompt + 生成"不超过模型上下文窗口。
 */
object ContextBudget {

    /**
     * 给定模型上下文窗口(字符)与生成预留(字符),返回可用于 prefix+suffix 的总字符预算。
     * 结果 >= 0。nPredict 以字符计(调用方按需换算)。
     */
    fun totalBudget(contextChars: Int, nPredictReserveChars: Int): Int {
        require(contextChars >= 0) { "contextChars 不能为负: $contextChars" }
        require(nPredictReserveChars >= 0) { "nPredictReserveChars 不能为负: $nPredictReserveChars" }
        return (contextChars - nPredictReserveChars).coerceAtLeast(0)
    }

    /**
     * 在总预算内分配 prefix/suffix 的有效上限。
     *
     * @param prefixWant 用户期望的 prefix 字符数
     * @param suffixWant 用户期望的 suffix 字符数
     * @param budget [totalBudget] 的结果
     * @return (effectivePrefix, effectiveSuffix),均 >= 0 且和 <= budget
     */
    fun allocate(prefixWant: Int, suffixWant: Int, budget: Int): Pair<Int, Int> {
        require(prefixWant >= 0 && suffixWant >= 0 && budget >= 0)
        if (budget == 0) return 0 to 0
        // 先满足 prefix(光标附近更重要),余量给 suffix。
        val effPrefix = prefixWant.coerceAtMost(budget)
        val effSuffix = suffixWant.coerceAtMost((budget - effPrefix).coerceAtLeast(0))
        return effPrefix to effSuffix
    }

    /**
     * 在总预算内分配跨文件上下文 / prefix / suffix(第四阶段)。
     *
     * 优先级:crossFile > prefix > suffix。crossFile 先满足,余量给 prefix,
     * 再余量给 suffix。
     *
     * @param crossFileWant 期望的跨文件上下文字符数
     * @param prefixWant    用户期望的 prefix 字符数
     * @param suffixWant    用户期望的 suffix 字符数
     * @param budget        [totalBudget] 的结果
     * @return (effCrossFile, effPrefix, effSuffix),均 >= 0 且和 <= budget
     */
    fun allocateWithCrossFile(
        crossFileWant: Int,
        prefixWant: Int,
        suffixWant: Int,
        budget: Int
    ): Triple<Int, Int, Int> {
        require(crossFileWant >= 0 && prefixWant >= 0 && suffixWant >= 0 && budget >= 0)
        if (budget == 0) return Triple(0, 0, 0)
        val effCrossFile = crossFileWant.coerceAtMost(budget)
        val remaining1 = (budget - effCrossFile).coerceAtLeast(0)
        val effPrefix = prefixWant.coerceAtMost(remaining1)
        val effSuffix = suffixWant.coerceAtMost((remaining1 - effPrefix).coerceAtLeast(0))
        return Triple(effCrossFile, effPrefix, effSuffix)
    }

    /**
     * 在总预算内分配 RAG / crossFile / prefix / suffix(Phase 1)。
     *
     * 优先级:RAG > crossFile > prefix > suffix。各级联扣除,总和 <= budget。
     *
     * @param ragWant       期望的 RAG 上下文字符数
     * @param crossFileWant 期望的跨文件上下文字符数
     * @param prefixWant    用户期望的 prefix 字符数
     * @param suffixWant    用户期望的 suffix 字符数
     * @param budget         [totalBudget] 的结果
     * @return (effRag, effCrossFile, effPrefix, effSuffix),均 >= 0 且和 <= budget
     */
    fun allocateWithRagAndCrossFile(
        ragWant: Int,
        crossFileWant: Int,
        prefixWant: Int,
        suffixWant: Int,
        budget: Int
    ): BudgetAllocation {
        require(ragWant >= 0 && crossFileWant >= 0 && prefixWant >= 0 && suffixWant >= 0 && budget >= 0)
        if (budget == 0) return BudgetAllocation(0, 0, 0, 0)
        val effRag = ragWant.coerceAtMost(budget)
        val remaining1 = (budget - effRag).coerceAtLeast(0)
        val effCrossFile = crossFileWant.coerceAtMost(remaining1)
        val remaining2 = (remaining1 - effCrossFile).coerceAtLeast(0)
        val effPrefix = prefixWant.coerceAtMost(remaining2)
        val effSuffix = suffixWant.coerceAtMost((remaining2 - effPrefix).coerceAtLeast(0))
        return BudgetAllocation(effRag, effCrossFile, effPrefix, effSuffix)
    }

    /**
     * 在总预算内分配 RAG / Graph / cross-file / prefix / suffix。
     * 未启用的上下文由调用方传入 0，避免为关闭的功能预留空间。
     */
    fun allocateWithOptionalContexts(
        ragWant: Int,
        graphWant: Int,
        crossFileWant: Int,
        prefixWant: Int,
        suffixWant: Int,
        budget: Int
    ): OptionalContextBudgetAllocation {
        require(
            ragWant >= 0 && graphWant >= 0 && crossFileWant >= 0 &&
                prefixWant >= 0 && suffixWant >= 0 && budget >= 0
        )
        if (budget == 0) return OptionalContextBudgetAllocation(0, 0, 0, 0, 0)

        val effRag = ragWant.coerceAtMost(budget)
        val remaining1 = budget - effRag
        val effGraph = graphWant.coerceAtMost(remaining1)
        val remaining2 = remaining1 - effGraph
        val effCrossFile = crossFileWant.coerceAtMost(remaining2)
        val remaining3 = remaining2 - effCrossFile
        val effPrefix = prefixWant.coerceAtMost(remaining3)
        val effSuffix = suffixWant.coerceAtMost(remaining3 - effPrefix)
        return OptionalContextBudgetAllocation(effRag, effGraph, effCrossFile, effPrefix, effSuffix)
    }
}

/**
 * 四路预算分配结果(Phase 1:RAG + crossFile + prefix + suffix)。
 */
data class BudgetAllocation(
    val rag: Int,
    val crossFile: Int,
    val prefix: Int,
    val suffix: Int
) {
    init {
        require(rag >= 0 && crossFile >= 0 && prefix >= 0 && suffix >= 0)
    }
}

data class OptionalContextBudgetAllocation(
    val rag: Int,
    val graph: Int,
    val crossFile: Int,
    val prefix: Int,
    val suffix: Int
) {
    init {
        require(rag >= 0 && graph >= 0 && crossFile >= 0 && prefix >= 0 && suffix >= 0)
    }
}
