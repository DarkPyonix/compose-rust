@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package dev.darkpyonix.composerust.test

import dev.darkpyonix.composerust.protocol.HostEvent
import dev.darkpyonix.composerust.protocol.Mutation
import dev.darkpyonix.composerust.protocol.PropertyKind
import dev.darkpyonix.composerust.protocol.PropertyValue
import dev.darkpyonix.composerust.protocol.WidgetKind
import dev.darkpyonix.composerust.runtime.ComposeRustContent
import dev.darkpyonix.composerust.runtime.ComposeRustHost
import dev.darkpyonix.composerust.runtime.HostConnection
import dev.darkpyonix.composerust.ui.platform.FrameRequestSource
import dev.darkpyonix.composerust.ui.platform.MacosPlatformWindow
import dev.darkpyonix.composerust.ui.platform.MacosWindowBackend
import dev.darkpyonix.composerust.ui.platform.PlatformWindowConfig
import dev.darkpyonix.composerust.ui.platform.PlatformWindowListener
import dev.darkpyonix.composerust.ui.platform.ScreenBounds
import dev.darkpyonix.composerust.ui.platform.startSingleWindowTurns
import org.thisisthepy.compose.window.MacosAx
import org.thisisthepy.compose.window.macos.MacosWindow
import org.thisisthepy.compose.window.macos.accessibilitySnapshot
import platform.AppKit.NSApplication
import platform.AppKit.NSWorkspace
import platform.Foundation.NSDate
import platform.Foundation.NSDefaultRunLoopMode
import platform.Foundation.NSRunLoop
import platform.Foundation.dateWithTimeIntervalSinceNow
import platform.Foundation.runMode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

private class OneLabelHost(private val label: String) : HostConnection {
    override fun init(onMutation: (Mutation) -> Unit) {
        onMutation(Mutation.Create(1, WidgetKind.Column))
        onMutation(Mutation.Insert(0, 1, -1))
        onMutation(Mutation.Create(2, WidgetKind.Button))
        onMutation(Mutation.SetProp(2, PropertyKind.Text, PropertyValue.Text(label)))
        onMutation(Mutation.SetProp(2, PropertyKind.OnClick, PropertyValue.Integer(1L)))
        onMutation(Mutation.Insert(1, 2, -1))
    }

    override fun dispatchEvent(event: HostEvent, onMutation: (Mutation) -> Unit): Long = 0

    override fun renderFrame(frameTimeNanos: Long, onMutation: (Mutation) -> Unit) {}

    override fun shutdown() {}
}

private object QuietListener : PlatformWindowListener {
    override fun onCloseRequested() {}
    override fun onFocusChanged(focused: Boolean) {}
    override fun onMoved(bounds: ScreenBounds) {}
    override fun onFollowEnded(cancelled: Boolean) {}
}

private fun turnLoop(seconds: Double) {
    NSRunLoop.currentRunLoop.runMode(NSDefaultRunLoopMode, beforeDate = NSDate.dateWithTimeIntervalSinceNow(seconds))
}

private fun turnLoopUntil(turns: Int = 60, until: () -> Boolean) {
    var n = 0
    while (!until() && n < turns) {
        turnLoop(0.05)
        n++
    }
}

private fun readerSees(label: String): Boolean =
    accessibilitySnapshot().nodes.any { it.role == MacosAx.BUTTON && it.label == label && it.width > 0.0 }

/**
 * A window turns reader listening on only when a reader asks for its tree (or VoiceOver is
 * on), and describes the tree at most once a frame: the scene's own turn does it, and
 * nothing describes again after a draw.
 */
class MacosAccessibilityUpdateTest {
    private val voiceOver: Boolean get() = NSWorkspace.sharedWorkspace.voiceOverEnabled

