package com.leejlredstar.redefinencm.kmp.ui.amll

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import com.leejlredstar.redefinencm.kmp.ui.theme.contrastRatio
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class AmllArtworkBackdropTest {
    @Test
    fun originalTwoColorLayoutAndExtraWashesUseTheSameDarkTones() {
        val swatches = listOf(Color.Red, Color.Blue, Color.Green, Color.Yellow, Color.Magenta)
        val pair = amllBackdropColors(swatches.take(2))
        val expanded = amllBackdropColors(swatches)
        assertEquals(pair.base, expanded.base)
        assertEquals(pair.washes.take(2), expanded.washes.take(2))
        assertTrue(pair.washes.first().blue > pair.washes.first().red)
        assertTrue(pair.washes[1].red > pair.washes[1].blue)
        assertEquals(listOf(Color.Transparent, Color.Transparent), pair.washes.takeLast(2))
        assertTrue(expanded.washes.all { it.alpha == 1f })
    }

    @Test
    fun brightArtAndTrackBlendsKeepWhiteControlsLegible() {
        val colors = listOf(Color.White, Color.Red, Color.Green, Color.Blue, Color.Yellow, Color.Black, Color.Cyan)
        val plans = colors.indices.map { start -> amllBackdropColors(List(5) { colors[(start + it) % colors.size] }) } +
            amllBackdropColors(emptyList())
        for (from in plans) for (to in plans) for (fraction in listOf(0f, 0.25f, 0.5f, 0.75f, 1f)) {
            val base = blendAmllBackdropColor(from.base, to.base, fraction)
            val washes = from.washes.zip(to.washes) { a, b -> blendAmllBackdropColor(a, b, fraction) }
            for (fill in listOf(base) + washes.map { it.compositeOver(base) }) {
                assertTrue(contrastRatio(Color.White.copy(alpha = 0.78f), fill) >= 4.5f, "Unreadable over $fill")
            }
        }
    }

    @Test
    fun aNewWashFadesInWithoutDarkeningItsHue() {
        assertEquals(Color.Blue.copy(alpha = 0.5f), blendAmllBackdropColor(Color.Transparent, Color.Blue, 0.5f))
        assertEquals(Color.Blue.copy(alpha = 0.5f), blendAmllBackdropColor(Color.Blue, Color.Transparent, 0.5f))
    }

    @Test
    fun driftLoopsSeamlesslyAndWorksInEitherOrientation() {
        for (size in listOf(Size(1200f, 600f), Size(400f, 900f))) for (phase in listOf(0.0, 1.7, 5.6)) {
            val start = amllBackdropDrift(0f, phase, size)
            val end = amllBackdropDrift(1f, phase, size)
            assertEquals(Offset.Zero, start)
            assertEquals(start.x, end.x, 0.001f)
            assertEquals(start.y, end.y, 0.001f)
            val middle = amllBackdropDrift(0.5f, phase, size)
            assertNotEquals(start, middle)
            assertTrue(abs(middle.x) <= size.width * 0.24f)
            assertTrue(abs(middle.y) <= size.height * 0.28f)
        }
    }
}
