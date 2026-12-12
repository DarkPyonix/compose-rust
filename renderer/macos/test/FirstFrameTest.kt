package dev.darkpyonix.composerust.test

import dev.darkpyonix.composerust.ui.platform.drawFirstFrame
import org.thisisthepy.compose.window.macos.MacosWindow
import platform.AppKit.NSApplication
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The first frame of a window that has just opened reaches it before the run loop turns.
 *
 * The window draws on its display's clock, whose first tick can come long after the window
 * opened. The Host's frame requests are served without the clock once it has not answered
 * for a quarter of a second, so a run that waited for that tick could render its frames and
 * end before anything reached the window, and then never say that a frame was drawn.
 */
class FirstFrameTest {

    @Test
    fun nfr14_a_new_window_draws_its_first_frame_without_waiting_for_its_display_clock() {
        NSApplication.sharedApplication()
        val window = MacosWindow(name = "first frame", width = 320, height = 200)
        var drawn: Pair<Int, Int>? = null
        window.onFrameDrawn = { width, height -> if (drawn == null) drawn = width to height }
        try {
            @Suppress("DEPRECATION")
            window.setContent {}
            // No turn of the run loop between the two: nothing the display clock does can
            // have drawn this frame.
            assertTrue(drawFirstFrame(window), "the first frame did not reach the window")
            val frame = assertNotNull(drawn, "the window did not report the frame it was given")
            val measured = window.measure()
            assertEquals(measured.width to measured.height, frame)
        } finally {
            // Taken off the screen rather than closed: a closed window releases itself, and the
            // reference held here would then be released a second time.
            window.window.orderOut(null)
        }
    }
}
