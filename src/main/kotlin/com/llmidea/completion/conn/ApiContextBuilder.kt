package com.llmidea.completion.conn

import com.llmidea.completion.completion.ContextTruncator

internal data class ApiContext(val prefix: String, val suffix: String)

internal object ApiContextBuilder {
    fun build(data: FimRequestData): ApiContext? {
        val prefix = ContextTruncator.takePrefixTail(data.prefix, data.effPrefix)
        val suffix = ContextTruncator.takeSuffixHead(data.suffix, data.effSuffix)
        if (prefix.isBlank() && suffix.isBlank()) {
            val hasMetadata = !data.metadata.isNullOrBlank()
            if (!data.allowMetadataOnly || !hasMetadata) return null
        }

        val fullPrefix = buildString(
            prefix.length + (data.metadata?.length ?: 0) +
                (data.crossFileContext?.length ?: 0) + (data.ragContext?.length ?: 0) +
                (data.graphContext?.length ?: 0) + 16
        ) {
            appendSection(data.metadata)
            appendSection(data.ragContext)
            appendSection(data.graphContext)
            appendSection(data.crossFileContext)
            append(prefix)
        }
        return ApiContext(fullPrefix, suffix.toString())
    }

    private fun StringBuilder.appendSection(section: CharSequence?) {
        if (!section.isNullOrBlank()) append(section).append('\n')
    }
}
