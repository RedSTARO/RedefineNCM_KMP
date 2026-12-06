package com.leejlredstar.redefinencm.kmp.transition

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.expm1
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.sqrt

private const val FRAME_MS = 1_000.0 / BeatModelFeatures.FRAMES_PER_SECOND
private const val MAX_FRAMES = 30 * BeatModelFeatures.FRAMES_PER_SECOND
private const val MIN_BARS = 6
private const val BEATS_PER_BAR = 4
private const val MIN_GRID_BEATS = MIN_BARS * BEATS_PER_BAR
private const val MIN_TEMPO_BEATS = 12
// Do not octave-fold an ambiguous pulse. A groove outside this range can still use the model.
private const val MIN_PERIOD = 16.0 // frames, about 188 BPM
private const val MAX_PERIOD = 48.0 // about 63 BPM

/**
 * A narrow alternative to a model-derived grid: a steady percussive pulse with a recurring,
 * measurably stronger bass attack on one beat in four. A tempo alone is *not* evidence of a
 * downbeat. Missing/ambiguous evidence yields null rather than putting an arbitrary phase on
 * a metronome, a waltz or a recording whose tempo drifts. No inference or additional FFT.
 */
fun estimateOnsetBeatGrid(
    mel: MelFrames,
    sectionStartMs: Long,
    fromMs: Long,
    untilMs: Long,
    edge: GridEdge,
): BeatGrid? {
    val (first, clock, inliers, confidence) =
        fitSteadyPulse(mel, sectionStartMs, fromMs, untilMs, edge, MIN_GRID_BEATS) ?: return null
    val accents = measureAccents(inliers, BEATS_PER_BAR)
    val phase = accents.indices.maxBy { accents[it].share }
    val accent = accents[phase]
    if (accent.ratios.size < MIN_BARS || accent.share < 0.8 || median(accent.ratios) < 1.12) return null
    // Two equally strong beats per bar have no unique downbeat. A conflicting four-beat phase
    // or a comparable triple/irregular meter is not resolved by a preference for 4/4.
    if (accents.indices.any { it != phase && accents[it].share >= accent.share - 0.1 }) return null
    for (meter in intArrayOf(2, 3, 5, 6, 7)) {
        if (measureAccents(inliers, meter).any { it.ratios.size >= 4 && it.share >= accent.share - 0.1 }) return null
    }
    return BeatGrid(
        anchorMs = sectionStartMs + (first + clock.origin) * FRAME_MS,
        periodMs = clock.period * FRAME_MS,
        beatsPerBar = BEATS_PER_BAR,
        downbeatIndex = phase,
        confidence = confidence,
        downbeatConfidence = accent.share,
    )
}

/**
 * Fits a steady tempo in the first 30 seconds of the requested track-time window. [mel] starts
 * at track time zero. Returns null without enough pulse evidence; no meter or downbeat is required.
 */
internal fun estimateOnsetTempoBpm(mel: MelFrames, fromMs: Long, untilMs: Long): Double? {
    // At a slow tempo, a short attack may occupy less than 5% of the frames even in
    // a steady groove. Retry with a sparser flux reference, but keep the clock/evidence gates.
    val fit = fitSteadyPulse(mel, 0, fromMs, untilMs, GridEdge.START, MIN_TEMPO_BEATS)
        ?: fitSteadyPulse(mel, 0, fromMs, untilMs, GridEdge.START, MIN_TEMPO_BEATS, fluxPercentile = 0.98)
        ?: return null
    return 60_000.0 / (fit.clock.period * FRAME_MS)
}

private data class PulseFit(
    val first: Int,
    val clock: PulseClock,
    val inliers: List<Pulse>,
    val confidence: Double,
)

private fun fitSteadyPulse(
    mel: MelFrames,
    sectionStartMs: Long,
    fromMs: Long,
    untilMs: Long,
    edge: GridEdge,
    minBeats: Int,
    fluxPercentile: Double = 0.95,
): PulseFit? {
    if (untilMs <= fromMs || mel.frameCount == 0) return null
    var first = ceil((fromMs.toDouble() - sectionStartMs) / FRAME_MS).toInt().coerceAtLeast(0)
    var last = floor((untilMs.toDouble() - sectionStartMs) / FRAME_MS).toInt().coerceAtMost(mel.frameCount - 1)
    if (last < first) return null
    if (last - first >= MAX_FRAMES) {
        if (edge == GridEdge.START) last = first + MAX_FRAMES - 1 else first = last - MAX_FRAMES + 1
    }
    val count = last - first + 1
    if (count < (minBeats - 1) * MIN_PERIOD) return null
    val attacks = findAttacks(mel, first, count, fluxPercentile) ?: return null
    if (attacks.size < minBeats) return null

    val intervals = attacks.zipWithNext { a, b -> (b.frame - a.frame).toDouble() }
    val plausible = intervals.filter { it in MIN_PERIOD..MAX_PERIOD }
    if (plausible.isEmpty()) return null
    val period = median(plausible)
    if (intervals.count { abs(it / period - 1.0) <= 0.13 } < intervals.size * 0.78) return null

    // Number the observed pulses, allowing occasional missing beats. Validate the resulting
    // long clock in media time: plausible adjacent intervals alone also fit a tempo ramp.
    var number = 0
    val beats = attacks.mapIndexed { i, attack ->
        if (i > 0) number += (intervals[i - 1] / period).roundToInt().coerceAtLeast(1)
        Pulse(number, attack)
    }
    val initial = fitLine(beats)
    val inliers = beats.filter { abs(initial.error(it)) <= 2.0 }
    if (inliers.size < minBeats || inliers.size < beats.size * 0.90) return null
    val clock = fitLine(inliers)
    val jitter = sqrt(inliers.sumOf { val e = clock.error(it); e * e } / inliers.size)
    val coverage = (inliers.size * clock.period / count).coerceAtMost(1.0)
    if (clock.period !in MIN_PERIOD..MAX_PERIOD || jitter > 1.0 || coverage < 0.87 ||
        inliers.first().attack.frame > 2.25 * clock.period ||
        count - inliers.last().attack.frame > 2.25 * clock.period
    ) return null
    return PulseFit(first, clock, inliers, coverage * (1.0 - jitter / 2.0))
}

