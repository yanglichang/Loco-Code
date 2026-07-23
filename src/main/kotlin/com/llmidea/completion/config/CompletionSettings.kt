package com.llmidea.completion.config

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.util.xmlb.XmlSerializerUtil

/**
 * 插件持久化配置。
 *
 * @State name 必须唯一,会作为 xml 文件名(经 Storage 指定)。
 * Service.Level.APP = 应用级,跨项目共享。
 */
@State(
    name = "com.llmidea.completion.settings",
    storages = [Storage("llm-idea-completion.xml")]
)
@Service(Service.Level.APP)
class CompletionSettings : PersistentStateComponent<CompletionSettings> {

    /** llama.cpp server 地址,默认 8080 */
    var serverUrl: String = "http://127.0.0.1:8080"

    /** 模型别名(llama-server --alias),仅用于显示;实际 /completion 不需要 */
    var modelAlias: String = "qwen-7b-coder"

    /** 模型变体:base / instruct */
    var modelVariant: String = "base"

    /** 生成温度,inline 补全建议 0.1~0.2;过低易贪心截断,过高易跑题 */
    var temperature: Double = 0.2

    /** 最大生成 token 数;需覆盖一个完整方法体(约 30~80 tokens) */
    var nPredict: Int = 128

    /** 自动触发防抖 ms */
    var debounceMs: Int = 300

    /** 是否启用自动触发(打字时自动请求) */
    var autoTrigger: Boolean = true

    /** prefix 截断长度(近似 token,按 4 字符/token 估算) */
    var prefixChars: Int = 6000

    /** suffix 截断长度 */
    var suffixChars: Int = 2000

    /** 插件总开关,与 [autoTrigger] 分离:关闭后不请求任何补全(含手动)。 */
    var enabled: Boolean = true

    /** 模型上下文窗口,按字符计(路线图第三阶段以 chars 为 UI 单位)。 */
    var contextChars: Int = 28000

    /** 超过此字符数的文件跳过补全,防止大文件拖慢。 */
    var maxFileChars: Int = 200_000

    /** 禁用的语言 ID 列表(逗号分隔,如 "markdown,text")。 */
    var disabledLanguages: String = ""

    /**
     * 补全模式(第四阶段):
     *  - `SINGLE_LINE`:遇到单个 `\n` 即停止,只补当前行;
     *  - `MULTI_LINE`:遇到 `\n\n`(双换行)停止,可补多行块。
     * 默认 `MULTI_LINE` 与历史行为一致。
     */
    var completionMode: String = DEFAULT_COMPLETION_MODE

    /**
     * 补全结果最大行数(第四阶段)。
     * 由 [CompletionSanitizer] 在清洗时按行截断,防止异常长响应。
     * 默认 64 与历史行为一致。
     */
    var maxNewLines: Int = DEFAULT_MAX_NEW_LINES

    /**
     * 是否在 FIM prompt 中加入文件元信息(第四阶段)。
     * 格式:`# {filename} ({languageId})`,插入到 prefix 之前。
     * 帮助模型区分语言、文件名,对空文件手动触发时尤其有用。
     */
    var includeMetadata: Boolean = true

    /**
     * 是否启用 llama.cpp prompt 缓存(第四阶段)。
     * 开启后在请求中发送 `cache_prompt: true`,server 会复用上一次
     * prompt 前缀的 KV cache,只计算新增 token,显著降低连续相似
     * 请求的首字延迟。
     * 默认关闭:多文件共享同一 server 时缓存命中率低,需要用户
     * 根据自己的使用场景决定是否开启。
     */
    var cachePrompt: Boolean = false

    /**
     * 是否启用流式补全(第四阶段)。
     * 开启后用 llama.cpp `/completion` 的 SSE 流式响应,逐 token
     * 推送到 inline completion 的 ghost text,降低首字等待时间。
     * 平台 2023.3 的 [InlineCompletionSuggestion.withFlow] 原生支持
     * Flow 多次 emit;关闭时走非流式路径,一次返回完整结果。
     * 默认关闭:需要实际验证 IDE 对渐进 ghost text 的渲染效果。
     */
    var streaming: Boolean = false

    /**
     * 跨文件上下文模式(第四阶段):
     *  - `NONE`:不收集跨文件上下文(默认);
     *  - `IMPORTS`:仅收集当前文件的 import 语句文本;
     *  - `SYMBOLS`:从光标位置的符号引用解析定义,提取签名文本。
     * 收集到的上下文插入到 FIM prompt 的 metadata 之后、prefix 之前。
     */
    var crossFileContext: String = NONE_CROSS_FILE_MODE

