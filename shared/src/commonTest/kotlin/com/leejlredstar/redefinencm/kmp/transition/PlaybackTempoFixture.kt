package com.leejlredstar.redefinencm.kmp.transition

import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.random.Random

/** A repeatable kick over a steady tone. No tempo labels are passed to the analyzer. */
internal fun pcmGroove(bpm: Double?, seconds: Int = 24): FloatArray {
    val rate = BeatModelFeatures.SAMPLE_RATE_HZ
    val bed = FloatArray(seconds * rate) { (0.018 * sin(2 * PI * 330 * it / rate)).toFloat() }
    if (bpm == null) return bed
    val rng = Random(23)
    val kick = FloatArray(rate / 6) { i ->
        val t = i.toDouble() / rate
        val envelope = minOf(t / 0.015, 1.0) * (1.0 - i.toDouble() / (rate / 6))
        (envelope * (0.52 * sin(2 * PI * 82 * t) + 0.16 * (2 * rng.nextDouble() - 1))).toFloat()
    }
    var beat = 0
    while (true) {
        val at = ((0.7 + beat * 60.0 / bpm) * rate).roundToInt()
        if (at + kick.size > bed.size) break
        for (i in kick.indices) bed[at + i] += kick[i]
        beat++
    }
    return bed
}
