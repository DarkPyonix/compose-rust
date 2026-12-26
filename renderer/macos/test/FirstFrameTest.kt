package dev.darkpyonix.composerust.test

import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.layout.Layout
import kotlin.time.TimeSource
import dev.darkpyonix.composerust.ui.platform.OpeningFrame
import dev.darkpyonix.composerust.ui.platform.reportWindowStart
import org.thisisthepy.compose.window.macos.MacosWindow
import org.thisisthepy.compose.window.scene.WindowSteps
import platform.AppKit.NSApplication
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.fail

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
        openWindow { opened ->
            // No turn of the run loop since the window opened: nothing the display clock does
            // can have drawn this frame.
            val frame = assertNotNull(opened.drawn, "the window opened without drawing its first frame")
            if (opened.totalMillis >= FIRST_FRAME_BOUND_MILLIS) {
                // A second window tells what every window costs from what the process pays once.
                openWindow { second ->
                    fail(
                        "the first frame took ${opened.totalMillis} ms, more than " +
                            "$FIRST_FRAME_BOUND_MILLIS ms: ${opened.phases}; " +
                            "a second window: ${second.phases}",
                    )
                }
            }
            val measured = opened.window.measure()
            assertEquals(measured.width to measured.height, frame)
        }
    }

    /** Opens a window the way the renderer does, hands [check] what it took, and takes it away. */
    private fun openWindow(check: (OpenedWindow) -> Unit) {
        val started = TimeSource.Monotonic.markNow()
        // What the window itself reports, from the GPU device to the frame handed to the display:
        // each step's own time. Printed for every run, so a fast run can be compared with a slow one.
        val steps = ArrayList<String>()
        var stepped = started.elapsedNow().inWholeMicroseconds
        WindowSteps.listener = { step ->
            val now = started.elapsedNow().inWholeMicroseconds
            steps += "$step ${(now - stepped) / 1000}.${(now - stepped) % 1000 / 100}"
            stepped = now
        }
        val window = try {
            MacosWindow(name = "first frame", width = 320, height = 200)
        } catch (failure: Throwable) {
            WindowSteps.listener = null
            throw failure
        }
        val made = started.elapsedNow().inWholeMilliseconds
        var drawn: Pair<Int, Int>? = null
        // When each part of filling the window was first reached, so a slow first frame says
        // which part was slow.
        val reached = LinkedHashMap<String, Long>()
        fun reach(part: String) {
            if (part !in reached) reached[part] = started.elapsedNow().inWholeMilliseconds
        }
        window.onFrameRendered = { reach("submitted") }
        window.onFrameDrawn = { width, height ->
            reach("presented")
            if (drawn == null) drawn = width to height
        }
        try {
            @Suppress("DEPRECATION")
            window.setContent {
                reach("composing")
                Layout(modifier = Modifier.drawBehind { reach("drawing") }) { _, constraints ->
                    reach("measuring")
                    layout(constraints.maxWidth, constraints.maxHeight) {}
                }
            }
            val filled = started.elapsedNow().inWholeMilliseconds
            WindowSteps.listener = null
            println("first frame steps, ms each: ${steps.joinToString()}; total $filled")
            window.window.makeKeyAndOrderFront(null)
            val shown = started.elapsedNow().inWholeMilliseconds
            check(OpenedWindow(window, drawn, made, filled - made, shown - filled, reached))
        } finally {
            WindowSteps.listener = null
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

    private class OpenedWindow(
        val window: MacosWindow,
        val drawn: Pair<Int, Int>?,
        private val madeMillis: Long,
        private val contentMillis: Long,
        private val shownMillis: Long,
        private val reachedMillis: Map<String, Long>,
    ) {
        val totalMillis = madeMillis + contentMillis + shownMillis
        val phases = "window $madeMillis ms, content $contentMillis ms, shown $shownMillis ms " +
            reachedMillis.entries.joinToString(prefix = "(from the start: ", postfix = ")") { (part, at) ->
                "$part at $at ms"
            }
    }
}

/** Well under the quarter second after which the Host stops waiting for the clock. */
private const val FIRST_FRAME_BOUND_MILLIS = 200L
