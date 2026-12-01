package dev.darkpyonix.composerust.ui.platform

import androidx.compose.runtime.staticCompositionLocalOf
import dev.darkpyonix.composerust.runtime.FRAME_PHASES
import dev.darkpyonix.composerust.runtime.activeFramePhases
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withTimeoutOrNull

/**
 * A counter that Host worker threads bump to ask for a frame.
 *
 * Domain work (network, file I/O, process management) runs on Host worker threads, never on
 * the UI thread. This counter is the one signal those threads send across: they update their
 * state and ask for a frame, and the UI thread does the rest.
 *
 * Any number of requests between two frames coalesce into one: the renderer observes the
 * counter from the UI thread and calls `compose_rust_host_render_frame` once per change
 * it sees inside the frame clock.
 */
internal class FrameRequestSource {
    private val requests = MutableStateFlow(0L)

    val counter: StateFlow<Long> = requests.asStateFlow()

    /** Thread-safe; called from `compose_rust_renderer_request_frame`. */
    fun request() = requests.update { it + 1 }
}

/**
 * The process-wide source, and the one the C entry point feeds.
 *
 * It is a singleton because `compose_rust_renderer_request_frame` takes no host handle:
 * at run time there is one process, one isolate and one host, so there is nothing to
 * disambiguate. A test process holds several hosts at once, which is what
 * [LocalFrameRequests] is for.
 */
internal object FrameRequests {
    val global = FrameRequestSource()

    /** Thread-safe; called from `compose_rust_renderer_request_frame`. */
    fun request() = global.request()
}

/**
 * The source the enclosing composition drives its frame loop from.
 *
 * Production leaves it at the global one. A test provides its own so that two hosts alive
 * in the same process cannot drive each other's frame loops: a stray request from one
 * otherwise keeps another's `withFrameNanos` running and its composition never goes idle.
 */
internal val LocalFrameRequests = staticCompositionLocalOf { FrameRequests.global }

/**
 * How long a request waits for the frame clock before the clock is taken to be stopped.
 *
 * A window that is minimised, covered or in the background may stop being drawn, and its
 * frame clock with it. A request a worker made then would wait for the next time the window
 * is drawn, which is exactly when it is least needed: a notification that the session has
 * finished matters while nobody is looking. A quarter of a second is long enough that a
 * clock which is running always answers first, and short enough that what was asked for
 * is out well inside a second.
 */
internal const val STOPPED_CLOCK_MILLIS = 250L

/**
 * How many times [serveFrameRequests] has called the Host, over the whole process, and in a
 * process with several windows, for which window's frame.
 *
 * Read by a platform's frame report to compare against how often the window's display clock
 * ticked: a window should give the Host no more frames than its display shows. It only counts.
 * It is a plain field rather than an atomic because every call it counts is made on the UI
 * thread, and a report reads it there too.
 */
internal object HostFrameCount {
    var calls: Long = 0L
        private set

    private val perWindow = HashMap<Any, Long>()

    /**
     * Told the new count after every call, for a platform whose report is read from outside
     * the process (the web page reads it from the page). Null, and so nothing, unless frames
     * are being reported.
     */
    var onCounted: ((Long) -> Unit)? = null

    fun counted() {
        calls++
        onCounted?.invoke(calls)
    }

    /**
     * Counts a call made for the frame of [window], when several windows share one driver
     * and each makes its own frames. Every key is a window that is still the one it counted.
     */
    fun countedFor(window: Any) {
        perWindow[window] = (perWindow[window] ?: 0L) + 1
    }

    /** The calls made for [window]'s frames, or the process's when [window] is null. */
    fun callsFor(window: Any?): Long = if (window == null) calls else perWindow[window] ?: 0L
}

