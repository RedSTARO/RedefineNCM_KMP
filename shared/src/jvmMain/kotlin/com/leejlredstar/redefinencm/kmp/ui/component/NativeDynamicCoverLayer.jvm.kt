/*
 * Copyright (c) 2026 AMLL contributors and RedefineNCM KMP contributors.
 *
 * Native Compose translation/adaptation of Apple Music-like Lyrics and the former
 * RedefineNCM AMLL host.
 *
 * Modified for RedefineNCM KMP on 2026-07-27.
 * SPDX-License-Identifier: AGPL-3.0-only
 */
package com.leejlredstar.redefinencm.kmp.ui.component

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.layout.ContentScale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.bytedeco.javacv.FFmpegFrameGrabber
import org.bytedeco.javacv.Java2DFrameConverter
import java.awt.Frame
import java.awt.Window
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import kotlin.math.max
import kotlin.math.min

@Composable
internal actual fun NativeDynamicCoverLayer(
    url: String,
    modifier: Modifier,
    play: Boolean,
    showBadge: Boolean,
    reducedMotion: Boolean,
    onVisibilityChanged: (Boolean) -> Unit,
) {
    val videoUrl = url.trim()
    if (videoUrl.isEmpty()) return

    val visualSpec = remember(showBadge) {
        nativeDynamicCoverVisualSpec(
            showBadge = showBadge,
            androidPresentation = false,
        )
    }
    val lifecycleActive by DesktopDynamicCoverWindowLifecycle.lifecycleActive.collectAsState()
    val decoderShouldPlay = nativeDynamicCoverShouldPlay(
        requestedPlay = play,
        lifecycleActive = lifecycleActive,
    )
    val decoder = remember(videoUrl) {
        JvmDynamicCoverDecoder(
            url = videoUrl,
            initiallyPlaying = decoderShouldPlay,
        )
    }
    val frame by decoder.frames.collectAsState()

    LaunchedEffect(decoder, decoderShouldPlay) {
        decoder.setPlaying(decoderShouldPlay)
    }
    DisposableEffect(decoder) {
        onDispose {
            decoder.release()
        }
    }

    NativeDynamicCoverScaffold(
        modifier = modifier,
        visualSpec = visualSpec,
        hasPresentedFrame = frame != null,
        play = play,
        showBadge = showBadge,
        reducedMotion = reducedMotion,
        onVisibilityChanged = onVisibilityChanged,
    ) { videoAlpha ->
        frame?.let { bitmap ->
            Image(
                bitmap = bitmap,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                colorFilter = ColorFilter.colorMatrix(
                    ColorMatrix().apply {
                        setToSaturation(visualSpec.saturation)
                    },
                ),
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer {
                        alpha = videoAlpha
                    },
            )
        }
    }
}

/**
 * FFmpeg runs off the Compose thread and publishes immutable Skia-backed frame copies.
 * A single decoder stays alive while [setPlaying] is false: no frame is cleared or
 * advanced, which preserves the exact last picture, as HTMLVideoElement.pause() does.
 */
