package com.leejlredstar.redefinencm.kmp.transition

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ln1p
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OnsetBeatGridTest {
    // Make actual attack/decay spectra on an off-grid clock. No beat labels, track IDs or
    // timestamps other than the audio window's position are passed to the estimator.
    private fun groove(
        frames: Int = 2_250,
        period: Double = 23.51,
        first: Double = 6.3,
        accent: (Int) -> Boolean = { it % 4 == 2 },
        nextInterval: (Int) -> Double = { period },
    ): MelFrames {
        val bins = BeatModelFeatures.MEL_BINS
        val data = FloatArray(frames * bins)
        fun hit(time: Double, bass: Double, treble: Double) {
            for (dt in 0 until 15) {
                val frame = time.roundToInt() + dt
                if (frame !in 0 until frames) continue
                val shape = when (dt) { 0 -> 0.45; 1 -> 0.85; else -> 1.0 / (dt - 1) }
                for (b in 0 until bins) {
                    val level = if (b < 18) bass * (1.0 - b / 24.0) else treble
                    val i = frame * bins + b
                    data[i] = maxOf(data[i], ln1p(level * shape).toFloat())
                }
            }
        }
        var t = first
        var beat = 0
        while (t < frames) {
            val interval = nextInterval(beat)
            hit(t, if (accent(beat)) 32.0 else 18.0, if (beat % 2 == 0) 8.0 else 12.0)
            hit(t + interval / 2, 0.0, 10.0) // eighth-note hats are not the tactus
            t += interval
            beat++
        }
        return MelFrames(frames, data)
    }

    @Test
    fun findsThePulseAndAccentInTrackCoordinatesFromEitherEdge() {
        val sectionStart = 137_533L
        val period = 23.51
        val ms = 20.0
        val mel = groove(period = period, first = 6.3)
        val bpm = assertNotNull(estimateOnsetTempoBpm(mel, 0, 44_980))
        assertEquals(60_000.0 / (period * ms), bpm, 0.2)
        val expectedDownbeat = sectionStart + (6.3 + 2 * period) * ms
        for (edge in GridEdge.entries) {
            val grid = assertNotNull(estimateOnsetBeatGrid(mel, sectionStart, sectionStart, sectionStart + 44_980, edge))
            assertEquals(4, grid.beatsPerBar)
            assertTrue(abs(grid.periodMs - period * ms) < 0.4, "$edge period=$grid")
            // Extrapolate even the tail fit back to the known first accent. A grid that
            // happens to have the right BPM but starts a beat late must not pass.
            val nearest = grid.downbeatAtOrAfterMs(expectedDownbeat - 40)
            assertTrue(abs(nearest - expectedDownbeat) < 30, "$edge downbeat=$nearest")
            assertTrue(grid.confidence > 0.7 && grid.downbeatConfidence >= 0.8)
        }
    }

    @Test
    fun plainOrConflictingMeterCannotInventADownbeat() {
        for (meter in listOf(1, 2, 3, 5, 6, 7)) {
            val mel = groove(accent = { it % meter == 0 })
            assertNull(estimateOnsetBeatGrid(mel, 0, 0, 30_000, GridEdge.START), "meter=$meter")
            val bpm = assertNotNull(estimateOnsetTempoBpm(mel, 0, 30_000), "meter=$meter")
            assertEquals(3_000.0 / 23.51, bpm, 0.2, "meter=$meter")
        }
        // Strong beats on the same phase for just half the window do not establish a bar.
        val changed = groove(accent = { if (it < 32) it % 4 == 0 else it % 4 == 2 })
        assertNull(estimateOnsetBeatGrid(changed, 0, 0, 30_000, GridEdge.START))
    }

    @Test
    fun fitsTwelvePcmBeatsInAnOffsetWindowAtSlowAndFastTempos() {
        val rate = BeatModelFeatures.SAMPLE_RATE_HZ
        val rng = Random(23)
        // A bass drum with a broadband attack exercises the real PCM-to-mel path.
        val kick = FloatArray(rate / 6) { i ->
            val t = i.toDouble() / rate
            val envelope = minOf(t / 0.015, 1.0) * (1.0 - i.toDouble() / (rate / 6))
            (envelope * (0.52 * sin(2 * PI * 82 * t) + 0.16 * (2 * rng.nextDouble() - 1))).toFloat()
        }
        val fromMs = 2_513L
        for (expected in listOf(72.0, 147.5)) {
            val beatMs = 60_000.0 / expected
            val untilMs = fromMs + (12 * beatMs).roundToInt()
            val samples = FloatArray((untilMs * rate / 1_000).toInt())
            repeat(12) { i ->
                val at = ((fromMs + (i + 0.25) * beatMs) * rate / 1_000).roundToInt()
                kick.copyInto(samples, at)
            }
            val mel = SpectralAnalyzer().analyze(samples).mel
            val bpm = assertNotNull(estimateOnsetTempoBpm(mel, fromMs, untilMs), "$expected BPM")
            assertEquals(expected, bpm, 0.5)
            // Moving the end back one beat leaves just eleven observed beats.
            assertNull(estimateOnsetTempoBpm(mel, fromMs, untilMs - beatMs.roundToInt()), "$expected BPM")
        }
    }

    @Test
    fun sparseSlowAttacksCanSetDriftSpeedWithoutSupplyingABeatGrid() {
        val frames = 1_200
        val bins = BeatModelFeatures.MEL_BINS
        val values = FloatArray(frames * bins)
        val period = 42
        // Only one rising frame per pulse, so the 95th-percentile flux is zero.
        for (frame in 35 until frames step period) {
            for (bin in 0 until bins) values[frame * bins + bin] = if (bin < 8) 2f else 1f
        }
        val mel = MelFrames(frames, values)
        assertEquals(3_000.0 / period, assertNotNull(estimateOnsetTempoBpm(mel, 0, 24_000)), 0.01)
        assertNull(estimateOnsetBeatGrid(mel, 0, 0, 24_000, GridEdge.START))
    }

    @Test
    fun rejectsTempoRampsRandomNoiseFlatAndInsufficientMusic() {
        val ramp = groove(nextInterval = { 19.0 + it * 0.17 })
        val constant = MelFrames(1_500, FloatArray(1_500 * BeatModelFeatures.MEL_BINS) { 2f })
        val rng = Random(72)
        val noise = MelFrames(1_500, FloatArray(constant.values.size) { rng.nextFloat() * 4f })
        for (unmatched in listOf(ramp, constant, noise, groove(frames = 250))) {
            assertNull(estimateOnsetBeatGrid(unmatched, 0, 0, 30_000, GridEdge.START))
            assertNull(estimateOnsetTempoBpm(unmatched, 0, 30_000))
        }
        assertNull(estimateOnsetBeatGrid(groove(), 90_000, 0, 30_000, GridEdge.END))
    }
}
