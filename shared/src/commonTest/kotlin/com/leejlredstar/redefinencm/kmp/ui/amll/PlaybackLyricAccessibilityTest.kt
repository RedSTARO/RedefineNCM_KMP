package com.leejlredstar.redefinencm.kmp.ui.amll

import com.leejlredstar.redefinencm.kmp.i18n.AppLanguage
import kotlin.test.Test
import kotlin.test.assertEquals

class PlaybackLyricAccessibilityTest {
    @Test
    fun accessibilityPhrasesUseEachAppLanguageAndKeepTheBodyIntact() {
        val line = "Sing with me"
        val (zh, en, ja) = listOf(AppLanguage.ZH, AppLanguage.EN, AppLanguage.JA).map {
            it.strings.amllAccessibilityLabels()
        }
        assertEquals(listOf("歌词", "Lyrics", "歌詞"), listOf(zh.lyrics, en.lyrics, ja.lyrics))
        assertEquals("当前歌词：$line", zh.currentAnnouncement(line))
        assertEquals("Translation: $line", en.translation(line))
        assertEquals("読み：$line", ja.pronunciation(line))
    }
}
