package com.llmidea.completion.rag

import com.intellij.openapi.project.Project
import com.intellij.openapi.startup.StartupActivity
import com.llmidea.completion.config.CompletionSettings

/** Starts persistent warm-up and optional incremental indexing after project open. */
class RagAutoIndexActivity : StartupActivity.Background {
    override fun runActivity(project: Project) {
        val settings = CompletionSettings.instance
        if (!settings.ragEnabled && !settings.graphEnabled) return
        RagProjectIndexService.getInstance(project).start()
    }
}
