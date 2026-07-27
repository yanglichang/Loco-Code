package com.llmidea.completion.rag

/**
 * RAG 检索结果格式化器(纯函数,不依赖平台)。
 *
 * 把检索到的 [ScoredChunk] 列表格式化为 FIM prompt 片段,
 * 按预算截断(超出 [maxChars] 停止,复用 [com.llmidea.completion.completion.CrossFileContextGatherer] 的截断模式)。
 *
 * 格式:
 * ```
 * // related code from Player.java:
 * fun attack() {
 *     val damage = DamageCalculator.calculate(this)
 *     ...
 * }
 * // end
 * ```
 *
 * 纯函数设计便于单测:参数为纯列表/字符串,不依赖平台 API。
 */
object RagFormatter {

    /**
     * 把检索结果格式化为 prompt 片段。
     *
     * @param chunks  检索到的代码块列表(已按相似度降序排列)
     * @param maxChars 最大字符数(超出停止添加)
     * @return 格式化的文本;列表为空或 maxChars<=0 时返回空串
     */
    fun format(chunks: List<ScoredChunk>, maxChars: Int): String {
        if (chunks.isEmpty() || maxChars <= 0) return ""
        val title = "// related code:\n"
        if (title.length > maxChars) return ""
        val sb = StringBuilder(maxChars + 64)
        sb.append(title)
        for (scored in chunks) {
            val chunk = scored.chunk
            val header = "// from ${chunk.filePath}" +
                (if (chunk.symbol != null) " (${chunk.symbol})" else "") +
                " [score=${"%.3f".format(scored.score)}]:\n"
            val code = chunk.code.trimEnd()
            val entry = header + code + "\n// end\n"
            if (sb.length + entry.length > maxChars) {
                // 当前块超出预算:如果已有内容就停,否则尝试截断放入第一个块
                if (sb.length > title.length) break
                // 只有一个块且超长:截断放入
                val remaining = maxChars - sb.length
                if (remaining > 20) {
                    sb.append(entry, 0, remaining)
                }
                break
            }
            sb.append(entry)
        }
        return sb.toString().trimEnd()
    }
}
