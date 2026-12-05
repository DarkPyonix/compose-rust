@file:OptIn(androidx.compose.ui.InternalComposeUiApi::class)

package dev.darkpyonix.composerust.test

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asComposeCanvas
import androidx.compose.ui.input.pointer.isAltPressed
import androidx.compose.ui.input.pointer.isShiftPressed
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.scene.CanvasLayersComposeScene
import androidx.compose.ui.scene.ComposeScene
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntSize
import dev.darkpyonix.composerust.ui.platform.NativePlatformContext
import dev.darkpyonix.composerust.ui.platform.NativeSemantics
import dev.darkpyonix.composerust.ui.platform.NativeTextInput
import dev.darkpyonix.composerust.ui.platform.WindowModifiers
import dev.darkpyonix.composerust.ui.platform.receive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import org.jetbrains.skia.Surface
import org.thisisthepy.compose.window.ModifierKeys
import org.thisisthepy.compose.window.WindowEvent

/**
 * A modifier key pressed on its own reaches the scene's `WindowInfo.keyboardModifiers`, with no
 * pointer move after it and no focused field to take the key. A code editor deciding what a
 * hover shows reads it there: Alt held switches the debug hover to the language hover, and
 * letting go switches it back. Every window hands over a modifier alone as a key in AppKit's
 * numbering with NSEvent's bits, so the macOS, X11 and Windows windows are one case here.
 */
class WindowModifiersTest {

    /** A scene standing on [NativePlatformContext], as the native windows build theirs. */
    private class Window {
        val modifiers = WindowModifiers()
        val context = NativePlatformContext(
            size = { IntSize(100, 100) },
            textInput = NativeTextInput(),
            semantics = NativeSemantics { },
            setCursor = { },
            keyboardModifiers = { modifiers.value },
        )
        val scene: ComposeScene = CanvasLayersComposeScene(
            density = Density(1f),
            size = IntSize(100, 100),
            coroutineContext = Dispatchers.Unconfined,
            platformContext = context,
        )
        private val surface = Surface.makeRasterN32Premul(100, 100)

        /** What composition last read as Alt held. */
        var composedAlt: Boolean? = null

        init {
            scene.setContent {
                val alt = LocalWindowInfo.current.keyboardModifiers.isAltPressed
                SideEffect { composedAlt = alt }
                Box(Modifier.fillMaxSize())
            }
            frame()
        }

        /** What the window does with one event it heard. */
        fun hear(event: WindowEvent) {
            modifiers.heard(event)
            scene.receive(event)
            frame()
        }

        fun frame() {
            Snapshot.sendApplyNotifications()
            scene.render(surface.canvas.asComposeCanvas(), 0L)
        }
    }

    private fun key(kind: Int, keyCode: Int, modifiers: Int) =
        WindowEvent(kind, 0f, 0f, 0, modifiers, keyCode, 0, "")

    @Test
    fun fr38_held_alt_reaches_window_info_without_a_pointer_move() {
        val window = Window()
        try {
            assertFalse(window.context.windowInfo.keyboardModifiers.isAltPressed)

            window.hear(key(WindowEvent.KEY_DOWN, ModifierKeys.OPTION, ModifierKeys.OPTION_BIT))
            assertTrue(window.context.windowInfo.keyboardModifiers.isAltPressed, "Alt went down and the window did not say so")
            assertEquals(true, window.composedAlt, "LocalWindowInfo did not recompose with Alt held")

            window.hear(key(WindowEvent.KEY_UP, ModifierKeys.OPTION, 0))
            assertFalse(window.context.windowInfo.keyboardModifiers.isAltPressed, "Alt was let go and still reads as held")
            assertEquals(false, window.composedAlt)
        } finally {
            window.scene.close()
        }
    }

    @Test
    fun fr38_held_alt_is_let_go_when_the_window_loses_the_keyboard() {
        val window = Window()
        try {
            window.hear(key(WindowEvent.KEY_DOWN, ModifierKeys.RIGHT_OPTION, ModifierKeys.OPTION_BIT))
            assertTrue(window.context.windowInfo.keyboardModifiers.isAltPressed)

            // Its release goes to whichever window has the keyboard by then, never to this one.
            window.modifiers.follow(focused = false)
            window.frame()
            assertFalse(window.context.windowInfo.keyboardModifiers.isAltPressed, "Alt stayed held after the window lost the keyboard")
            assertEquals(false, window.composedAlt)

            // Still unfocused: only the change to unfocused lets go, so a pointer over the window
            // reports what the platform says is held.
            window.modifiers.follow(focused = false)
            window.hear(WindowEvent(WindowEvent.POINTER_MOVE, 10f, 10f, 0, ModifierKeys.SHIFT_BIT, 0, 0, ""))
            assertTrue(window.context.windowInfo.keyboardModifiers.isShiftPressed)
            window.modifiers.follow(focused = false)
            assertTrue(window.context.windowInfo.keyboardModifiers.isShiftPressed)
        } finally {
            window.scene.close()
        }
    }
}
