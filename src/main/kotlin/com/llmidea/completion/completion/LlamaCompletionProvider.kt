package com.llmidea.completion.completion

import com.intellij.codeInsight.inline.completion.DebouncedInlineCompletionProvider
import com.intellij.codeInsight.inline.completion.InlineCompletionEvent
import com.intellij.codeInsight.inline.completion.InlineCompletionProviderID
import com.intellij.codeInsight.inline.completion.InlineCompletionRequest
import com.intellij.codeInsight.inline.completion.InlineCompletionSuggestion
import com.intellij.codeInsight.inline.completion.elements.InlineCompletionGrayTextElement
import com.intellij.openapi.application.ApplicationInfo
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.editor.Document
import com.intellij.ide.PowerSaveMode
import com.intellij.openapi.project.Project
import com.llmidea.completion.config.CompletionSettings
import com.llmidea.completion.conn.CompletionOutcome
import com.llmidea.completion.conn.FimRequestData
import com.llmidea.completion.conn.LlamaConnectionService
import com.llmidea.completion.completion.StreamingEvent
import com.llmidea.completion.graph.CodeGraphService
import com.llmidea.completion.graph.GraphContextResult
import com.llmidea.completion.rag.RagProjectIndexService
import com.llmidea.completion.rag.RagRetriever
import com.llmidea.completion.rag.EmbeddingStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.produceIn
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID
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

    init {
        log.info("inline completion provider loaded (IDE build=${ApplicationInfo.getInstance().build.asString()})")
    }

    override suspend fun getSuggestionDebounced(request: InlineCompletionRequest): InlineCompletionSuggestion {
        val settings = CompletionSettings.instance
        if (!settings.enabled) return emptySuggestion()

        val requestId = UUID.randomUUID().toString().substring(0, 8)
        val requestStartedAt = System.nanoTime()
        val trigger = if (request.event is InlineCompletionEvent.DirectCall) "MANUAL" else "AUTO"
        log.info(
            "completion.trace req=$requestId phase=start trigger=$trigger " +
                "backend=${settings.backend} streaming=${settings.streaming}"
        )

        val document = request.document
        // 超大文件跳过,避免大文件拖慢。
        if (document.textLength > settings.maxFileChars) {
            logSkipped(requestId, requestStartedAt, "file_too_large")
            return emptySuggestion()
        }

        val psiFile = request.file
        // 261 平台在 DefaultDispatcher 上执行防抖回调,不会隐式持有 PSI 读锁。
        val snapshotStartedAt = System.nanoTime()
        val psiSnapshot = ReadAction.compute<PsiFileSnapshot?, RuntimeException> {
            if (!psiFile.isValid) return@compute null
            PsiFileSnapshot(
                languageId = psiFile.language.id,
                fileName = psiFile.name,
                filePath = psiFile.virtualFile?.path.orEmpty(),
                modificationStamp = psiFile.viewProvider.document?.modificationStamp
                    ?: psiFile.virtualFile?.modificationStamp
                    ?: -1L,
                project = psiFile.project
            )
        }
        if (psiSnapshot == null) {
            logSkipped(requestId, requestStartedAt, "invalid_psi")
            return emptySuggestion()
        }
        val snapshotMs = elapsedMillis(snapshotStartedAt)

        // 禁用语言跳过。
        if (LanguageGate.isDisabled(psiSnapshot.languageId, settings.disabledLanguages)) {
            logSkipped(requestId, requestStartedAt, "language_disabled")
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

        val classifyStartedAt = System.nanoTime()
        val scopeDecision = CompletionScopeClassifier.classify(
            settings.completionStrategy,
            buildScopeInput(
                document = document,
                content = cs,
                offset = offset,
                languageId = psiSnapshot.languageId,
                manualTrigger = request.event is InlineCompletionEvent.DirectCall
            )
        )
        val executionPolicy = CompletionExecutionPolicy.create(
            scopeDecision,
            configuredNPredict = settings.nPredict,
            configuredMaxLines = settings.maxNewLines
        )
        log.info(
            "completion.trace req=$requestId phase=scope strategy=${scopeDecision.strategy} " +
                "resolved=${scopeDecision.mode} reason=${scopeDecision.reason} " +
                "confidence=${scopeDecision.confidence} classifyMs=${elapsedMillis(classifyStartedAt)}"
        )

        // 第四阶段:文件元信息(文件名/语言),帮助模型区分语言、辅助空文件补全。
        val metadata = if (settings.includeMetadata) {
            FimPromptBuilder.buildMetadata(psiSnapshot.fileName, psiSnapshot.languageId)
        } else null

        // 第四阶段:跨文件上下文预算分配。当 crossFileContext != NONE 时,
        // 跨文件字符数优先从总预算扣除,余量给 prefix/suffix。
        val useCrossFile =
            settings.crossFileContext == CompletionSettings.IMPORTS_CROSS_FILE_MODE
        // Phase 1:RAG 和 Graph 上下文也参与预算分配。
        val useRag = settings.ragEnabled
        val useGraph = settings.graphEnabled
        val project = psiSnapshot.project
        val ragIndexService = if (useRag) {
            RagProjectIndexService.getInstance(project).also { it.start() }
        } else null
        val ragLookupStartedAt = System.nanoTime()
        val cachedRagResult = if (useRag && psiSnapshot.filePath.isNotEmpty()) {
            RagRetriever.retrieveCachedResult(project, psiSnapshot.filePath)
        } else {
            com.llmidea.completion.rag.CachedRagResult.EMPTY
        }
        val cachedRagContext = cachedRagResult.context
        val ragLookupMs = elapsedMillis(ragLookupStartedAt)

        val allocation = FimPromptBuilder.effectiveCapsWithOptionalContexts(
            settings,
            cachedRagContext.isNotBlank(),
            useGraph,
            useCrossFile,
            nPredict = executionPolicy.nPredict
        )
        val effRag = allocation.rag
        val effGraph = allocation.graph
        val effCrossFile = allocation.crossFile
        val effPrefix = allocation.prefix
        val effSuffix = allocation.suffix

        // 收集器内部只在读取 PSI 时短暂持有读锁。
        val crossFileStartedAt = System.nanoTime()
        val crossFileContext = if (useCrossFile && effCrossFile > 0) {
            CrossFileContextGatherer.gather(psiFile, offset, settings.crossFileContext, effCrossFile)
        } else ""
        val crossFileMs = elapsedMillis(crossFileStartedAt)

        // Phase 1:RAG 上下文检索。
        // 策略:异步预取 + 内存缓存
        //  - SQLite 向量索引是持久的(用户构建项目缓存后存磁盘,不丢)
        //  - 检索结果缓存在内存中(文件路径 → RAG 上下文文本)
        //  - 补全时取缓存(零延迟);后台 prefetch 更新缓存供下次用
        //  - 首次补全不等待查询 embedding,后台结果供后续补全使用
        //  - 索引为空:跳过 RAG,返回空串
        val filePath = psiSnapshot.filePath
        val boundedRagContext = if (useRag && effRag > 0 && filePath.isNotEmpty()) {
            // 补全热路径只读缓存;首次和过期检索均在后台完成,供后续请求使用。
            val nearCursor = prefix.takeLast(minOf(prefix.length, 500)).toString()
            val query = RagRetriever.buildQuery(psiSnapshot.fileName, nearCursor)
            ragIndexService?.prefetchRag(query, filePath, settings.ragMaxChars)
            ContextTruncator.takeSuffixHead(cachedRagContext, effRag).toString()
        } else if (useRag && filePath.isNotEmpty()) {
            val nearCursor = prefix.takeLast(minOf(prefix.length, 500)).toString()
            val query = RagRetriever.buildQuery(psiSnapshot.fileName, nearCursor)
            ragIndexService?.prefetchRag(query, filePath, settings.ragMaxChars)
            ""
        } else ""

        // Phase 1:Code Graph 上下文。
        val graphStartedAt = System.nanoTime()
        val graphResult = if (useGraph && effGraph > 0 && psiSnapshot.filePath.isNotEmpty()) {
            val graphService = CodeGraphService.getInstance(project)
            val currentLine = if (offset <= document.textLength) document.getLineNumber(offset) else 0
            val cached = graphService.relatedSymbolsCached(
                psiSnapshot.filePath,
                currentLine,
                effGraph
            )
            graphService.scheduleRefresh(
                psiFile,
                psiSnapshot.languageId,
                psiSnapshot.filePath,
                psiSnapshot.modificationStamp
            )
            cached
        } else GraphContextResult("", false)
        val graphChunks = if (graphResult.relatedSymbols.isNotEmpty()) {
            EmbeddingStore.getInstance(project).chunksForSymbols(
                graphResult.relatedSymbols,
                excludeFilePath = psiSnapshot.filePath,
                maxResults = MAX_GRAPH_CODE_CHUNKS
            )
        } else {
            emptyList()
        }
        val rankedProjectContext = ProjectContextFormatter.formatRankedProjectChunks(
            cachedRagResult.scoredChunks,
            graphChunks,
            effRag + effGraph
        )
        val ragContext = rankedProjectContext.ifBlank { boundedRagContext }
        val graphContext = if (graphChunks.isNotEmpty() && rankedProjectContext.isNotEmpty()) {
            ""
        } else {
            graphResult.context
        }
        val graphLookupMs = elapsedMillis(graphStartedAt)

        // 手动触发(DirectCall)时允许空文件:只发 metadata-only prompt。
        // 自动触发(DocumentChange)仍跳过空文件,避免频繁请求。
        val allowMetadataOnly = request.event is InlineCompletionEvent.DirectCall

        val params = CompletionCallParams(
            serverUrl = settings.serverUrl,
            nPredict = executionPolicy.nPredict,
            temperature = settings.temperature,
            stopTokens = executionPolicy.stopTokens,
            cachePrompt = settings.backend == CompletionSettings.LLAMA_CPP_BACKEND &&
                settings.cachePrompt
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
            graphContext = graphContext,
            requestId = requestId
        )

        // Debug:把发给模型的请求信息写到 IDE 日志(Help → Show Log),
        // 便于确认 prefix/suffix 是否完整、截断是否合理。不打印 API key。
        if (log.isDebugEnabled) {
            val prefLen = prefix.length
            val suffLen = suffix.length
            log.debug("FIM request backend=${settings.backend} prefixLen=$prefLen suffixLen=$suffLen effPrefix=$effPrefix effSuffix=$effSuffix")
        }

        val prepMs = elapsedMillis(requestStartedAt)
        log.info(
            "completion.trace req=$requestId phase=context snapshotMs=$snapshotMs " +
                "crossFileMs=$crossFileMs ragLookupMs=$ragLookupMs " +
                "ragHit=${cachedRagContext.isNotBlank()} graphLookupMs=$graphLookupMs " +
                "graphHit=${graphResult.cacheHit} graphSymbols=${graphResult.relatedSymbols.size} " +
                "graphChunks=${graphChunks.size} graphChars=${graphContext.length} " +
                "cachePrompt=${params.cachePrompt} prepMs=$prepMs"
        )

        if (settings.streaming) {
            // 流式补全。DeepSeek API 后端由 service 内部回退非流式。
            return streamCompletion(service, fimData, executionPolicy, request, requestStartedAt)
        }
        val outcome = try {
            service.requestCompletion(fimData)
        } catch (cancelled: CancellationException) {
            log.info(
                "completion.trace req=$requestId phase=cancelled " +
                    "totalMs=${elapsedMillis(requestStartedAt)}"
            )
            throw cancelled
        }

        // 文档已被改动:丢弃这次晚到的响应。
        if (document.modificationStamp != stamp) {
            log.info(
                "completion.trace req=$requestId phase=stale totalMs=${elapsedMillis(requestStartedAt)}"
            )
            return emptySuggestion()
        }

        return when (outcome) {
            is CompletionOutcome.Content -> {
                // 用已截断的 suffix 做重叠去重,避免对整文档做匹配。
                val boundedSuffix = ContextTruncator.takeSuffixHead(suffix, effSuffix).toString()
                val rawLen = outcome.text.length
                val sanitizeStartedAt = System.nanoTime()
                val content = CompletionSanitizer.sanitize(
                    outcome.text,
                    suffix = boundedSuffix,
                    maxLines = executionPolicy.maxLines
                )
                val sanitizeMs = elapsedMillis(sanitizeStartedAt)
                // 无条件记录:原始长度 vs 清洗后长度,便于排查重复截断是否生效
                log.info("completion result: rawLen=$rawLen sanitizedLen=${content.length} truncated=${rawLen > content.length}")
                log.info(
                    "completion.trace req=$requestId phase=done outcome=content " +
                        "sanitizeMs=$sanitizeMs totalMs=${elapsedMillis(requestStartedAt)} " +
                        "resolvedMode=${scopeDecision.mode} rawChars=$rawLen " +
                        "outputChars=${content.length} outputLines=${lineCount(content)}"
                )
                if (content.isEmpty()) emptySuggestion()
                else InlineCompletionSuggestion.withFlow {
                    emit(InlineCompletionGrayTextElement(content))
                }
            }
            CompletionOutcome.Empty -> {
                // 模型可达但无建议:静默,不打扰用户。
                log.info(
                    "completion.trace req=$requestId phase=done outcome=empty " +
                        "totalMs=${elapsedMillis(requestStartedAt)}"
                )
                emptySuggestion()
            }
            is CompletionOutcome.Unavailable -> {
                // 自动触发失败只更新状态(由 service 负责),不弹通知。
                // 手动触发失败显示一次可操作提示。
                if (request.event is InlineCompletionEvent.DirectCall) {
                    FailureNotifier.notifyManualFailure(outcome.reason)
                }
                log.info(
                    "completion.trace req=$requestId phase=done outcome=unavailable " +
                        "category=${outcome.category} totalMs=${elapsedMillis(requestStartedAt)}"
                )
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
     * 网络层逐 token 接收并增量展示。可能与 suffix 重叠的末尾会暂存到
     * Done 后统一清洗,避免先展示后无法回删。
     * - 错误事件:自动触发只更新状态,手动触发额外提示一次。
     * - 取消由平台/协程机制处理,withFlow 的 Flow 收集被取消即停止推送。
     */
    @OptIn(FlowPreview::class)
    private suspend fun streamCompletion(
        service: LlamaConnectionService,
        fimData: FimRequestData,
        executionPolicy: CompletionExecutionPolicy,
        request: InlineCompletionRequest,
        requestStartedAt: Long
    ): InlineCompletionSuggestion {
        val isDirectCall = request.event is InlineCompletionEvent.DirectCall
        val document = request.document
        val stamp = document.modificationStamp
        val boundedSuffix = ContextTruncator.takeSuffixHead(fimData.suffix, fimData.effSuffix).toString()
        return InlineCompletionSuggestion.withFlow {
            val accumulated = StringBuilder()
            val emitted = StringBuilder()
            val flushPolicy = StreamingFlushPolicy()
            var completed = false
            var incrementalStopped = false
            var rawChunks = 0
            var uiEmits = 0

            suspend fun flushIncremental() {
                if (incrementalStopped || !flushPolicy.hasPending) return
                val now = System.nanoTime()
                val delta = CompletionSanitizer.incrementalDelta(
                    accumulated = accumulated.toString(),
                    alreadyEmitted = emitted.toString(),
                    maxLines = executionPolicy.maxLines,
                    suffix = boundedSuffix
                )
                if (delta == null) {
                    incrementalStopped = true
                    flushPolicy.markProcessed(now, emittedToUi = false)
                } else {
                    val hasDelta = delta.isNotEmpty()
                    if (hasDelta) {
                        emitted.append(delta)
                        uiEmits++
                        emit(InlineCompletionGrayTextElement(delta))
                    }
                    flushPolicy.markProcessed(now, emittedToUi = hasDelta)
                }
            }

            try {
                coroutineScope {
                    val channel = service.requestStreamingCompletion(fimData).produceIn(this)
                    try {
                        while (!completed) {
                            val result = if (flushPolicy.hasPending) {
                                val now = System.nanoTime()
                                if (flushPolicy.shouldFlushOnTimer(now)) {
                                    flushIncremental()
                                    continue
                                }
                                withTimeoutOrNull(flushPolicy.millisUntilTimerFlush(now)) {
                                    channel.receiveCatching()
                                }
                            } else {
                                channel.receiveCatching()
                            }

                            if (result == null) {
                                if (flushPolicy.shouldFlushOnTimer(System.nanoTime())) {
                                    flushIncremental()
                                }
                                continue
                            }

                            if (result.isClosed) {
                                if (document.modificationStamp == stamp) {
                                    flushIncremental()
                                }
                                break
                            }

                            when (val event = result.getOrThrow()) {
                                is StreamingEvent.Token -> {
                                    if (document.modificationStamp != stamp) {
                                        log.info(
                                            "completion.trace req=${fimData.requestId} phase=stale " +
                                                "totalMs=${elapsedMillis(requestStartedAt)}"
                                        )
                                        break
                                    }
                                    accumulated.append(event.content)
                                    rawChunks++
                                    if (!incrementalStopped &&
                                        flushPolicy.onChunk(event.content.length, System.nanoTime())
                                    ) {
                                        flushIncremental()
                                    }
                                }
                                is StreamingEvent.Metrics -> {
                                    // 连接服务已写入缓存/推理诊断日志，不生成 UI 文本。
                                }
                                StreamingEvent.Done -> {
                                    completed = true
                                    if (document.modificationStamp == stamp) {
                                        val rawLength = accumulated.length
                                        val sanitizeStartedAt = System.nanoTime()
                                        val content = CompletionSanitizer.sanitize(
                                            accumulated.toString(),
                                            suffix = boundedSuffix,
                                            maxLines = executionPolicy.maxLines
                                        )
                                        val sanitizeMs = elapsedMillis(sanitizeStartedAt)
                                        log.info(
                                            "streaming completion result: rawLen=$rawLength " +
                                                "sanitizedLen=${content.length} truncated=${rawLength > content.length}"
                                        )
                                        if (!incrementalStopped && content.startsWith(emitted)) {
                                            val finalDelta = content.substring(emitted.length)
                                            if (finalDelta.isNotEmpty()) {
                                                uiEmits++
                                                emit(InlineCompletionGrayTextElement(finalDelta))
                                            }
                                        }
                                        log.info(
                                            "completion.trace req=${fimData.requestId} phase=done " +
                                                "outcome=${if (content.isEmpty()) "empty" else "content"} " +
                                                "sanitizeMs=$sanitizeMs totalMs=${elapsedMillis(requestStartedAt)} " +
                                                "rawChunks=$rawChunks uiEmits=$uiEmits rawChars=$rawLength " +
                                                "resolvedMode=${executionPolicy.decision.mode} " +
                                                "outputChars=${content.length} outputLines=${lineCount(content)}"
                                        )
                                    } else {
                                        log.info(
                                            "completion.trace req=${fimData.requestId} phase=stale " +
                                                "totalMs=${elapsedMillis(requestStartedAt)}"
                                        )
                                    }
                                }
                                is StreamingEvent.HttpError,
                                is StreamingEvent.ProtocolError,
                                is StreamingEvent.ConnectError -> {
                                    completed = true
                                    val reason = when (event) {
                                        is StreamingEvent.HttpError -> "服务器返回 HTTP ${event.code}"
                                        is StreamingEvent.ProtocolError -> "响应解析失败"
                                        is StreamingEvent.ConnectError -> event.message
                                        else -> "未知错误"
                                    }
                                    if (isDirectCall) {
                                        FailureNotifier.notifyManualFailure(reason)
                                    }
                                    log.info(
                                        "completion.trace req=${fimData.requestId} phase=done outcome=error " +
                                            "totalMs=${elapsedMillis(requestStartedAt)} rawChunks=$rawChunks " +
                                            "uiEmits=$uiEmits"
                                    )
                                }
                            }
                        }
                    } finally {
                        channel.cancel()
                    }
                }
            } catch (cancelled: CancellationException) {
                log.info(
                    "completion.trace req=${fimData.requestId} phase=cancelled " +
                        "totalMs=${elapsedMillis(requestStartedAt)} rawChunks=$rawChunks uiEmits=$uiEmits"
                )
                throw cancelled
            }
        }
    }

    private fun elapsedMillis(startedAtNanos: Long): Long =
        (System.nanoTime() - startedAtNanos) / 1_000_000

    private fun buildScopeInput(
        document: Document,
        content: CharSequence,
        offset: Int,
        languageId: String,
        manualTrigger: Boolean
    ): CompletionScopeInput {
        val currentLine = document.getLineNumber(offset)
        val lineStart = document.getLineStartOffset(currentLine)
        val lineEnd = document.getLineEndOffset(currentLine)
        val beforeStart = maxOf(lineStart, offset - MAX_SCOPE_LINE_CHARS)
        val afterEnd = minOf(lineEnd, offset + MAX_SCOPE_LINE_CHARS)
        val before = content.subSequence(beforeStart, offset).toString()
        val after = content.subSequence(offset, afterEnd).toString()

        var previousNonBlank = ""
        var previousLine = currentLine - 1
        var inspectedLines = 0
        while (previousLine >= 0 && inspectedLines < MAX_PREVIOUS_LINES_TO_INSPECT) {
            val previousStart = document.getLineStartOffset(previousLine)
            val previousEnd = document.getLineEndOffset(previousLine)
            val candidateStart = maxOf(previousStart, previousEnd - MAX_SCOPE_LINE_CHARS)
            val candidate = content.subSequence(candidateStart, previousEnd).toString()
            if (candidate.isNotBlank()) {
                previousNonBlank = candidate
                break
            }
            previousLine--
            inspectedLines++
        }

        return CompletionScopeInput(
            languageId = languageId,
            currentLineBeforeCursor = before,
            currentLineAfterCursor = after,
            previousNonBlankLine = previousNonBlank,
            manualTrigger = manualTrigger
        )
    }

    private fun lineCount(content: String): Int =
        if (content.isEmpty()) 0 else content.count { it == '\n' } + 1

    private fun logSkipped(requestId: String, startedAtNanos: Long, reason: String) {
        log.info(
            "completion.trace req=$requestId phase=done outcome=skipped reason=$reason " +
                "totalMs=${elapsedMillis(startedAtNanos)}"
        )
    }

    private data class PsiFileSnapshot(
        val languageId: String,
        val fileName: String,
        val filePath: String,
        val modificationStamp: Long,
        val project: Project
    )

    companion object {
        private const val MAX_SCOPE_LINE_CHARS = 500
        private const val MAX_PREVIOUS_LINES_TO_INSPECT = 20
        private const val MAX_GRAPH_CODE_CHUNKS = 8
    }
}
