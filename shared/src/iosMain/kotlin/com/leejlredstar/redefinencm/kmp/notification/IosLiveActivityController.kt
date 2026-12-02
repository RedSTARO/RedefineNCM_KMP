package com.leejlredstar.redefinencm.kmp.notification

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import platform.posix.time
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * iOS lyric surface.
 *
 * On iOS, this bridges to ActivityKit Live Activities for 灵动岛 (Dynamic Island)
 * and Lock Screen lyric display via a shared data mechanism.
 *
 * The ActivityKit calls themselves are made from Swift code in the iOS app target.
 * This Kotlin object owns the lyric data and exposes a Swift-friendly observer bridge.
 *
 * How the pieces fit together:
 * - Kotlin owns the lyric data as a StateFlow and exposes [startObserving]/[stopObserving].
 * - The Swift `LiveActivityManager` (main app) observes it and drives ActivityKit:
 *   `Activity.request` / `activity.update(ContentState)` / `activity.end`.
 * - The `LyricWidget` extension renders the ContentState on the Lock Screen + Dynamic Island.
 * - Text flows via ActivityKit ContentState (no App Group needed). Album artwork inside the
 *   Live Activity would require App-Group image caching (TODO).
 *
 * Plain [LyricSurface]. ActivityKit owns whether it appears, so there is nothing for Settings to
 * switch.
 */
object IosLiveActivity : LyricSurface {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private val _liveActivityData = MutableStateFlow<LiveActivityData?>(null)
    val liveActivityData: StateFlow<LiveActivityData?> = _liveActivityData.asStateFlow()

    private var observerJob: Job? = null
    private var lastPayload: LyricPayload? = null
    private var lastLyricIsTitle = false
    private var lastSentMark: TimeMark? = null

    /**
     * Swift bridge: the Swift `LiveActivityManager` calls this once at startup. [onChange] fires
     * on the main thread with each new value (null = clear / end the Live Activity). Replaces any
     * previously registered observer.
     */
    fun startObserving(onChange: (LiveActivityData?) -> Unit) {
        observerJob?.cancel()
        observerJob = scope.launch {
            liveActivityData.collect { onChange(it) }
        }
    }

    /** Stop the Swift observer started by [startObserving]. */
    fun stopObserving() {
        observerJob?.cancel()
        observerJob = null
    }

    override fun updateLyric(
        title: String?,
        artist: String?,
        currentLyric: String?,
        nextLyric: String?,
        artworkUri: String?,
        isPlaying: Boolean,
        positionMs: Long,
        durationMs: Long,
        trackId: String?,
    ) {
        val received = lyricPayloadOf(
            title = title,
            artist = artist,
            currentLyric = currentLyric,
            nextLyric = nextLyric,
            artworkUri = artworkUri,
            isPlaying = isPlaying,
            positionMs = positionMs,
            durationMs = durationMs,
        )
        val payload = received.asSingleLineSurface() ?: return
        // The single line is the title when the track has no line now, and also when the line
        // is the title: the flag tells the widget which, so a sung title is not hidden.
        val lyricIsTitle = received.currentLyric.isEmpty()
        val last = lastPayload
        val sinceLastMs = lastSentMark?.elapsedNow()?.inWholeMilliseconds
        // The widget moves the progress bar itself: a position it already shows is not sent.
        if (
            last != null && sinceLastMs != null && lyricIsTitle == lastLyricIsTitle &&
            trackId == _liveActivityData.value?.trackId &&
            isRedundantTimedUpdate(last, payload, sinceLastMs)
        ) return
        lastPayload = payload
        lastLyricIsTitle = lyricIsTitle
        lastSentMark = TimeSource.Monotonic.markNow()

        _liveActivityData.value = LiveActivityData(
            title = payload.title,
            artist = payload.artist,
            currentLyric = payload.currentLyric,
            nextLyric = payload.nextLyric,
            artworkUri = payload.artworkUri,
            isPlaying = payload.isPlaying,
            positionMs = payload.positionMs,
            durationMs = payload.durationMs,
            lyricIsTitle = lyricIsTitle,
            timestamp = currentTimeMillis(),
            trackId = trackId,
        )
    }

    override fun clearFocus() {
        lastPayload = null
        lastSentMark = null
        _liveActivityData.value = null
    }

    override fun reset() {
        lastPayload = null
        lastSentMark = null
        _liveActivityData.value = null
    }

    @OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
    private fun currentTimeMillis(): Long = time(null) * 1000L
}

/**
 * Data class for Live Activity content.
 * Mirrored in Swift as a Codable struct for ActivityKit.
 */
actual val lyricSurface: LyricSurface = IosLiveActivity

data class LiveActivityData(
    val title: String,
    val artist: String,
    val currentLyric: String,
    val nextLyric: String,
    val artworkUri: String,
    val isPlaying: Boolean,
    val positionMs: Long,
    val durationMs: Long,
    /** [currentLyric] is the title, standing in because the track has no line at this moment. */
    val lyricIsTitle: Boolean,
    val timestamp: Long,
    val trackId: String?,
)


