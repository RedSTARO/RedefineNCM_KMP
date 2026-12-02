@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package com.leejlredstar.redefinencm.kmp

import androidx.compose.ui.input.key.Key
import com.leejlredstar.redefinencm.kmp.player.PlatformPlayer
import kotlin.JsFun

/**
 * The desktop window's keyboard shortcuts, in the browser page. A key reaches them only when the
 * app left it alone: Compose marks the key events it uses as handled (a focused button taking
 * Space, a dialog taking Esc), and keys typed into a text field are skipped outright.
 */
internal fun installWebKeyboardShortcuts(player: PlatformPlayer) {
    installWebShortcutListener { code, command, shift ->
        val key = when (code) {
            "Space" -> Key.Spacebar
            "ArrowLeft" -> Key.DirectionLeft
            "ArrowRight" -> Key.DirectionRight
            "ArrowUp" -> Key.DirectionUp
            "ArrowDown" -> Key.DirectionDown
            "KeyF" -> Key.F
            else -> null
        }
        key?.let { appShortcutFor(it, command, shift) }?.perform(player) ?: false
    }
}

@JsFun(
    """(onShortcut) => {
        let spaceArmed = false;
        const typing = event => event.target instanceof HTMLElement &&
            (event.target.isContentEditable || /^(INPUT|TEXTAREA|SELECT|BUTTON)$/.test(event.target.tagName));
        window.addEventListener("blur", () => { spaceArmed = false; });
        window.addEventListener("keydown", event => {
            if (event.code === "Space") {
                if (!event.repeat) {
                    spaceArmed = !event.defaultPrevented && !event.isComposing && !event.altKey &&
                        !event.ctrlKey && !event.metaKey && !event.shiftKey && !typing(event);
                }
                if (spaceArmed && !event.defaultPrevented) event.preventDefault();
                return;
            }
            if (event.defaultPrevented || event.isComposing || event.altKey || typing(event)) return;
            // Holding an arrow keeps seeking; other shortcuts are one-shot.
            if (event.repeat && !event.code.startsWith("Arrow")) return;
            if (event.code === "Escape") {
                // The page's back handlers answer the browser's back button; Esc goes the same
                // way, but only while one is there to answer, or it would leave the site.
                if (globalThis.__redefineNcmBackState?.handlers.size > 0) {
                    event.preventDefault();
                    history.back();
                }
                return;
            }
            if (onShortcut(event.code, event.ctrlKey || event.metaKey, event.shiftKey)) {
                event.preventDefault();
            }
        });
        window.addEventListener("keyup", event => {
            if (event.code !== "Space") return;
            const armed = spaceArmed;
            spaceArmed = false;
            if (armed && !event.defaultPrevented && !event.isComposing && !event.altKey &&
                !event.ctrlKey && !event.metaKey && !event.shiftKey && !typing(event) &&
                onShortcut(event.code, false, false)) event.preventDefault();
        });
    }""",
)
private external fun installWebShortcutListener(onShortcut: (String, Boolean, Boolean) -> Boolean)
