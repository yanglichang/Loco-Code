package com.llmidea.completion.completion

/**
 * 语言范围判断(纯函数)。
 * 解析逗号分隔的禁用语言列表,判断给定语言 ID 是否被禁用(大小写不敏感)。
 */
object LanguageGate {

    fun parseDisabledList(disabled: String): List<String> =
        disabled.split(',').map { it.trim().lowercase() }.filter { it.isNotEmpty() }

    fun isDisabled(languageId: String, disabled: String): Boolean {
        val id = languageId.lowercase()
        return parseDisabledList(disabled).any { it == id }
    }
}
