@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package dev.darkpyonix.composerust.ui.platform

import androidx.compose.runtime.CompositionLocalProvider
import dev.darkpyonix.composerust.foundation.LocalNativeViewWindow
import dev.darkpyonix.composerust.foundation.NativeRect
import dev.darkpyonix.composerust.foundation.NativeHole
import dev.darkpyonix.composerust.foundation.NativeViewPlatform
import dev.darkpyonix.composerust.foundation.NativeViewWindow
import dev.darkpyonix.composerust.runtime.ComposeRustContent
import dev.darkpyonix.composerust.runtime.ComposeRustHost
import dev.darkpyonix.composerust.runtime.Zoom
import dev.darkpyonix.composerust.test.FRAME_BUDGET_PAIRS
import dev.darkpyonix.composerust.test.FramePair
import dev.darkpyonix.composerust.test.NativeViewPage
import dev.darkpyonix.composerust.test.medianScrollingFrameMs
import dev.darkpyonix.composerust.test.recordFrameBudget
import dev.darkpyonix.composerust.tooling.FakeHostConnection
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.TimeSource
import kotlinx.cinterop.toKString
import org.thisisthepy.compose.window.WindowConfig
import platform.posix.getenv
import x11.XCloseDisplay
import x11.XCreateSimpleWindow
import x11.XDefaultRootWindow
import x11.XDestroyWindow
import x11.XOpenDisplay
import x11.XSync

/**
 * What four native views cost a frame of a scrolling page in a real X11 window, against the
 * same page with plain boxes in their places. A frame's time is the turn of the window that
 * drew it, from the events to the frame handed to the server, without the wait for events
 * before it.
 */
class LinuxNativeViewFrameCostTest {
    /** The window's slot, counting how often the page moved a view. */
    private class CountingSlot(private val inner: NativeViewWindow) : NativeViewWindow by inner {
        var placed = 0

        override fun setFrameAndVisibleRegion(id: Int, frame: NativeRect, clip: NativeRect?, holes: List<NativeHole>) {
            placed++
            inner.setFrameAndVisibleRegion(id, frame, clip, holes)
        }
    }

    private fun hasDisplay(): Boolean {
        if (!getenv("DISPLAY")?.toKString().isNullOrEmpty()) return true
        assertTrue(getenv("CI") == null, "no DISPLAY under CI, so the cost of native views was not measured")
        return false
    }

    /** The median frame time of the page with [handles] in it, 0 for a plain box. */
    private fun measure(handles: List<Long>): Double {
        val connection = FakeHostConnection(NativeViewPage.timedPage(handles.first(), handles.drop(1)))
        val host = ComposeRustHost(connection)
        host.start()
        val work = mainForTests()
        val window = assertNotNull(
            LinuxWindow.open(WindowConfig(title = "fr81 frame cost", width = 480, height = 320), work, Zoom()),
            "no window on a display that is there",
        )
        val slot = CountingSlot(window.nativeViewWindow)
        try {
            window.setContent {
                CompositionLocalProvider(LocalNativeViewWindow provides slot) { ComposeRustContent(host) }
            }

            /** One turn of the loop; how long it took if it drew. */
            fun turn(): Long? {
                window.x11.pump(FRAME_WAIT_MILLIS)
                window.pollFocus()
                val woken = work.takeWake()
                work.runPending()
                val drawn = window.framesDrawn
                val begun = TimeSource.Monotonic.markNow()
                window.processTurn(woken)
                return if (window.framesDrawn > drawn) begun.elapsedNow().inWholeNanoseconds else null
            }
            repeat(40) { turn() }
            slot.placed = 0
            val median = medianScrollingFrameMs(
                scale = window.x11.measure().scale.toDouble(),
                send = { mutation ->
                    connection.scheduleFrame(listOf(mutation))
                    host.renderFrame(0L)
                },
                turn = ::turn,
            )
            if (handles.any { it != 0L }) assertTrue(slot.placed > 0, "the scroll moved no native view")
            return median
        } finally {
            window.close()
            host.shutdown()
        }
    }

    @Test
    fun fr81_native_views_stay_inside_the_frame_budget_linux() {
        if (!hasDisplay()) return
        val display = assertNotNull(XOpenDisplay(null), "the display does not open")
        NativeViewPlatform.available = true
        try {
            val pairs = List(FRAME_BUDGET_PAIRS) {
                val without = measure(List(4) { 0L })
                // Another client's windows, as a Host's toolkit makes them.
                val views = List(4) {
                    XCreateSimpleWindow(display, XDefaultRootWindow(display), 0, 0, 10u, 10u, 0u, 0uL, 0xFF0000uL)
                }
                XSync(display, 0)
                val with = measure(views.map { it.toLong() })
                views.forEach { XDestroyWindow(display, it) }
                XSync(display, 0)
                FramePair(without, with)
            }
            recordFrameBudget("linux", "wall time", pairs, judged = getenv("CI") == null)
        } finally {
            NativeViewPlatform.available = false
            XCloseDisplay(display)
        }
    }
}

/** The longest a turn waits for the server, in milliseconds: a frame at 60 a second. */
private const val FRAME_WAIT_MILLIS = 16L
