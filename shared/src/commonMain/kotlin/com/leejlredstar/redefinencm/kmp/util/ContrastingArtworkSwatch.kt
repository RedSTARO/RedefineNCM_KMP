package com.leejlredstar.redefinencm.kmp.util

import androidx.compose.ui.graphics.Color
import com.leejlredstar.redefinencm.kmp.ui.theme.Oklch
import com.leejlredstar.redefinencm.kmp.ui.theme.toOklch
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sqrt

private const val HueBins = 12
private const val MaxArtworkSwatches = 5
private const val MinHueDistance = 0.70f
private val FullCircle = (2 * PI).toFloat()

/** Keep the landscape page's primary/contrasting pair, then select other well-represented hues. */
internal fun artworkBackdropSwatches(
    primary: Long?,
    width: Int,
    height: Int,
    argbAt: (x: Int, y: Int) -> Int,
): List<Long> {
    if (primary == null || width <= 0 || height <= 0) return emptyList()
    val main = Color(primary).toOklch()
    val populations = IntArray(HueBins)
    val scores = FloatArray(HueBins)
    val best = LongArray(HueBins)
    val bestScores = FloatArray(HueBins)
    val samples = HashMap<Int, Oklch>()
    var opaqueSamples = 0
    val stepX = (width - 1) / 64 + 1
    val stepY = (height - 1) / 64 + 1
    for (y in 0 until height step stepY) for (x in 0 until width step stepX) {
        val argb = argbAt(x, y)
        if (argb ushr 24 < 128) continue
        opaqueSamples++
        val bucket = argb and 0xF8F8F8
        val rgb = 0xFF000000L or bucket.toLong()
        val color = samples.getOrPut(bucket) { Color(rgb).toOklch() }
        if (color.lightness !in 0.24f..0.86f || color.chroma < 0.045f) continue
        val distance = if (main.chroma < 0.025f) 0f else hueDistance(color.hue, main.hue)
        // About 40° excludes near-duplicates, including ones on opposite sides of a bin boundary.
        if (main.chroma >= 0.025f && distance < MinHueDistance) continue
        val bin = ((color.hue / FullCircle + 0.5f) * HueBins).toInt().coerceIn(0, HueBins - 1)
        val weight = minOf(0.18f, color.chroma) * (0.6f + distance / PI.toFloat())
        populations[bin]++
        scores[bin] += weight
        val representative = weight * (1f - abs(color.lightness - 0.47f))
        if (representative > bestScores[bin]) {
            bestScores[bin] = representative
            best[bin] = rgb
        }
    }
    if (opaqueSamples == 0) return emptyList()

    // Stray lettering and compression artifacts must not get a full-screen wash of their own.
    val minimum = maxOf(3, opaqueSamples / 42)
    val candidates = populations.indices
        .filter { populations[it] + populations[(it + 1) % HueBins] + populations[(it + HueBins - 1) % HueBins] >= minimum }
        .sortedByDescending { sqrt(populations[it].toFloat() * scores[it]) }
    val selected = mutableListOf(primary)
    val selectedHues = mutableListOf<Float>()
    for (bin in candidates) {
        val rgb = best[bin]
        if (rgb == 0L) continue
        val hue = Color(rgb).toOklch().hue
        if (selectedHues.none { hueDistance(it, hue) < MinHueDistance }) {
            selected += rgb
            selectedHues += hue
            if (selected.size == MaxArtworkSwatches) break
        }
    }
    return selected
}

private fun hueDistance(first: Float, second: Float): Float = abs(first - second).let { minOf(it, FullCircle - it) }
