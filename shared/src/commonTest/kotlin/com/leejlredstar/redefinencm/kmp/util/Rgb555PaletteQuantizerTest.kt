package com.leejlredstar.redefinencm.kmp.util

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class Rgb555PaletteQuantizerTest {
    @Test
    fun solidColorIsQuantizedAndUsedByEveryPreference() {
        val pixels = intArrayOf(0xFF336699.toInt())
        val expected = 0xFF31629CL

        assertEquals(expected, extract(pixels, preferStyle = 0))
        assertEquals(expected, extract(pixels, preferStyle = 1))
        assertEquals(expected, extract(pixels, preferStyle = 2))
    }

    @Test
    fun preferencesSelectMutedVibrantAndDominantSwatches() {
        val pixels = IntArray(14) { index ->
            when {
                index < 8 -> 0xFF808080.toInt()
                index < 12 -> 0xFF996666.toInt()
                else -> 0xFFFF0000.toInt()
            }
        }

        assertEquals(0xFF9C6262L, extract(pixels, preferStyle = 0))
        assertEquals(0xFFFF0000L, extract(pixels, preferStyle = 1))
        assertEquals(0xFF838383L, extract(pixels, preferStyle = 2))
    }

    @Test
    fun contrastingSwatchRetainsAnIndigoAccentAgainstPlumArtwork() {
        val plum = 0xFF732952L
        val indigo = 0xFF3848A0L
        val pixels = IntArray(64) { if (it < 56) plum.toInt() else indigo.toInt() }
        assertEquals(listOf(plum, indigo), artworkBackdropSwatches(plum, 64, 1) { x, _ -> pixels[x] })
        assertEquals(listOf(plum), artworkBackdropSwatches(plum, 64, 1) { x, _ ->
            if (x == 0) indigo.toInt() else plum.toInt()
        })
        assertEquals(emptyList(), artworkBackdropSwatches(plum, 64, 1) { _, _ -> 0x008080FF })
    }

    @Test
    fun backdropUsesUpToFivePopulatedHueFamilies() {
        val hues = listOf(0xFFC83868L, 0xFFC87828L, 0xFFA0A028L, 0xFF389840L, 0xFF3098A0L, 0xFF4850B8L)
        val pixels = IntArray(60) { hues[it / 10].toInt() }
        val swatches = artworkBackdropSwatches(hues.first(), pixels.size, 1) { x, _ -> pixels[x] }
        assertEquals(5, swatches.size)
        assertEquals(hues.first(), swatches.first())
        assertEquals(swatches, swatches.distinct())
        assertEquals(emptyList(), swatches - hues.toSet())
    }

    @Test
    fun monochromeArtDoesNotInventExtraHues() {
        val grey = 0xFF808080L
        assertEquals(listOf(grey), artworkBackdropSwatches(grey, 64, 1) { _, _ -> grey.toInt() })
    }

    @Test
    fun transparentPixelsAreIgnored() {
        val pixels = intArrayOf(
            0x7FFF0000,
            0x0000FF00,
        )

        assertNull(extract(pixels, preferStyle = 0))
    }

    @Test
    fun dominantTieBreakIsStableAcrossPlatformMapImplementations() {
        val pixels = intArrayOf(
            0xFFFF0000.toInt(),
            0xFF808080.toInt(),
        )

        assertEquals(0xFF838383L, extract(pixels, preferStyle = 2))
    }

    @Test
    fun invalidDimensionsReturnNullWithoutReadingPixels() {
        var readCount = 0

        val result = rgb555ThemeColor(
            width = 0,
            height = 1,
            preferStyle = 0,
        ) { _, _ ->
            readCount += 1
            0xFFFFFFFF.toInt()
        }

        assertNull(result)
        assertEquals(0, readCount)
    }

    private fun extract(pixels: IntArray, preferStyle: Int): Long? =
        rgb555ThemeColor(
            width = pixels.size,
            height = 1,
            preferStyle = preferStyle,
        ) { x, _ -> pixels[x] }
}