    @Test
    fun nfr9_accessibility_startup_does_not_latch_reader_listening_single_window() {
        NSApplication.sharedApplication()
        val host = ComposeRustHost(OneLabelHost("single latch"))
        host.start(FrameRequestSource())
        val window = MacosWindow(name = "single latch", width = 320, height = 200)
        @Suppress("DEPRECATION")
        window.setContent { ComposeRustContent(host) }
        var drawn = 0
        window.onFrameDrawn = { _, _ -> drawn++ }
        val turns = startSingleWindowTurns(window)
        try {
            turnLoopUntil { drawn > 0 }
            turnLoop(0.2)
            assertTrue(drawn > 0, "the window draws before the check")
            assertEquals(voiceOver, window.accessibilityActive, "frames drawn with no reader must leave listening off")
            // A reader turning on later: its first query for the window's children turns
            // listening on and is answered with the whole tree.
            turnLoopUntil { readerSees("single latch") }
            assertTrue(readerSees("single latch"), "a reader's first query finds the tree")
            assertTrue(window.accessibilityActive, "a reader's query turns listening on")
        } finally {
            turns.invalidate()
            window.host?.close()
            window.window.close()
            turnLoop(0.05)
        }
    }

    @Test
    fun nfr9_accessibility_startup_does_not_latch_reader_listening_multi_window() {
        NSApplication.sharedApplication()
        val host = ComposeRustHost(OneLabelHost("multi latch"))
        host.start(FrameRequestSource())
        val backend = MacosWindowBackend(scene = { _, _, _, _ -> { ComposeRustContent(host) } })
        val opened = assertNotNull(
            backend.open(PlatformWindowConfig(nodeId = 0, title = "multi latch", width = 320f, height = 200f), QuietListener),
        )
        try {
            val window = opened as MacosPlatformWindow
            turnLoop(0.3)
            assertEquals(voiceOver, window.accessibilityActive, "opening a window must leave listening off")
            turnLoopUntil { readerSees("multi latch") }
            assertTrue(readerSees("multi latch"), "a reader's first query finds the tree")
            assertTrue(window.accessibilityActive, "a reader's query turns listening on")
        } finally {
            opened.close()
            turnLoop(0.05)
        }
    }

    @Test
    fun nfr9_accessibility_describes_at_most_once_per_frame_single_window() {
        NSApplication.sharedApplication()
        val host = ComposeRustHost(OneLabelHost("single once"))
        host.start(FrameRequestSource())
        val window = MacosWindow(name = "single once", width = 320, height = 200)
        @Suppress("DEPRECATION")
        window.setContent { ComposeRustContent(host) }
        val own: (Int, Int) -> Unit = { _, _ -> }
        window.onFrameDrawn = own
        val turns = startSingleWindowTurns(window)
        try {
            // The turn already describes once a frame; a hook on the drawn frame would be a
            // second describe of the same frame.
            assertSame(own, window.onFrameDrawn, "starting the turns must not hang a describe on the drawn frame")
        } finally {
            turns.invalidate()
            window.host?.close()
            window.window.close()
            turnLoop(0.05)
        }
    }

    @Test
    fun nfr9_accessibility_describes_at_most_once_per_frame_multi_window() {
        NSApplication.sharedApplication()
        val host = ComposeRustHost(OneLabelHost("multi once"))
        host.start(FrameRequestSource())
        var created: MacosWindow? = null
        var hookAtCreation: ((Int, Int) -> Unit)? = null
        val backend = MacosWindowBackend(scene = { _, window, _, _ ->
            created = window
            hookAtCreation = window.onFrameDrawn;
            { ComposeRustContent(host) }
        })
        val opened = assertNotNull(
            backend.open(PlatformWindowConfig(nodeId = 0, title = "multi once", width = 320f, height = 200f), QuietListener),
        )
        try {
            val window = assertNotNull(created, "the backend hands the scene its window")
            assertSame(hookAtCreation, window.onFrameDrawn, "opening a window must not hang a describe on the drawn frame")
        } finally {
            opened.close()
            turnLoop(0.05)
        }
    }
}
