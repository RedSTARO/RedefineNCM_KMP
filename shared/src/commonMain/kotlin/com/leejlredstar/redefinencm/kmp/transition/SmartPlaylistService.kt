package com.leejlredstar.redefinencm.kmp.transition

import com.leejlredstar.redefinencm.kmp.player.MediaInfo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

data class SmartPlaylistProgress(val completed: Int, val total: Int)

data class SmartPlaylistPreview(
    val tracks: List<MediaInfo>,
    val order: SmartPlaylistOrder,
    /** Different media IDs with usable audio at one or both ends; duplicate slots are counted once. */
    val analyzedCount: Int,
)

/** Optional catalog evidence, never a source of cue points or proof an overlap can execute. */
fun interface PlaylistHintLookup {
    suspend fun hintsFor(tracks: List<MediaInfo>): Map<String, PlaylistMixHint>
}

/** User-initiated analysis only. Preparing a preview cannot change a playlist, queue or preference. */
class SmartPlaylistService(
    private val analyzer: TrackAnalyzer,
    private val catalog: PlaylistHintLookup = PlaylistHintLookup { emptyMap() },
    private val compute: CoroutineDispatcher = Dispatchers.Default,
) {
    suspend fun prepare(tracks: List<MediaInfo>, onProgress: (SmartPlaylistProgress) -> Unit = {}): SmartPlaylistPreview {
        val input = tracks.toList()
        val measured = mutableMapOf<String, TrackAnalysis>()
        val pending = mutableListOf<MediaInfo>()
        val candidates = input.distinctBy(MediaInfo::id).filterNot { it.duration in 1 until TransitionPlanner.MIN_TRACK_MS }
        if (input.size > 1) for (track in candidates) {
            currentCoroutineContext().ensureActive()
            val existing = analyzer.cached(track.id)
            if (existing != null) measured[track.id] = existing
            else if (pending.size < MAX_NEW_ANALYSES) pending += track
        }
        // All callbacks execute serially in the caller's context. Do not schedule one decoder
        // per song: the player may need the other analysis slot for its own impending handover.
        onProgress(SmartPlaylistProgress(0, pending.size))
        withTimeoutOrNull(AUDIO_BUDGET_MS) {
            for ((index, track) in pending.withIndex()) {
                currentCoroutineContext().ensureActive()
                withTimeoutOrNull(TRACK_TIMEOUT_MS) { analyzer.analyzeForPlaylist(track) }?.let { measured[track.id] = it }
                onProgress(SmartPlaylistProgress(index + 1, pending.size))
            }
        }
        // Keep the measured and the catalog paths separate. With working audio we don't even
        // need to send those IDs to another endpoint. Large playlists have bounded lookup cost.
        val missing = candidates.filter { measured[it.id]?.let { a -> a.head?.grid != null && a.tail?.grid != null } != true }
        val hints = if (input.size < 2 || missing.isEmpty()) emptyMap() else try {
            withTimeoutOrNull(HINT_TIMEOUT_MS) { catalog.hintsFor(missing.take(MAX_CATALOG_TRACKS)) }.orEmpty()
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { emptyMap() }
        val order = withContext(compute) { SmartPlaylistArranger.arrange(input, measured, hints) }
        return SmartPlaylistPreview(order.occurrenceIndices.map(input::get), order, measured.values.count { it.head != null || it.tail != null })
    }

    companion object {
        const val MAX_NEW_ANALYSES = 24
        internal const val MAX_CATALOG_TRACKS = 24
        private const val AUDIO_BUDGET_MS = 90_000L
        private const val TRACK_TIMEOUT_MS = 25_000L
        private const val HINT_TIMEOUT_MS = 10_000L
    }
}
