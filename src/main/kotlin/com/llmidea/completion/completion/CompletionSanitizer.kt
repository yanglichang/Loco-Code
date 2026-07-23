package com.llmidea.completion.completion

/**
 * 补全结果清洗器(纯函数,无平台依赖,便于单测)。
 *
 * 处理 llama.cpp 返回 content 中可能污染文档的内容:
 *  1. 截断 FIM 特殊标记和已知 EOS / Qwen 特殊 token;
 *  2. 仅在整段被包裹时去除 Markdown 代码围栏;
 *  3. 删除 NUL 等不适合文档的控制字符(保留 \t \n \r);
 *  4. 规范化换行;
 *  5. 退化重复检测(模型陷入循环时截断重复块);
 *  6. 按最大字符数 / 最大行数截断,防止异常长响应;
 *  7. 与右侧已有 suffix 做最长安全重叠去重;
 *  8. 按当前文档行分隔符规范化换行。
 */
object CompletionSanitizer {

    /**
     * 匹配 Qwen / 通用特殊标记,形如 <|fim_prefix|>、<|im_end|>、<|endoftext|> 等。
     * 出现即终止输出,避免 token 后的 prompt echo 进入文档。
     */
    private val specialTokenRegex = Regex("<\\|[a-zA-Z0-9_]+\\|>")

    /** 流式响应末尾尚未收完整的特殊标记,暂不展示。 */
    private val partialSpecialTokenRegex = Regex("<(?:\\|[a-zA-Z0-9_]*(?:\\|)?)?$")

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
     * @param maxLines      最大行数(第四阶段,默认 [MAX_LINES]);
     *                      由调用方按 [CompletionSettings.maxNewLines] 传入
     * @return 清洗后的补全文本,可能为空字符串
     */
    fun sanitize(
        raw: String,
        suffix: String = "",
        lineSeparator: String = "\n",
        maxLines: Int = MAX_LINES
    ): String {
        if (raw.isEmpty()) return ""

        // 1. 特殊 token 表示生成边界，丢弃它以及后续 prompt echo。
        var s = truncateAtSpecialToken(raw)

        // 2. 仅在整段被围栏包裹时去围栏。
        val fencedMatch = fencedRegex.find(s)
        if (fencedMatch != null) {
            s = fencedMatch.groupValues[1]
        }

        // 3. 删控制字符:保留 \t \n \r;删除 0x00-0x08, 0x0B, 0x0C, 0x0E-0x1F, 0x7F。
        s = stripControlChars(s)

        // 4. 规范化换行:统一成 \n 便于后续按行处理;最后再换成目标分隔符。
        s = s.replace("\r\n", "\n").replace("\r", "\n")

        // 5. 退化重复检测:模型可能陷入循环,不断重复同一块代码。
        //    检测到重复后只保留第一次出现的内容。
        s = dedupeRepetition(s)

        // 6. 截断行数 / 字符数。先按行截,再按字符截,避免异常长响应。
        s = capLines(s, maxLines)
        s = capChars(s, MAX_CHARS)

        // 7. 与 suffix 最长安全重叠去重。
        val normalizedSuffix = suffix.replace("\r\n", "\n").replace("\r", "\n")
        s = dedupeOverlap(s, normalizedSuffix)

        // 8. 转换为目标文档行分隔符。
        if (lineSeparator != "\n") {
            s = s.replace("\n", lineSeparator)
        }

        return s
    }

    /**
     * 流式增量清洗(第四阶段):用于流式补全过程中对累积文本做轻量清洗。
     *
     * 与 [sanitize] 的区别:
     *  - 不做 suffix 重叠去重(去重只在最终结果做,流式过程中 suffix 可能还在变);
     *  - 不做行数/字符上限(由流式调用方限制增量);
     *  - 仍去特殊 token、控制字符、规范换行(去特殊 token 时若跨 chunk
     *    出现部分 `<|`,会暂存到完整 `<|...|>` 后再清掉)。
     *
     * @param accumulated 当前累积的完整文本(不是单 chunk)
     */
    fun incrementalClean(accumulated: String): String {
        if (accumulated.isEmpty()) return ""
        var s = truncateAtSpecialToken(accumulated)
        s = s.replace(partialSpecialTokenRegex, "")
        s = stripControlChars(s)
        s = s.replace("\r\n", "\n").replace("\r", "\n")
        return s
    }

