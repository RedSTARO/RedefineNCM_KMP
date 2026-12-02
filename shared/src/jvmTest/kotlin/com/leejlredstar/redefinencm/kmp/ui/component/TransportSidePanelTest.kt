package com.leejlredstar.redefinencm.kmp.ui.component

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getAllSemanticsNodes
import androidx.compose.ui.semantics.getOrNull
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalComposeUiApi::class)
class TransportSidePanelTest {
    @Test
    fun dialogOwnsKeyboardFocusAndExposesDialogAndPaneSemantics() {
        var open by mutableStateOf(false)
        var backgroundClicks = 0
        var panelClicks = 0
        var frameTime = 0L
        val backgroundFocus = FocusRequester()
        val scene = ImageComposeScene(width = 820, height = 520) {
            MaterialTheme {
                Box(Modifier.fillMaxSize()) {
                    Button(
                        onClick = { backgroundClicks++ },
                        modifier = Modifier.focusRequester(backgroundFocus).testTag("background"),
                    ) { Text("Background action") }
                    if (open) {
                        TransportSidePanel(title = "Queue test pane", onDismiss = { open = false }) {
                            Button(onClick = { panelClicks++ }, modifier = Modifier.testTag("panel-action")) {
                                Text("Panel action")
                            }
                        }
                    }
                }
            }
        }
        fun render(frames: Int) = repeat(frames) {
            frameTime += 16_000_000L
            scene.render(frameTime).close()
        }
        try {
            render(2)
            assertTrue(backgroundFocus.requestFocus())
            open = true
            render(36)
            val nodes = scene.semanticsOwners.flatMap { it.getAllSemanticsNodes(mergingEnabled = false) }
            assertTrue(nodes.any { it.config.contains(SemanticsProperties.IsDialog) })
            assertTrue(nodes.any { it.config.getOrNull(SemanticsProperties.PaneTitle) == "Queue test pane" })
            scene.press(Key.Tab)
            scene.press(Key.Spacebar)
            assertEquals(1, panelClicks)
            assertEquals(0, backgroundClicks)
            assertTrue(open)
            scene.press(Key.Escape)
            render(3)
            assertFalse(open)
        } finally {
            scene.close()
        }
    }

    // ImageComposeScene is public/experimental, but only its unstable desktop KeyEvent factory
    // constructs keyboard input without creating an AWT window or injecting system-wide events.
    @OptIn(InternalComposeUiApi::class)
    private fun ImageComposeScene.press(key: Key) {
        sendKeyEvent(KeyEvent(key, KeyEventType.KeyDown))
        sendKeyEvent(KeyEvent(key, KeyEventType.KeyUp))
    }
}
