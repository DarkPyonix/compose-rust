package dev.darkpyonix.composerust.test

import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.CaretBlink
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.WindowInfo
import androidx.compose.ui.unit.dp
import dev.darkpyonix.composerust.ui.platform.IDLE_TRIM_DELAY_MS
import dev.darkpyonix.composerust.ui.platform.IdleHeapTrimmer
import dev.darkpyonix.composerust.ui.platform.IdleTrimHandle
import dev.darkpyonix.composerust.ui.platform.IdleTrimScheduler
import dev.darkpyonix.composerust.ui.platform.MacosWindowBackend
import dev.darkpyonix.composerust.ui.platform.PlatformWindowConfig
import dev.darkpyonix.composerust.ui.platform.PlatformWindowListener
import dev.darkpyonix.composerust.ui.platform.RENDERER_HEAP_UTILIZATION
import dev.darkpyonix.composerust.ui.platform.ScreenBounds
import dev.darkpyonix.composerust.ui.platform.configureRendererHeap
import dev.darkpyonix.composerust.ui.platform.trimRendererHeap
import dev.darkpyonix.composerust.ui.platform.trimRendererHeapInBackground
import org.thisisthepy.compose.window.macos.MacosWindow
import platform.AppKit.NSApplication
import platform.Foundation.NSDate
import platform.Foundation.NSRunLoop
import platform.Foundation.NSThread
import platform.Foundation.dateWithTimeIntervalSinceNow
import platform.Foundation.runUntilDate
import platform.darwin.DISPATCH_TIME_NOW
import platform.darwin.NSEC_PER_SEC
import platform.darwin.dispatch_semaphore_create
import platform.darwin.dispatch_semaphore_signal
import platform.darwin.dispatch_semaphore_wait
import platform.darwin.dispatch_time
import kotlin.native.runtime.GC
import kotlin.native.runtime.NativeRuntimeApi
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.TimeSource
import kotlin.time.measureTime

/**
 * The room the collector gives this renderer's heap (#939) and the debounced idle trim that
 * returns empty pages to the OS after quiet periods (#1043).
 *
 * Left at Kotlin/Native's default, the heap is allowed to reach twice what the collector
 * counts as in use before the next collection, and an application that opened eight screens
 * four times held 69 to 87 MB of heap pages for 20 MB of objects.
 */
@OptIn(NativeRuntimeApi::class, ExperimentalStdlibApi::class, kotlinx.cinterop.ExperimentalForeignApi::class, InternalComposeUiApi::class)
class RendererHeapTest {
    private var before = 0.0

    @BeforeTest
    fun remember() {
        before = GC.targetHeapUtilization
    }

    @AfterTest
    fun restore() {
        GC.targetHeapUtilization = before
    }

    @Test
    fun nfr3_the_renderer_tells_the_collector_how_full_its_heap_may_be() {
        GC.targetHeapUtilization = 0.5
        configureRendererHeap()
        assertEquals(
            RENDERER_HEAP_UTILIZATION,
            GC.targetHeapUtilization,
            "the renderer starts without telling the collector its target, so the heap is " +
                "allowed to grow to twice what is in use before a collection is due",
        )
    }

    @Test
    fun nfr3_the_heap_is_not_given_twice_what_is_in_use() {
        assertTrue(
            RENDERER_HEAP_UTILIZATION > 0.5 && RENDERER_HEAP_UTILIZATION < 1.0,
            "the target must leave less room than the default 0.5 and still leave some, " +
                "or every allocation would be due a collection; it is $RENDERER_HEAP_UTILIZATION",
        )
    }

    @Test
    fun nfr3_idle_trim_does_not_fire_before_delay_elapses() {
        val clock = FakeIdleTrimScheduler()
        var trims = 0
        val trimmer = IdleHeapTrimmer(
            delayMs = IDLE_TRIM_DELAY_MS,
            scheduler = clock,
            onTrim = { trims++ },
        )

        trimmer.noteActivity()
        clock.advanceBy(IDLE_TRIM_DELAY_MS - 1L)
        assertEquals(
            0,
            trims,
            "idle trim must not fire before the full quiet delay ($IDLE_TRIM_DELAY_MS ms) has elapsed",
        )

        clock.advanceBy(1L)
        assertEquals(
            1,
            trims,
            "idle trim must fire once the quiet delay ($IDLE_TRIM_DELAY_MS ms) elapses",
        )
    }

