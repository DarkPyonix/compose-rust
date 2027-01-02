@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package dev.darkpyonix.composerust.test

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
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
import kotlinx.cinterop.useContents
import org.thisisthepy.compose.window.AccessibleElement
import org.thisisthepy.compose.window.MacosAx
import org.thisisthepy.compose.window.macos.AxElement
import org.thisisthepy.compose.window.macos.MacosWindow
import org.thisisthepy.compose.window.macos.accessibilitySnapshot
import platform.AppKit.NSAccessibilityProtocol
import platform.AppKit.NSApplication
import platform.AppKit.NSWorkspace
import platform.AppKit.voiceOverEnabled
import platform.Foundation.NSDate
import platform.Foundation.NSDefaultRunLoopMode
import platform.Foundation.NSRunLoop
import platform.Foundation.NSThread
import platform.Foundation.dateWithTimeIntervalSinceNow
import platform.Foundation.runMode
import kotlin.math.abs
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

/** Every element under [root], asked the way a reader asks: each one for its children. */
private fun readerElements(root: Any?, into: MutableList<AxElement> = ArrayList()): List<AxElement> {
    if (root is AxElement) into += root
    for (child in (root as? NSAccessibilityProtocol)?.accessibilityChildren().orEmpty()) readerElements(child, into)
    return into
}

/** The reader's elements of [window] by label, with what each was last told. */
private fun readerByLabel(window: MacosWindow): Map<String, Pair<AxElement, AccessibleElement>> =
    readerElements(window.window.contentView).associate { it.element.label to (it to it.element) }

/** Opens a single window on [content], with its turns running, and closes it after [body]. */
private fun singleWindow(name: String, content: @Composable () -> Unit, body: (MacosWindow) -> Unit) {
    NSApplication.sharedApplication()
    val window = MacosWindow(name = name, width = 420, height = 300)
    @Suppress("DEPRECATION")
    window.setContent(content)
    val turns = startSingleWindowTurns(window)
    try {
        body(window)
    } finally {
        turns.invalidate()
        window.host?.close()
        window.window.close()
        turnLoop(0.05)
    }
}

/**
 * A window turns reader listening on only when a reader asks for its tree (or VoiceOver is
 * on), describes the tree at most once a frame, sends a reader only what changed, and answers
 * its questions on the scene's thread with where things are drawn now.
 */
class MacosAccessibilityUpdateTest {
    private val voiceOver: Boolean get() = NSWorkspace.sharedWorkspace.voiceOverEnabled

    @Test
    fun nfr9_accessibility_startup_does_not_latch_reader_listening() {
        startupLeavesListeningOffInTheSingleWindow()
        startupLeavesListeningOffInAWindowOfSeveral()
    }

    @Test
    fun nfr9_accessibility_describes_at_most_once_per_frame() {
        singleWindowHangsNoDescribeOnTheDrawnFrame()
        windowOfSeveralHangsNoDescribeOnTheDrawnFrame()
    }

