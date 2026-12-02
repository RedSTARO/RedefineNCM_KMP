package com.leejlredstar.redefinencm.kmp.ui.screen

import androidx.compose.ui.unit.dp
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class HomeGalleryTest {
    @Test
    fun compactFocalWidthLeavesSpaceForArtworkOnOtherKeylines() {
        for (pane in listOf(264.dp, 288.dp, 328.dp, 358.dp, 398.dp)) {
            val focal = homeGalleryPreferredWidth(pane)
            assertTrue(focal >= 164.dp, "Unreadable focal target in $pane")
            assertTrue(pane - focal - 8.dp >= 48.dp, "No room for another sleeve in $pane")
        }
        // At 390dp the parent gives 358dp. Leave room for a medium impression *and* a spine.
        val remaining = 358.dp - homeGalleryPreferredWidth(358.dp) - 16.dp
        assertTrue(remaining >= 100.dp + 48.dp)
    }

    @Test
    fun wideRacksAddOpenPrintsAndLargeTypeGetsALargerLabel() {
        val preferred = homeGalleryPreferredWidth(683.dp)
        assertEquals(216.dp, preferred)
        assertEquals(preferred, homeGalleryPreferredWidth(1040.dp))
        assertTrue(683.dp >= preferred * 2 + 16.dp + 48.dp)
        val largeType = homeGalleryPreferredWidth(358.dp, 1.6f)
        assertTrue(largeType > homeGalleryPreferredWidth(358.dp))
        assertTrue(homeGalleryPlateHeight(largeType, 1.6f) > homeGalleryPlateHeight(preferred, 1f) + 48.dp)
    }

    @Test
    fun collapsedOrTinyPanesNeverSupplyANegativeOrOversizedFocalTarget() {
        assertEquals(0.dp, homeGalleryPreferredWidth((-1).dp))
        assertEquals(0.dp, homeGalleryPreferredWidth(0.dp))
        assertEquals(64.dp, homeGalleryPreferredWidth(64.dp))
        assertEquals(180.dp, homeGalleryPreferredWidth(180.dp, 2f))
    }

    @Test
    fun aPageIsWholeSleevesIncludingTheirGapsAndWorksBackFromAPartialEnd() {
        assertEquals(0, homePlaylistPageDistance(0, 240, 8))
        assertEquals(0, homePlaylistPageDistance(560, 0, 8))
        assertEquals(248, homePlaylistPageDistance(300, 240, 8))
        assertEquals(496, homePlaylistPageDistance(488, 240, 8))
        assertEquals(496, homePlaylistPageDistance(560, 240, 8))
        // Two records barely overflow the pane. Scrolling back must not choose the already
        // visible first index (zero); LazyListState can apply this delta up to the real start.
        val partialEndOffset = 2 * 240 + 8 - 475
        assertTrue(homePlaylistPageDistance(475, 240, 8) >= partialEndOffset)
    }

    @Test
    fun shelfAndDialogUseTheSameOrderedOpenableRecordsEvenWithMalformedIds() {
        val first = HomePlaylist(id = 7, name = "Untyped", cover = "", plays = 0L)
        val last = HomePlaylist(id = Long.MAX_VALUE, name = "A different record")
        val items = listOf(HomePlaylist(0L, "No id"), first, last, first.copy(name = "Duplicate"), HomePlaylist(-3L, "Bad id"))
        assertEquals(listOf(first, last), openableHomePlaylists(items))
        assertTrue(openableHomePlaylists(listOf(HomePlaylist(0L, ""))).isEmpty())
    }
}
