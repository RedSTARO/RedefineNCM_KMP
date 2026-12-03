package com.leejlredstar.redefinencm.kmp.ui.amll

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.toArgb
import com.leejlredstar.redefinencm.kmp.ui.theme.contrastRatio
import com.materialkolor.dynamiccolor.ColorSpec
import com.materialkolor.hct.Hct
import com.materialkolor.palettes.TonalPalette
import com.materialkolor.scheme.SchemeContent
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AmllArtworkBackdropTest {
    @Test
    fun coverSeedsBecomeContentAndHctTonesRatherThanRawSwatches() {
        val seeds = listOf(Color.Red, Color.Blue, Color.Green, Color.Yellow, Color.Magenta).map { it.toArgb() }
        val scheme = SchemeContent(Hct.fromInt(seeds.first()), true, 0.0, ColorSpec.SpecVersion.SPEC_2021)
        val one = amllArtworkPalette(seeds.take(1))
        val pair = amllArtworkPalette(seeds.take(2)).backdrop
        val expanded = amllArtworkPalette(seeds).backdrop
        assertEquals(Color.Red, one.accent)
        assertEquals(Color(scheme.neutralVariantPalette.tone(20)), one.backdrop.base)
        assertEquals(Color(scheme.secondaryPalette.tone(32)), one.backdrop.washes[2])
        assertEquals(pair.base, expanded.base)
        assertEquals(pair.washes.take(2), expanded.washes.take(2))
        assertEquals(Color(TonalPalette.fromInt(seeds[1]).tone(34)), expanded.washes[0])
        assertEquals(Color(scheme.primaryPalette.tone(30)), expanded.washes[1])
        assertEquals(Color(TonalPalette.fromInt(seeds[2]).tone(32)), expanded.washes[2])
        assertEquals(Color(TonalPalette.fromInt(seeds[3]).tone(28)), expanded.washes[3])
        assertEquals(Color(TonalPalette.fromInt(seeds[4]).tone(32)), expanded.washes[4])
        assertEquals(listOf(Color.Transparent, Color.Transparent), pair.washes.takeLast(2))
    }

    @Test
    fun emptySeedListStaysNeutral() {
        val neutral = amllArtworkPalette(emptyList())
        assertNull(neutral.accent)
        for (color in listOf(neutral.backdrop.base) + neutral.backdrop.washes) {
            assertEquals(color.red, color.green)
            assertEquals(color.green, color.blue)
        }
    }

    @Test
    fun brightArtAndTrackBlendsKeepWhiteControlsLegible() {
        val colors = listOf(Color.White, Color.Red, Color.Green, Color.Blue, Color.Yellow, Color.Black, Color.Cyan)
        val plans = colors.indices.map { start ->
            amllArtworkPalette(List(5) { colors[(start + it) % colors.size].toArgb() }).backdrop
        } + amllArtworkPalette(emptyList()).backdrop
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
    fun motionReachesAQuarterCycleInTwoAndAHalfSecondsWithoutJumpingOverStalls() {
        var phase = 0f
        repeat(100) { phase = advanceAmllBackdropPhase(phase, frameDeltaNanos = 25_000_000L) }
        assertEquals(0.25f, phase, 0.00001f)
        assertEquals(phase, advanceAmllBackdropPhase(phase, frameDeltaNanos = -1L))
        assertEquals(phase + 0.0064f, advanceAmllBackdropPhase(phase, frameDeltaNanos = 20_000_000_000L))
        assertEquals(0.002f, advanceAmllBackdropPhase(0.998f, frameDeltaNanos = 40_000_000L), 0.00001f)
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
