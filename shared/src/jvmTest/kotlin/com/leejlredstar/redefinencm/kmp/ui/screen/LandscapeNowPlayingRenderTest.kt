package com.leejlredstar.redefinencm.kmp.ui.screen

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getAllSemanticsNodes
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import com.leejlredstar.redefinencm.kmp.i18n.strings
import com.leejlredstar.redefinencm.kmp.ui.amll.amllLyricViewport
import com.leejlredstar.redefinencm.kmp.ui.amll.amllNavigationBarOverlap
import com.leejlredstar.redefinencm.kmp.ui.amll.amllStatusBarOverlap
import com.leejlredstar.redefinencm.kmp.ui.theme.DarkColors
import com.leejlredstar.redefinencm.kmp.ui.theme.buildContentAccentPalette
import org.jetbrains.skia.Bitmap
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@OptIn(ExperimentalComposeUiApi::class)
class LandscapeNowPlayingRenderTest {
    @Test
    fun lyricsDrawIntoTheSystemBarsWhileControlsStayInSafePanes() {
        val safeOrigin = IntOffset(40, 28)
        val safeViewport = IntRect(0, 0, 920, 556)
        val panes = assertNotNull(landscapePlayerPanes(safeViewport, Density(1f), null, wideWindow = true))
        val statusBarOverlap = amllStatusBarOverlap(safeTop = safeOrigin.y, statusBarTop = 28, obstructedTop = 8)
        val navigationBarOverlap = amllNavigationBarOverlap(
            safeBottom = 600 - safeOrigin.y - safeViewport.height,
            chromeBottom = 16,
            obstructedBottom = 0,
        )
        val lyricViewport = amllLyricViewport(
            panes.lyrics,
            statusBarOverlap,
            fold = null,
            navigationBarOverlap = navigationBarOverlap,
        )
        val palette = buildContentAccentPalette(DarkColors.primaryContainer, DarkColors)
        var collapsed = 0
        val scene = ImageComposeScene(width = 1_000, height = 600, density = Density(1f)) {
            MaterialTheme(colorScheme = DarkColors) {
                LandscapeNowPlayingLayout(
                    panes = panes,
                    safeOrigin = safeOrigin,
                    lyricViewport = lyricViewport,
                    onBack = { collapsed++ },
                    onOpenLyrics = {},
                    onOpenQueue = {},
                    hasMedia = true,
                    palette = palette,
                    artwork = { Box(it) },
                    controls = { _, _, _ -> },
                    volume = {},
                    mute = {},
                    lyrics = { _, modifier -> Box(modifier.fillMaxSize().background(Color.Green)) },
                    modifier = Modifier.background(Color.Black),
                )
            }
        }
        try {
            val lyricLeft = safeOrigin.x + panes.lyrics.left
            scene.render().use { image ->
                Bitmap.makeFromImage(image).use { pixels ->
                    assertEquals(Color.Green.toArgb(), pixels.getColor(lyricLeft + 1, safeOrigin.y - 1))
                    assertEquals(Color.Black.toArgb(), pixels.getColor(lyricLeft - 1, safeOrigin.y - 1))
                    assertEquals(Color.Black.toArgb(), pixels.getColor(lyricLeft + 1, 7))
                    // The column runs to the window's bottom edge, not to the safe pane.
                    assertEquals(Color.Green.toArgb(), pixels.getColor(lyricLeft + 1, 592))
                    assertEquals(Color.Black.toArgb(), pixels.getColor(lyricLeft - 1, 592))
                }
            }
            val nodes = scene.semanticsOwners.flatMap { it.getAllSemanticsNodes(mergingEnabled = true) }
            fun bounds(label: String): Rect = nodes.single {
                label in it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
            }.boundsInRoot
            val collapse = bounds(strings.collapsePlayer)
            assertEquals(Rect(56f, 28f, 104f, 76f), collapse)
            val footer = bounds(strings.openLyrics)
            // The footer stays above the navigation bar even though the words run behind it.
            assertTrue(footer.left >= lyricLeft && footer.top > collapse.bottom && footer.bottom <= 584f)
            scene.sendPointerEvent(PointerEventType.Press, collapse.center, type = PointerType.Touch)
            scene.sendPointerEvent(PointerEventType.Release, collapse.center, type = PointerType.Touch)
            scene.render().close()
            assertEquals(1, collapsed)
        } finally {
            scene.close()
        }
    }
}
