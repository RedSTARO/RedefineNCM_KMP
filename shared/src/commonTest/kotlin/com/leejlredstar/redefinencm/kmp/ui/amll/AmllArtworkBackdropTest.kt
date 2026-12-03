package com.leejlredstar.redefinencm.kmp.ui.amll

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import com.leejlredstar.redefinencm.kmp.ui.theme.contrastRatio
import com.leejlredstar.redefinencm.kmp.util.materialArtworkSeeds
import com.materialkolor.hct.Hct
import com.materialkolor.palettes.TonalPalette
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AmllArtworkBackdropTest {
    @Test
    fun blueArtworkDoesNotGenerateAnUnrelatedVioletWash() {
        val blue = 0xff2266bb.toInt()
        val seeds = checkNotNull(materialArtworkSeeds(32, 32) { _, _ -> blue })
        assertEquals(listOf(blue), seeds)
        val source = Hct.fromInt(blue)
        val palette = amllArtworkPalette(seeds)
        assertEquals(Color(blue), palette.accent)
        // A CONTENT scheme's tertiary for this cover is violet; all of our shades keep the
        // sampled blue hue, with less chroma at the same hue rather than a new accent color.
        for (shade in palette.backdrop.floor + palette.backdrop.light) {
            val hct = Hct.fromInt(shade.toArgb())
            assertTrue(abs(hct.hue - source.hue) < 8.0, "Unexpected hue ${hct.hue}")
            assertTrue(hct.chroma < source.chroma)
        }
        assertEquals(Color(TonalPalette.fromHueAndChroma(source.hue, 26.0).tone(39)), palette.backdrop.light)
    }

    @Test
    fun additionalCoverColorsTintTheFloorWithoutChangingTheMovingLight() {
        val colors = listOf(Color.Blue, Color.Yellow, Color.Green, Color.Magenta, Color.Cyan)
        val one = amllArtworkPalette(listOf(colors.first().toArgb())).backdrop
        val expanded = amllArtworkPalette(colors.map { it.toArgb() }).backdrop
        assertEquals(one.light, expanded.light)
        assertEquals(one.floor.first(), expanded.floor.first())
        assertEquals(5, expanded.floor.size)
        for (i in 1..4) assertTrue(one.floor[i] != expanded.floor[i])
    }

    @Test
    fun emptySeedListStaysNeutralAndHasTonalContrastForMovement() {
        val neutral = amllArtworkPalette(emptyList())
        assertNull(neutral.accent)
        for (color in neutral.backdrop.floor + neutral.backdrop.light) {
            assertEquals(color.red, color.green)
            assertEquals(color.green, color.blue)
        }
        assertTrue(neutral.backdrop.light.luminance() > neutral.backdrop.floor.maxOf { it.luminance() } * 2)
    }

    @Test
    fun brightArtAndTrackBlendsKeepWhiteControlsLegible() {
        val colors = listOf(Color.White, Color.Red, Color.Green, Color.Blue, Color.Yellow, Color.Black, Color.Cyan)
        val plans = colors.indices.map { start ->
            amllArtworkPalette(List(5) { colors[(start + it) % colors.size].toArgb() }).backdrop
        } + amllArtworkPalette(emptyList()).backdrop
        for (from in plans) for (to in plans) for (fraction in listOf(0f, 0.25f, 0.5f, 0.75f, 1f)) {
            val (floor, light) = from.blendTo(to, fraction)
            for (base in floor) for (alpha in listOf(0f, 0.25f, 0.5f, 0.75f, 1f)) {
                val fill = light.copy(alpha = alpha).compositeOver(base)
                assertTrue(contrastRatio(Color.White.copy(alpha = 0.78f), fill) >= 4.5f, "Unreadable over $fill")
            }
        }
    }

    @Test
    fun aNewLightFadesInWithoutDarkeningItsHue() {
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
    fun lightMakesAVisiblePassWithinTheViewportAndLoopsSeamlessly() {
        for (size in listOf(Size(1200f, 600f), Size(400f, 900f))) {
            val start = amllBackdropLightCenter(0f, size)
            val end = amllBackdropLightCenter(1f, size)
            assertEquals(start.x, end.x, 0.001f)
            assertEquals(start.y, end.y, 0.001f)
            assertTrue(amllBackdropLightCenter(0.5f, size).x - start.x >= size.width * 0.5f)
            for (step in 0..20) {
                val point = amllBackdropLightCenter(step / 20f, size)
                assertTrue(point.x in (size.width * 0.19f)..(size.width * 0.81f))
                assertTrue(point.y in (size.height * 0.27f)..(size.height * 0.73f))
            }
        }
    }
}
