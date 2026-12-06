package com.leejlredstar.redefinencm.kmp.data

import com.leejlredstar.redefinencm.kmp.data.api.ApiJson
import com.leejlredstar.redefinencm.kmp.data.api.dto.SongWikiSummaryResponse
import com.leejlredstar.redefinencm.kmp.player.MediaInfo
import com.leejlredstar.redefinencm.kmp.transition.PlaylistMixHint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class NeteasePlaylistHintsTest {
    // Minimal projection of the public song 185868 response; recommendations deliberately conflict.
    private val response = """
        {"code":200,"data":{"blocks":[
          {"showType":"LIST_SONG","creatives":[{"uiElement":{"mainTitle":{"title":"BPM"},"textLinks":[{"text":"130"}]}}]},
          {"showType":"SONG_PLAY_ABOUT_TAB_SONG_BASIC","creatives":[
            {"creativeType":"songTag","uiElement":{"mainTitle":{"title":"曲风"},"textLinks":[{"text":"流行"}]}},
            {"creativeType":"bpm","uiElement":{"mainTitle":{"title":"BPM"},"textLinks":[{"text":"71"}]},"resources":[]}
          ]}
        ]}}
    """.trimIndent()

    @Test
    fun realWikiStructureKeepsOnlyTheExplicitTempoSection() {
        val summary = ApiJson.decodeFromString<SongWikiSummaryResponse>(response).toSongWikiSummary()
        assertEquals(71.0, summary.explicitBpm())
    }

    @Test
    fun rejectsUnlabeledOutOfRangeOrContradictoryNumbers() {
        fun bpm(vararg sections: SongWikiSection) = SongWikiSummary(sections.toList()).explicitBpm()
        assertNull(bpm(SongWikiSection("Date", listOf("2022", "123"))))
        assertNull(bpm(SongWikiSection("BPM", listOf("110–116"))))
        assertNull(bpm(SongWikiSection("BPM", listOf("300"))))
        assertNull(bpm(SongWikiSection("BPM", listOf("122", "128 BPM"))))
        assertEquals(122.5, bpm(SongWikiSection("bpm", listOf("122.5 BPM", "122.50"))))
    }

    @Test
    fun restrictsLookupsToDistinctPositiveNeteaseIdsAndKeepsTheInputKeys() = runTest {
        val ids = mutableListOf<Long>()
        val lookup = NeteasePlaylistHints { id ->
            ids += id
            if (id == 185868L) ApiJson.decodeFromString<SongWikiSummaryResponse>(response).toSongWikiSummary()
            else error("wiki unavailable")
        }
        val tracks = listOf("185868", "ncm:185868", "qq:185868", "0", "fixture:x", "333")
            .map { MediaInfo(it, it, "fixture") }
        assertEquals(mapOf("185868" to PlaylistMixHint(71.0), "ncm:185868" to PlaylistMixHint(71.0)), lookup.hintsFor(tracks))
        assertEquals(listOf(333L, 185868L), ids.sorted())
        assertFailsWith<CancellationException> {
            NeteasePlaylistHints { throw CancellationException() }.hintsFor(listOf(tracks.first()))
        }
    }
}