    /**
     * 跨文件上下文最大字符数(第四阶段)。
     * 收集到的跨文件片段总长度上限,从总上下文预算中优先扣除。
     * 默认 2000;过大可能挤占当前文件 prefix/suffix 预算。
     */
    var crossFileMaxChars: Int = DEFAULT_CROSS_FILE_MAX_CHARS

    /**
     * 补全后端选择(第五阶段):
     *  - `LLAMA_CPP`:走本地 llama.cpp server 的 /completion 端点;
     *  - `DEEPSEEK_API`:走 DeepSeek 官方 FIM API(/beta/completions)。
     * 默认 `LLAMA_CPP`,与历史行为一致。
     */
    var backend: String = DEFAULT_BACKEND

    /**
     * DeepSeek API base URL(第五阶段)。
     * 默认 `https://api.deepseek.com`,可指向兼容端点。
     * API key 不在此存储(走 PasswordSafe → 系统 keystore)。
     */
    var apiBaseUrl: String = DEFAULT_API_BASE_URL

    /** DeepSeek API 模型名(第五阶段),默认 `deepseek-v4-flash`。 */
    var apiModel: String = DEFAULT_API_MODEL

    /**
     * 是否启用 RAG 代码索引(Phase 1)。
     * 开启后从本地 llama.cpp /embedding 端点生成代码向量,检索相关代码片段
     * 插入到 FIM prompt,帮助模型理解当前文件之外的代码。
     * 默认关闭:需要本地 llama.cpp server 加载 embedding 模型(如 bge-small)。
     */
    var ragEnabled: Boolean = false

    /**
     * RAG 上下文最大字符数(Phase 1)。
     * 从总上下文预算中优先扣除,余量给 crossFile/prefix/suffix。
     */
    var ragMaxChars: Int = DEFAULT_RAG_MAX_CHARS

    /**
     * 是否启用 Code Graph 代码知识图谱(Phase 1)。
     * 开启后用 Tree-sitter AST 构建符号调用图,查询当前符号的相关上下文。
     * 默认关闭:原生库未就绪时走正则退化提取。
     */
    var graphEnabled: Boolean = false

    /**
     * Code Graph 上下文最大字符数(Phase 1)。
     * 从 RAG 预算中分配(共享上限),避免四路分配过于零碎。
     */
    var graphMaxChars: Int = DEFAULT_GRAPH_MAX_CHARS

    /**
     * Embedding 模型名(Phase 1),仅用于显示和预留。
     * 实际请求 llama.cpp /embedding 不需要指定模型(由 server 加载决定)。
     */
    var embeddingModel: String = DEFAULT_EMBEDDING_MODEL

    /**
     * 是否在项目打开时自动索引(Phase 1)。
     * 开启后项目打开时后台遍历源文件,生成 embedding 存入 SQLite。
     * 默认关闭:索引耗时,需用户主动开启。
     */
    var autoIndex: Boolean = false

    /**
     * Embedding server 端口(Phase 1)。
     * 插件自动启动的 embedding llama-server 监听端口,独立于补全 server。
     * 默认 8089,避免与补全 server(默认 8080)冲突。
     */
    var embeddingPort: Int = DEFAULT_EMBEDDING_PORT

    /**
     * 是否自动启动 embedding server(Phase 1)。
     * 开启后 RAG 功能首次使用时自动启动内置 bge-small embedding server。
     * 默认开启:插件内置 GGUF 模型,无需用户配置。
     */
    var autoStartEmbedding: Boolean = true

    /**
     * 是否启用多候选补全(Phase 2)。
     * 开启后每次补全生成 N 个候选,经 Ranker 排序后取最优。
     * 多候选与流式互斥:开启时自动走非流式路径。
     * 默认关闭:多候选会增加请求次数或延迟,需用户主动开启。
     */
    var multiCandidateEnabled: Boolean = false

    /**
     * 候选数量(Phase 2)。
     * llama.cpp 后端:N 次并行请求(不同 seed);
     * DeepSeek 后端:单请求 n 参数,一次返回 N 个 choices。
     * 默认 3;范围 [2, 5]。
     */
    var numCandidates: Int = DEFAULT_NUM_CANDIDATES

    /**
     * 是否启用 Ranker 排序(Phase 2)。
     * 开启后对多候选用主模型 logprobs 或启发式评分排序。
     * 默认关闭:多候选已去重清洗,无排序时取第一个。
     */
    var rankerEnabled: Boolean = false

    /**
     * Ranker 评分方式(Phase 2):
     *  - `true`:用主模型 logprobs 评分(n_predict=0 + n_probs=1);
     *  - `false`:用启发式评分(suffix 重叠 + 长度 + 退化检测)。
     * 默认 `true`:logprobs 评分质量更高。
     */
    var rankerByLogprobs: Boolean = true

