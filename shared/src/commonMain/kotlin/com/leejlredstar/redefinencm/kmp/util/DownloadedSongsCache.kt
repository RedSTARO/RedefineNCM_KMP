package com.leejlredstar.redefinencm.kmp.util

import com.leejlredstar.redefinencm.kmp.i18n.strings
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** O(1) process-local UI reads; only explicit sync points perform filesystem I/O. */
object DownloadedSongsCache {
    private val cache = DownloadedSongIndex(::scanDownloadedSongs)
    val version: StateFlow<Int> = cache.version
    fun isDownloaded(songId: Long): Boolean = songId in cache.snapshot()
    fun snapshot(): Map<Long, DownloadedSongSnapshot> = cache.snapshot()
    internal fun observeTrack(songId: Long): Flow<DownloadedSongSnapshot?> = cache.observeTrack(songId)
    suspend fun ensureInitialized(): DownloadScanResult = cache.ensureInitialized()
    suspend fun refreshSnapshots(): DownloadScanResult = cache.refreshSnapshots()
    fun upsert(snapshot: DownloadedSongSnapshot) = cache.upsert(snapshot)
    fun remove(songId: Long) = cache.remove(songId)
}

internal class DownloadedSongIndex(private val scan: suspend () -> DownloadScanResult) {
    private data class CacheState(
        val snapshots: Map<Long, DownloadedSongSnapshot> = emptyMap(),
        val revision: Long = 0L,
        val hasSuccessfulScan: Boolean = false,
    )

    private val state = MutableStateFlow(CacheState())
    private val scanMutex = Mutex()
    private val mutableVersion = MutableStateFlow(0)
    val version: StateFlow<Int> = mutableVersion

    fun snapshot(): Map<Long, DownloadedSongSnapshot> = state.value.snapshots

    fun observeTrack(songId: Long): Flow<DownloadedSongSnapshot?> =
        state.map { it.snapshots[songId] }.distinctUntilChanged()

    /** An upsert alone is not proof that the whole library was ever read. */
    suspend fun ensureInitialized(): DownloadScanResult {
        val current = state.value
        if (current.hasSuccessfulScan) return current.asSuccess()
        return scanMutex.withLock {
            val latest = state.value
            if (latest.hasSuccessfulScan) latest.asSuccess() else scanLocked()
        }
    }

    suspend fun refreshSnapshots(): DownloadScanResult = scanMutex.withLock { scanLocked() }

    private suspend fun scanLocked(): DownloadScanResult {
        repeat(3) {
            val start = state.value
            when (val result = scan()) {
                is DownloadScanResult.Failure -> return result
                is DownloadScanResult.Success -> {
                    val scanned = linkedMapOf<Long, DownloadedSongSnapshot>()
                    result.snapshots.forEach { if (it.id !in scanned) scanned[it.id] = it }
                    val next = start.copy(
                        snapshots = scanned,
                        revision = start.revision + 1,
                        hasSuccessfulScan = true,
                    )
                    // Do not substitute the partial in-process state for an invalidated scan:
                    // downstream callers use Success as evidence that a missing file was deleted.
                    if (state.compareAndSet(start, next)) {
                        if (start.snapshots != scanned) bumpVersion()
                        return next.asSuccess()
                    }
                }
            }
        }
        return DownloadScanResult.Failure(strings.localFileStatusUnknown)
    }

    fun upsert(snapshot: DownloadedSongSnapshot) = mutate { it + (snapshot.id to snapshot) }

    fun remove(songId: Long) = mutate { it - songId }

    private fun mutate(change: (Map<Long, DownloadedSongSnapshot>) -> Map<Long, DownloadedSongSnapshot>) {
        while (true) {
            val current = state.value
            val updated = change(current.snapshots)
            // Even removing an uncached ID invalidates an in-flight scan that might return it.
            if (state.compareAndSet(current, current.copy(snapshots = updated, revision = current.revision + 1))) {
                if (current.snapshots != updated) bumpVersion()
                return
            }
        }
    }

    private fun CacheState.asSuccess() = DownloadScanResult.Success(snapshots.values.toList())
    private fun bumpVersion() = mutableVersion.update { it + 1 }
}