    private fun startupLeavesListeningOffInTheSingleWindow() {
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

    private fun startupLeavesListeningOffInAWindowOfSeveral() {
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

    private fun singleWindowHangsNoDescribeOnTheDrawnFrame() {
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

    private fun windowOfSeveralHangsNoDescribeOnTheDrawnFrame() {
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

    /**
     * A box that slides without end and says the same thing throughout. Once the reader has
     * the tree, nothing it holds is replaced: no element is made again and none is told
     * anything new, however many frames are drawn.
     */
    @Test
    fun nfr9_accessibility_animation_without_semantics_change_sends_nothing() {
        singleWindow("still animation", {
            val shift by rememberInfiniteTransition().animateFloat(
                initialValue = 0f,
                targetValue = 120f,
                animationSpec = infiniteRepeatable(tween(400), RepeatMode.Reverse),
            )
            Column {
                Box(Modifier.graphicsLayer { translationX = shift }.semantics { contentDescription = "sliding" }) {
                    BasicText("still")
                }
            }
        }) { window ->
            turnLoopUntil { "sliding" in readerByLabel(window) }
            val before = readerByLabel(window)
            assertTrue("sliding" in before, "the reader finds the sliding box, found: ${before.keys}")
            turnLoop(0.6)
            val after = readerByLabel(window)
            for ((label, held) in before) {
                val now = assertNotNull(after[label], "$label left the reader's tree while nothing about it changed")
                assertSame(held.first, now.first, "$label was made again while nothing about it changed")
                assertSame(held.second, now.second, "$label was sent again while nothing about it changed (it only moved)")
            }
        }
    }

    /**
     * A thousand lines, one of which changes its text. The reader is sent that one: the other
     * 999 keep the same element and are told nothing.
     */
    @Test
    fun nfr9_accessibility_one_node_change_updates_that_node_only() {
        val first = mutableStateOf("changing 0")
        singleWindow("one change", {
            Column {
                BasicText(first.value)
                for (row in 1 until 1000) BasicText("line $row")
            }
        }) { window ->
            turnLoopUntil { readerByLabel(window).size >= 1000 }
            val before = readerByLabel(window)
            assertTrue(before.size >= 1000, "the reader has all thousand lines, found ${before.size}")
            first.value = "changing 1"
            turnLoopUntil { "changing 1" in readerByLabel(window) }
            val after = readerByLabel(window)
            assertTrue("changing 1" in after, "the changed line reaches the reader")
            var resent = 0
            for (row in 1 until 1000) {
                val label = "line $row"
                val held = assertNotNull(before[label])
                val now = assertNotNull(after[label], "$label left the reader's tree")
                assertSame(held.first, now.first, "$label was made again")
                if (held.second !== now.second) resent++
            }
            assertEquals(0, resent, "$resent of the 999 unchanged lines were sent again")
        }
    }

    /**
     * Nobody reads the window while its screen fills and changes. The first question a reader
     * asks is answered with every element there is.
     */
    @Test
    fun nfr9_accessibility_first_reader_query_sees_the_whole_tree() {
        val first = mutableStateOf("changing 0")
        singleWindow("first query", {
            Column {
                BasicText(first.value)
                for (row in 1 until 300) BasicText("line $row")
            }
        }) { window ->
            var drawn = 0
            window.onFrameDrawn = { _, _ -> drawn++ }
            turnLoopUntil { drawn > 0 }
            for (step in 1..5) {
                first.value = "changing $step"
                turnLoop(0.05)
            }
            if (!voiceOver) assertTrue(!window.accessibilityActive, "nothing has asked yet, so nothing listens")
            val labels = accessibilitySnapshot().nodes.map { it.label }.toSet()
            assertTrue("changing 5" in labels, "the first query has the line as it is now")
            val missing = (1 until 300).count { "line $it" !in labels }
            assertEquals(0, missing, "the first query is missing $missing of 299 lines")
        }
    }

    /**
     * A reader's request reaches the scene on the scene's own thread, the main thread here,
     * which is what lets a bound be read from the node when it is asked for.
     */
    @Test
    fun nfr9_accessibility_macos_reader_query_arrives_on_the_scene_thread() {
        var sceneOnMain: Boolean? = null
        var pressOnMain: Boolean? = null
        singleWindow("reader thread", {
            SideEffect { sceneOnMain = NSThread.isMainThread }
            Box(
                Modifier.width(120.dp).height(40.dp)
                    .semantics { contentDescription = "ask me" }
                    .clickable { pressOnMain = NSThread.isMainThread },
            )
        }) { window ->
            turnLoopUntil { readerByLabel(window).containsKey("ask me") }
            val element = assertNotNull(readerByLabel(window)["ask me"], "the reader finds the control").first
            assertTrue(element.accessibilityPerformPress(), "the press is taken")
            turnLoopUntil { pressOnMain != null }
            assertEquals(true, sceneOnMain, "the scene composes on the main thread")
            assertEquals(sceneOnMain, pressOnMain, "the reader's press runs on the scene's thread")
        }
    }

    /**
     * A box whose width changes on every frame. Asked where it is at any moment, the reader is
     * told the width it was drawn with in that frame.
     */
    @Test
    fun nfr9_accessibility_bounds_are_read_when_asked_during_a_resize_animation() {
        var drawnWidth = -1
        singleWindow("resize animation", {
            val width by rememberInfiniteTransition().animateFloat(
                initialValue = 80f,
                targetValue = 320f,
                animationSpec = infiniteRepeatable(tween(500), RepeatMode.Reverse),
            )
            Box(
                Modifier.width(width.dp).height(40.dp)
                    .semantics { contentDescription = "growing" }
                    .onGloballyPositioned { drawnWidth = it.size.width },
            )
        }) { window ->
            val scale = window.window.backingScaleFactor
            turnLoopUntil { readerByLabel(window).containsKey("growing") }
            val widths = HashSet<Int>()
            repeat(20) {
                turnLoop(0.03)
                val element = assertNotNull(readerByLabel(window)["growing"], "the reader finds the box").first
                val asked = element.accessibilityFrame().useContents { size.width } * scale
                widths += drawnWidth
                assertTrue(
                    abs(asked - drawnWidth) <= 1.5,
                    "the reader was told a width of $asked px where the frame drew $drawnWidth px",
                )
            }
            assertTrue(widths.size > 3, "the box should have been drawn at several widths, saw $widths")
        }
    }
}
