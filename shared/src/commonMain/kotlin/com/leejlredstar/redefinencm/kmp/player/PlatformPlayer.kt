package com.leejlredstar.redefinencm.kmp.player

import com.leejlredstar.redefinencm.kmp.transition.TransitionCapability
import com.leejlredstar.redefinencm.kmp.transition.TransitionPlan
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlin.math.roundToLong

/**
 * Cross-platform music player abstraction.
 * Each platform provides an actual implementation.
 */
interface PlatformPlayer {

    /** Current player state. */
    val state: StateFlow<PlayerState>

    /** Current playback position in milliseconds. */
    val position: StateFlow<Long>

    /** Whether audio is currently playing. */
    val isPlaying: StateFlow<Boolean>

    /** Total song duration in milliseconds (-1 if unknown). */
    val duration: StateFlow<Long>

    /** Current media item metadata. */
    val currentMedia: StateFlow<MediaInfo?>

    /**
     * Monotonically increasing playback-selection occurrence.
     *
     * This changes whenever a playback item is selected, including selecting the same song
     * again after [PlayerState.ENDED] and moving between adjacent equal songs. Plain
     * pause/resume, seek, shuffle and queue-append operations do not change it.
     */
    val playbackOccurrence: StateFlow<Long>

    /** Counts explicit position jumps, including system media controls. A jump does not select
     * a new song; reporting uses the count to exclude seek distance. */
    val positionDiscontinuity: StateFlow<Long>

    /** The current play queue. */
    val queue: StateFlow<List<MediaInfo>>

    /** Index of the current item in the queue. */
    val currentIndex: StateFlow<Int>

    /** Whether shuffle mode is enabled. */
    val shuffleEnabled: StateFlow<Boolean>

    /**
     * Queue, visible index, current media and shuffle flag from one player timeline snapshot.
     * [PlayerQueueSnapshot.items] is in actual play order, including when shuffle is enabled.
     */
    val queueSnapshot: StateFlow<PlayerQueueSnapshot>

    /** Output volume in the inclusive range 0f..1f. */
    val volume: StateFlow<Float>

    // ── Playback control ──

    fun play()
    fun pause()
    fun togglePlayPause()
    fun seekTo(positionMs: Long)
    fun seekToPrevious()
    fun seekToNext()

    // ── Queue management ──

    fun setQueue(items: List<MediaInfo>, startIndex: Int = 0)
    fun addToQueue(item: MediaInfo)
    fun clearQueue()
    fun skipToIndex(index: Int)

    /**
     * Removes the track at [position] in play order: the position the queue sheet shows and
     * [skipToIndex] takes, which under shuffle is not an index into the original list.
     * Removing the current track moves to the next one, playing if playback was running.
     */
    fun removeFromQueue(position: Int)

    /** Moves the track at play-order [from] to [to]. Ignored under shuffle; see [PlayQueue]. */
    fun moveInQueue(from: Int, to: Int)

    /**
     * 恢复上次的播放状态：装载队列并 seek 到上次位置，但**不**自动开始播放
     * （与原版 restorePlayerStatus 行为一致）。所有平台都必须直接恢复暂停状态。
     * [startIndex] indexes the original [items]; [playOrder] is the saved permutation of them.
     */
    fun restoreQueue(
        items: List<MediaInfo>,
        startIndex: Int,
        positionMs: Long,
        shuffle: Boolean = false,
        playOrder: List<Int>? = null,
    )

    // ── Shuffle ──

    fun setShuffleEnabled(enabled: Boolean)

    // ── Volume ──

    fun setVolume(volume: Float)

    // ── Song transitions ──

    /** What [armTransition] can do on this backend; [TransitionCapability.NONE] ignores it. */
    val transitionCapability: TransitionCapability get() = TransitionCapability.NONE

    /**
     * Arms [plan]: when the current track reaches [TransitionPlan.startMs] in continuous
     * playback, the next track starts under it, becomes the current track after
     * [TransitionPlan.swapAfterMs], and the old one fades out and stops.
     *
     * Replaces any plan armed before. A backend ignores a plan whose outgoing and incoming ids
     * are not its current and next track, and a blend already under way is not replaced. Until
     * the swap the incoming track is invisible: it publishes no state, no queue, no position,
     * no playback occurrence and no stream failure. Any transport or queue action during the
     * blend ends it: the outgoing track is faded out quickly and the action applies as usual.
     */
    fun armTransition(plan: TransitionPlan) {}

    /** Drops an armed plan that has not started yet. */
    fun disarmTransition() {}

