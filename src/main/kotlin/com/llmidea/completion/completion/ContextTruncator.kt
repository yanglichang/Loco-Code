package com.llmidea.completion.completion

/**
 * 上下文截断(纯函数,不依赖平台)。
 *
 * 相比简单 [String.substring],这里:
 *  - 输入 [CharSequence] 视图(可由 Document.charsSequence.subSequence 得到,不复制整文档);
 *  - prefix 取尾部、suffix 取头部,长度不超过上限;
 *  - 尽量对齐到完整行边界(prefix 从某行行首开始,suffix 在某行行末结束);
 *  - 不切断 surrogate pair(低位代理项回退到高位代理项起点)。
 */
object ContextTruncator {

    /**
     * 取 prefix 尾部,长度不超过 [maxChars],并对齐到行首。
     * 如果截断点落在某行中间,丢弃该不完整首行,从下一行行首开始。
     */
    fun takePrefixTail(prefix: CharSequence, maxChars: Int): CharSequence {
        require(maxChars >= 0) { "maxChars 不能为负: $maxChars" }
        if (prefix.length <= maxChars) return prefix
        var start = prefix.length - maxChars
        // 对齐到行首:找到截断点之后的第一个换行,从其后开始。
        val nl = indexOfNewline(prefix, start, prefix.length)
        if (nl >= 0) {
            start = nl + 1
        }
        // 若仍超长(理论上不会),回退到 start。
        start = start.coerceAtMost(prefix.length)
        start = avoidLowSurrogate(prefix, start)
        return prefix.subSequence(start, prefix.length)
    }

    /**
     * 取 suffix 头部,长度不超过 [maxChars],并对齐到行末。
     * 如果截断点落在某行中间,丢弃该不完整末行,在前一个换行之后结束(保留完整行)。
     */
    fun takeSuffixHead(suffix: CharSequence, maxChars: Int): CharSequence {
        require(maxChars >= 0) { "maxChars 不能为负: $maxChars" }
        if (suffix.length <= maxChars) return suffix
        var end = maxChars
        // 对齐到行末:在 [0, end) 内找最后一个换行,end 置为该换行之后(含换行)。
        val nl = lastIndexOfNewline(suffix, end)
        if (nl >= 0) {
            end = nl + 1
        }
        end = end.coerceAtLeast(0).coerceAtMost(suffix.length)
        end = avoidSplittingLowSurrogateBefore(suffix, end)
        return suffix.subSequence(0, end)
    }

    private fun indexOfNewline(s: CharSequence, from: Int, to: Int): Int {
        var i = from
        while (i < to) {
            if (s[i] == '\n') return i
            i++
        }
        return -1
    }

    private fun lastIndexOfNewline(s: CharSequence, toExclusive: Int): Int {
        var i = toExclusive - 1
        while (i >= 0) {
            if (s[i] == '\n') return i
            i--
        }
        return -1
    }

    /** 如果 start 落在低位代理项上,跳过整个 code point，避免超过字符上限。 */
    private fun avoidLowSurrogate(s: CharSequence, start: Int): Int {
        if (start <= 0 || start >= s.length) return start
        if (Character.isLowSurrogate(s[start])) return start + 1
        return start
    }

    /** 如果 end 落在低位代理项上,回退一格避免切断 surrogate pair。 */
    private fun avoidSplittingLowSurrogateBefore(s: CharSequence, end: Int): Int {
        if (end <= 0 || end > s.length) return end
        if (end < s.length && Character.isLowSurrogate(s[end])) return end - 1
        return end
    }
}
