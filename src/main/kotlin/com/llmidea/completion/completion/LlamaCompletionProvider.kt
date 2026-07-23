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
import com.llmidea.completion.conn.FimRequestData
import com.llmidea.completion.conn.LlamaConnectionService
import com.llmidea.completion.completion.StreamingEvent
import com.llmidea.completion.graph.CodeGraphService
import com.llmidea.completion.rag.RagRetriever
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
        if (!settings.enabled) return emptySuggestion()

        val document = request.document
        // 超大文件跳过,避免大文件拖慢。
        if (document.textLength > settings.maxFileChars) return emptySuggestion()

        // 禁用语言跳过。
        val langId = request.file?.language?.id
        if (langId != null && LanguageGate.isDisabled(langId, settings.disabledLanguages)) {
            return emptySuggestion()
        }

        val offset = request.endOffset.coerceIn(0, document.textLength)

        // 在发起任何异步工作前记录文档版本;响应返回后用于判断是否已陈旧。
        val stamp = document.modificationStamp

        // 只取光标附近的 CharSequence 视图,不在大文件上整文档拷贝。
        // FimPromptBuilder 内部按 prefixChars/suffixChars + 上下文预算截断。
        val cs = document.charsSequence
        val prefix = cs.subSequence(0, offset)
        val suffix = cs.subSequence(offset, cs.length)

        // 第四阶段:文件元信息(文件名/语言),帮助模型区分语言、辅助空文件补全。
        val psiFile = request.file
        val metadata = if (settings.includeMetadata) {
            FimPromptBuilder.buildMetadata(psiFile?.name, psiFile?.language?.id)
        } else null

        // 第四阶段:跨文件上下文预算分配。当 crossFileContext != NONE 时,
        // 跨文件字符数优先从总预算扣除,余量给 prefix/suffix。
        val useCrossFile = settings.crossFileContext != CompletionSettings.NONE_CROSS_FILE_MODE
        // Phase 1:RAG 和 Graph 上下文也参与预算分配。
        val useRag = settings.ragEnabled
        val useGraph = settings.graphEnabled

        val allocation = FimPromptBuilder.effectiveCapsWithOptionalContexts(
            settings, useRag, useGraph, useCrossFile
        )
        val effRag = allocation.rag
        val effGraph = allocation.graph
        val effCrossFile = allocation.crossFile
        val effPrefix = allocation.prefix
        val effSuffix = allocation.suffix

        // 跨文件上下文收集:在 PSI 读锁内进行(getSuggestionDebounced 已持锁)。
        val crossFileContext = if (useCrossFile && effCrossFile > 0) {
            CrossFileContextGatherer.gather(psiFile, offset, settings.crossFileContext, effCrossFile)
        } else ""

        // Phase 1:RAG 上下文检索。
        // 策略:异步预取 + 内存缓存
        //  - SQLite 向量索引是持久的(用户点"重建索引"后存磁盘,不丢)
        //  - 检索结果缓存在内存中(文件路径 → RAG 上下文文本)
        //  - 补全时取缓存(零延迟);后台 prefetch 更新缓存供下次用
        //  - 首次补全(无缓存):同步做一次检索(只延迟这一次),后续走缓存
        //  - 索引为空:跳过 RAG,返回空串
        val filePath = psiFile?.virtualFile?.path ?: ""
        val project = psiFile.project
        val ragContext = if (useRag && effRag > 0 && filePath.isNotEmpty() && RagRetriever.hasIndex(project)) {
            if (RagRetriever.hasCached(project, filePath)) {
                val cached = RagRetriever.retrieveCached(project, filePath)
                // 有缓存:直接用(零延迟),同时后台 prefetch 更新
                if (RagRetriever.shouldPrefetch(project, filePath)) {
                    val nearCursor = prefix.takeLast(minOf(prefix.length, 500)).toString()
                    val query = RagRetriever.buildQuery(psiFile?.name ?: "", nearCursor)
                    service.prefetchRag(project, query, filePath, effRag)
                }
                cached
            } else {
                // 首次补全无缓存:同步检索一次(有延迟但只这一次),后续走缓存
                val nearCursor = prefix.takeLast(minOf(prefix.length, 500)).toString()
                val query = RagRetriever.buildQuery(psiFile?.name ?: "", nearCursor)
                service.retrieveRag(project, query, filePath, effRag)
            }
        } else ""

        // Phase 1:Code Graph 上下文。
        val graphContext = if (useGraph && effGraph > 0 && psiFile != null) {
            val langId = psiFile.language.id
            CodeGraphService.getInstance(project).relatedSymbols(psiFile, offset, langId, effGraph)
        } else ""

        // 手动触发(DirectCall)时允许空文件:只发 metadata-only prompt。
        // 自动触发(DocumentChange)仍跳过空文件,避免频繁请求。
        val allowMetadataOnly = request.event is InlineCompletionEvent.DirectCall

        // 按 completionMode 选择 stop tokens:
        //  - SINGLE_LINE:遇 \n 即停,只补当前行;
        //  - MULTI_LINE:不设置文本 stop,依赖 FIM 自然结束与 maxNewLines 兜底。
        val stopTokens = when (settings.completionMode) {
            CompletionSettings.SINGLE_LINE_MODE -> listOf("\n")
            CompletionSettings.MULTI_LINE_MODE -> emptyList()
            else -> emptyList()
        }
        val params = CompletionCallParams(
            serverUrl = settings.serverUrl,
            nPredict = settings.nPredict,
            temperature = settings.temperature,
            stopTokens = stopTokens,
            cachePrompt = settings.cachePrompt
        )

        // 第五阶段:构造 FimRequestData,由 service 按 backend 路由。
        // llama.cpp 后端:FimPromptBuilder 拼 FIM prompt;
        // DeepSeek 后端:prefix/suffix 分开发 /beta/completions。
        val fimData = FimRequestData(
            prefix = prefix,
            suffix = suffix,
            effPrefix = effPrefix,
            effSuffix = effSuffix,
            metadata = metadata,
            crossFileContext = crossFileContext,
            params = params,
            allowMetadataOnly = allowMetadataOnly,
            ragContext = ragContext,
            graphContext = graphContext
        )

        // Debug:把发给模型的请求信息写到 IDE 日志(Help → Show Log),
        // 便于确认 prefix/suffix 是否完整、截断是否合理。不打印 API key。
        if (log.isDebugEnabled) {
            val prefLen = prefix.length
            val suffLen = suffix.length
            log.debug("FIM request backend=${settings.backend} prefixLen=$prefLen suffixLen=$suffLen effPrefix=$effPrefix effSuffix=$effSuffix")
        }

        // Phase 2:多候选生成 + Ranker 排序。
        // 多候选与流式互斥:多候选模式自动走非流式路径(收集 N 个完整候选 → 排序 → 一次性展示)。
        // 两种模式互斥；同时开启时优先单请求 streaming，避免每次打字并发 N 次慢请求。
        val multiCandidate = settings.multiCandidateEnabled && settings.numCandidates > 1 && !settings.streaming

        val path = when {
            multiCandidate -> "MULTI_CANDIDATE(n=${settings.numCandidates})"
            settings.streaming -> "STREAMING"
            else -> "SINGLE"
        }
        log.info("Phase2 dispatch path=$path multiCandidateEnabled=${settings.multiCandidateEnabled} streaming=${settings.streaming}")

        val outcome = when {
            multiCandidate -> service.requestMultiCandidate(fimData, settings.numCandidates)
            settings.streaming -> {
                // 流式补全。DeepSeek API 后端由 service 内部回退非流式。
                return streamCompletion(service, fimData, settings, request)
            }
            else -> service.requestCompletion(fimData)
        }

        // 文档已被改动:丢弃这次晚到的响应。
        if (document.modificationStamp != stamp) {
            log.debug("dropping stale inline completion (stamp changed)")
            return emptySuggestion()
        }

        return when (outcome) {
            is CompletionOutcome.Content -> {
                // 用已截断的 suffix 做重叠去重,避免对整文档做匹配。
                val boundedSuffix = ContextTruncator.takeSuffixHead(suffix, effSuffix).toString()
                val rawLen = outcome.text.length
                val content = CompletionSanitizer.sanitize(
                    outcome.text,
                    suffix = boundedSuffix,
                    maxLines = settings.maxNewLines
                )
                // 无条件记录:原始长度 vs 清洗后长度,便于排查重复截断是否生效
                log.info("completion result: rawLen=$rawLen sanitizedLen=${content.length} truncated=${rawLen > content.length}")
                if (content.isEmpty()) emptySuggestion()
                else InlineCompletionSuggestion.withFlow {
                    emit(InlineCompletionGrayTextElement(content))
                }
            }
            CompletionOutcome.Empty -> {
                // 模型可达但无建议:静默,不打扰用户。
                emptySuggestion()
            }
            is CompletionOutcome.Unavailable -> {
                // 自动触发失败只更新状态(由 service 负责),不弹通知。
                // 手动触发失败显示一次可操作提示。
                if (request.event is InlineCompletionEvent.DirectCall) {
                    FailureNotifier.notifyManualFailure(outcome.reason)
                }
                emptySuggestion()
            }
        }
    }

    override suspend fun getDebounceDelay(request: InlineCompletionRequest): Duration =
        CompletionSettings.instance.debounceMs.milliseconds

    private fun emptySuggestion(): InlineCompletionSuggestion =
        InlineCompletionSuggestion.withFlow { }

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

    /**
     * 流式补全路径(第四阶段):用 [InlineCompletionSuggestion.withFlow] 逐 token
     * 推送 ghost text。
     *
     * 网络层仍逐 token 接收，但 ghost text 在 Done 时统一清洗后展示。
     * IntelliJ 的追加式 Flow 无法回删已经展示的 suffix 重叠或重复块。
     * - 错误事件:自动触发只更新状态,手动触发额外提示一次。
     * - 取消由平台/协程机制处理,withFlow 的 Flow 收集被取消即停止推送。
     */
    private suspend fun streamCompletion(
        service: LlamaConnectionService,
        fimData: FimRequestData,
        settings: CompletionSettings,
        request: InlineCompletionRequest
    ): InlineCompletionSuggestion {
        val isDirectCall = request.event is InlineCompletionEvent.DirectCall
        val document = request.document
        val stamp = document.modificationStamp
        val boundedSuffix = ContextTruncator.takeSuffixHead(fimData.suffix, fimData.effSuffix).toString()
        return InlineCompletionSuggestion.withFlow {
            val accumulated = StringBuilder()
            var completed = false
            service.requestStreamingCompletion(fimData).collect { event ->
                when (event) {
                    is StreamingEvent.Token -> {
                        accumulated.append(event.content)
                    }
                    StreamingEvent.Done -> {
                        if (!completed && document.modificationStamp == stamp) {
                            completed = true
                            val content = CompletionSanitizer.sanitize(
                                accumulated.toString(),
                                suffix = boundedSuffix,
                                maxLines = settings.maxNewLines
                            )
                            if (content.isNotEmpty()) emit(InlineCompletionGrayTextElement(content))
                        }
                    }
                    is StreamingEvent.HttpError,
                    is StreamingEvent.ProtocolError,
                    is StreamingEvent.ConnectError -> {
                        val reason = when (event) {
                            is StreamingEvent.HttpError -> "服务器返回 HTTP ${event.code}"
                            is StreamingEvent.ProtocolError -> "响应解析失败"
                            is StreamingEvent.ConnectError -> event.message
                            else -> "未知错误"
                        }
                        if (isDirectCall) {
                            FailureNotifier.notifyManualFailure(reason)
                        }
                    }
                }
            }
        }
    }
}
