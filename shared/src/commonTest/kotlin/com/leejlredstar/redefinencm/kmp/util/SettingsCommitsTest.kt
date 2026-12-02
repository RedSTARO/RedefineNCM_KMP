package com.leejlredstar.redefinencm.kmp.util

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

@OptIn(ExperimentalCoroutinesApi::class)
class SettingsCommitsTest {
    @Test
    fun failedWriteFinishesAfterLeavingAndDoesNotOvertakeAQueuedNewEdit() = runTest {
        val enteredBarrier = CompletableDeferred<Unit>()
        val finishBarrier = CompletableDeferred<Unit>()
        val commits = SettingsCommits(backgroundScope)
        var durable = "saved"
        var visible = durable
        var staged = durable
        val oldPage = launch {
            commits.submit {
                staged = "will fail"
                enteredBarrier.complete(Unit)
                finishBarrier.await()
                staged = durable
                visible = durable
            }
            kotlinx.coroutines.awaitCancellation()
        }
        enteredBarrier.await()
        oldPage.cancelAndJoin()
        val nextEdit = commits.submit {
            assertEquals("saved", visible)
            assertEquals("saved", staged)
            staged = "new"
            durable = staged
            visible = durable
        }
        runCurrent()
        assertFalse(nextEdit.isCompleted)
        finishBarrier.complete(Unit)
        nextEdit.join()
        assertEquals("new", durable)
        assertEquals("new", visible)
    }
}