private class JvmDynamicCoverDecoder(
    private val url: String,
    initiallyPlaying: Boolean,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _frames = MutableStateFlow<androidx.compose.ui.graphics.ImageBitmap?>(null)
    val frames = _frames.asStateFlow()

    // A flow rather than a polled flag: paused, or with the window hidden, the decoder waited on
    // a 16 ms timer for as long as the app ran, keeping the CPU out of idle.
    private val playingState = MutableStateFlow(initiallyPlaying)
    private val playing: Boolean get() = playingState.value

    @Volatile
    private var released = false

    private val decodeJob: Job = scope.launch {
        decodeOnce()
    }

    fun setPlaying(value: Boolean) {
        if (!released) playingState.value = value
    }

    fun release() {
        if (released) return
        released = true
        playingState.value = false
        decodeJob.cancel()
        scope.cancel()
    }

    private suspend fun decodeOnce() {
        val grabber = FFmpegFrameGrabber(url).apply {
            // Bound source replacement if the CDN stalls, but do not reconnect:
            // player.html's video.onerror clears this source for the rest of its
            // lifecycle and falls back to the static artwork.
            setOption("rw_timeout", NETWORK_TIMEOUT_MICROS.toString())
        }
        val converter = Java2DFrameConverter()
        try {
            grabber.start()
            decodeLoop(grabber, converter)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            _frames.value = null
        } finally {
            runCatching { grabber.stop() }
            runCatching { grabber.release() }
            converter.close()
        }
    }

    private suspend fun decodeLoop(
        grabber: FFmpegFrameGrabber,
        converter: Java2DFrameConverter,
    ) {
        var previousTimestampMicros = -1L
        val loopGuard = DynamicCoverLoopGuard()
        while (currentCoroutineContext().isActive && !released) {
            awaitPlayback()

            val nativeFrame = grabber.grabImage()
            if (nativeFrame == null) {
                // Dynamic covers are finite MP4s with loop=true in player.html.
                // Seeking the same native decoder retains buffers and avoids a
                // black surface between the last and first frame.
                if (!loopGuard.mayRewind()) {
                    _frames.value = null
                    return
                }
                val rewound = runCatching {
                    grabber.setTimestamp(0L)
                    true
                }.getOrDefault(false)
                if (!rewound) {
                    _frames.value = null
                    return
                }
                // Pace the loop boundary, including single-frame covers with no timestamp delta.
                delayWhilePlaying((MICROS_PER_SECOND / grabber.frameRate.takeIf { it > 0.0 }
                    .orDefault(DEFAULT_FRAME_RATE)).toLong().coerceIn(MIN_FRAME_DELAY_MICROS, MAX_FRAME_DELAY_MICROS))
                previousTimestampMicros = -1L
                continue
            }

            val currentTimestampMicros = grabber.timestamp
            if (previousTimestampMicros >= 0L) {
                val fallbackFrameMicros =
                    (MICROS_PER_SECOND / grabber.frameRate.takeIf { it > 0.0 }
                        .orDefault(DEFAULT_FRAME_RATE)).toLong()
                val frameDeltaMicros =
                    (currentTimestampMicros - previousTimestampMicros)
                        .takeIf { it > 0L }
                        ?: fallbackFrameMicros
                delayWhilePlaying(
                    frameDeltaMicros.coerceIn(
                        MIN_FRAME_DELAY_MICROS,
                        MAX_FRAME_DELAY_MICROS,
                    ),
                )
            }
            awaitPlayback()

            val bufferedImage = converter.convert(nativeFrame)
            if (bufferedImage == null) {
                if (!loopGuard.maySkip()) {
                    _frames.value = null
                    return
                }
                continue
            }
            loopGuard.framePresented()
            // toComposeImageBitmap copies BufferedImage pixels, so FFmpeg may safely
            // reuse its native Frame storage on the next grabImage() call.
            _frames.value = bufferedImage.toComposeImageBitmap()
            previousTimestampMicros = currentTimestampMicros
        }
    }

    /** Suspends until playback resumes; [release] cancels the decode job, which ends the wait. */
    private suspend fun awaitPlayback() {
        if (released || playing) return
        playingState.first { it }
    }

    /**
     * Count only time spent in the playing state. If the wiki opens halfway
     * through a frame interval, the remaining interval resumes after close.
     */
    private suspend fun delayWhilePlaying(durationMicros: Long) {
        var remainingNanos = durationMicros * NANOS_PER_MICRO
        var lastTick = System.nanoTime()
        while (
            currentCoroutineContext().isActive &&
            !released &&
            remainingNanos > 0L
        ) {
            if (!playing) {
                awaitPlayback()
                lastTick = System.nanoTime()
                continue
            }
            val sliceMillis = max(
                1L,
                min(
                    FRAME_DELAY_SLICE_MILLIS,
                    remainingNanos / NANOS_PER_MILLI,
                ),
            )
            delay(sliceMillis)
            val now = System.nanoTime()
            if (playing) {
                remainingNanos -= (now - lastTick).coerceAtLeast(0L)
            }
            lastTick = now
        }
    }

    private companion object {
        const val NETWORK_TIMEOUT_MICROS = 5_000_000L
        const val FRAME_DELAY_SLICE_MILLIS = 16L
        const val MICROS_PER_SECOND = 1_000_000.0
        const val NANOS_PER_MICRO = 1_000L
        const val NANOS_PER_MILLI = 1_000_000L
        const val DEFAULT_FRAME_RATE = 30.0
        const val MIN_FRAME_DELAY_MICROS = 1_000L
        const val MAX_FRAME_DELAY_MICROS = 250_000L
    }
}

