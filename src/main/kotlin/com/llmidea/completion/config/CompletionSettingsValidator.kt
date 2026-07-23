package com.llmidea.completion.config

import com.intellij.openapi.options.ConfigurationException
import java.net.URI

/**
 * 配置校验器(纯函数,便于单测)。
 *
 * 输入是 UI 文本字段原值,输出是已校验的、可安全写回 [CompletionSettings] 的值集合。
 * 任一字段非法时抛出 [ConfigurationException],消息指明具体字段和原因;
 * 调用方应在全部校验通过后再统一写回,避免半提交状态。
 */
object CompletionSettingsValidator {

    /**
     * 校验并解析全部字段。任一非法即抛 [ConfigurationException]。
     */
    @Throws(ConfigurationException::class)
    fun validate(
        serverUrl: String,
        temperature: String,
        nPredict: String,
        debounceMs: String,
        prefixChars: String,
        suffixChars: String,
        contextChars: String,
        maxFileChars: String,
        disabledLanguages: String,
        completionMode: String,
        maxNewLines: String,
        crossFileContext: String,
        crossFileMaxChars: String,
        startScriptPath: String,
        stopScriptPath: String,
        backend: String,
        apiKey: String,
        apiBaseUrl: String,
        apiModel: String,
        ragEnabled: Boolean,
        ragMaxChars: String,
        graphEnabled: Boolean,
        graphMaxChars: String,
        embeddingModel: String,
        autoIndex: Boolean,
        embeddingPort: String,
        autoStartEmbedding: Boolean,
        multiCandidateEnabled: Boolean,
        numCandidates: String,
        rankerEnabled: Boolean,
        rankerByLogprobs: Boolean
    ): ValidatedSettings {
        val url = serverUrl.trim()
        if (url.isEmpty()) {
            throw ConfigurationException("Server URL 不能为空")
        }
        try {
            val uri = URI(url)
            val host = uri.host
            if (!uri.isAbsolute || (uri.scheme != "http" && uri.scheme != "https") || host.isNullOrBlank()) {
                throw ConfigurationException("Server URL 必须是合法的 http(s) 绝对地址,且包含 host")
            }
        } catch (_: Exception) {
            throw ConfigurationException("Server URL 格式非法,必须是 http(s)://host[:port]")
        }

        val temp = temperature.trim().toDoubleOrNull()
            ?: throw ConfigurationException("Temperature 必须是数字")
        if (temp.isNaN() || temp.isInfinite()) {
            throw ConfigurationException("Temperature 不能是 NaN 或 Infinity")
        }
        if (temp < CompletionSettings.MIN_TEMPERATURE || temp > CompletionSettings.MAX_TEMPERATURE) {
            throw ConfigurationException(
                "Temperature 必须在 ${CompletionSettings.MIN_TEMPERATURE}~${CompletionSettings.MAX_TEMPERATURE} 之间"
            )
        }

        val np = nPredict.trim().toIntOrNull()
            ?: throw ConfigurationException("n_predict 必须是整数")
        if (np < CompletionSettings.MIN_N_PREDICT || np > CompletionSettings.MAX_N_PREDICT) {
            throw ConfigurationException(
                "n_predict 必须在 ${CompletionSettings.MIN_N_PREDICT}~${CompletionSettings.MAX_N_PREDICT} 之间"
            )
        }

        val db = debounceMs.trim().toIntOrNull()
            ?: throw ConfigurationException("Debounce 必须是整数(ms)")
        if (db < CompletionSettings.MIN_DEBOUNCE_MS || db > CompletionSettings.MAX_DEBOUNCE_MS) {
            throw ConfigurationException(
                "Debounce 必须在 ${CompletionSettings.MIN_DEBOUNCE_MS}~${CompletionSettings.MAX_DEBOUNCE_MS} ms 之间"
            )
        }

        val pre = prefixChars.trim().toIntOrNull()
            ?: throw ConfigurationException("Prefix chars 必须是整数")
        val suf = suffixChars.trim().toIntOrNull()
            ?: throw ConfigurationException("Suffix chars 必须是整数")
        if (pre < 0) throw ConfigurationException("Prefix chars 不能为负")
        if (suf < 0) throw ConfigurationException("Suffix chars 不能为负")
        if (pre == 0 && suf == 0) {
            throw ConfigurationException("Prefix chars 与 Suffix chars 不能同时为 0")
        }

        val ctx = contextChars.trim().toIntOrNull()
            ?: throw ConfigurationException("Context chars 必须是整数")
        if (ctx < CompletionSettings.MIN_CONTEXT_CHARS || ctx > CompletionSettings.MAX_CONTEXT_CHARS) {
            throw ConfigurationException(
                "Context chars 必须在 ${CompletionSettings.MIN_CONTEXT_CHARS}~${CompletionSettings.MAX_CONTEXT_CHARS} 之间"
            )
        }

        val mfc = maxFileChars.trim().toIntOrNull()
            ?: throw ConfigurationException("Max file chars 必须是整数")
        if (mfc < CompletionSettings.MIN_MAX_FILE_CHARS || mfc > CompletionSettings.MAX_MAX_FILE_CHARS) {
            throw ConfigurationException(
                "Max file chars 必须在 ${CompletionSettings.MIN_MAX_FILE_CHARS}~${CompletionSettings.MAX_MAX_FILE_CHARS} 之间"
            )
        }

        val langs = disabledLanguages.trim()
        // 简单清洗:小写、去空白,非字母数字/逗号字符拒绝,避免注入异常语言 ID。
        if (langs.any { c -> !(c.isLetterOrDigit() || c == ',' || c.isWhitespace() || c == '_' || c == '-') }) {
            throw ConfigurationException("禁用语言列表只能含字母、数字、逗号和空格")
        }

        // 第四阶段:补全模式必须是合法枚举值。
        val mode = completionMode.trim()
        if (mode != CompletionSettings.SINGLE_LINE_MODE && mode != CompletionSettings.MULTI_LINE_MODE) {
            throw ConfigurationException(
                "Completion mode 必须是 ${CompletionSettings.SINGLE_LINE_MODE} 或 ${CompletionSettings.MULTI_LINE_MODE}"
            )
        }

        // 第四阶段:最大行数。
        val mnl = maxNewLines.trim().toIntOrNull()
            ?: throw ConfigurationException("Max new lines 必须是整数")
        if (mnl < CompletionSettings.MIN_MAX_NEW_LINES || mnl > CompletionSettings.MAX_MAX_NEW_LINES) {
            throw ConfigurationException(
                "Max new lines 必须在 ${CompletionSettings.MIN_MAX_NEW_LINES}~${CompletionSettings.MAX_MAX_NEW_LINES} 之间"
            )
        }

        // 第四阶段:跨文件上下文模式。
        val cfm = crossFileContext.trim()
        if (cfm != CompletionSettings.NONE_CROSS_FILE_MODE &&
            cfm != CompletionSettings.IMPORTS_CROSS_FILE_MODE &&
            cfm != CompletionSettings.SYMBOLS_CROSS_FILE_MODE) {
            throw ConfigurationException(
                "Cross-file context 必须是 ${CompletionSettings.NONE_CROSS_FILE_MODE}、" +
                    "${CompletionSettings.IMPORTS_CROSS_FILE_MODE} 或 ${CompletionSettings.SYMBOLS_CROSS_FILE_MODE}"
            )
        }

        // 第四阶段:跨文件上下文字符数。
        val cfmc = crossFileMaxChars.trim().toIntOrNull()
            ?: throw ConfigurationException("Cross-file max chars 必须是整数")
        if (cfmc < 0 || cfmc > CompletionSettings.MAX_CROSS_FILE_MAX_CHARS) {
            throw ConfigurationException(
                "Cross-file max chars 必须在 0~${CompletionSettings.MAX_CROSS_FILE_MAX_CHARS} 之间"
            )
        }

        // 启停脚本路径:只 trim,空值合法(未配置);不做存在性校验
        val startPath = startScriptPath.trim()
        val stopPath = stopScriptPath.trim()

        // 第五阶段:后端选择校验。
        val backendVal = backend.trim()
        if (backendVal != CompletionSettings.LLAMA_CPP_BACKEND &&
            backendVal != CompletionSettings.DEEPSEEK_API_BACKEND
        ) {
            throw ConfigurationException(
                "Backend 必须是 ${CompletionSettings.LLAMA_CPP_BACKEND} 或 ${CompletionSettings.DEEPSEEK_API_BACKEND}"
            )
        }

        // 第五阶段:DEEPSEEK_API 后端的 API 配置校验。
        val apiKeyVal = apiKey.trim()
        val apiBaseUrlVal = apiBaseUrl.trim()
        val apiModelVal = apiModel.trim()
        if (backendVal == CompletionSettings.DEEPSEEK_API_BACKEND) {
            if (apiKeyVal.isEmpty()) {
                throw ConfigurationException("DeepSeek API 模式下 API Key 不能为空")
            }
            try {
                val uri = URI(apiBaseUrlVal)
                if (!uri.isAbsolute || (uri.scheme != "http" && uri.scheme != "https") || uri.host.isNullOrBlank()) {
                    throw ConfigurationException("API Base URL 必须是合法的 http(s) 绝对地址")
                }
            } catch (e: ConfigurationException) {
                throw e
            } catch (_: Exception) {
                throw ConfigurationException("API Base URL 格式非法,必须是 http(s)://host[:port]")
            }
            if (apiModelVal.isEmpty()) {
                throw ConfigurationException("API 模型名不能为空")
            }
        }

        // Phase 1:RAG / Graph 配置校验。
        val ragMax = ragMaxChars.trim().toIntOrNull()
            ?: throw ConfigurationException("RAG max chars 必须是整数")
        if (ragMax < 0 || ragMax > CompletionSettings.MAX_RAG_MAX_CHARS) {
            throw ConfigurationException(
                "RAG max chars 必须在 0~${CompletionSettings.MAX_RAG_MAX_CHARS} 之间"
            )
        }

        val graphMax = graphMaxChars.trim().toIntOrNull()
            ?: throw ConfigurationException("Graph max chars 必须是整数")
        if (graphMax < 0 || graphMax > CompletionSettings.MAX_GRAPH_MAX_CHARS) {
            throw ConfigurationException(
                "Graph max chars 必须在 0~${CompletionSettings.MAX_GRAPH_MAX_CHARS} 之间"
            )
        }

        val embeddingModelVal = embeddingModel.trim()

        // Phase 1:embedding server 端口校验。
        val embeddingPortVal = embeddingPort.trim().toIntOrNull()
            ?: throw ConfigurationException("Embedding 端口必须是整数")
        if (embeddingPortVal < CompletionSettings.MIN_EMBEDDING_PORT ||
            embeddingPortVal > CompletionSettings.MAX_EMBEDDING_PORT
        ) {
            throw ConfigurationException(
                "Embedding 端口必须在 ${CompletionSettings.MIN_EMBEDDING_PORT}~" +
                    "${CompletionSettings.MAX_EMBEDDING_PORT} 之间"
            )
        }

        // Phase 2:多候选数量校验。
        val numCandidatesVal = numCandidates.trim().toIntOrNull()
            ?: throw ConfigurationException("候选数量必须是整数")
        if (numCandidatesVal < CompletionSettings.MIN_NUM_CANDIDATES ||
            numCandidatesVal > CompletionSettings.MAX_NUM_CANDIDATES
        ) {
            throw ConfigurationException(
                "候选数量必须在 ${CompletionSettings.MIN_NUM_CANDIDATES}~" +
                    "${CompletionSettings.MAX_NUM_CANDIDATES} 之间"
            )
        }

        return ValidatedSettings(
            serverUrl = url,
            temperature = temp,
            nPredict = np,
            debounceMs = db,
            prefixChars = pre,
            suffixChars = suf,
            contextChars = ctx,
            maxFileChars = mfc,
            disabledLanguages = langs,
            completionMode = mode,
            maxNewLines = mnl,
            crossFileContext = cfm,
            crossFileMaxChars = cfmc,
            startScriptPath = startPath,
            stopScriptPath = stopPath,
            backend = backendVal,
            apiKey = apiKeyVal,
            apiBaseUrl = apiBaseUrlVal,
            apiModel = apiModelVal,
            ragEnabled = ragEnabled,
            ragMaxChars = ragMax,
            graphEnabled = graphEnabled,
            graphMaxChars = graphMax,
            embeddingModel = embeddingModelVal,
            autoIndex = autoIndex,
            embeddingPort = embeddingPortVal,
            autoStartEmbedding = autoStartEmbedding,
            multiCandidateEnabled = multiCandidateEnabled,
            numCandidates = numCandidatesVal,
            rankerEnabled = rankerEnabled,
            rankerByLogprobs = rankerByLogprobs
        )
    }
}

/**
 * 通过校验、可直接写回 [CompletionSettings] 的值集合。
 */
data class ValidatedSettings(
    val serverUrl: String,
    val temperature: Double,
    val nPredict: Int,
    val debounceMs: Int,
    val prefixChars: Int,
    val suffixChars: Int,
    val contextChars: Int,
    val maxFileChars: Int,
    val disabledLanguages: String,
    val completionMode: String,
    val maxNewLines: Int,
    val crossFileContext: String,
    val crossFileMaxChars: Int,
    val startScriptPath: String,
    val stopScriptPath: String,
    val backend: String,
    val apiKey: String,
    val apiBaseUrl: String,
    val apiModel: String,
    val ragEnabled: Boolean,
    val ragMaxChars: Int,
    val graphEnabled: Boolean,
    val graphMaxChars: Int,
    val embeddingModel: String,
    val autoIndex: Boolean,
    val embeddingPort: Int,
    val autoStartEmbedding: Boolean,
    val multiCandidateEnabled: Boolean,
    val numCandidates: Int,
    val rankerEnabled: Boolean,
    val rankerByLogprobs: Boolean
)
