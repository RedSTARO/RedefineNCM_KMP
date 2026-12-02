package com.leejlredstar.redefinencm.kmp.notification

import com.leejlredstar.redefinencm.kmp.i18n.strings
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The desktop's lyric surface: a floating always-on-top window.
 *
 * The desktop app's main.kt creates the window with Compose Desktop; this object holds the state
 * it renders.
 *
 * The only [WindowedLyricSurface]. It is the one surface with a position and a layout of its
 * own, which is why locking and alignment are its interface rather than members every target has
 * to answer for. Its window state below is desktop-only and deliberately not on any interface.
 */
object DesktopLyricWindow : WindowedLyricSurface {
    override val settingLabel: String get() = strings.showDesktopLyricsSetting

    private val _floatingLyricData = MutableStateFlow<FloatingLyricData?>(null)
    val floatingLyricData: StateFlow<FloatingLyricData?> = _floatingLyricData.asStateFlow()

    private val _playbackProgress = MutableStateFlow(FloatingLyricProgress())
    val playbackProgress: StateFlow<FloatingLyricProgress> = _playbackProgress.asStateFlow()

    private val _isWindowVisible = MutableStateFlow(false)
    val isWindowVisible: StateFlow<Boolean> = _isWindowVisible.asStateFlow()

    private val _isEnabled = MutableStateFlow(false)
    /** Whether the user has the desktop lyric turned on, for the tray menu to reflect. */
    override val isEnabled: StateFlow<Boolean> = _isEnabled.asStateFlow()

    private val _textScale = MutableStateFlow(1f)
    /** The lyric text size relative to the default, adjusted from the window itself. */
    val textScale: StateFlow<Float> = _textScale.asStateFlow()

    private val _isWindowLocked = MutableStateFlow(false)
    /** Whether the window ignores the pointer and stays where it is. */
    override val isWindowLocked: StateFlow<Boolean> = _isWindowLocked.asStateFlow()

    private val _windowAlignment = MutableStateFlow(LyricSurfaceAlignment.DEFAULT)
    /** How the two lyric lines sit inside the window. */
    val windowAlignment: StateFlow<LyricSurfaceAlignment> = _windowAlignment.asStateFlow()
    private var currentTrackKey: String? = null
    private var dismissedTrackKey: String? = null
    private var optionalSurfaceEnabled = false
    private var latestLyricData: FloatingLyricData? = null
    private var latestProgress = FloatingLyricProgress()

    @Synchronized
    override fun setEnabled(enabled: Boolean) {
        optionalSurfaceEnabled = enabled
        _isEnabled.value = enabled
        if (enabled) {
            latestLyricData?.let { publish(it, latestProgress) }
        } else {
            clearDisplayedState()
        }
    }

    override fun setLocked(locked: Boolean) {
        _isWindowLocked.value = locked
    }

    override fun setAlignment(alignment: LyricSurfaceAlignment) {
        _windowAlignment.value = alignment
    }

    fun setTextScale(scale: Float) {
        _textScale.value = scale.coerceIn(MinTextScale, MaxTextScale)
    }

    const val MinTextScale = 0.7f
    const val MaxTextScale = 2.0f

    @Synchronized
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
        // Deliberately not asSingleLineSurface(): this window draws the title, the artist and
        // the lyric on separate lines, so substituting the title for a blank lyric line would
        // show it twice. A blank line between lyrics is what the window is supposed to show.
        val payload = lyricPayloadOf(
            title = title,
            artist = artist,
            currentLyric = currentLyric,
            nextLyric = nextLyric,
            artworkUri = artworkUri,
            isPlaying = isPlaying,
            positionMs = positionMs,
            durationMs = durationMs,
        )
        val data = FloatingLyricData(
            title = payload.title,
            artist = payload.artist,
            currentLyric = payload.currentLyric,
            nextLyric = payload.nextLyric,
            artworkUri = payload.artworkUri,
            isPlaying = payload.isPlaying,
            trackId = trackId,
        )
        latestLyricData = data
        latestProgress = FloatingLyricProgress(
            positionMs = payload.positionMs,
            durationMs = payload.durationMs,
        )
        if (!optionalSurfaceEnabled) return
        publish(data, latestProgress)
    }

    private fun publish(data: FloatingLyricData, progress: FloatingLyricProgress = latestProgress) {
        // Position advances every 100 ms on JVM. Keep that high-frequency state out of the
        // metadata payload so Compose only redraws the progress indicator instead of the whole
        // floating window (artwork, gradients, lyric transitions and controls).
        if (_floatingLyricData.value != data) _floatingLyricData.value = data
        if (_playbackProgress.value != progress) _playbackProgress.value = progress
        if (data.trackId != currentTrackKey) {
            currentTrackKey = data.trackId
            dismissedTrackKey = null
        }
        _isWindowVisible.value = data.trackId == null || dismissedTrackKey != data.trackId
    }

    @Synchronized
    override fun clearFocus() {
        latestLyricData = null
        latestProgress = FloatingLyricProgress()
        clearDisplayedState()
    }

    @Synchronized
    override fun reset() {
        latestLyricData = null
        latestProgress = FloatingLyricProgress()
        clearDisplayedState()
    }

    private fun clearDisplayedState() {
        _floatingLyricData.value = null
        _playbackProgress.value = FloatingLyricProgress()
        _isWindowVisible.value = false
        currentTrackKey = null
        dismissedTrackKey = null
    }

    @Synchronized
    fun show() {
        if (!optionalSurfaceEnabled || _floatingLyricData.value == null) return
        dismissedTrackKey = null
        _isWindowVisible.value = true
    }
    @Synchronized
    fun hide() {
        dismissedTrackKey = currentTrackKey
        _isWindowVisible.value = false
    }
    @Synchronized
    fun toggle() { if (_isWindowVisible.value) hide() else show() }
}

actual val lyricSurface: LyricSurface = DesktopLyricWindow

data class FloatingLyricData(
    val title: String,
    val artist: String,
    val currentLyric: String,
    val nextLyric: String,
    val artworkUri: String,
    val isPlaying: Boolean,
    val trackId: String? = null,
)

data class FloatingLyricProgress(
    val positionMs: Long = 0L,
    val durationMs: Long = -1L,
) {
    val fraction: Float
        get() = if (durationMs > 0L) {
            (positionMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f)
        } else {
            0f
        }
}