    /**
     * 计算流式响应本次应追加到 inline suggestion 的文本。
     *
     * IntelliJ 会把 `InlineCompletionSuggestion.withFlow` 的每次 emit 顺序拼接,
     * 因此这里必须返回相对 [alreadyEmitted] 的增量,不能再次返回累计全文。
     * 清洗结果若不再以已展示内容开头,说明它需要回删旧内容;平台的追加式 Flow
     * 无法安全表达回删,此时返回 null,由调用方停止追加。
     * 与 [suffix] 前缀匹配的末尾会暂不返回,直到后续字符证明它不是重叠内容,
     * 或最终 [sanitize] 确认应当去除。
     */
    internal fun incrementalDelta(
        accumulated: String,
        alreadyEmitted: String,
        maxLines: Int = MAX_LINES,
        suffix: String = ""
    ): String? {
        var cleaned = incrementalClean(accumulated)
        cleaned = capLines(cleaned, maxLines)
        cleaned = capChars(cleaned, MAX_CHARS)
        val normalizedSuffix = suffix.replace("\r\n", "\n").replace("\r", "\n")
        val pendingOverlap = pendingSuffixOverlap(cleaned, normalizedSuffix)
        val safeToEmit = cleaned.substring(0, cleaned.length - pendingOverlap)
        if (!safeToEmit.startsWith(alreadyEmitted)) return null
        return safeToEmit.substring(alreadyEmitted.length)
    }

    private fun pendingSuffixOverlap(result: String, suffix: String): Int {
        if (result.isEmpty() || suffix.isEmpty()) return 0
        val maxOverlap = minOf(MAX_OVERLAP, result.length, suffix.length)
        var overlap = 0
        for (len in 1..maxOverlap) {
            if (endsWith(result, len, suffix)) overlap = len
        }
        return overlap
    }

    /**
     * 退化重复检测:模型陷入循环时会不断重复同一块代码。
     *
     * 算法有两层:
     *
     * **层1 — 完整行重复**:如果同一行(trim 后)出现 ≥ 2 次,
     * 从第 2 次出现的位置截断。简单直接,覆盖最常见的循环模式。
     *
     * **层2 — 行块重复**:模型退化时往往不是逐行重复,而是每行
     * 前面不断粘贴更多文本(渐进式重复)。检测方法:取前 blockLen
     * 行作为一个"指纹块",检查后续内容是否以这个块的某一行开头
     * 重复。如果找到从第 start 行开始的块和从 start 之前的某行
     * 开始的块高度相似,截断。
     *
     * 实际效果:对"一堆一堆"的退化输出,只要任意一行重复出现
     * 第二次就截断,防止重复内容进入文档。
     */
    private fun dedupeRepetition(s: String): String {
        // 层0:行内字符级退化检测。
        // 模型在单行内可能陷入字符粘贴循环,如:
        //   "PlayerPlayerEmailPlayerEmailMergePlayerEmailMergeRData..."
        // 每次重复都往前面粘一个更长的前缀。
        // 检测:如果单行长度异常长(>= 80)且包含重复的子串模式,截断。
        val firstNewline = s.indexOf('\n')
        val firstLine = if (firstNewline >= 0) s.substring(0, firstNewline) else s
        if (firstLine.length >= 80) {
            val truncated = truncateInlineRepetition(firstLine)
            if (truncated.length < firstLine.length) {
                // 行内退化被截断,只保留截断后的内容
                return if (firstNewline >= 0) {
                    truncated + s.substring(firstNewline)
                } else {
                    truncated
                }
            }
        }

        val lines = s.split('\n')
        if (lines.size < 3) return s

        // 层1:检测相邻重复块。短结构行(如 `}`)本身不构成退化证据。
        for (start in 1 until lines.size) {
            val maxBlockLength = minOf(12, start, lines.size - start)
            for (blockLength in 1..maxBlockLength) {
                val previousStart = start - blockLength
                val previous = lines.subList(previousStart, start).map(String::trim)
                val current = lines.subList(start, start + blockLength).map(String::trim)
                val signalLength = previous.sumOf(String::length)
                if (signalLength >= 20 && previous == current) {
                    return lines.subList(0, start).joinToString("\n")
                }
            }
        }

        // 层2:同一条较长代码行第三次出现时截断。三次比两次更能说明模型退化。
        val seen = HashMap<String, Int>()
        for (i in lines.indices) {
            val trimmed = lines[i].trim()
            if (trimmed.length < 20) continue
            val key = trimmed
            val count = seen[key] ?: 0
            if (count >= 2) {
                return lines.subList(0, i).joinToString("\n")
            }
            seen[key] = count + 1
        }

        // 层3:渐进式重复检测。
        // 模型退化时,每行前面会粘越来越多文本,但每行都以相同
        // 的核心内容结尾(如 ".setId(playerEmailRuntime.getId());")。
        // 检测:如果多行的后缀(最后一个分号后的内容)高度相似,截断。
        if (lines.size >= 6) {
            val suffixSeen = HashMap<String, Int>()
            for (i in lines.indices) {
                val trimmed = lines[i].trim()
                if (trimmed.isEmpty()) continue
                // 取行尾特征:最后一个分号后的内容,或整行如果没分号
                val lastSemi = trimmed.lastIndexOf(';')
                val tail = if (lastSemi >= 0 && lastSemi < trimmed.length - 1) {
                    trimmed.substring(0, lastSemi + 1)
                } else {
                    trimmed
                }
                // 只对长度 >= 10 的行做后缀检测,避免短行误判
                if (tail.length < 10) continue
                val count = suffixSeen[tail] ?: 0
                if (count >= 2) {
                    return lines.subList(0, i).joinToString("\n")
                }
                suffixSeen[tail] = count + 1
            }
        }

        return s
    }

