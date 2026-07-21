package com.llmidea.completion.completion

import com.intellij.codeInsight.inline.completion.DebouncedInlineCompletionProvider
import com.intellij.codeInsight.inline.completion.InlineCompletionEvent
import com.intellij.codeInsight.inline.completion.InlineCompletionProviderID
import com.intellij.codeInsight.inline.completion.InlineCompletionRequest
import com.intellij.codeInsight.inline.completion.InlineCompletionSuggestion
import com.intellij.codeInsight.inline.completion.elements.InlineCompletionGrayTextElement
import com.intellij.openapi.diagnostic.logger
import com.intellij.ide.PowerSaveMode
import com.llmidea.completion.config.CompletionSettings
import com.llmidea.completion.conn.CompletionOutcome
import com.llmidea.completion.conn.LlamaConnectionService
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/**
 * 基于 llama.cpp 的 inline 补全 Provider(2023.3 API)。
 *
 * 继承 [DebouncedInlineCompletionProvider]:
 *  - 打字触发(DocumentChange)走防抖,延时见 [getDebounceDelay];
 *  - 手动触发(DirectCall,即 alt+\)由父类自动跳过防抖立即请求。
 *
 * 通过 [LlamaConnectionService] 统一发起请求:服务负责连接状态、熔断与失败区分。
 *  - "模型返回空结果"与"服务器不可用"被区分:前者静默,后者在手动触发时提示一次。
 *  - 取消与陈旧响应:请求前记录文档 modification stamp,响应返回后只在 stamp 仍匹配时展示。
 *
 * 范围与上下文(第三阶段):
 *  - 总开关 [CompletionSettings.enabled] 关闭时不补全(含手动);
 *  - Power Save Mode / 超大文件 / 禁用语言 跳过;
 *  - 只取光标附近 TextRange(charsSequence 子序列视图),不在大文件上整文档拷贝。
 */
class LlamaCompletionProvider : DebouncedInlineCompletionProvider() {

    /** 必须与 plugin.xml 中 <inline.completion.provider id="..."> 一致 */
    override val id = InlineCompletionProviderID("com.llmidea.completion.completion.LlamaCompletionProvider")

    private val log = logger<LlamaCompletionProvider>()
    private val service get() = LlamaConnectionService.instance

    override suspend fun getSuggestionDebounced(request: InlineCompletionRequest): InlineCompletionSuggestion {
        val settings = CompletionSettings.instance
        if (!settings.enabled) return InlineCompletionSuggestion.empty()

        val document = request.document
        // 超大文件跳过,避免大文件拖慢。
        if (document.textLength > settings.maxFileChars) return InlineCompletionSuggestion.empty()

        // 禁用语言跳过。
        val langId = request.file?.language?.id
        if (langId != null && LanguageGate.isDisabled(langId, settings.disabledLanguages)) {
            return InlineCompletionSuggestion.empty()
        }

        val offset = request.endOffset.coerceIn(0, document.textLength)

        // 在发起任何异步工作前记录文档版本;响应返回后用于判断是否已陈旧。
        val stamp = document.modificationStamp

        // 只取光标附近的 CharSequence 视图,不在大文件上整文档拷贝。
        // FimPromptBuilder 内部按 prefixChars/suffixChars + 上下文预算截断。
        val cs = document.charsSequence
        val prefix = cs.subSequence(0, offset)
        val suffix = cs.subSequence(offset, cs.length)

        val prompt = FimPromptBuilder.build(prefix, suffix) ?: return InlineCompletionSuggestion.empty()

        val params = CompletionCallParams(settings.serverUrl, settings.nPredict, settings.temperature)
        val outcome = service.requestCompletion(prompt, params)

        // 文档已被改动:丢弃这次晚到的响应。
        if (document.modificationStamp != stamp) {
            log.debug("dropping stale inline completion (stamp changed)")
            return InlineCompletionSuggestion.empty()
        }

        return when (outcome) {
            is CompletionOutcome.Content -> {
                // 用已截断的 suffix 做重叠去重,避免对整文档做匹配。
                val (_, effSuffix) = FimPromptBuilder.effectiveCaps(settings)
                val boundedSuffix = ContextTruncator.takeSuffixHead(suffix, effSuffix).toString()
                val content = CompletionSanitizer.sanitize(outcome.text, suffix = boundedSuffix)
                if (content.isEmpty()) InlineCompletionSuggestion.empty()
                else InlineCompletionSuggestion.withFlow {
                    emit(InlineCompletionGrayTextElement(content))
                }
            }
            CompletionOutcome.Empty -> {
                // 模型可达但无建议:静默,不打扰用户。
                InlineCompletionSuggestion.empty()
            }
            is CompletionOutcome.Unavailable -> {
                // 自动触发失败只更新状态(由 service 负责),不弹通知。
                // 手动触发失败显示一次可操作提示。
                if (request.event is InlineCompletionEvent.DirectCall) {
                    FailureNotifier.notifyManualFailure(outcome.reason)
                }
                InlineCompletionSuggestion.empty()
            }
        }
    }

    override suspend fun getDebounceDelay(request: InlineCompletionRequest): Duration =
        CompletionSettings.instance.debounceMs.milliseconds

    override fun isEnabled(event: InlineCompletionEvent): Boolean {
        // 总开关关闭时不补全(含手动)。
        if (!CompletionSettings.instance.enabled) return false
        // Power Save Mode 下不补全,省电。
        if (PowerSaveMode.isEnabled()) return false
        return when (event) {
            // 手动触发始终允许(总开关已开)
            is InlineCompletionEvent.DirectCall -> true
            // 打字触发看自动开关
            is InlineCompletionEvent.DocumentChange -> CompletionSettings.instance.autoTrigger
            // 普通补全弹窗打开/变化时不抢戏
            else -> false
        }
    }
}
