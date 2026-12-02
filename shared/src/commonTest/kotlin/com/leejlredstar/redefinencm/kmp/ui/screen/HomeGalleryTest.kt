package com.leejlredstar.redefinencm.kmp.ui.screen

import androidx.compose.ui.unit.dp
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class HomeGalleryTest {
    @Test
    fun phoneLeavesARecognizableNextSleeveAndRoomForTheCaptions() {
        for (pane in listOf(264.dp, 288.dp, 328.dp, 358.dp, 398.dp)) {
            val edge = homePlaylistCoverWidth(pane)
            assertTrue(edge >= 160.dp, "Cover too small in $pane")
            assertTrue(pane - edge - 8.dp >= 48.dp, "No next-cover preview in $pane")
        }
        // A 390dp phone supplies 358dp after its two parent-owned gutters.
        assertEquals(179.dp, homePlaylistCoverWidth(358.dp))
    }

    @Test
    fun widerPaneGainsSleevesRatherThanEnlargingAnySingleRecord() {
        val edge = homePlaylistCoverWidth(560.dp)
        assertEquals(200.dp, edge)
        assertEquals(edge, homePlaylistCoverWidth(720.dp))
        assertEquals(edge, homePlaylistCoverWidth(1040.dp))
        assertTrue(edge * 2 + 8.dp <= 560.dp)
        assertTrue(720.dp - (edge + 8.dp) * 3 >= 48.dp)
    }

    @Test
    fun collapsedOrTinyPanesNeverSupplyANegativeOrOversizedCover() {
        assertEquals(0.dp, homePlaylistCoverWidth((-1).dp))
        assertEquals(0.dp, homePlaylistCoverWidth(0.dp))
        assertEquals(64.dp, homePlaylistCoverWidth(64.dp))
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
