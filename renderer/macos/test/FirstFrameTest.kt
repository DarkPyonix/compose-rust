package dev.darkpyonix.composerust.test

import kotlin.time.Duration
import kotlin.time.TimeSource
import org.thisisthepy.compose.window.macos.MacosWindow
import platform.AppKit.NSApplication
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * A window that has just opened draws its first frame without waiting for its display clock.
 *
 * The window draws on its display's clock, whose first tick can come long after the window
 * opened. The Host's frame requests are served without the clock once it has not answered
 * for a quarter of a second, so a run that waited for that tick could render its frames and
 * end before anything reached the window, and then never say that a frame was drawn.
 *
 * The window is opened the way the renderer opens one, and the run loop never turns, so no
 * display clock tick can be what drew the frame. The window itself has to draw it.
 *
 * The first window of a process also pays for what every later window shares: the Metal
 * device, Skia's context and the first shader compiles. On CI runners that first window has
 * taken 613 ms and 2519 ms while passing locally. So one window is opened
 * and drawn first, and the bound applies to the next one, whose time is what a window's
 * first frame costs.
 */
class FirstFrameTest {

    @Test
    fun nfr14_a_new_window_draws_its_first_frame_without_waiting_for_its_display_clock() {
        NSApplication.sharedApplication()
        val first = openAndDraw("first window")
        val next = openAndDraw("first frame")
        assertTrue(
            next.elapsed.inWholeMilliseconds < FIRST_FRAME_BOUND_MILLIS,
            "the first frame took ${next.elapsed.inWholeMilliseconds} ms, " +
                "more than $FIRST_FRAME_BOUND_MILLIS ms (${next.phases}; " +
                "the process's first window took ${first.elapsed.inWholeMilliseconds} ms: " +
                "${first.phases})",
        )
    }

    private class Opened(val elapsed: Duration, val phases: String)

    /**
     * Opens a window, checks that it drew a frame of its own size before the run loop
     * turned, and takes it off the screen again.
     */
    private fun openAndDraw(name: String): Opened {
        val started = TimeSource.Monotonic.markNow()
        val window = MacosWindow(name = name, width = 320, height = 200)
        val constructed = started.elapsedNow()
        var drawn: Pair<Int, Int>? = null
        window.onFrameDrawn = { width, height -> if (drawn == null) drawn = width to height }
        try {
            @Suppress("DEPRECATION")
            window.setContent {}
            val composed = started.elapsedNow()
            window.window.makeKeyAndOrderFront(null)
            val elapsed = started.elapsedNow()
            // No turn of the run loop since the window opened: nothing the display clock does
            // can have drawn this frame.
            val frame = assertNotNull(drawn, "$name opened without drawing its first frame")
            val measured = window.measure()
            assertEquals(measured.width to measured.height, frame)
            val phases = "window ${constructed.inWholeMilliseconds} ms, " +
                "content ${(composed - constructed).inWholeMilliseconds} ms, " +
                "shown ${(elapsed - composed).inWholeMilliseconds} ms"
            return Opened(elapsed, phases)
        } finally {
            // Taken off the screen rather than closed: a closed window releases itself, and the
            // reference held here would then be released a second time.
            window.window.orderOut(null)
        }
    }
}

/** Well under the quarter second after which the Host stops waiting for the clock. */
private const val FIRST_FRAME_BOUND_MILLIS = 200L
