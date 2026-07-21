package com.llmidea.completion.completion

import com.llmidea.completion.config.CompletionSettings

/**
 * 把光标前/后文本拼成 Qwen2.5-Coder 的 FIM prompt。
 *
 * Qwen FIM 格式:
 *   <|fim_prefix|>{prefix}<|fim_suffix|>{suffix}<|fim_middle|>
 *
 * 关键实现(第三阶段):
 *  - 接受 [CharSequence] 视图,可直接由 `document.charsSequence.subSequence(...)` 得到,
 *    避免大文件整文档拷贝;
 *  - 截断交给 [ContextTruncator],保证行边界与 code point 完整;
 *  - 输出仍是 [String](FIM 标记 + 有界上下文,拷贝量已被上下文预算限制)。
 */
object FimPromptBuilder {

    /**
     * 运行期入口:从 [CompletionSettings] 读取截断长度后拼接。
     */
    fun build(prefix: CharSequence, suffix: CharSequence): String? {
        val settings = CompletionSettings.instance
        val (effPrefix, effSuffix) = effectiveCaps(settings)
        return build(prefix, suffix, effPrefix, effSuffix)
    }

    /**
     * 显式传入截断上限的纯函数版本,便于单测,不依赖平台服务。
     *
     * @param prefix      光标前文本视图(可为整文档 subSequence)
     * @param suffix      光标后文本视图
     * @param prefixChars prefix 保留末尾长度(已含预算分配)
     * @param suffixChars suffix 保留开头长度(已含预算分配)
     * @return 完整 FIM prompt;prefix 与 suffix(截断后)都为空白时返回 null
     */
    fun build(prefix: CharSequence, suffix: CharSequence, prefixChars: Int, suffixChars: Int): String? {
        require(prefixChars >= 0) { "prefixChars 不能为负: $prefixChars" }
        require(suffixChars >= 0) { "suffixChars 不能为负: $suffixChars" }

        val p = ContextTruncator.takePrefixTail(prefix, prefixChars)
        val s = ContextTruncator.takeSuffixHead(suffix, suffixChars)

        if (isBlank(p) && isBlank(s)) return null

        // suffix 为空时,模型仍需 <|fim_suffix|> 占位,Qwen 官方样例允许空 suffix
        return buildString(p.length + s.length + 40) {
            append("<|fim_prefix|>")
            append(p)
            append("<|fim_suffix|>")
            append(s)
            append("<|fim_middle|>")
        }
    }

    /**
     * 根据设置计算有效的 prefix/suffix 上限(已扣除 nPredict 预留、按总上下文预算分配)。
     */
    internal fun effectiveCaps(settings: CompletionSettings): Pair<Int, Int> {
        val budget = ContextBudget.totalBudget(settings.contextChars, nPredictReserveChars(settings))
        return ContextBudget.allocate(settings.prefixChars, settings.suffixChars, budget)
    }

    private fun isBlank(cs: CharSequence): Boolean {
        for (i in 0 until cs.length) {
            val c = cs[i]
            if (c != ' ' && c != '\t' && c != '\n' && c != '\r') return false
        }
        return true
    }

    /** nPredict 预留以字符计(4 字符/token 近似)。 */
    internal fun nPredictReserveChars(settings: CompletionSettings): Int =
        (settings.nPredict * 4).coerceAtLeast(0)
}