    @Test
    fun nfr3_repeated_activity_debounces_and_cancels_previous_idle_timer() {
        val clock = FakeIdleTrimScheduler()
        var trims = 0
        val trimmer = IdleHeapTrimmer(
            delayMs = IDLE_TRIM_DELAY_MS,
            scheduler = clock,
            onTrim = { trims++ },
        )

        trimmer.noteActivity()
        repeat(5) {
            clock.advanceBy(IDLE_TRIM_DELAY_MS - 1_000L)
            trimmer.noteActivity()
        }

        assertEquals(
            0,
            trims,
            "idle trim must never run while activity keeps arriving before the deadline",
        )
        assertEquals(
            5,
            clock.cancelledCount,
            "each new activity call must cancel the previously scheduled idle timer",
        )

        clock.advanceBy(IDLE_TRIM_DELAY_MS - 1L)
        assertEquals(0, trims, "deadline must be measured from the latest activity call")

        clock.advanceBy(1L)
        assertEquals(1, trims, "idle trim must fire once after the final activity goes quiet")
    }

    @Test
    fun nfr3_idle_trim_fires_once_per_quiet_period_and_waits_for_new_activity() {
        val clock = FakeIdleTrimScheduler()
        var trims = 0
        val trimmer = IdleHeapTrimmer(
            delayMs = IDLE_TRIM_DELAY_MS,
            scheduler = clock,
            onTrim = { trims++ },
        )

        trimmer.noteActivity()
        clock.advanceBy(IDLE_TRIM_DELAY_MS)
        assertEquals(1, trims)

        // Sustained inactivity must not keep re-running GC.
        clock.advanceBy(IDLE_TRIM_DELAY_MS * 10L)
        assertEquals(
            1,
            trims,
            "idle trim must not re-fire during continued inactivity without new activity",
        )

        // New activity starts a fresh quiet period.
        trimmer.noteActivity()
        clock.advanceBy(IDLE_TRIM_DELAY_MS - 1L)
        assertEquals(1, trims)
        clock.advanceBy(1L)
        assertEquals(2, trims)
    }

    /**
     * An application that declares its windows opens them through [MacosWindowBackend] and
     * never through the single window's start, where the trim was first counted from.
     */
    @Test
    fun nfr3_a_declared_windows_frames_start_the_idle_trim() {
        NSApplication.sharedApplication()
        val clock = FakeIdleTrimScheduler()
        var trims = 0
        val trimmer = IdleHeapTrimmer(scheduler = clock, onTrim = { trims++ })
        var shown: MacosWindow? = null
        val backend = MacosWindowBackend(
            scene = { _, window, _, _ ->
                shown = window
                {}
            },
            frameDrawn = trimmer::noteActivity,
        )
        val opened = assertNotNull(
            backend.open(PlatformWindowConfig(nodeId = 0, title = "idle-trim", width = 320f, height = 240f), NoWindowEvents),
        )
        try {
            clock.advanceBy(IDLE_TRIM_DELAY_MS)
            assertEquals(1, trims, "a declared window that drew its first frame and went quiet must be trimmed")

            val window = assertNotNull(shown)
            val drawn = assertNotNull(window.onFrameDrawn, "nobody hears the window's frames")
            clock.advanceBy(IDLE_TRIM_DELAY_MS)
            drawn(320, 240)
            clock.advanceBy(IDLE_TRIM_DELAY_MS - 1L)
            assertEquals(1, trims, "a new frame must put the next trim off by the whole delay")
            clock.advanceBy(1L)
            assertEquals(2, trims, "a declared window's later frames must start the trim again")
        } finally {
            opened.close()
        }
    }

    /**
     * The renderer hears of a blink's frame like of any other, so what is checked is that a
     * focused field in a declared window leaves the trim its quiet time.
     */
    @Test
    fun nfr3_a_blinking_caret_does_not_put_the_idle_trim_off() {
        NSApplication.sharedApplication()
        var activity = 0
        var frames = 0
        var shown: MacosWindow? = null
        val backend = MacosWindowBackend(
            scene = { _, window, _, _ ->
                shown = window
                val previous = window.onFrameDrawn
                window.onFrameDrawn = { width, height ->
                    previous?.invoke(width, height)
                    frames++
                }
                { FocusedField() }
            },
            frameDrawn = { activity++ },
        )
        val opened = assertNotNull(
            backend.open(PlatformWindowConfig(nodeId = 0, title = "idle-caret", width = 320f, height = 240f), NoWindowEvents),
        )
        try {
            assertNotNull(shown)
            fun turn(seconds: Double) = NSRunLoop.mainRunLoop.runUntilDate(NSDate.dateWithTimeIntervalSinceNow(seconds))
            // The window settles: it opens, takes the focus and shows its caret.
            turn(1.0)
            val quietFrom = activity
            val framesFrom = frames
            val blinksFrom = CaretBlink.count
            turn(2.6)
            val blinks = CaretBlink.count - blinksFrom
            assertTrue(blinks >= 4, "the caret blinked $blinks times in 2.6 s, so this shows nothing")
            assertTrue(frames - framesFrom >= blinks - 1, "${frames - framesFrom} frames for $blinks blinks: some were not drawn")
            assertEquals(quietFrom, activity, "a caret's blink counted as activity, so the trim never gets its quiet time")
        } finally {
            opened.close()
        }
    }

