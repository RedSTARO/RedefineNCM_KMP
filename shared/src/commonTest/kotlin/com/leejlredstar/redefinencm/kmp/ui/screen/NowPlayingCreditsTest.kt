package com.leejlredstar.redefinencm.kmp.ui.screen

import com.leejlredstar.redefinencm.kmp.data.api.dto.SongAlbum
import com.leejlredstar.redefinencm.kmp.data.api.dto.SongDetailSongs
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

class NowPlayingCreditsTest {
    @Test
    fun failedLookupCanBeRetriedAndRejectsAnotherTracksResults() = runTest {
        val expected = SongDetailSongs(id = 42, al = SongAlbum(id = 7, name = "Album"))
        val responses = listOf(null, expected.copy(id = 55), expected).iterator()
        val fetch: suspend (Long) -> SongDetailSongs? = { id ->
            assertEquals(42L, id)
            responses.next()
        }
        assertEquals(NowPlayingCreditsState.Error, fetchNowPlayingCredits(42, fetch))
        assertEquals(NowPlayingCreditsState.Error, fetchNowPlayingCredits(42, fetch))
        assertEquals(NowPlayingCreditsState.Content(expected), fetchNowPlayingCredits(42, fetch))
    }

    @Test
    fun successfulTrackWithoutNavigableCreditsIsNotLoading() = runTest {
        assertEquals(NowPlayingCreditsState.Empty, fetchNowPlayingCredits(42) { SongDetailSongs(id = it) })
    }
}
