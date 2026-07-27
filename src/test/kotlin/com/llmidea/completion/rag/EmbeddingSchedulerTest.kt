package com.llmidea.completion.rag

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class EmbeddingSchedulerTest {

    @Test
    fun `index waits for active completion to finish`() = runBlocking {
        val scheduler = EmbeddingScheduler()
        val completionStarted = CompletableDeferred<Unit>()
        val releaseCompletion = CompletableDeferred<Unit>()
        val indexStarted = CompletableDeferred<Unit>()

        val completionJob = launch(start = CoroutineStart.UNDISPATCHED) {
            scheduler.withCompletion {
                completionStarted.complete(Unit)
                releaseCompletion.await()
            }
        }
        withTimeout(TIMEOUT_MILLIS) { completionStarted.await() }

        val indexJob = launch(start = CoroutineStart.UNDISPATCHED) {
            scheduler.runIndex {
                indexStarted.complete(Unit)
            }
        }

        assertFalse(indexStarted.isCompleted)
        releaseCompletion.complete(Unit)

        withTimeout(TIMEOUT_MILLIS) {
            indexStarted.await()
            completionJob.join()
            indexJob.join()
        }
    }

    @Test
    fun `waiting query runs before later index`() = runBlocking {
        val scheduler = EmbeddingScheduler()
        val currentIndexStarted = CompletableDeferred<Unit>()
        val releaseCurrentIndex = CompletableDeferred<Unit>()
        val queryStarted = CompletableDeferred<Unit>()
        val releaseQuery = CompletableDeferred<Unit>()
        val laterIndexStarted = CompletableDeferred<Unit>()
        val executionOrder = mutableListOf<String>()

        val currentIndexJob = launch(start = CoroutineStart.UNDISPATCHED) {
            scheduler.runIndex {
                currentIndexStarted.complete(Unit)
                releaseCurrentIndex.await()
            }
        }
        withTimeout(TIMEOUT_MILLIS) { currentIndexStarted.await() }

        val queryJob = launch(start = CoroutineStart.UNDISPATCHED) {
            scheduler.runQuery {
                executionOrder += "query"
                queryStarted.complete(Unit)
                releaseQuery.await()
            }
        }
        val laterIndexJob = launch(start = CoroutineStart.UNDISPATCHED) {
            scheduler.runIndex {
                executionOrder += "index"
                laterIndexStarted.complete(Unit)
            }
        }

        assertFalse(queryStarted.isCompleted)
        assertFalse(laterIndexStarted.isCompleted)
        releaseCurrentIndex.complete(Unit)

        withTimeout(TIMEOUT_MILLIS) { queryStarted.await() }
        assertFalse(laterIndexStarted.isCompleted)
        releaseQuery.complete(Unit)

        withTimeout(TIMEOUT_MILLIS) {
            laterIndexStarted.await()
            currentIndexJob.join()
            queryJob.join()
            laterIndexJob.join()
        }
        assertEquals(listOf("query", "index"), executionOrder)
    }

    @Test
    fun `exceptions restore gate and counters for later work`() = runBlocking {
        val scheduler = EmbeddingScheduler()
        val completionFailure = IllegalStateException("completion failed")
        val caughtCompletionFailure = withTimeout(TIMEOUT_MILLIS) {
            catchIllegalStateException {
                scheduler.withCompletion { throw completionFailure }
            }
        }
        assertEquals(completionFailure.message, caughtCompletionFailure.message)

        val queryFailure = IllegalStateException("query failed")
        val caughtQueryFailure = withTimeout(TIMEOUT_MILLIS) {
            catchIllegalStateException {
                scheduler.runQuery { throw queryFailure }
            }
        }
        assertEquals(queryFailure.message, caughtQueryFailure.message)

        val result = withTimeout(TIMEOUT_MILLIS) {
            scheduler.runIndex { "index completed" }
        }
        assertEquals("index completed", result)
    }

    private suspend fun catchIllegalStateException(block: suspend () -> Unit): IllegalStateException {
        try {
            block()
        } catch (failure: IllegalStateException) {
            return failure
        }
        throw AssertionError("Expected IllegalStateException")
    }

    private companion object {
        const val TIMEOUT_MILLIS = 1_000L
    }
}
