package com.llmidea.completion.rag

import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project
import com.intellij.openapi.startup.StartupActivity
import com.llmidea.completion.config.CompletionSettings
import com.llmidea.completion.conn.LlamaConnectionService
import kotlinx.coroutines.runBlocking

/** Schedules the optional full-project RAG index after a project opens. */
class RagAutoIndexActivity : StartupActivity.Background {
    override fun runActivity(project: Project) {
        val settings = CompletionSettings.instance
        if (!settings.ragEnabled || !settings.autoIndex) return

        object : Task.Backgroundable(project, "自动构建 RAG 代码索引", true) {
            override fun run(indicator: ProgressIndicator) {
                if (!LlamaConnectionService.instance.ensureEmbeddingServer()) return
                runBlocking {
                    CodeIndexer.indexProject(
                        project,
                        indicator,
                        EmbeddingClient(),
                        EmbeddingStore.getInstance(project)
                    )
                }
            }
        }.queue()
    }
}
