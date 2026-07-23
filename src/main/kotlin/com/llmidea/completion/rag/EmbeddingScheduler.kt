package com.llmidea.completion.rag

import com.intellij.openapi.application.ApplicationManager
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import java.util.concurrent.atomic.AtomicInteger

/** Serializes embedding work and gives local code completion the highest priority. */
class EmbeddingScheduler {

    private val embeddingGate = Mutex()
    private val activeCompletions = AtomicInteger(0)
    private val waitingQueries = AtomicInteger(0)

    suspend fun <T> withCompletion(block: suspend () -> T): T {
        activeCompletions.incrementAndGet()
        try {
            return block()
        } finally {
            activeCompletions.decrementAndGet()
        }
    }

    suspend fun <T> runQuery(block: suspend () -> T): T {
        waitingQueries.incrementAndGet()
        try {
            acquireWhen { activeCompletions.get() == 0 }
            try {
                return block()
            } finally {
                embeddingGate.unlock()
            }
        } finally {
            waitingQueries.decrementAndGet()
        }
    }

    suspend fun <T> runIndex(block: suspend () -> T): T {
        acquireWhen {
            activeCompletions.get() == 0 && waitingQueries.get() == 0
        }
        try {
            return block()
        } finally {
            embeddingGate.unlock()
        }
    }

    private suspend fun acquireWhen(canRun: () -> Boolean) {
        while (true) {
            while (!canRun()) delay(RETRY_DELAY_MILLIS)
            embeddingGate.lock()
            if (canRun()) return
            embeddingGate.unlock()
        }
    }

    companion object {
        private const val RETRY_DELAY_MILLIS = 20L

        val instance: EmbeddingScheduler
            get() = ApplicationManager.getApplication().getService(EmbeddingScheduler::class.java)
    }
}
