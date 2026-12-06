package com.leejlredstar.redefinencm.kmp.ui.amll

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
        assertEquals(5, palette.backdrop.patches.distinct().size)
        for (shade in palette.backdrop.floor + palette.backdrop.patches) {
            val hct = Hct.fromInt(shade.toArgb())
            assertTrue(abs(hct.hue - source.hue) < 8.0, "Unexpected hue ${hct.hue}")
            assertTrue(hct.chroma < source.chroma)
        }
        assertEquals(Color(TonalPalette.fromHueAndChroma(source.hue, 26.0).tone(39)), palette.backdrop.patches.first())
    }

    @Test
    fun eachAdditionalCoverColorSuppliesAMovingPatch() {
        val colors = listOf(Color.Blue, Color.Yellow, Color.Green, Color.Magenta, Color.Cyan)
        val one = amllArtworkPalette(listOf(colors.first().toArgb())).backdrop
        val expanded = amllArtworkPalette(colors.map { it.toArgb() }).backdrop
        assertEquals(one.patches.first(), expanded.patches.first())
        assertEquals(5, expanded.patches.size)
        for (i in colors.indices) {
            val source = Hct.fromInt(colors[i].toArgb())
            val rendered = Hct.fromInt(expanded.patches[i].toArgb())
            val hueGap = abs(source.hue - rendered.hue)
            assertTrue(minOf(hueGap, 360.0 - hueGap) < 8.0, "Patch $i changed the cover hue")
        }
    }

    @Test
    fun emptySeedListStaysNeutralAndHasTonalContrastForMovement() {
        val neutral = amllArtworkPalette(emptyList())
        assertNull(neutral.accent)
        for (color in neutral.backdrop.floor + neutral.backdrop.patches) {
            assertEquals(color.red, color.green)
            assertEquals(color.green, color.blue)
        }
        assertTrue(neutral.backdrop.patches.minOf { it.luminance() } > neutral.backdrop.floor.maxOf { it.luminance() } * 2)
    }

    @Test
    fun brightArtAndTrackBlendsKeepWhiteControlsLegible() {
        val colors = listOf(Color.White, Color.Red, Color.Green, Color.Blue, Color.Yellow, Color.Black, Color.Cyan)
        val plans = colors.indices.map { start ->
            amllArtworkPalette(List(5) { colors[(start + it) % colors.size].toArgb() }).backdrop
        } + amllArtworkPalette(emptyList()).backdrop
        for (from in plans) for (to in plans) for (fraction in listOf(0f, 0.25f, 0.5f, 0.75f, 1f)) {
            val (floor, patches) = from.blendTo(to, fraction)
            for (base in floor) for (alpha in listOf(0f, 0.25f, 0.5f, 0.75f, 1f)) {
                var fill = base
                for (patch in patches.asReversed()) {
                    fill = patch.copy(alpha = alpha).compositeOver(fill)
                    assertTrue(contrastRatio(Color.White.copy(alpha = 0.78f), fill) >= 4.5f, "Unreadable over $fill")
                }
            }
        }
    }

    @Test
    fun aNewLightFadesInWithoutDarkeningItsHue() {
        assertEquals(Color.Blue.copy(alpha = 0.5f), blendAmllBackdropColor(Color.Transparent, Color.Blue, 0.5f))
        assertEquals(Color.Blue.copy(alpha = 0.5f), blendAmllBackdropColor(Color.Blue, Color.Transparent, 0.5f))
    }

    @Test
    fun elapsedPlaybackTimeDoesNotLoopOrJumpOverStalls() {
        val clock = AmllBackdropClock(1.0)
        repeat(500) { clock.advance(frameDeltaNanos = 25_000_000L, targetSpeed = 1.0) }
        assertEquals(12_500_000_000L, clock.elapsedNanos)
        assertEquals(12_500_000_000L, clock.advance(frameDeltaNanos = -1L, targetSpeed = 1.0))
        assertEquals(12_564_000_000L, clock.advance(frameDeltaNanos = 20_000_000_000L, targetSpeed = 1.0))
    }

    @Test
    fun driftSpeedFollowsBpmWithoutWildExtremes() {
        assertEquals(0.6, amllBackdropSpeed(72.0))
        assertEquals(1.0, amllBackdropSpeed(120.0))
        assertEquals(1.25, amllBackdropSpeed(150.0))
        assertEquals(1.6, amllBackdropSpeed(240.0))
        assertEquals(1.0, amllBackdropSpeed(null))
        assertEquals(1.0, amllBackdropSpeed(Double.NaN))
        assertEquals(1.0, amllBackdropSpeed(Double.POSITIVE_INFINITY))
        assertEquals(1.0, amllBackdropSpeed(0.0))
    }

    @Test
    fun tempoChangesOnlyTheNewDeltaAndEasesIntoTheNewSpeed() {
        val clock = AmllBackdropClock(amllBackdropSpeed(72.0))
        repeat(100) { clock.advance(20_000_000L, amllBackdropSpeed(72.0)) }
        val atChange = clock.elapsedNanos
        assertEquals(1_200_000_000L, atChange)
        val fast = amllBackdropSpeed(150.0)
        assertEquals(atChange, clock.advance(0, fast))
        val next = clock.advance(20_000_000L, fast)
        assertTrue(next - atChange in 12_000_001L until 20_000_000L)
        assertTrue(clock.speed in 0.6..fast)
        repeat(120) { clock.advance(20_000_000L, fast) }
        assertEquals(fast, clock.speed, 0.001)
        assertTrue(clock.advance(20_000_000L, fast) - atChange > 2_700_000_000L)
    }

    @Test
    fun patchesDriftIndependentlyWithoutReturningToTheOldTenSecondLoop() {
        val start = AmllBackdropPatches.mapIndexed { index, patch -> patch.centerAt(0L, 4286 + index) }
        val later = AmllBackdropPatches.mapIndexed { index, patch -> patch.centerAt(10_000_000_000L, 4286 + index) }
        val offsets = start.zip(later) { a, b -> b - a }
        assertEquals(5, offsets.distinct().size)
        assertTrue(offsets.all { it.getDistance() > 0.03f })
        for (patch in AmllBackdropPatches) {
            assertTrue((patch.centerAt(0L, 4286) - patch.centerAt(0L, 8221)).getDistance() > 0.03f)
        }
    }

    @Test
    fun splinesStayOnScreenAndTurnWithoutAJumpInPositionOrVelocity() {
        val step = 1_000_000L
        for ((index, patch) in AmllBackdropPatches.withIndex()) {
            val seed = 4286 + index
            for (knot in 1..20) {
                val time = knot * patch.segmentNanos
                val a = patch.centerAt(time - step, seed)
                val b = patch.centerAt(time, seed)
                val c = patch.centerAt(time + step, seed)
                assertTrue((b - a).getDistance() < 0.001f)
                assertTrue((c - b * 2f + a).getDistance() < 0.00001f)
            }
            for (tick in 0..200) {
                val center = patch.centerAt(tick * 200_000_000L, seed)
                assertTrue(center.x in 0.059f..0.941f && center.y in 0.059f..0.941f)
            }
        }
    }
}
