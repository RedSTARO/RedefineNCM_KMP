package com.leejlredstar.redefinencm.kmp.transition

import com.leejlredstar.redefinencm.kmp.data.provider.toProviderItemIdOrNull
import com.leejlredstar.redefinencm.kmp.player.PlatformPlayer
import com.leejlredstar.redefinencm.kmp.util.DownloadedSongSnapshot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.runningReduce
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/** Best-effort BPM for the visible playback backdrop. Does not arm transitions or resolve streams. */
internal class PlaybackTempoSource(
    private val analyzer: TrackAnalyzer,
    private val localAudio: AnalysisLocalAudio?,
    private val localDecoder: LocalTrackIntroDecoder?,
    private val catalogBpm: suspend (Long) -> Double?,
    private val compute: CoroutineDispatcher = Dispatchers.Default,
    private val downloadedTrack: (Long) -> Flow<DownloadedSongSnapshot?> = { flowOf(null) },
    private val clock: TimeSource = TimeSource.Monotonic,
) {
    private sealed interface CacheKey {
        data class Catalog(val id: Long) : CacheKey
        data class Local(val id: Long, val uri: String, val file: DownloadedSongSnapshot?) : CacheKey
    }

    private data class Entry(val bpm: Double?, val checkedAt: TimeMark) {
        fun isFresh() = checkedAt.elapsedNow() < (if (bpm == null) 30.seconds else 30.minutes)
    }

    private val cacheLock = Mutex()
    private val fallbacks = LinkedHashMap<CacheKey, Entry>()

    @OptIn(ExperimentalCoroutinesApi::class)
    fun observeSelectionBpm(player: PlatformPlayer, mediaId: String, occurrence: Long): Flow<Double?> {
        fun stillPlaying() = player.currentMedia.value?.id == mediaId &&
            player.playbackOccurrence.value == occurrence && player.isPlaying.value
        return combine(player.currentMedia, player.playbackOccurrence, player.isPlaying) { _, _, _ ->
            stillPlaying()
        }.distinctUntilChanged().flatMapLatest { active ->
            if (active && stillPlaying()) observeBpm(mediaId, player.position, ::stillPlaying) else flowOf(null)
        }.buffer(0).map { it.takeIf { stillPlaying() } }.distinctUntilChanged()
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    fun observeBpm(mediaId: String, position: Flow<Long>, isCurrent: () -> Boolean = { true }): Flow<Double?> =
        analyzer.observeCached(mediaId)
            .map { it?.measuredTempo() }
            // If a playlist preview evicts the current track, keep the evidence until leaving it.
            .runningReduce { previous, latest -> latest ?: previous }
            .distinctUntilChanged()
            .flatMapLatest { measured ->
                if (measured != null) position.map(measured::at) else observeFallbackBpm(mediaId, isCurrent)
            }
            .buffer(0)
            .distinctUntilChanged()

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun observeFallbackBpm(mediaId: String, isCurrent: () -> Boolean): Flow<Double?> = flow {
        val id = mediaId.toProviderItemIdOrNull()?.neteaseIdOrNull?.takeIf { it > 0L }
        if (id == null) {
            emit(null)
        } else if (localDecoder == null) {
            emit(lookupCatalog(id, isCurrent))
        } else {
            var initial = true
            emitAll(downloadedTrack(id).distinctUntilChanged().transformLatest { file ->
                val mayProbe = initial
                initial = false
                // Don't reuse an earlier local result on removal, even if a later file has
                // the same URI and metadata. Leave the independent catalog hint cached.
                if (!mayProbe) {
                    cacheLock.withLock { fallbacks.keys.removeAll { it is CacheKey.Local && it.id == id } }
                    emit(null)
                }
                val bpm = if (file != null || mayProbe) lookupLocal(id, file, isCurrent) else null
                emit(bpm ?: lookupCatalog(id, isCurrent))
            }.buffer(0))
        }
    }

    private suspend fun lookupCatalog(id: Long, isCurrent: () -> Boolean): Double? =
        cachedBpm(CacheKey.Catalog(id), isCurrent) {
            optionalLookup(3_000L) { withContext(compute) { catalogBpm(id) } }
        }

    private suspend fun lookupLocal(id: Long, file: DownloadedSongSnapshot?, isCurrent: () -> Boolean): Double? {
        val decoder = localDecoder?.takeIf { isCurrent() } ?: return null
        // Prefer the published download; the platform's targeted resolver can find one before
        // the in-memory download index finishes its scan. No online audio URL is accepted here.
        val uri = (file?.uri ?: optionalLookup(2_000L) { withContext(compute) { localAudio?.uri(id) } })
            ?.takeIf { it.startsWith("file:") || it.startsWith("content:") } ?: return null
        return cachedBpm(CacheKey.Local(id, uri, file), isCurrent) {
            optionalLookup(6_000L) {
                val intro = decoder.decodeLocalIntro(uri, 24_000L) ?: return@optionalLookup null
                withContext(compute) {
                    val context = currentCoroutineContext()
                    estimateLocalIntroBpm(intro) { context.ensureActive() }
                }
            }
        }
    }

    private suspend fun cachedBpm(key: CacheKey, isCurrent: () -> Boolean, lookup: suspend () -> Double?): Double? {
        cacheLock.withLock {
            if (!isCurrent()) return null
            val cached = fallbacks.remove(key)
            if (cached != null && cached.isFresh()) {
                fallbacks[key] = cached
                return cached.bpm
            }
        }
        // No slow decode or request holds the shared lock while another song is selected.
        val bpm = lookup().validBpm()
        return cacheLock.withLock {
            currentCoroutineContext().ensureActive()
            if (!isCurrent()) return@withLock null
            val other = fallbacks.remove(key)
            val entry = if (other != null && other.isFresh() && (other.bpm != null || bpm == null)) other
            else Entry(bpm, clock.markNow())
            fallbacks[key] = entry
            if (fallbacks.size > 64) fallbacks.remove(fallbacks.keys.first())
            entry.bpm
        }
    }
}

internal fun estimateLocalIntroBpm(intro: AnalysisWindow, checkCancelled: () -> Unit = {}): Double? {
    val energy = EnergyProfile.measure(intro.samples, BeatModelFeatures.SAMPLE_RATE_HZ, 0L)
    val first = energy.firstAudibleMs() ?: return null
    val last = energy.lastAudibleEndMs() ?: return null
    val mel = SpectralAnalyzer().analyze(intro.samples, checkCancelled).mel
    return estimateOnsetTempoBpm(mel, first, last)
}

private suspend fun <T> optionalLookup(timeoutMs: Long, lookup: suspend () -> T?): T? = try {
    withTimeoutOrNull(timeoutMs) { lookup() }
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (_: Exception) {
    null
}

private fun Double?.validBpm(): Double? = this?.takeIf { it in 45.0..250.0 }

internal data class MeasuredTrackTempo(val openingBpm: Double, val endingBpm: Double, val endingFromMs: Long) {
    fun at(positionMs: Long): Double = if (positionMs >= endingFromMs) endingBpm else openingBpm
}

internal fun TrackAnalysis.measuredTempo(): MeasuredTrackTempo? {
    fun SectionAnalysis?.bpm() = this?.grid?.takeIf { it.confidence >= 0.5 }?.bpm.validBpm()
    val ending = tail.bpm()
    val opening = head.bpm() ?: ending ?: return null
    val endingFrom = if (ending != null && ending != opening && tail != null) {
        // A short file may share the same decoded window for both ends. Its ending grid was
        // fitted to the last audible part of that window, not to the start of the file.
        val audibleEnd = tail.energy.lastAudibleEndMs() ?: tail.endMs
        maxOf(tail.startMs, durationMs / 2, audibleEnd - GRID_FOCUS_MS)
    } else Long.MAX_VALUE
    return MeasuredTrackTempo(opening, ending ?: opening, endingFrom)
}