    /**
     * 启动大模型的脚本路径(可为空)。
     * 状态栏点击"启动大模型"时执行此脚本。
     * 支持 .bat/.cmd(Windows)、.sh(Unix)、.ps1(PowerShell)。
     */
    var startScriptPath: String = ""

    /**
     * 停止大模型的脚本路径(可为空)。
     * 状态栏点击"停止大模型"时执行此脚本。
     */
    var stopScriptPath: String = ""

    override fun getState(): CompletionSettings = this

    override fun loadState(state: CompletionSettings) {
        // 持久化文件可能来自旧版本或外部手改,这里统一规范化非法值,
        // 避免每次补全都因为损坏状态而抛异常。
        state.normalize()
        XmlSerializerUtil.copyBean(state, this)
    }

    /**
     * 把外部损坏或旧版本配置规范化进合法区间。
     * 只做"保证可用"的最小修正:NaN/Infinity、负数、超界值回落默认。
     */
    fun normalize() {
        serverUrl = serverUrl.trim()
        if (!isValidHttpUrl(serverUrl)) serverUrl = DEFAULT_SERVER_URL

        if (temperature.isNaN() || temperature.isInfinite()) {
            temperature = DEFAULT_TEMPERATURE
        } else {
            temperature = temperature.coerceIn(MIN_TEMPERATURE, MAX_TEMPERATURE)
        }

        nPredict = nPredict.coerceIn(MIN_N_PREDICT, MAX_N_PREDICT)
        debounceMs = debounceMs.coerceIn(MIN_DEBOUNCE_MS, MAX_DEBOUNCE_MS)
        prefixChars = prefixChars.coerceAtLeast(0)
        suffixChars = suffixChars.coerceAtLeast(0)
        contextChars = contextChars.coerceIn(MIN_CONTEXT_CHARS, MAX_CONTEXT_CHARS)
        maxFileChars = maxFileChars.coerceIn(MIN_MAX_FILE_CHARS, MAX_MAX_FILE_CHARS)
        disabledLanguages = disabledLanguages.trim()
        // 不能同时为零(否则 FIM 上下文为空)
        if (prefixChars == 0 && suffixChars == 0) {
            prefixChars = DEFAULT_PREFIX_CHARS
            suffixChars = DEFAULT_SUFFIX_CHARS
        }

        // 第四阶段:补全模式与最大行数规范化。
        if (completionMode != SINGLE_LINE_MODE && completionMode != MULTI_LINE_MODE) {
            completionMode = DEFAULT_COMPLETION_MODE
        }
        if (maxNewLines < MIN_MAX_NEW_LINES) {
            maxNewLines = MIN_MAX_NEW_LINES
        } else if (maxNewLines > MAX_MAX_NEW_LINES) {
            maxNewLines = MAX_MAX_NEW_LINES
        }

        // 第四阶段:跨文件上下文模式与字符数规范化。
        if (crossFileContext != NONE_CROSS_FILE_MODE &&
            crossFileContext != IMPORTS_CROSS_FILE_MODE &&
            crossFileContext != SYMBOLS_CROSS_FILE_MODE) {
            crossFileContext = NONE_CROSS_FILE_MODE
        }
        if (crossFileMaxChars < 0) {
            crossFileMaxChars = 0
        } else if (crossFileMaxChars > MAX_CROSS_FILE_MAX_CHARS) {
            crossFileMaxChars = MAX_CROSS_FILE_MAX_CHARS
        }

        // 启停脚本路径:只 trim,不做存在性校验(校验在 Configurable 用文件选择器)。
        startScriptPath = startScriptPath.trim()
        stopScriptPath = stopScriptPath.trim()

        // 第五阶段:后端选择与 API 配置规范化。
        if (backend != LLAMA_CPP_BACKEND && backend != DEEPSEEK_API_BACKEND) {
            backend = DEFAULT_BACKEND
        }
        apiBaseUrl = apiBaseUrl.trim()
        if (!isValidHttpUrl(apiBaseUrl)) apiBaseUrl = DEFAULT_API_BASE_URL
        apiModel = apiModel.trim()
        if (apiModel.isEmpty()) apiModel = DEFAULT_API_MODEL

        // Phase 1:RAG / Graph 配置规范化。
        if (ragMaxChars < 0) {
            ragMaxChars = 0
        } else if (ragMaxChars > MAX_RAG_MAX_CHARS) {
            ragMaxChars = MAX_RAG_MAX_CHARS
        }
        if (graphMaxChars < 0) {
            graphMaxChars = 0
        } else if (graphMaxChars > MAX_GRAPH_MAX_CHARS) {
            graphMaxChars = MAX_GRAPH_MAX_CHARS
        }
        embeddingModel = embeddingModel.trim()
        if (embeddingModel.isEmpty()) embeddingModel = DEFAULT_EMBEDDING_MODEL
        if (embeddingPort < MIN_EMBEDDING_PORT || embeddingPort > MAX_EMBEDDING_PORT) {
            embeddingPort = DEFAULT_EMBEDDING_PORT
        }

        // Phase 2:多候选与 Ranker 配置规范化。
        if (numCandidates < MIN_NUM_CANDIDATES) {
            numCandidates = MIN_NUM_CANDIDATES
        } else if (numCandidates > MAX_NUM_CANDIDATES) {
            numCandidates = MAX_NUM_CANDIDATES
        }
    }