/**
 * Says, once a second, how many Host frames one window was given against how many times its
 * frame clock ticked, so a check can hold the two side by side: a window should give the Host
 * no more frames than its clock ticks, and not many fewer.
 *
 * Each line reads
 * `compose-rust: frame clock window=<n> host_frames=<H> display_ticks=<D> millis=<t> clock=<c>`,
 * the format `.github/scripts/frame-clock-check.sh` reads on every platform. The ticks and the
 * time count from when the report was made, the Host frames from the start of the process, so
 * a check takes the difference between two lines.
 *
 * D is counted one of two ways. A platform whose clock calls back counts each call with
 * [tick] ([clock] names it). A platform whose window has no synchronisation signal of its own
 * (a virtual display, a session with no display) is held to the clock it should have there:
 * a timer at the rate the platform reports, or 60 Hz when it reports none. That clock is
 * [fallbackHz], and D is the ticks such a timer makes in the time that has passed.
 *
 * It only counts and prints. It is made only when frames are being reported, which each
 * platform decides from `DXC_REPORT_FRAMES` or its own equivalent, and making it changes
 * nothing about how or when a window draws. [poll] and [tick] are called on one thread.
 */
internal class FrameClockReport(
    private val window: Int,
    private val emit: (String) -> Unit,
    private val clock: String,
    private val fallbackHz: Double = 0.0,
    private val frameKey: () -> Any? = { null },
) {
    private val started: TimeMark = TimeSource.Monotonic.markNow()
    private var ticks = 0L
    private var reportedAt = 0L

    init {
        // A window that times its own frames reports them beside its clock.
        FrameTimeReport.enabled = true
    }

    /** One tick of the window's clock, for a platform that counts them itself. */
    fun tick() {
        ticks++
    }

    /** Prints a line when a second has passed since the last one; does nothing otherwise. */
    fun poll() {
        val millis = started.elapsedNow().inWholeMilliseconds
        if (millis - reportedAt < REPORT_EVERY_MILLIS) return
        reportedAt = millis
        val clockTicks = if (fallbackHz > 0.0) (millis * fallbackHz / 1000.0).toLong() else ticks
        emit(frameClockLine(window, HostFrameCount.callsFor(frameKey()), clockTicks, millis, clock))
        FrameTimeReport.line()?.let(emit)
    }

    companion object {
        private const val REPORT_EVERY_MILLIS = 1000L

        /** The rate a window with no synchronisation signal and no reported rate is held to. */
        const val FALLBACK_HZ = 60.0

        /** The name a fallback clock of [hz] is reported under. */
        fun fallbackName(hz: Double): String = "fallback-${hz.toInt()}hz"
    }
}

/**
 * The report for the one window of a desktop window that cannot count its display's refreshes,
 * held to a 60 Hz timer, when `DXC_REPORT_FRAMES` is set; null otherwise. Printed on standard
 * error.
 */
internal fun fallbackFrameClockReport(): FrameClockReport? {
    if (java.lang.System.getenv("DXC_REPORT_FRAMES") == null) return null
    return FrameClockReport(
        window = 1,
        emit = { java.lang.System.err.println(it) },
        clock = FrameClockReport.fallbackName(FrameClockReport.FALLBACK_HZ),
        fallbackHz = FrameClockReport.FALLBACK_HZ,
    )
}

/** One report line, in the format `.github/scripts/frame-clock-check.sh` reads. */
internal fun frameClockLine(window: Int, hostFrames: Long, clockTicks: Long, millis: Long, clock: String): String =
    "compose-rust: frame clock window=$window host_frames=$hostFrames display_ticks=$clockTicks" +
        " millis=$millis clock=$clock"

/**
 * Serves the Host's frame requests: inside the frame clock while it runs, and directly on
 * this thread when it has stopped.
 *
 * However many requests arrive, each pass serves one call: the counter is read when the
 * pass starts and anything that arrives during it is the next pass. [awaitFrame] is the
 * frame clock (`withFrameNanos` in a composition), and [serve] runs on the thread this
 * coroutine runs on, which is the thread the composition is applied on and so the Host's.
 *
 * Only how the call is scheduled changes when the clock has stopped. It is the same call,
 * with the same coalescing, and its batch is applied on the same call stack. The time it is
 * given continues the frame clock's own: the last frame's time plus what has passed since,
 * so the Host never sees time go backwards when the clock starts again.
 */