    /**
     * The transition under way while its two tracks sound together, from the moment the incoming
     * track becomes audible until the outgoing one has faded out or the blend was abandoned; null
     * otherwise. For screens that show the hand-over; it changes nothing about playback.
     */
    val transitionBlend: StateFlow<TransitionBlend?> get() = NoTransitionBlend

    // ── Lifecycle ──

    fun release()
}

enum class PlayerState {
    IDLE,
    BUFFERING,
    READY,
    PLAYING,
    PAUSED,
    ENDED,
    ERROR,
}

data class MediaInfo(
    val id: String,
    val title: String,
    val artist: String,
    val albumTitle: String = "",
    val artworkUri: String = "",
    val placeholderUri: String = "",   // redefinencm://playbackPlaceHolder?id=xxx
    val duration: Long = 0,
    val sourceId: String = "",
)

internal const val PLAYBACK_PLACEHOLDER_SCHEME = "redefinencm"
internal const val PLAYBACK_PLACEHOLDER_HOST = "playbackPlaceHolder"
internal const val PLAYBACK_PLACEHOLDER_ID_PARAM = "id"

internal fun playbackPlaceholderUri(mediaId: String): String =
    "$PLAYBACK_PLACEHOLDER_SCHEME://$PLAYBACK_PLACEHOLDER_HOST?$PLAYBACK_PLACEHOLDER_ID_PARAM=$mediaId"

internal data class QueueOccurrence(val number: Long, val playIndex: Int, val media: MediaInfo) {
    fun matches(snapshot: PlayerQueueSnapshot, occurrence: Long): Boolean =
        !snapshot.shuffleEnabled && occurrence == number && snapshot.currentIndex == playIndex &&
            snapshot.items.getOrNull(playIndex) == media
}

internal fun PlatformPlayer.currentQueueOccurrence(): QueueOccurrence? {
    val number = playbackOccurrence.value
    val snapshot = queueSnapshot.value
    val item = snapshot.items.getOrNull(snapshot.currentIndex) ?: return null
    return QueueOccurrence(number, snapshot.currentIndex, item).takeIf {
        it.matches(snapshot, playbackOccurrence.value)
    }
}

data class PlayerQueueSnapshot(
    val items: List<MediaInfo> = emptyList(),
    val currentIndex: Int = -1,
    val currentMedia: MediaInfo? = null,
    val shuffleEnabled: Boolean = false,
    /** Original order and its permutation come from the same snapshot as the visible queue. */
    val originalItems: List<MediaInfo> = items,
    val playOrder: List<Int> = items.indices.toList(),
)

/**
 * Called when a placeholder URI needs to be resolved to a real stream URL.
 */
fun interface StreamUrlResolver {
    suspend fun resolve(mediaId: String): String?
}

internal const val DEFAULT_PLAYER_VOLUME_PERCENT: Long = 100L

internal fun normalizePlayerVolume(volume: Float): Float =
    when {
        volume.isNaN() -> 1f
        volume < 0f -> 0f
        volume > 1f -> 1f
        else -> volume
    }

internal fun playerVolumeFromPercent(percent: Long): Float =
    percent.coerceIn(0L, 100L).toFloat() / 100f

internal fun playerVolumeToPercent(volume: Float): Long =
    (normalizePlayerVolume(volume) * 100f).roundToLong().coerceIn(0L, 100L)

internal fun MutableStateFlow<Long>.advancePlaybackOccurrence() {
    check(value != Long.MAX_VALUE) { "Playback occurrence exhausted" }
    value += 1L
}

/**
 * A song transition while both tracks sound: the two tracks, the [plan] they follow, and
 * [elapsedMs] of it heard so far, from 0 when the incoming track becomes audible to the plan's
 * overlap when the outgoing one has faded out. The swap, where the incoming track becomes the
 * current one, is at the plan's swap point, the middle for every plan made today.
 *
 * The plan says what kind of blend the listener hears, beat matched or a plain crossfade, and for
 * a beat-matched one where the shared beats fall: the incoming track is then at
 * `plan.incomingEntryMs + elapsedMs` of its own media time.
 */
data class TransitionBlend(
    val outgoing: MediaInfo,
    val incoming: MediaInfo,
    val plan: TransitionPlan,
    val elapsedMs: Long,
) {
    /** How far the blend has gone, 0 to 1. */
    val progress: Float get() = (elapsedMs.toFloat() / plan.overlapMs).coerceIn(0f, 1f)
}

private val NoTransitionBlend: StateFlow<TransitionBlend?> = MutableStateFlow(null)
