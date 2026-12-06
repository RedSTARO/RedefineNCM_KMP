package com.leejlredstar.redefinencm.kmp.util

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class DownloadedSongIndexTest {
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun perTrackObserverIgnoresUnrelatedDownloadsAndFailedScans() = runTest {
        var scans = 0
        val index = DownloadedSongIndex { scans++; DownloadScanResult.Failure("offline fixture") }
        val file = DownloadedSongSnapshot(1, "1.wav", "file:/fixture/1.wav", 100, 2L)
        val changed = file.copy(lastModifiedEpochMillis = 3L)
        val updates = mutableListOf<DownloadedSongSnapshot?>()
        backgroundScope.launch { index.observeTrack(file.id).collect { updates += it } }
        runCurrent()
        assertEquals(0, scans)
        index.upsert(file)
        runCurrent()
        index.upsert(DownloadedSongSnapshot(2, "2.wav"))
        index.refreshSnapshots()
        runCurrent()
        index.upsert(changed)
        runCurrent()
        index.remove(file.id)
        runCurrent()
        assertEquals(listOf(null, file, changed, null), updates)
        assertEquals(1, scans)
    }

    @Test
    fun anUpsertDuringTheFirstScanCannotTurnAPartialCacheIntoSuccess() = runTest {
        val enumerating = CompletableDeferred<Unit>()
        val complete = CompletableDeferred<Unit>()
        val otherwiseUnknown = DownloadedSongSnapshot(1, "1.mp3")
        val stale = DownloadedSongSnapshot(2, "2.mp3")
        val published = stale.copy(fileName = "2.flac")
        var scans = 0
        val index = DownloadedSongIndex {
            val result = if (scans++ == 0) {
                enumerating.complete(Unit)
                complete.await()
                listOf(otherwiseUnknown, stale)
            } else {
                listOf(otherwiseUnknown, published)
            }
            DownloadScanResult.Success(result)
        }
        val refresh = async { index.refreshSnapshots() }
        enumerating.await()
        index.upsert(published)
        complete.complete(Unit)
        assertEquals(listOf(otherwiseUnknown, published), assertIs<DownloadScanResult.Success>(refresh.await()).snapshots)
        assertEquals(2, scans)
    }

    @Test
    fun aFailedRescanAfterAnUncachedRemovalLeavesTheLatestPartialStateIntact() = runTest {
        val entered = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        val deleted = DownloadedSongSnapshot(1, "1.mp3")
        val preserved = DownloadedSongSnapshot(2, "2.flac")
        var scans = 0
        val index = DownloadedSongIndex {
            if (scans++ == 0) {
                entered.complete(Unit)
                resume.await()
                DownloadScanResult.Success(listOf(deleted))
            } else {
                DownloadScanResult.Failure("synthetic directory failure")
            }
        }
        val refresh = async { index.refreshSnapshots() }
        entered.await()
        index.remove(deleted.id)
        index.upsert(preserved)
        resume.complete(Unit)
        assertIs<DownloadScanResult.Failure>(refresh.await())
        assertEquals(mapOf(preserved.id to preserved), index.snapshot())
    }
}
