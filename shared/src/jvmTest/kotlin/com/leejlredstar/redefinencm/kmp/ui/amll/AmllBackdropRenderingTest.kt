package com.leejlredstar.redefinencm.kmp.ui.amll

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import org.jetbrains.skia.Bitmap
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalComposeUiApi::class)
class AmllBackdropRenderingTest {
    @Test
    fun drawsOpaqueColorAndStopsDriftingWhenPausedHiddenOrReduced() {
        val owner = object : LifecycleOwner {
            override val lifecycle = LifecycleRegistry.createUnsafe(this)
        }
        owner.lifecycle.currentState = Lifecycle.State.STARTED
        val seeds = listOf(Color.Red, Color.Blue, Color.Green, Color.Yellow, Color.Magenta).map { it.toArgb() }
        val colors = amllArtworkPalette(seeds).backdrop
        var playing by mutableStateOf(true)
        var reducedMotion by mutableStateOf(false)
        val scene = ImageComposeScene(width = 240, height = 400) {
            CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                MaterialTheme {
                    AmllArtworkBackdrop(colors, playing, reducedMotion, Modifier.fillMaxSize())
                }
            }
        }
        var frameTime = 0L
        fun nextFrame(): org.jetbrains.skia.Image {
            frameTime += 16_000_000L
            return scene.render(frameTime)
        }
        fun render(frames: Int): List<Int> {
            repeat(frames - 1) { nextFrame().close() }
            return nextFrame().use { image ->
                Bitmap.makeFromImage(image).use { pixels ->
                    listOf(pixels.getColor(0, 0), pixels.getColor(99, 178), pixels.getColor(239, 399))
                }
            }
        }
        try {
            val initial = render(2)
            assertTrue(initial.all { it ushr 24 == 0xff })
            assertTrue(initial.distinct().size > 1)
            assertNotEquals(initial, render(48))

            playing = false
            assertEquals(render(3), render(24))
            playing = true
            assertNotEquals(render(3), render(48))

            owner.lifecycle.currentState = Lifecycle.State.CREATED
            assertEquals(render(3), render(24))
            owner.lifecycle.currentState = Lifecycle.State.STARTED
            assertNotEquals(render(3), render(48))

            reducedMotion = true
            assertEquals(render(3), render(24))
        } finally {
            scene.close()
        }
    }
}
