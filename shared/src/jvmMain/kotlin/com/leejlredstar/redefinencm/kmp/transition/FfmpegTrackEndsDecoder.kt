package com.leejlredstar.redefinencm.kmp.transition

import com.leejlredstar.redefinencm.kmp.player.FfmpegAudioSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlin.math.roundToLong

/**
 * Decodes a track's two ends with the same FFmpeg the desktop player plays through, resampled by
 * FFmpeg itself to the beat model's 22 050 Hz mono.
 *
 * The head is decoded from the start, so its timeline is exactly the one playback uses. The tail
 * is reached with a decoder seek, over HTTP a range request, so a CDN stream costs the two ends
 * and not the whole file. A seek into an MP3 reports a timestamp that is off from that timeline
 * by the encoder delay, about one MP3 frame, and a beat grid that far off is heard as a flam once
 * two tracks play together. So the decoder first seeks once inside the head it already has, finds
 * by matching samples where it really landed, and moves the tail's start by the same error.
 */
internal class FfmpegTrackEndsDecoder : TrackEndsDecoder, LocalTrackIntroDecoder {
    override suspend fun decode(url: String, sectionMs: Long, knownDurationMs: Long): DecodedTrackEnds? =
        readTrack { checkCancelled -> decodeBlocking(url, sectionMs, knownDurationMs, checkCancelled) }

    override suspend fun decodeLocalIntro(uri: String, lengthMs: Long): AnalysisWindow? {
        if (!uri.startsWith("file:")) return null
        return readTrack { checkCancelled ->
            checkCancelled()
            FfmpegAudioSource.open(uri, 0L, RATE, 1).use { source ->
                AnalysisWindow(0L, readMs(source, lengthMs, checkCancelled))
            }
        }
    }

    private suspend fun <T> readTrack(read: (() -> Unit) -> T): T? =
        withContext(Dispatchers.IO) {
            try {
                read { ensureActive() }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                System.err.println("FfmpegTrackEndsDecoder: ${failure.javaClass.simpleName}: ${failure.message}")
                null
            }
        }

    private fun decodeBlocking(url: String, sectionMs: Long, knownDurationMs: Long, checkCancelled: () -> Unit): DecodedTrackEnds {
        checkCancelled()
        FfmpegAudioSource.open(url, 0L, RATE, 1).use { source ->
            val duration = source.durationMs.takeIf { it > 0L } ?: knownDurationMs.takeIf { it > 0L } ?: -1L
            val head = AnalysisWindow(0L, readMs(source, sectionMs, checkCancelled))
            if (duration <= 0L) return DecodedTrackEnds(-1L, head, null)
            val tailStart = duration - sectionMs
            if (tailStart <= head.lengthMs) {
                // Short enough that the head already reaches the end: decode the rest and use the
                // whole track for both.
                val rest = readMs(source, duration, checkCancelled)
                val whole = AnalysisWindow(0L, head.samples + rest)
                return DecodedTrackEnds(duration, whole, whole)
            }
            val seekErrorMs = measureSeekError(source, head.samples, checkCancelled) ?: 0.0
            checkCancelled()
            source.seekTo(tailStart)
            val samples = readMs(source, sectionMs + TAIL_MARGIN_MS, checkCancelled)
            val landed = source.landedAtMs ?: tailStart.toDouble()
            return DecodedTrackEnds(duration, head, AnalysisWindow((landed - seekErrorMs).roundToLong(), samples))
        }
    }

    /**
     * How far this stream's seek timestamps are from its decoded-from-the-start timeline; see
     * [measureSeekErrorMs]. Null when the probe cannot be placed.
     */
    private fun measureSeekError(source: FfmpegAudioSource, head: FloatArray, checkCancelled: () -> Unit): Double? {
        if (head.size < (PROBE_AT_MS + PROBE_SETTLE_MS + PROBE_LENGTH_MS + 200) * RATE / 1000) return null
        checkCancelled()
        source.seekTo(PROBE_AT_MS)
        // The first frames after a seek can still be warming up the decoder; compare later ones.
        readMs(source, PROBE_SETTLE_MS, checkCancelled)
        val landed = source.landedAtMs ?: return null
        val probe = readMs(source, PROBE_LENGTH_MS, checkCancelled)
        if (probe.size != (PROBE_LENGTH_MS * RATE / 1_000L).toInt()) return null
        return measureSeekErrorMs(head, probe, landed + PROBE_SETTLE_MS, RATE, checkCancelled = checkCancelled)
    }

    private fun readMs(source: FfmpegAudioSource, ms: Long, checkCancelled: () -> Unit): FloatArray {
        val frames = (ms * RATE / 1_000L).toInt()
        val buffer = FloatArray(frames)
        var got = 0
        while (got < frames) {
            checkCancelled()
            val count = source.read(buffer, got, minOf(RATE, frames - got))
            if (count == 0) break
            got += count
        }
        checkCancelled()
        return if (got == frames) buffer else buffer.copyOf(got)
    }

    private companion object {
        const val RATE = BeatModelFeatures.SAMPLE_RATE_HZ

        /** A duration from the container can be a little short; read past it to the real end. */
        const val TAIL_MARGIN_MS = 3_000L

        const val PROBE_AT_MS = 20_000L
        const val PROBE_SETTLE_MS = 200L
        const val PROBE_LENGTH_MS = 1_000L
    }
}
