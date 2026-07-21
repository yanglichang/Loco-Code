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

    /** 生成温度,inline 补全建议 0 */
    var temperature: Double = 0.0

    /** 最大生成 token 数 */
    var nPredict: Int = 64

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
        contextChars = contextChars.coerceAtLeast(0)
        maxFileChars = maxFileChars.coerceAtLeast(0)
        disabledLanguages = disabledLanguages.trim()
        // 不能同时为零(否则 FIM 上下文为空)
        if (prefixChars == 0 && suffixChars == 0) {
            prefixChars = DEFAULT_PREFIX_CHARS
            suffixChars = DEFAULT_SUFFIX_CHARS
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
        const val DEFAULT_TEMPERATURE = 0.0
        const val DEFAULT_N_PREDICT = 64
        const val DEFAULT_DEBOUNCE_MS = 300
        const val DEFAULT_PREFIX_CHARS = 6000
        const val DEFAULT_SUFFIX_CHARS = 2000
        const val DEFAULT_CONTEXT_CHARS = 28000
        const val DEFAULT_MAX_FILE_CHARS = 200_000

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
