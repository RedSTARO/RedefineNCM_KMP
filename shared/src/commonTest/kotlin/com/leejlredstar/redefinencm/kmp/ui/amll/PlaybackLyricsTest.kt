package com.leejlredstar.redefinencm.kmp.ui.amll

import com.leejlredstar.amll.compose.lyric.LyricParser
import com.leejlredstar.redefinencm.kmp.i18n.UiText
import com.leejlredstar.redefinencm.kmp.lyric.LyricCapabilityLevel
import com.leejlredstar.redefinencm.kmp.viewmodel.LyricUiState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class PlaybackLyricsTest {
    @Test
    fun waitingForThePlayerOrLyricsNeverExposesThePreviousTracksPayload() {
        val old = PlaybackLyricInputs(
            currentMediaId = "old",
            lyricMediaId = "old",
            state = LyricUiState.Content(1, LyricCapabilityLevel.LINE_SYNCED),
            lyricMap = mapOf(1_000L to "old lyric"),
        )
        for (inputs in listOf(old, old.copy(currentMediaId = "new"), old.copy(lyricMediaId = "new"))) {
            val pending = inputs.forMedia("new")
            assertEquals(LyricUiState.Loading, pending.state)
            assertTrue(pending.document.groups.isEmpty())
            assertTrue(pending.untimedLines.isEmpty())
        }
        assertEquals(LyricUiState.Idle, old.forMedia(null).state)

        val new = old.copy(currentMediaId = "new", lyricMediaId = "new", lyricMap = mapOf(1_000L to "new lyric"))
        assertEquals("new lyric", new.forMedia("new").document.groups.single().mainLine.mainText)
    }

    @Test
    fun untimedAndErrorsAreScopedToTheTrackToo() {
        val untimed = PlaybackLyricInputs(
            currentMediaId = "track",
            lyricMediaId = "track",
            state = LyricUiState.Content(2, LyricCapabilityLevel.UNSYNCED),
            untimedLines = listOf("first", "second"),
        )
        assertEquals(untimed.untimedLines, untimed.forMedia("track").untimedLines)
        assertTrue(untimed.forMedia("track").document.groups.isEmpty())
        assertTrue(untimed.forMedia("next").untimedLines.isEmpty())

        val error = LyricUiState.Error(UiText { it.lyricsRequestFailed })
        val failed = untimed.copy(state = error)
        assertEquals(error, failed.forMedia("track").state)
        assertTrue(failed.forMedia("track").untimedLines.isEmpty())
        assertEquals(LyricUiState.Loading, failed.forMedia("next").state)
    }

    @Test
    fun sharedDocumentRetainsGroupTimingSeekSourceAndDisplayOptions() {
        val inputs = PlaybackLyricInputs(
            currentMediaId = "track",
            lyricMediaId = "track",
            state = LyricUiState.Content(3, LyricCapabilityLevel.TTML_FULL),
            lyricMap = mapOf(2_000L to "ignored fallback"),
            wordLines = listOf(
                LyricParser.WordLine(
                    2_000L,
                    2_400L,
                    listOf(
                        LyricParser.Word(2_000L, 2_200L, "lead "),
                        LyricParser.Word(2_200L, 2_400L, "vocal"),
                    ),
                ),
                wordLine(2_050L, 2_450L, "harmony", isBackground = true),
                wordLine(5_000L, 5_400L, "chorus"),
            ),
            translatedLrc = "[00:02.00]translation",
            romanLrc = "[00:02.00]romanization",
            showTranslated = true,
            showRoman = true,
        )
        val document = inputs.forMedia("track").document
        assertEquals(2, document.groups.size)
        val group = document.groups.first()
        assertTrue(document.hasWordTiming)
        assertEquals("lead vocal", group.mainLine.mainText)
        assertEquals(listOf(2_000L, 2_200L), group.mainLine.words.map { it.startTimeMs })
        assertEquals("harmony", assertNotNull(group.backgroundLine).mainText)
        assertEquals("translation", group.mainLine.translatedText)
        assertEquals("romanization", group.mainLine.romanText)
        assertEquals(2_000L, group.mainLine.sourceStartTimeMs)
        assertEquals(-1, document.activeGroupIndexAt(0L))
        assertEquals(0, document.activeGroupIndexAt(2_000L))
        assertEquals(1, document.activeGroupIndexAt(5_000L))

        val hidden = inputs.copy(showTranslated = false, showRoman = false).forMedia("track").document
        assertTrue(!hidden.hasTranslatedLyrics && !hidden.hasRomanLyrics)
    }

    private fun wordLine(start: Long, end: Long, text: String, isBackground: Boolean = false) =
        LyricParser.WordLine(start, end, listOf(LyricParser.Word(start, end, text)), isBackground = isBackground)
}