    private fun isValidHttpUrl(s: String): Boolean = try {
        val uri = java.net.URI(s)
        val host = uri.host
        !host.isNullOrBlank() && (uri.scheme == "http" || uri.scheme == "https") && uri.isAbsolute
    } catch (_: Exception) {
        false
    }

    companion object {
        val instance: CompletionSettings
            get() = ApplicationManager.getApplication().getService(CompletionSettings::class.java)

        // 默认值,供 normalize 与 Configurable 回退共用。
        const val DEFAULT_SERVER_URL = "http://127.0.0.1:8080"
        const val DEFAULT_TEMPERATURE = 0.2
        const val DEFAULT_N_PREDICT = 128
        const val DEFAULT_DEBOUNCE_MS = 300
        const val DEFAULT_PREFIX_CHARS = 6000
        const val DEFAULT_SUFFIX_CHARS = 2000
        const val DEFAULT_CONTEXT_CHARS = 28000
        const val DEFAULT_MAX_FILE_CHARS = 200_000

        // 第四阶段:补全模式与最大行数。
        const val SINGLE_LINE_MODE = "SINGLE_LINE"
        const val MULTI_LINE_MODE = "MULTI_LINE"
        const val DEFAULT_COMPLETION_MODE = MULTI_LINE_MODE
        const val DEFAULT_MAX_NEW_LINES = 64
        const val MIN_MAX_NEW_LINES = 1
        const val MAX_MAX_NEW_LINES = 500

        // 第四阶段:跨文件上下文。
        const val NONE_CROSS_FILE_MODE = "NONE"
        const val IMPORTS_CROSS_FILE_MODE = "IMPORTS"
        const val SYMBOLS_CROSS_FILE_MODE = "SYMBOLS"
        const val DEFAULT_CROSS_FILE_MAX_CHARS = 2000
        const val MAX_CROSS_FILE_MAX_CHARS = 20_000

        // 第五阶段:后端选择与 API 配置。
        const val LLAMA_CPP_BACKEND = "LLAMA_CPP"
        const val DEEPSEEK_API_BACKEND = "DEEPSEEK_API"
        const val DEFAULT_BACKEND = LLAMA_CPP_BACKEND
        const val DEFAULT_API_BASE_URL = "https://api.deepseek.com"
        const val DEFAULT_API_MODEL = "deepseek-v4-flash"

        // Phase 1:RAG / Code Graph 配置。
        const val DEFAULT_RAG_MAX_CHARS = 2000
        const val MAX_RAG_MAX_CHARS = 10_000
        const val DEFAULT_GRAPH_MAX_CHARS = 1000
        const val MAX_GRAPH_MAX_CHARS = 5_000
        const val DEFAULT_EMBEDDING_MODEL = "bge-small"
        const val DEFAULT_EMBEDDING_PORT = 8089
        const val MIN_EMBEDDING_PORT = 1024
        const val MAX_EMBEDDING_PORT = 65535

        // Phase 2:多候选与 Ranker。
        const val DEFAULT_NUM_CANDIDATES = 3
        const val MIN_NUM_CANDIDATES = 2
        const val MAX_NUM_CANDIDATES = 5

        // 合法区间,供 Configurable 校验共用。
        const val MIN_TEMPERATURE = 0.0
        const val MAX_TEMPERATURE = 2.0
        const val MIN_N_PREDICT = 1
        const val MAX_N_PREDICT = 4096
        const val MIN_DEBOUNCE_MS = 0
        const val MAX_DEBOUNCE_MS = 60_000
        const val MIN_CONTEXT_CHARS = 0
        const val MAX_CONTEXT_CHARS = 1_000_000
        const val MIN_MAX_FILE_CHARS = 0
        const val MAX_MAX_FILE_CHARS = 100_000_000
    }
}
