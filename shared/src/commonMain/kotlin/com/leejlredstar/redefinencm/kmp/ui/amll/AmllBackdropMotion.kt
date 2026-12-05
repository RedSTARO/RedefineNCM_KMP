package com.leejlredstar.redefinencm.kmp.ui.amll

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size

// Loosely spread the patches across the page. Their roaming areas overlap; the main patch
// can drift across the page, and the others don't have to move in step with it.
internal val AmllBackdropPatches = listOf(
    AmllBackdropPatch(Offset(0.50f, 0.52f), Size(0.32f, 0.43f), 2_600_000_000L, tone = 39, range = 0.80f),
    AmllBackdropPatch(Offset(0.25f, 0.25f), Size(0.30f, 0.36f), 3_350_000_000L, tone = 36),
    AmllBackdropPatch(Offset(0.75f, 0.25f), Size(0.27f, 0.39f), 3_850_000_000L, tone = 37),
    AmllBackdropPatch(Offset(0.26f, 0.75f), Size(0.26f, 0.33f), 3_100_000_000L, tone = 34),
    AmllBackdropPatch(Offset(0.76f, 0.74f), Size(0.29f, 0.36f), 4_150_000_000L, tone = 35),
)

internal data class AmllBackdropPatch(
    val anchor: Offset,
    val radii: Size,
    val segmentNanos: Long,
    val tone: Int,
    val range: Float = 0.54f,
) {
    private val margin = 0.06f
    private val origin = Offset(
        (anchor.x - range / 2f).coerceIn(margin, 1f - margin - range),
        (anchor.y - range / 2f).coerceIn(margin, 1f - margin - range),
    )

    /** Cubic B-spline over a new pseudorandom point at every knot, not a repeating orbit. */
    fun centerAt(elapsedNanos: Long, seed: Int): Offset {
        val segment = (elapsedNanos / segmentNanos).toInt()
        val t = (elapsedNanos % segmentNanos).toFloat() / segmentNanos.toFloat()
        val inv = 1f - t
        val t2 = t * t
        val t3 = t2 * t
        // The weights sum to one and stay nonnegative, so motion has a continuous velocity
        // through each turn and never overshoots the roaming area. Keep coordinates normalized
        // so resizing or rotating the page doesn't reset the path.
        val p = (
            backdropKnot(seed, segment - 1) * (inv * inv * inv) +
                backdropKnot(seed, segment) * (4f - 6f * t2 + 3f * t3) +
                backdropKnot(seed, segment + 1) * (1f + 3f * t + 3f * t2 - 3f * t3) +
                backdropKnot(seed, segment + 2) * t3
            ) / 6f
        return origin + p * range
    }
}

private fun backdropKnot(seed: Int, index: Int): Offset {
    // Mix the seed and knot index with the MurmurHash3 finalizer. A knot is reproducible
    // without keeping a path in memory or using a random generator on every frame.
    var bits = seed + index * 0x9e3779b9.toInt()
    bits = (bits xor (bits ushr 16)) * 0x85ebca6b.toInt()
    bits = (bits xor (bits ushr 13)) * 0xc2b2ae35.toInt()
    bits = bits xor (bits ushr 16)
    return Offset((bits ushr 16) / 65_536f, (bits and 0xffff) / 65_536f)
}

internal fun advanceAmllBackdropTime(elapsedNanos: Long, frameDeltaNanos: Long): Long =
    // A stalled UI or hidden browser tab should not jump the colors on return.
    elapsedNanos + frameDeltaNanos.coerceIn(0L, 64_000_000L)