private data class Attack(val frame: Int, val strength: Double)
private data class Pulse(val number: Int, val attack: Attack)
private data class PulseClock(val origin: Double, val period: Double) {
    fun error(beat: Pulse) = beat.attack.frame - (origin + beat.number * period)
}

private fun fitLine(beats: List<Pulse>): PulseClock {
    val x = beats.sumOf { it.number.toDouble() } / beats.size
    val y = beats.sumOf { it.attack.frame.toDouble() } / beats.size
    val period = beats.sumOf { (it.number - x) * (it.attack.frame - y) } /
        beats.sumOf { (it.number - x) * (it.number - x) }
    return PulseClock(y - x * period, period)
}

private fun findAttacks(mel: MelFrames, first: Int, count: Int, reference: Double): List<Attack>? {
    val bins = BeatModelFeatures.MEL_BINS
    val flux = Array(3) { DoubleArray(count) }
    val bass = DoubleArray(count)
    for (t in 0 until count) {
        val at = (first + t) * bins
        for (b in 0 until bins) {
            val v = mel.values[at + b].toDouble()
            if (!v.isFinite() || v !in 0.0..32.0) return null // log1p magnitudes of normalized PCM
            // The first four Slaney bins cover bass attacks (~55–125 Hz). Integrate in
            // magnitude, not log space: otherwise real differences in loudness disappear.
            if (b < 4) bass[t] += expm1(v)
            if (t == 0) continue
            val band = when { b < 8 -> 0; b < 32 -> 1; else -> 2 }
            flux[band][t] += (v - mel.values[at + b - bins]).coerceAtLeast(0.0)
        }
    }
    val widths = intArrayOf(8, 24, bins - 32)
    val scales = DoubleArray(3) { percentile(flux[it], reference) / widths[it] }
    if (scales[0] < 0.04 || maxOf(scales[1], scales[2]) < 0.04) return null
    for (band in flux.indices) {
        val normalizer = widths[band] * maxOf(scales[band], 0.04)
        for (t in 0 until count) flux[band][t] = (flux[band][t] / normalizer).coerceAtMost(3.0)
    }
    // Bass supplies the pulse, mids and highs sharpen its position without letting a hi-hat
    // subdivision double the tempo. A stationary noise floor must not count as an attack.
    val onset = DoubleArray(count) { t -> 0.75 * flux[0][t] + 0.17 * flux[1][t] + 0.08 * flux[2][t] }
    val threshold = maxOf(0.20, 3 * percentile(onset, 0.5), 0.2 * percentile(onset, 0.99))
    val peaks = mutableListOf<Int>()
    for (t in 3 until count - 3) {
        if (onset[t] <= threshold || flux[0][t] <= 0.22 ||
            (1..3).any { onset[t] < onset[t - it] || onset[t] <= onset[t + it] }
        ) continue
        // Keep one onset from a drum attack and its immediate resonances (160 ms).
        if (peaks.isNotEmpty() && t - peaks.last() < 8) {
            if (onset[t] > onset[peaks.last()]) peaks[peaks.lastIndex] = t
        } else peaks.add(t)
    }
    return peaks.map { t ->
        val end = minOf(t + 5, count)
        var strength = 0.0
        for (i in t - 1 until end) strength += bass[i]
        Attack(t, strength / (end - t + 1))
    }
}

private class Accent {
    val ratios = mutableListOf<Double>()
    val share: Double get() = if (ratios.isEmpty()) 0.0 else ratios.count { it >= 1.08 }.toDouble() / ratios.size
}

/** Count independent complete bars at each phase; never borrow a missing beat as evidence. */
private fun measureAccents(beats: List<Pulse>, meter: Int): Array<Accent> {
    val accents = Array(meter) { Accent() }
    for (i in 0..beats.size - meter) {
        val beat = beats[i]
        if (beats[i + meter - 1].number != beat.number + meter - 1) continue
        var runnerUp = 0.0
        for (j in 1 until meter) runnerUp = maxOf(runnerUp, beats[i + j].attack.strength)
        accents[beat.number % meter].ratios += beat.attack.strength / runnerUp.coerceAtLeast(1e-9)
    }
    return accents
}

private fun median(values: List<Double>): Double = percentile(values.toDoubleArray(), 0.5)

private fun percentile(values: DoubleArray, fraction: Double): Double {
    val sorted = values.copyOf().apply { sort() }
    val index = sorted.lastIndex * fraction
    val lower = index.toInt()
    return sorted[lower] + (sorted[minOf(lower + 1, sorted.lastIndex)] - sorted[lower]) * (index - lower)
}
