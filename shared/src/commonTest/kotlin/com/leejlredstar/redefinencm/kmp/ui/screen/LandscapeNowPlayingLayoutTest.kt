package com.leejlredstar.redefinencm.kmp.ui.screen

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.dp
import com.leejlredstar.redefinencm.kmp.ui.adaptive.WindowFold
import com.leejlredstar.redefinencm.kmp.ui.component.PlaybackFold
import com.leejlredstar.redefinencm.kmp.ui.theme.contrastRatio
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LandscapeNowPlayingLayoutTest {
    private val density = Density(1f)

    @Test
    fun tabletKeepsTheReferenceSplitAndCoverWidth() {
        val view = IntRect(0, 0, 1_024, 768)
        val panes = assertNotNull(landscapePlayerPanes(view, density, null, wideWindow = true))
        assertEquals(49, panes.deck.left)
        assertEquals(495, panes.lyrics.left)
        assertEquals(979, panes.lyrics.right)
        assertEquals(20, panes.lyrics.left - panes.deck.right)
        val width = landscapeDeckWidth(panes.deck.width.dp, 768.dp).value
        assertEquals(361f, width, 1f)
        assertEquals(44f, landscapeLyricFontSize(panes.lyrics.width.dp, 768.dp).value, 1f)
    }

    @Test
    fun shortLandscapePreservesRoomForBothPanesButTinyAndNearSquareFallBack() {
        val short = IntRect(0, 0, 852, 262)
        val panes = assertNotNull(landscapePlayerPanes(short, density, null, wideWindow = true))
        assertTrue(panes.lyrics.width >= 220)
        assertTrue(panes.deck.width >= 5 * 48)
        assertNull(landscapePlayerPanes(IntRect(0, 0, 600, 225), density, null, wideWindow = true))
        assertNull(landscapePlayerPanes(IntRect(0, 0, 500, 290), density, null, wideWindow = true))
        assertNull(landscapePlayerPanes(IntRect(0, 0, 860, 790), density, null, wideWindow = false))
        // Excluding bottom insets from a near-square display does not change its presentation.
        assertNull(landscapePlayerPanes(IntRect(0, 0, 860, 668), density, null, wideWindow = false))
    }

    @Test
    fun layoutNeverCrossesAnOpaqueHinge() {
        val view = IntRect(0, 0, 1_000, 600)
        fun fold(bounds: IntRect, vertical: Boolean) = PlaybackFold(
            WindowFold(bounds, isVertical = vertical, isOccluding = true), IntOffset.Zero,
        )
        val book = fold(IntRect(483, 0, 501, 600), true)
        val both = assertNotNull(landscapePlayerPanes(view, density, book, wideWindow = true))
        assertEquals(483, both.deck.right)
        assertTrue(both.lyrics.left >= 501)
        val narrowBook = fold(IntRect(770, 0, 790, 600), true)
        val tabletop = fold(IntRect(0, 290, 1_000, 310), false)
        val partial = fold(IntRect(490, 200, 510, 400), true)
        for (hinge in listOf(narrowBook, tabletop, partial)) {
            assertNull(landscapePlayerPanes(view, density, hinge, wideWindow = true))
        }
    }

    @Test
    fun controlDeckKeepsPriorityOverCoverOnShortOrLargeTextWindows() {
        assertEquals(361, landscapeCoverSize(361, 625, 212, 24))
        assertEquals(132, landscapeCoverSize(240, 292, 152, 8))
        assertEquals(0, landscapeCoverSize(240, 152, 146, 8))
    }

    @Test
    fun whiteControlsRemainLegibleEvenWithVeryBrightArtwork() {
        val colors = listOf(Color.White, Color.Red, Color.Green, Color.Blue, Color.Yellow, Color.Black)
        for (first in colors) for (second in colors) {
            val backdrop = landscapeBackdropColors(first, second)
            for (fill in listOf(backdrop.base, backdrop.top, backdrop.lowerLeft, backdrop.upperRight)) {
                assertTrue(contrastRatio(Color.White.copy(alpha = 0.78f), fill) >= 4.5f)
            }
        }
    }
}
