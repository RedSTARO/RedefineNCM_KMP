package com.leejlredstar.redefinencm.kmp.util

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ManagedDownloadsTest {
    @Test
    fun deletesOnlyExactAudioFilesIncludingKnownEmptyAudio() {
        val directory = Files.createTempDirectory("managed-audio").toFile()
        try {
            val retained = listOf("1.txt", "1.lyric.lrc", "1.cover.png", "1.mp3.part", "11.mp3", "01.wav", "1")
            retained.forEach { File(directory, it).writeText("fixture") }
            File(directory, "1.mp3").writeText("audio")
            File(directory, "1.FLAC").createNewFile()
            val folder = File(directory, "1.wav").apply { mkdir() }
            File(folder, "nested").writeText("fixture")
            assertEquals(setOf("1.mp3", "11.mp3"), scanJvmDownloadedSongs(directory).map { it.fileName }.toSet())
            assertTrue(deleteJvmDownloadedSong(directory, 1L))
            assertFalse(deleteJvmDownloadedSong(directory, 1L))
            assertEquals(retained.toSet() + "1.wav", directory.list().orEmpty().toSet())
            assertTrue(File(folder, "nested").isFile)
        } finally {
            directory.deleteRecursively()
        }
    }
}
