package com.leejlredstar.redefinencm.kmp.ui.screen

import com.leejlredstar.redefinencm.kmp.data.api.dto.SongAlbum
import com.leejlredstar.redefinencm.kmp.data.api.dto.SongArtist
import com.leejlredstar.redefinencm.kmp.data.api.dto.SongDetailSongs
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PlaylistSearchTest {
    private val song = SongDetailSongs(
        id = 1,
        name = "晴天",
        ar = listOf(SongArtist(id = 1, name = "周杰伦")),
        al = SongAlbum(id = 1, name = "叶惠美"),
    )

    @Test
    fun aBlankQueryMatchesEverySong() {
        assertTrue(matchesPlaylistSearch("", song))
        assertTrue(matchesPlaylistSearch("   ", song))
    }

    @Test
    fun theTitleAnArtistOrTheAlbumMatches() {
        assertTrue(matchesPlaylistSearch("晴天", song))
        assertTrue(matchesPlaylistSearch("周杰伦", song))
        assertTrue(matchesPlaylistSearch("叶惠美", song))
        assertTrue(matchesPlaylistSearch("晴", song))
    }

    @Test
    fun everyWhitespaceSeparatedTermMustMatchSomewhere() {
        assertTrue(matchesPlaylistSearch("周杰伦 叶惠美", song))
        // Terms may be split between the fields; they are not required to sit in one field.
        assertTrue(matchesPlaylistSearch("晴天 周杰伦", song))
        // An ideographic space separates terms the same way a Latin space does.
        assertTrue(matchesPlaylistSearch("晴天\u3000叶惠美", song))
        assertFalse(matchesPlaylistSearch("晴天 方文山", song))
        assertFalse(matchesPlaylistSearch("七里香", song))
    }

    @Test
    fun latinTextIgnoresCaseAcrossArtistsAndAlbums() {
        val english = SongDetailSongs(
            id = 2,
            name = "Blinding Lights",
            ar = listOf(SongArtist(id = 1, name = "The Weeknd")),
            al = SongAlbum(id = 1, name = "After Hours"),
        )
        assertTrue(matchesPlaylistSearch("blinding", english))
        assertTrue(matchesPlaylistSearch("WEEKND", english))
        assertTrue(matchesPlaylistSearch("after hours", english))
        assertTrue(matchesPlaylistSearch("LIGHTS weeknd", english))
        assertFalse(matchesPlaylistSearch("lights dawn", english))
    }

    @Test
    fun allArtistNamesAreSearched() {
        val collaboration = SongDetailSongs(
            id = 3,
            name = "刀马旦",
            ar = listOf(SongArtist(id = 1, name = "周杰伦"), SongArtist(id = 2, name = "李玟")),
            al = SongAlbum(id = 1, name = "Promise"),
        )
        assertTrue(matchesPlaylistSearch("李玟", collaboration))
        assertTrue(matchesPlaylistSearch("杰伦 李玟", collaboration))
        assertFalse(matchesPlaylistSearch("王菲", collaboration))
    }
}
