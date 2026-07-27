package com.llmidea.completion.rag

import com.llmidea.completion.config.CompletionSettings

object RagIndexProfile {
    private const val CHUNKER_VERSION = 2

    fun current(settings: CompletionSettings = CompletionSettings.instance): String {
        return EmbeddingStore.sha256(
            "model=${settings.embeddingModel.trim()}|normalize=2|chunker=$CHUNKER_VERSION"
        )
    }
}
