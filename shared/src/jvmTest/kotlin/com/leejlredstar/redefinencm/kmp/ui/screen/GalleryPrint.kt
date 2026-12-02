package com.leejlredstar.redefinencm.kmp.ui.screen

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.semantics.SemanticsNode
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO
import kotlin.math.abs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

internal fun Int.twoDigits() = toString().padStart(2, '0')

/** Independent painted edges and accessible hit bounds from the same scene frame. */
internal data class PrintedMask(val left: Int, val right: Int, val inkPoint: Offset, val hit: Rect) {
    val inkWidth get() = right - left + 1

    // Ignore cards entering/leaving the viewport: those change visible width even in a LazyRow.
    fun isInside(rail: Rect) = left > rail.left + 2 && right < rail.right - 2 &&
        hit.left > rail.left + 2 && hit.right < rail.right - 2
}

internal class GalleryPrint(private val item: HomePlaylist) {
    // Derive the inks from the unscaled local print (including the interior motif and paper).
    // No theme, host font, screenshot golden, production keyline or particular card width.
    private val inks = assertNotNull(ImageIO.read(File(item.cover))).let { original ->
        buildSet {
            for (y in 0 until original.height step 2) for (x in 0 until original.width step 2) {
                add(original.getRGB(x, y))
            }
        }
    }

    fun measure(image: BufferedImage, rail: Rect, button: SemanticsNode): PrintedMask {
        val hit = button.boundsInWindow
        // Look across the WHOLE rail, NOT just inside the semantic rect: a too-small button
        // must not truncate the independent pixel measurement and make it match by construction.
        // Consult the button center only to distinguish editions that reuse the same cover.
        val xs = rail.left.toInt().coerceAtLeast(0) until rail.right.toInt().coerceAtMost(image.width)
        val bands = (3..5).mapNotNull { tenth ->
            val y = (hit.top + hit.height * tenth / 10f).toInt()
            if (y !in 0 until image.height) return@mapNotNull null
            val painted = xs.filter { image.getRGB(it, y) in inks }
            val anchor = painted.minByOrNull { abs(it - hit.center.x) } ?: return@mapNotNull null
            val index = painted.binarySearch(anchor)
            var lo = index
            var hi = index
            // Bridge individual antialiased motif pixels, but NOT the gap between sleeves.
            while (lo > 0 && painted[lo] - painted[lo - 1] <= 3) lo--
            while (hi < painted.lastIndex && painted[hi + 1] - painted[hi] <= 3) hi++
            PrintedMask(painted[lo], painted[hi], Offset(anchor + 0.5f, y + 0.5f), hit)
        }
        val mask = assertNotNull(bands.maxByOrNull { it.inkWidth }, "No ${item.name} print at $hit")
        assertTrue(mask.inkWidth > 12 && abs(mask.left - hit.left) <= 4f && abs(mask.right + 1 - hit.right) <= 4f,
            "Painted ${item.name} and its named hit target disagree: $mask, rail=$rail")
        return mask
    }
}
