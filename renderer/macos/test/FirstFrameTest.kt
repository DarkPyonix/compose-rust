package dev.darkpyonix.composerust.test

import kotlin.time.TimeSource
import dev.darkpyonix.composerust.ui.platform.OpeningFrame
import dev.darkpyonix.composerust.ui.platform.reportWindowStart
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
 */
class FirstFrameTest {

    @Test
    fun nfr14_a_new_window_draws_its_first_frame_without_waiting_for_its_display_clock() {
        NSApplication.sharedApplication()
        val started = TimeSource.Monotonic.markNow()
        val window = MacosWindow(name = "first frame", width = 320, height = 200)
        var drawn: Pair<Int, Int>? = null
        window.onFrameDrawn = { width, height -> if (drawn == null) drawn = width to height }
        try {
            @Suppress("DEPRECATION")
            window.setContent {}
            window.window.makeKeyAndOrderFront(null)
            val elapsed = started.elapsedNow()
            // No turn of the run loop since the window opened: nothing the display clock does
            // can have drawn this frame.
            val frame = assertNotNull(drawn, "the window opened without drawing its first frame")
            assertTrue(
                elapsed.inWholeMilliseconds < FIRST_FRAME_BOUND_MILLIS,
                "the first frame took ${elapsed.inWholeMilliseconds} ms, " +
                    "more than $FIRST_FRAME_BOUND_MILLIS ms",
            )
            val measured = window.measure()
            assertEquals(measured.width to measured.height, frame)
        } finally {
            // Taken off the screen rather than closed: a closed window releases itself, and the
            // reference held here would then be released a second time.
            window.window.orderOut(null)
        }
    }

    /**
     * The frame the start report names is the one the window drew as it opened.
     *
     * A listener set after `setContent` heard of the second frame first, and a run that ends
     * after two rendered frames could end before the line was printed. No turn of the run
     * loop happens here, so the only frame there is to report is the opening one.
     */
    @Test
    fun nfr14_the_start_report_names_the_frame_the_window_drew_as_it_opened() {
        NSApplication.sharedApplication()
        val window = MacosWindow(name = "first frame report", width = 320, height = 200)
        val reported = ArrayList<Pair<Int, Int>>()
        try {
            val opening = OpeningFrame(window)
            @Suppress("DEPRECATION")
            window.setContent {}
            window.window.makeKeyAndOrderFront(null)
            reportWindowStart(window, opening) { width, height -> reported += width to height }
            val measured = window.measure()
            assertEquals(listOf(measured.width to measured.height), reported)
        } finally {
            window.window.orderOut(null)
        }
    }
}

/** Well under the quarter second after which the Host stops waiting for the clock. */
private const val FIRST_FRAME_BOUND_MILLIS = 200L
