package com.leejlredstar.redefinencm.kmp.util

import androidx.compose.ui.graphics.Color
import com.leejlredstar.redefinencm.kmp.ui.theme.Oklch
import com.leejlredstar.redefinencm.kmp.ui.theme.toOklch
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sqrt

/** Find a second family of colors, not just a brighter version of the cover's main hue. */
internal fun contrastingArtworkSwatch(
    width: Int,
    height: Int,
    primary: Long,
    argbAt: (x: Int, y: Int) -> Int,
): Long? {
    if (width <= 0 || height <= 0) return null
    val main = Color(primary).toOklch()
    if (main.chroma < 0.025f) return null
    val bins = 12
    val populations = IntArray(bins)
    val scores = FloatArray(bins)
    val best = LongArray(bins)
    val bestScores = FloatArray(bins)
    val samples = HashMap<Int, Pair<Oklch, Long>>()
    var sampleCount = 0
    var y = 0
    while (y < height) {
        var x = 0
        while (x < width) {
            val argb = argbAt(x, y)
            x += (width / 64).coerceAtLeast(1)
            if (argb ushr 24 < 128) continue
            sampleCount++
            val bucket = argb and 0xF8F8F8
            val (color, opaque) = samples.getOrPut(bucket) {
                val rgb = 0xFF000000L or bucket.toLong()
                Color(rgb).toOklch() to rgb
            }
            if (color.lightness !in 0.24f..0.86f || color.chroma < 0.045f) continue
            val delta = abs(color.hue - main.hue).let { minOf(it, (2 * PI).toFloat() - it) }
            // ~40° excludes variation in the primary hue but keeps contrasts like the indigo
            // shirt against the plum wall in the reference cover.
            if (delta < 0.70f) continue
            val bin = ((color.hue / (2 * PI).toFloat() + 0.5f) * bins).toInt().coerceIn(0, bins - 1)
            val weight = minOf(0.18f, color.chroma) * (0.6f + delta / PI.toFloat())
            populations[bin]++
            scores[bin] += weight
            val representative = weight * (1f - abs(color.lightness - 0.47f))
            if (representative > bestScores[bin]) {
                bestScores[bin] = representative
                best[bin] = opaque
            }
        }
        y += (height / 64).coerceAtLeast(1)
    }
    // A few stray pixels (logos, lettering or compression) shouldn't color half the screen.
    val minimum = maxOf(3, sampleCount / 42)
    val winner = populations.indices
        .filter { populations[it] + populations[(it + 1) % bins] + populations[(it + bins - 1) % bins] >= minimum }
        .maxByOrNull { sqrt(populations[it].toFloat() * scores[it]) }
    return winner?.let { best[it].takeIf { color -> color != 0L } }
}