    /**
     * With a field focused the trim must come once, not again at each blink, and every blink,
     * the ones around it included, must be drawn. The line it prints is how long starting the
     * trim held the thread the caret is drawn on.
     */
    @Test
    fun nfr3_the_trim_runs_once_beside_a_blinking_caret_and_no_blink_is_missed() {
        NSApplication.sharedApplication()
        val pauses = mutableListOf<Double>()
        val trimmer = IdleHeapTrimmer(delayMs = 1_200L, onTrim = {
            pauses += measureTime { trimRendererHeapInBackground() }.inWholeMicroseconds / 1000.0
        })
        val drawnAt = mutableSetOf<Long>()
        val backend = MacosWindowBackend(
            scene = { _, window, _, _ ->
                val previous = window.onFrameDrawn
                window.onFrameDrawn = { width, height ->
                    previous?.invoke(width, height)
                    drawnAt += CaretBlink.count
                }
                { FocusedField() }
            },
            frameDrawn = trimmer::noteActivity,
        )
        val opened = assertNotNull(
            backend.open(PlatformWindowConfig(nodeId = 0, title = "trim-caret", width = 320f, height = 240f), NoWindowEvents),
        )
        try {
            fun turnUntil(seconds: Double, done: () -> Boolean): Boolean {
                val started = TimeSource.Monotonic.markNow()
                while (!done()) {
                    if (started.elapsedNow().inWholeMilliseconds > seconds * 1000) return false
                    NSRunLoop.mainRunLoop.runUntilDate(NSDate.dateWithTimeIntervalSinceNow(0.02))
                }
                return true
            }
            val first = CaretBlink.count
            assertTrue(turnUntil(5.0) { CaretBlink.count >= first + 2 }, "the caret does not blink")
            assertTrue(turnUntil(5.0) { pauses.isNotEmpty() }, "the caret's blinks held the trim off")
            val trimmedAt = CaretBlink.count
            assertTrue(turnUntil(5.0) { CaretBlink.count >= trimmedAt + 5 }, "the caret stopped blinking")
            println("idle heap trim beside a blinking caret held its thread, ms: $pauses")
            assertEquals(1, pauses.size, "a blink made the heap be trimmed again")
            // The last blink may still be waiting for its frame.
            val missed = (first + 1 until CaretBlink.count).filter { it !in drawnAt }
            assertTrue(missed.isEmpty(), "blinks $missed were never drawn (trim at $trimmedAt)")
            assertTrue(pauses[0] < CARET_PHASE_MS, "the trim held the caret for ${pauses[0]} ms, longer than it stays on")
        } finally {
            trimmer.cancel()
            opened.close()
        }
    }

    /** The trim here ends only once the window's thread has gone on, so waiting for it would fail. */
    @Test
    fun nfr3_the_window_does_not_wait_for_the_idle_trim() {
        val goneOn = dispatch_semaphore_create(0)
        val ended = dispatch_semaphore_create(0)
        fun soon() = dispatch_time(DISPATCH_TIME_NOW, 5L * NSEC_PER_SEC.toLong())
        var onWindowThread = true
        var waited = true
        val clock = FakeIdleTrimScheduler()
        val trimmer = IdleHeapTrimmer(
            scheduler = clock,
            onTrim = {
                trimRendererHeapInBackground {
                    onWindowThread = NSThread.isMainThread
                    waited = dispatch_semaphore_wait(goneOn, soon()) != 0L
                    dispatch_semaphore_signal(ended)
                }
            },
        )
        trimmer.noteActivity()
        clock.advanceBy(IDLE_TRIM_DELAY_MS)
        dispatch_semaphore_signal(goneOn)
        assertEquals(0L, dispatch_semaphore_wait(ended, soon()), "the trim never ran")
        assertTrue(!onWindowThread, "the trim ran on the window's thread")
        assertTrue(!waited, "the window's thread waited for the trim")
    }

