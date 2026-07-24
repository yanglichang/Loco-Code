package com.llmidea.completion.config

/**
 * 设置页只暴露用户目标，底层生成参数由响应偏好统一映射。
 *
 * CUSTOM 用于承接旧版本或开发者手工参数，避免用户只是打开设置页就被覆盖。
 */
internal enum class ResponseProfile(
    val displayName: String,
    val temperature: Double?,
    val nPredict: Int?,
    val debounceMs: Int?,
    val prefixChars: Int?,
    val suffixChars: Int?,
    val contextChars: Int?,
    val maxNewLines: Int?
) {
    FAST("快速", 0.15, 64, 200, 4_000, 1_000, 16_000, 16),
    BALANCED("均衡（推荐）", 0.2, 128, 300, 6_000, 2_000, 28_000, 64),
    COMPLETE("更完整", 0.2, 256, 350, 10_000, 3_000, 48_000, 128),
    CUSTOM("自定义（保留当前参数）", null, null, null, null, null, null, null);

    fun matches(settings: CompletionSettings): Boolean =
        temperature == settings.temperature &&
            nPredict == settings.nPredict &&
            debounceMs == settings.debounceMs &&
            prefixChars == settings.prefixChars &&
            suffixChars == settings.suffixChars &&
            contextChars == settings.contextChars &&
            maxNewLines == settings.maxNewLines

    companion object {
        fun infer(settings: CompletionSettings): ResponseProfile =
            entries.firstOrNull { it != CUSTOM && it.matches(settings) } ?: CUSTOM

        fun fromDisplayName(displayName: String?): ResponseProfile =
            entries.firstOrNull { it.displayName == displayName } ?: BALANCED
    }
}

internal object SettingsUiLabels {
    const val LOCAL_BACKEND = "本地模型"
    const val DEEPSEEK_BACKEND = "DeepSeek API"
    const val SMART_STRATEGY = "智能（推荐）"
    const val FORCE_SINGLE_LINE = "强制单行"
    const val FORCE_MULTI_LINE = "强制多行"

    fun backendLabel(backend: String): String =
        if (backend == CompletionSettings.DEEPSEEK_API_BACKEND) DEEPSEEK_BACKEND else LOCAL_BACKEND

    fun backendValue(label: String?): String =
        if (label == DEEPSEEK_BACKEND) {
            CompletionSettings.DEEPSEEK_API_BACKEND
        } else {
            CompletionSettings.LLAMA_CPP_BACKEND
        }

    fun completionStrategyLabel(strategy: String): String = when (strategy) {
        CompletionSettings.SINGLE_LINE_MODE -> FORCE_SINGLE_LINE
        CompletionSettings.MULTI_LINE_MODE -> FORCE_MULTI_LINE
        else -> SMART_STRATEGY
    }

    fun completionStrategyValue(label: String?): String = when (label) {
        FORCE_SINGLE_LINE -> CompletionSettings.SINGLE_LINE_MODE
        FORCE_MULTI_LINE -> CompletionSettings.MULTI_LINE_MODE
        else -> CompletionSettings.SMART_MODE
    }
}

internal data class ProjectContextProfile(
    val ragEnabled: Boolean,
    val graphEnabled: Boolean,
    val autoIndex: Boolean,
    val autoStartEmbedding: Boolean,
    val crossFileContext: String
)

/** “项目上下文”总开关对应的安全默认组合。 */
internal fun projectContextProfile(enabled: Boolean): ProjectContextProfile =
    if (enabled) {
        ProjectContextProfile(
            ragEnabled = true,
            graphEnabled = true,
            autoIndex = true,
            autoStartEmbedding = true,
            crossFileContext = CompletionSettings.IMPORTS_CROSS_FILE_MODE
        )
    } else {
        ProjectContextProfile(
            ragEnabled = false,
            graphEnabled = false,
            autoIndex = false,
            autoStartEmbedding = false,
            crossFileContext = CompletionSettings.NONE_CROSS_FILE_MODE
        )
    }
