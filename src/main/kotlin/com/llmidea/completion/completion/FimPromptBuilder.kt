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
     * @param metadata    文件元信息(第四阶段),插入到 `<|fim_prefix|>` 之后、prefix 之前。
     *                    为 null/空白时不插入。
     * @param allowMetadataOnly 当 prefix 与 suffix(截断后)都为空白时:
     *                    - `true`:若 metadata 非空,仍生成只含 metadata 的最小 prompt(空文件手动触发)。
     *                    - `false`(默认):保持历史行为,返回 null。
     * @return 完整 FIM prompt;prefix 与 suffix(截断后)都为空白,且不允许 metadata-only 时返回 null
     */
    fun build(
        prefix: CharSequence,
        suffix: CharSequence,
        prefixChars: Int,
        suffixChars: Int,
        metadata: CharSequence? = null,
        allowMetadataOnly: Boolean = false,
        crossFileContext: CharSequence? = null,
        ragContext: CharSequence? = null,
        graphContext: CharSequence? = null
    ): String? {
        require(prefixChars >= 0) { "prefixChars 不能为负: $prefixChars" }
        require(suffixChars >= 0) { "suffixChars 不能为负: $suffixChars" }

        val p = ContextTruncator.takePrefixTail(prefix, prefixChars)
        val s = ContextTruncator.takeSuffixHead(suffix, suffixChars)

        val meta = if (metadata != null && !isBlank(metadata)) metadata.toString() else null
        val cross = if (crossFileContext != null && !isBlank(crossFileContext)) crossFileContext.toString() else null
        val rag = if (ragContext != null && !isBlank(ragContext)) ragContext.toString() else null
        val graph = if (graphContext != null && !isBlank(graphContext)) graphContext.toString() else null

        if (isBlank(p) && isBlank(s)) {
            // 两侧都空:只有显式允许 metadata-only 且 metadata 非空时才继续。
            if (!allowMetadataOnly || meta == null) return null
        }

        return buildString(p.length + s.length + (meta?.length ?: 0) + (cross?.length ?: 0) + (rag?.length ?: 0) + (graph?.length ?: 0) + 64) {
            append("<|fim_prefix|>")
            if (meta != null) {
                append(meta)
                append('\n')
            }
            if (rag != null) {
                append(rag)
                append('\n')
            }
            if (graph != null) {
                append(graph)
                append('\n')
            }
            if (cross != null) {
                append(cross)
                append('\n')
            }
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

    /**
     * 计算有效跨文件/prefix/suffix 上限(第四阶段)。
     *
     * 跨文件上下文优先从总预算扣除,余量分配给 prefix 和 suffix。
     *
     * @return (effCrossFile, effPrefix, effSuffix)
     */
    internal fun effectiveCapsWithCrossFile(settings: CompletionSettings): Triple<Int, Int, Int> {
        val budget = ContextBudget.totalBudget(settings.contextChars, nPredictReserveChars(settings))
        return ContextBudget.allocateWithCrossFile(
            settings.crossFileMaxChars, settings.prefixChars, settings.suffixChars, budget
        )
    }

    /**
     * 计算有效 RAG/跨文件/prefix/suffix 上限(Phase 1)。
     *
     * RAG 上下文优先从总预算扣除,余量给 crossFile,再余量给 prefix 和 suffix。
     *
     * @return [BudgetAllocation](rag, crossFile, prefix, suffix)
     */
    internal fun effectiveCapsWithRagAndCrossFile(settings: CompletionSettings): BudgetAllocation {
        val budget = ContextBudget.totalBudget(settings.contextChars, nPredictReserveChars(settings))
        return ContextBudget.allocateWithRagAndCrossFile(
            settings.ragMaxChars,
            settings.crossFileMaxChars,
            settings.prefixChars,
            settings.suffixChars,
            budget
        )
    }

    internal fun effectiveCapsWithOptionalContexts(
        settings: CompletionSettings,
        includeRag: Boolean,
        includeGraph: Boolean,
        includeCrossFile: Boolean,
        nPredict: Int = settings.nPredict
    ): OptionalContextBudgetAllocation {
        val budget = ContextBudget.totalBudget(
            settings.contextChars,
            (nPredict * 4).coerceAtLeast(0)
        )
        return ContextBudget.allocateWithOptionalContexts(
            ragWant = if (includeRag) settings.ragMaxChars else 0,
            graphWant = if (includeGraph) settings.graphMaxChars else 0,
            crossFileWant = if (includeCrossFile) settings.crossFileMaxChars else 0,
            prefixWant = settings.prefixChars,
            suffixWant = settings.suffixChars,
            budget = budget
        )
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

    /**
     * 构造文件元信息字符串(第四阶段)。
     *
     * 格式 `# {filename} ({languageId})`,示例:
     *  - 两者都有:`# Main.kt (kotlin)`
     *  - 仅文件名:`# Main.kt`
     *  - 仅语言:`# language: kotlin`
     *  - 都为空:null
     */
    fun buildMetadata(filename: String?, languageId: String?): String? {
        val fname = filename?.trim()
        val lang = languageId?.trim()
        return when {
            !fname.isNullOrBlank() && !lang.isNullOrBlank() -> "# $fname ($lang)"
            !fname.isNullOrBlank() -> "# $fname"
            !lang.isNullOrBlank() -> "# language: $lang"
            else -> null
        }
    }
}