    /**
     * The trim an application gets, over a heap with enough in it that waiting would show. The
     * same collections are made once on this thread for comparison. The line it prints is for
     * reading: how long the thread would have been held, and its longest turn with the trim.
     */
    @Test
    fun nfr3_the_window_goes_on_while_an_idle_trim_collects() {
        fun millis(work: () -> Unit) = measureTime(work).inWholeMicroseconds / 1000.0
        val kept = List(300_000) { intArrayOf(it) }
        trimRendererHeap()
        val waiting = millis { trimRendererHeap() }

        val clock = FakeIdleTrimScheduler()
        val trimmer = IdleHeapTrimmer(scheduler = clock)
        val before = assertNotNull(GC.lastGCInfo).epoch
        trimmer.noteActivity()
        var longest = millis { clock.advanceBy(IDLE_TRIM_DELAY_MS) }
        val started = TimeSource.Monotonic.markNow()
        var turns = 0
        while (assertNotNull(GC.lastGCInfo).epoch < before + 2) {
            assertTrue(started.elapsedNow().inWholeSeconds < 10, "the trim did not make its two collections")
            longest = maxOf(longest, millis { NSRunLoop.mainRunLoop.runUntilDate(NSDate.dateWithTimeIntervalSinceNow(0.001)) })
            turns++
        }
        println("idle heap trim, ms: waiting for it $waiting, the window's longest turn beside it $longest ($turns turns)")
        assertEquals(300_000, kept.size)
        assertTrue(longest < waiting, "the window was held for $longest ms, as long as the trim takes ($waiting ms)")
    }

    @Test
    fun nfr3_stale_timer_callback_after_debounce_or_cancel_is_ignored() {
        val scheduled = mutableListOf<() -> Unit>()
        var trims = 0
        val trimmer = IdleHeapTrimmer(
            delayMs = IDLE_TRIM_DELAY_MS,
            scheduler = IdleTrimScheduler { _, action ->
                scheduled += action
                IdleTrimHandle {}
            },
            onTrim = { trims++ },
        )

        trimmer.noteActivity()
        trimmer.noteActivity()
        // Even if the first timer fires late, the generation check suppresses it.
        scheduled[0]()
        assertEquals(0, trims, "a stale callback from a superseded timer must not run onTrim")

        // Explicit cancel suppresses the currently scheduled timer too.
        trimmer.cancel()
        scheduled[1]()
        assertEquals(0, trims, "cancel() must prevent a pending timer callback from running onTrim")
    }

    @Test
    fun nfr3_trim_renderer_heap_collects_and_releases_malloc_pressure() {
        assertTrue(IDLE_TRIM_DELAY_MS > 0L, "default idle trim delay must be positive")
        trimRendererHeap()
        assertNotNull(
            GC.lastGCInfo,
            "trimRendererHeap must run a collection so empty pages can be returned to the OS",
        )
    }
}

/** How long a caret stays on, and then off, in milliseconds. */
private const val CARET_PHASE_MS = 500.0

/** A text field that has the focus and shows its caret. */
@Composable
private fun FocusedField() {
    val focus = remember { FocusRequester() }
    // The caret shows only in a window that has the focus, which a test's need not have.
    CompositionLocalProvider(LocalWindowInfo provides FocusedWindow) {
        BasicTextField("still", {}, Modifier.size(280.dp, 120.dp).focusRequester(focus))
    }
    LaunchedEffect(Unit) { focus.requestFocus() }
}

private object FocusedWindow : WindowInfo {
    override val isWindowFocused: Boolean get() = true
}

private object NoWindowEvents : PlatformWindowListener {
    override fun onCloseRequested() {}
    override fun onFocusChanged(focused: Boolean) {}
    override fun onMoved(bounds: ScreenBounds) {}
    override fun onFollowEnded(cancelled: Boolean) {}
}

private class FakeIdleTrimScheduler : IdleTrimScheduler {
    private data class Entry(
        val deadlineMs: Long,
        val action: () -> Unit,
        var cancelled: Boolean = false,
        var fired: Boolean = false,
    )

    private var nowMs: Long = 0L
    private val entries = mutableListOf<Entry>()
    var cancelledCount: Int = 0
        private set

    override fun schedule(delayMs: Long, action: () -> Unit): IdleTrimHandle {
        val entry = Entry(deadlineMs = nowMs + delayMs, action = action)
        entries += entry
        return IdleTrimHandle {
            if (!entry.cancelled && !entry.fired) {
                entry.cancelled = true
                cancelledCount++
            }
        }
    }

    fun advanceBy(deltaMs: Long) {
        require(deltaMs >= 0L)
        nowMs += deltaMs
        while (true) {
            val next = entries
                .filter { !it.cancelled && !it.fired && it.deadlineMs <= nowMs }
                .minByOrNull { it.deadlineMs }
                ?: break
            next.fired = true
            next.action()
        }
    }
}