/** A successful rewind must actually produce another drawable frame before we rewind again. */
internal class DynamicCoverLoopGuard {
    private var presentedSinceRewind = false
    private var skippedFrames = 0

    fun mayRewind(): Boolean = presentedSinceRewind.also { presentedSinceRewind = false }

    fun maySkip(): Boolean = ++skippedFrames < 8

    fun framePresented() {
        presentedSinceRewind = true
        skippedFrames = 0
    }
}

private fun Double?.orDefault(defaultValue: Double): Double = this ?: defaultValue

/**
 * The desktop launcher owns the public Compose [androidx.compose.ui.window.WindowScope.window]
 * reference. Binding it here avoids relying on Compose Desktop's internal LocalWindow while
 * still letting the shared JVM leaf suspend native decoding when that exact window is hidden
 * or iconified.
 */
object DesktopDynamicCoverWindowLifecycle {
    private val _lifecycleActive = MutableStateFlow(false)
    internal val lifecycleActive = _lifecycleActive.asStateFlow()
    private var binding: WindowLifecycleBinding? = null

    @Synchronized
    fun bind(window: Window): AutoCloseable {
        binding?.dispose()
        val nextBinding = WindowLifecycleBinding(
            window = window,
            onLifecycleChanged = { active -> _lifecycleActive.value = active },
        )
        binding = nextBinding
        nextBinding.install()
        return AutoCloseable {
            synchronized(this) {
                if (binding === nextBinding) {
                    nextBinding.dispose()
                    binding = null
                    _lifecycleActive.value = false
                }
            }
        }
    }
}

private class WindowLifecycleBinding(
    private val window: Window,
    private val onLifecycleChanged: (Boolean) -> Unit,
) {
    private val windowListener = object : WindowAdapter() {
        override fun windowOpened(event: WindowEvent) = publishCurrentState()

        override fun windowIconified(event: WindowEvent) {
            onLifecycleChanged(false)
        }

        override fun windowDeiconified(event: WindowEvent) = publishCurrentState()

        override fun windowStateChanged(event: WindowEvent) = publishCurrentState()

        override fun windowClosing(event: WindowEvent) {
            onLifecycleChanged(false)
        }

        override fun windowClosed(event: WindowEvent) {
            onLifecycleChanged(false)
        }
    }
    private val componentListener = object : ComponentAdapter() {
        override fun componentShown(event: ComponentEvent) = publishCurrentState()

        override fun componentHidden(event: ComponentEvent) {
            onLifecycleChanged(false)
        }
    }

    fun install() {
        window.addWindowListener(windowListener)
        window.addWindowStateListener(windowListener)
        window.addComponentListener(componentListener)
        publishCurrentState()
    }

    fun dispose() {
        window.removeComponentListener(componentListener)
        window.removeWindowStateListener(windowListener)
        window.removeWindowListener(windowListener)
    }

    private fun publishCurrentState() {
        onLifecycleChanged(window.isDynamicCoverLifecycleActive())
    }
}

private fun Window.isDynamicCoverLifecycleActive(): Boolean {
    val extendedState = (this as? Frame)?.extendedState ?: Frame.NORMAL
    return desktopDynamicCoverLifecycleActive(
        isVisible = isVisible,
        extendedState = extendedState,
    )
}

internal fun desktopDynamicCoverLifecycleActive(
    isVisible: Boolean,
    extendedState: Int,
): Boolean = isVisible && extendedState.and(Frame.ICONIFIED) == 0