internal suspend fun serveFrameRequests(
    requests: StateFlow<Long>,
    awaitFrame: suspend (onFrame: (Long) -> Unit) -> Unit,
    serve: (Long) -> Unit,
    stoppedAfterMillis: Long = STOPPED_CLOCK_MILLIS,
    alreadyServed: Long = requests.value,
) {
    var applied = alreadyServed
    var lastFrameNanos = 0L
    var lastFrame: TimeMark = TimeSource.Monotonic.markNow()
    requests.collect { requested ->
        if (requested == applied) return@collect
        applied = requested
        var servedInFrame = false
        withTimeoutOrNull(stoppedAfterMillis) {
            awaitFrame { frameTimeNanos ->
                servedInFrame = true
                lastFrameNanos = frameTimeNanos
                lastFrame = TimeSource.Monotonic.markNow()
                HostFrameCount.counted()
                serve(frameTimeNanos)
            }
        }
        // The clock did not answer. The frame callback may have run in the instant the
        // timeout fired, so it is asked rather than assumed, and the Host is called once.
        if (!servedInFrame) {
            val now = lastFrameNanos + lastFrame.elapsedNow().inWholeNanoseconds
            lastFrameNanos = now
            lastFrame = TimeSource.Monotonic.markNow()
            HostFrameCount.counted()
            if (FRAME_PHASES) {
                activeFramePhases?.let { phases ->
                    if (!phases.inFrame) phases.beginFrame(0)
                    phases.markFallbackClock()
                }
            }
            serve(now)
        }
    }
}

/**
 * How long a window's frames take on the UI thread, from the clock's tick to the buffer handed
 * to the display, for a window that draws its own frames. Printed beside the frame clock
 * report as `compose-rust: frame time p99=<ns> p50=<ns> frames=<n>`, the line a check of the
 * cost of frame-phase timing reads, compares between two builds of one application.
 *
 * Counted only while frames are being reported ([enabled]), into fixed log-linear buckets
 * (exact below 64ns, then 32 to each power of two), so a long run costs no more than a short
 * one and recording a frame allocates nothing.
 */
internal object FrameTimeReport {
    var enabled = false

    private const val BUCKETS = 64 + 32 * 32
    private val counts = LongArray(BUCKETS)
    private var frames = 0L

    /** One frame took [nanos]. */
    fun record(nanos: Long) {
        if (!enabled || nanos < 0) return
        counts[bucket(nanos)]++
        frames++
    }

    /** The line for the frames so far, or null before the first. */
    fun line(): String? {
        if (frames == 0L) return null
        return "compose-rust: frame time p99=${percentile(0.99)} p50=${percentile(0.50)} frames=$frames"
    }

    private fun bucket(nanos: Long): Int {
        if (nanos < 64) return nanos.toInt()
        val top = 63 - nanos.coerceAtMost(Long.MAX_VALUE).countLeadingZeroBits()
        val shift = top - 5
        val index = 64 + (top - 6) * 32 + ((nanos ushr shift) and 31).toInt()
        return index.coerceAtMost(BUCKETS - 1)
    }

    private fun value(bucket: Int): Long {
        if (bucket < 64) return bucket.toLong()
        val top = (bucket - 64) / 32 + 6
        val shift = top - 5
        val low = (32L + (bucket - 64) % 32) shl shift
        return low + (1L shl shift) / 2
    }

    private fun percentile(fraction: Double): Long {
        val rank = maxOf(1L, kotlin.math.ceil(fraction * frames).toLong())
        var seen = 0L
        for (bucket in 0 until BUCKETS) {
            seen += counts[bucket]
            if (seen >= rank) return value(bucket)
        }
        return 0L
    }
}
