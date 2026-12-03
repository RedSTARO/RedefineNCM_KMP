package com.leejlredstar.redefinencm.kmp.util

import com.materialkolor.quantize.QuantizerCelebi
import com.materialkolor.score.Score
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MaterialArtworkSeedsTest {
    @Test
    fun usesMaterialRankingForUpToFiveCoverSeeds() {
        val colors = intArrayOf(
            0xffff0000.toInt(), 0xffffff00.toInt(), 0xff00ff00.toInt(),
            0xff00ffff.toInt(), 0xff0000ff.toInt(), 0xffff00ff.toInt(),
        )
        val pixels = IntArray(60) { colors[it / 10] }
        val ranked = Score.score(QuantizerCelebi.quantize(pixels, 64), desired = 5, fallbackColorArgb = null)
        assertEquals(5, ranked.size)
        assertEquals(ranked, materialArtworkSeeds(pixels.size, 1) { x, _ -> pixels[x] })
    }

    @Test
    fun transparentPixelsNeitherSupplyNorOutrankVisibleArtwork() {
        val rose = 0xffcc2255.toInt()
        assertEquals(listOf(rose), materialArtworkSeeds(64, 1) { x, _ ->
            if (x == 31) rose else 0x7f00ff00
        })
        assertNull(materialArtworkSeeds(64, 1) { _, _ -> 0x7f00ff00 })
    }

    @Test
    fun grayscaleUsesNeutralInsteadOfDefaultGoogleBlue() {
        assertEquals(emptyList(), materialArtworkSeeds(16, 1) { x, _ ->
            val channel = x * 17
            (0xff shl 24) or (channel * 0x010101)
        })
    }

    @Test
    fun largeImagesAreSampledOnABoundedGridInsideTheBitmap() {
        val width = 1_001
        val height = 859
        var reads = 0
        materialArtworkSeeds(width, height) { x, y ->
            assertTrue(x in 0 until width && y in 0 until height)
            reads++
            0xffcc2255.toInt()
        }
        assertEquals(64 * 64, reads)
        assertNull(materialArtworkSeeds(0, height) { _, _ -> error("Invalid bitmap must not be sampled") })
    }
}
