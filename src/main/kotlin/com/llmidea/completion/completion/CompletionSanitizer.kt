package com.llmidea.completion.completion

/**
 * 补全结果清洗器(纯函数,无平台依赖,便于单测)。
 *
 * 处理 llama.cpp 返回 content 中可能污染文档的内容:
 *  1. 截断 FIM 特殊标记和已知 EOS / Qwen 特殊 token;
 *  2. 仅在整段被包裹时去除 Markdown 代码围栏;
 *  3. 删除 NUL 等不适合文档的控制字符(保留 \t \n \r);
 *  4. 保留有意义的前导缩进(不做全局 trim);
 *  5. 与右侧已有 suffix 做最长安全重叠去重;
 *  6. 按当前文档行分隔符规范化换行;
 *  7. 按最大字符数 / 最大行数截断,防止异常长响应。
 */
object CompletionSanitizer {

    /**
     * 匹配 Qwen / 通用特殊标记,形如 <|fim_prefix|>、<|im_end|>、<|endoftext|> 等。
     * 出现即删除,避免特殊 token 进入文档。
     */
    private val specialTokenRegex = Regex("<\\|[a-zA-Z0-9_]+\\|>")

    /** 整段被 Markdown 围栏包裹时匹配。 */
    private val fencedRegex = Regex("""(?s)\A\s*```[^\n\r]*\r?\n(.*)\r?\n```\s*\z""")

    /** 客户端硬上限,防止异常长响应进入文档。 */
    private const val MAX_CHARS = 4096
    private const val MAX_LINES = 64
    /** 重叠去重上限,避免在大串上做 O(n^2)。 */
    private const val MAX_OVERLAP = 256

    /**
     * @param raw           llama.cpp 返回的原始 content
     * @param suffix        光标后已有文本(用于重叠去重),可为空
     * @param lineSeparator 目标文档行分隔符,默认 "\n"
     * @return 清洗后的补全文本,可能为空字符串
     */
    fun sanitize(
        raw: String,
        suffix: String = "",
        lineSeparator: String = "\n"
    ): String {
        if (raw.isEmpty()) return ""

        // 1. 去特殊 token。
        var s = raw.replace(specialTokenRegex, "")

        // 2. 仅在整段被围栏包裹时去围栏。
        val fencedMatch = fencedRegex.find(s)
        if (fencedMatch != null) {
            s = fencedMatch.groupValues[1]
        }

        // 3. 删控制字符:保留 \t \n \r;删除 0x00-0x08, 0x0B, 0x0C, 0x0E-0x1F, 0x7F。
        s = stripControlChars(s)

        // 4. 规范化换行:统一成 \n 便于后续按行处理;最后再换成目标分隔符。
        s = s.replace("\r\n", "\n").replace("\r", "\n")

        // 5. 截断行数 / 字符数。先按行截,再按字符截,避免异常长响应。
        s = capLines(s, MAX_LINES)
        s = capChars(s, MAX_CHARS)

        // 6. 与 suffix 最长安全重叠去重。
        val normalizedSuffix = suffix.replace("\r\n", "\n").replace("\r", "\n")
        s = dedupeOverlap(s, normalizedSuffix)

        // 7. 转换为目标文档行分隔符。
        if (lineSeparator != "\n") {
            s = s.replace("\n", lineSeparator)
        }

        return s
    }

    private fun stripControlChars(s: String): String {
        val sb = StringBuilder(s.length)
        for (c in s) {
            val code = c.code
            val allowed = c == '\t' || c == '\n' || c == '\r'
            if (allowed || (code >= 0x20 && code != 0x7F)) {
                sb.append(c)
            }
        }
        return sb.toString()
    }

    /** 按行截断:保留前 [maxLines] 行(以 \n 切),多余部分丢弃。 */
    private fun capLines(s: String, maxLines: Int): String {
        val lines = s.split('\n')
        if (lines.size <= maxLines) return s
        return lines.subList(0, maxLines).joinToString("\n")
    }

    /** 按字符截断,不切断 surrogate pair。 */
    private fun capChars(s: String, maxChars: Int): String {
        if (s.length <= maxChars) return s
        var end = maxChars
        // 防止把高位代理项截断成孤立代理项
        if (end > 0 && Character.isHighSurrogate(s[end - 1])) end--
        return s.substring(0, end)
    }

    /**
     * 计算结果尾部与 suffix 头部的最长安全重叠并去重。
     * 要求重叠长度 >= 1,且不切断结果中的高位代理项。
     */
    private fun dedupeOverlap(result: String, suffix: String): String {
        if (result.isEmpty() || suffix.isEmpty()) return result
        val maxOverlap = minOf(MAX_OVERLAP, result.length, suffix.length)
        var overlap = 0
        for (len in 1..maxOverlap) {
            if (!endsWith(result, len, suffix)) continue
            overlap = len
        }
        if (overlap == 0) return result
        var newLen = result.length - overlap
        // 不要把高位代理项留在结果末尾成为孤立代理项
        if (newLen > 0 && Character.isHighSurrogate(result[newLen - 1])) newLen--
        return result.substring(0, newLen)
    }

    /** result 末尾 len 个字符 是否等于 suffix 开头 len 个字符。 */
    private fun endsWith(result: String, len: Int, suffix: String): Boolean {
        val rStart = result.length - len
        for (i in 0 until len) {
            if (result[rStart + i] != suffix[i]) return false
        }
        return true
    }
}