    private fun truncateAtSpecialToken(s: String): String {
        val match = specialTokenRegex.find(s) ?: return s
        return s.substring(0, match.range.first)
    }

    /**
     * 检测并截断行内字符级退化。
     *
     * 模型在单行内陷入字符粘贴循环时,输出类似:
     *   "PlayerPlayerEmailPlayerEmailMergePlayerEmailMergeRData merge = ..."
     * 每次重复都往前面粘一个更长的前缀,核心模式是同一个子串不断重复。
     *
     * 算法:对行内文本,检查是否存在一个子串(长度 4~40)在行内出现 ≥ 3 次。
     * 如果找到,截断到该子串第二次出现的位置。
     */
    private fun truncateInlineRepetition(line: String): String {
        val s = line.trim()
        if (s.length < 40) return line

        // 尝试不同的种子长度,寻找重复模式
        for (seedLen in 4..minOf(40, s.length / 3)) {
            // 取开头作为种子,检查它在行内出现多少次
            val seed = s.substring(0, seedLen)
            // 跳过单一字符重复的种子(如 "aaaa"),避免误判
            if (seed.chars().distinct().count() <= 1) continue
            var count = 0
            var lastPos = 0
            var searchFrom = 0
            while (true) {
                val idx = s.indexOf(seed, searchFrom)
                if (idx < 0) break
                count++
                if (count >= 3) {
                    // 找到重复 ≥ 3 次的种子 → 截断到第一次出现后的内容
                    return s.substring(0, seedLen)
                }
                searchFrom = idx + seedLen
                lastPos = idx
            }
        }

        // 另一种模式:行是渐进式粘贴,如 "AABABCABCD"
        // 检查行尾是否包含行头的一部分(回文式退化)
        // 例如 "PlayerEmailPlayerEmailMerge" → "PlayerEmail" 是重复的
        val half = s.length / 2
        for (len in half downTo 4) {
            val prefix = s.substring(0, len)
            // 跳过单一字符重复的前缀
            if (prefix.chars().distinct().count() <= 1) continue
            // 检查 prefix 是否在 s 的后半部分出现
            val rest = s.substring(len)
            if (rest.contains(prefix)) {
                // 找到重复前缀,截断到 prefix
                return prefix
            }
        }

        return line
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
