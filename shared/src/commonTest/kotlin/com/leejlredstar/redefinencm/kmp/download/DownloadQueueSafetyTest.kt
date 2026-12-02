package com.leejlredstar.redefinencm.kmp.download

import com.leejlredstar.redefinencm.kmp.util.DownloadedSongSnapshot
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DownloadQueueSafetyTest {
    private val task = SongDownloadTask(1, "Synthetic", "Artist", "")

    @Test
    fun unknownVersionAndReadFailureCannotReachTheWriter() = runTest {
        val newer = PersistedDownloadQueue(version = 99, tasks = emptyList())
        for (unreadable in listOf(Result.success(newer), Result.failure(IllegalStateException("unreadable")))) {
            var writes = 0
            val persistence = DownloadQueuePersistence({ unreadable }, { writes++; Result.success(Unit) })
            val flush = async { persistence.persist { listOf(task) } }
            assertTrue(persistence.restore().isFailure)
            assertFalse(persistence.canWrite())
            assertTrue(flush.await().isFailure)
            assertEquals(0, writes)
        }
    }

    @Test
    fun emptyRowAllowsWritesThatSampleAfterThePreviousWrite() = runTest {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val writes = mutableListOf<String>()
        val persistence = DownloadQueuePersistence({ Result.success(null) }, {
            if (writes.isEmpty()) {
                entered.complete(Unit)
                release.await()
            }
            writes += it.tasks.single().title
            Result.success(Unit)
        })
        assertTrue(persistence.restore().isSuccess)
        var latest = task
        val first = async { persistence.persist { listOf(latest) } }
        entered.await()
        latest = task.copy(title = "Intermediate")
        val second = async { persistence.persist { listOf(latest) } }
        latest = task.copy(title = "Newest")
        release.complete(Unit)
        assertTrue(first.await().isSuccess)
        assertTrue(second.await().isSuccess)
        assertEquals(listOf("Synthetic", "Newest"), writes)
    }

    @Test
    fun delayedMetadataCannotMarkAJustCompletedTaskDeleted() {
        val pending = task.copy(status = DownloadTaskStatus.Downloading)
        val complete = task.copy(status = DownloadTaskStatus.Completed, fileName = "1.mp3")
        val scanned = DownloadedSongSnapshot(2, "2.mp3")
        val reconciled = reconcileDownloadTasksWithLocalLibrary(
            tasks = listOf(complete), localFiles = mapOf(scanned.id to scanned), beforeScan = mapOf(1L to pending),
        )
        assertEquals(complete, reconciled.first())
        assertEquals(2L, reconciled.last().id)
    }
}
