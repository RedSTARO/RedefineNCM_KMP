package com.leejlredstar.redefinencm.kmp.ui.screen

import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.leejlredstar.redefinencm.kmp.ui.component.ExpressiveLayout
import com.leejlredstar.redefinencm.kmp.ui.component.PlaybackFold
import com.leejlredstar.redefinencm.kmp.ui.component.isWidePlaybackViewport
import com.leejlredstar.redefinencm.kmp.ui.component.placementIn
import kotlin.math.roundToInt

internal fun supportsLandscapeNowPlaying(width: Dp, height: Dp): Boolean =
    width >= 560.dp && height >= 250.dp && isWidePlaybackViewport(width, height)

internal data class LandscapePlayerPanes(val deck: IntRect, val lyrics: IntRect, val collapse: IntRect)

/**
 * The image starts at 5% of the display width, the lyrics at 48%. Keep that split on a flat
 * screen; with a physical divider, both sides have to fit on their own.
 */
internal fun landscapePlayerPanes(
    full: IntRect,
    density: Density,
    fold: PlaybackFold?,
    wideWindow: Boolean,
): LandscapePlayerPanes? = with(density) {
    if (!wideWindow || !supportsLandscapeNowPlaying(full.width.toDp(), full.height.toDp())) return null
    val placement = fold?.placementIn(full)
    if (placement != null) {
        val split = placement.split ?: return null
        val (left, right) = split
        if (left.right > right.left || left.width.toDp() < 276.dp || right.width.toDp() < 252.dp) return null
        val gutter = 16.dp.roundToPx()
        val handleWidth = ExpressiveLayout.MinimumTouchTarget.roundToPx()
        LandscapePlayerPanes(
            deck = left.copy(left = left.left + gutter),
            lyrics = right.copy(left = right.left + gutter, right = right.right - gutter),
            collapse = left.copy(left = left.right - handleWidth),
        )
    } else {
        // Limit the canvas on very wide desktops; the two columns should not drift apart as
        // the window becomes wider without gaining any height.
        val canvasWidth = minOf(full.width, maxOf((full.height * 2.4f).roundToInt(), 760.dp.roundToPx()), 1520.dp.roundToPx())
        val start = full.left + (full.width - canvasWidth) / 2
        // Keep five 48dp targets in the left column, even when height limits the cover.
        val minDeckWidth = ExpressiveLayout.MinimumTouchTarget * 5
        val deckStart = start + (canvasWidth * 0.048f).roundToInt().coerceAtLeast(12.dp.roundToPx())
        val lyricStart = maxOf(start + (canvasWidth * 0.483f).roundToInt(), deckStart + (minDeckWidth + 20.dp).roundToPx())
        val lyricEnd = start + (canvasWidth * 0.956f).roundToInt()
        if (lyricEnd - lyricStart < 220.dp.roundToPx()) return null
        LandscapePlayerPanes(
            deck = IntRect(deckStart, full.top, lyricStart - 20.dp.roundToPx(), full.bottom),
            lyrics = IntRect(lyricStart, full.top, lyricEnd, full.bottom),
            collapse = full,
        )
    }
}

internal fun landscapeDeckWidth(available: Dp, height: Dp): Dp =
    (height * 0.47f).coerceIn(ExpressiveLayout.MinimumTouchTarget * 5, 500.dp).coerceAtMost(available)

/** Reference scale: about 44sp on a 1024×768 canvas, down to 22sp on short phones. */
internal fun landscapeLyricFontSize(width: Dp, height: Dp) =
    minOf(width.value * 0.094f, height.value * 0.057f).coerceIn(22f, 56f).sp

internal fun landscapeCoverSize(width: Int, height: Int, deckHeight: Int, gap: Int): Int =
    minOf(width, height - deckHeight - gap).coerceAtLeast(0)
