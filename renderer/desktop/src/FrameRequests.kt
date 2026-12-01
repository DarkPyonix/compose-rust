package dev.darkpyonix.composerust.ui.platform

import androidx.compose.runtime.staticCompositionLocalOf
import dev.darkpyonix.composerust.runtime.FRAME_PHASES
import dev.darkpyonix.composerust.runtime.activeFramePhases
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.coroutines.Continuation
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
import kotlin.coroutines.intrinsics.intercepted
import kotlin.coroutines.intrinsics.startCoroutineUninterceptedOrReturn
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableJob
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine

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
    val counter: FrameRequestCounter = FrameRequestCounter()

    /** Thread-safe; called from `compose_rust_renderer_request_frame`. */
    fun request() = counter.request()
}

/**
 * How many frames have been asked for, and the loops waiting for the next request.
 *
 * Asking and waking allocate nothing: the count is a plain atomic number, never a boxed
 * one, and each loop that waits has one place it parks in, made when it starts.
 */
@OptIn(ExperimentalAtomicApi::class)
internal class FrameRequestCounter {
    private val requests = AtomicLong(0L)
    private val waiters = AtomicReference<Array<FrameParking>>(emptyArray())

    /** The requests made so far. */
    val value: Long get() = requests.load()

    /** Thread-safe. Counts a request and wakes every loop waiting for one. */
    fun request() {
        requests.increment()
        val parked = waiters.load()
        for (index in parked.indices) parked[index].wake()
    }

    internal fun add(waiter: FrameParking) {
        while (true) {
            val old = waiters.load()
            if (waiters.compareAndSet(old, old + waiter)) return
        }
    }

    internal fun remove(waiter: FrameParking) {
        while (true) {
            val old = waiters.load()
            val kept = old.filter { it !== waiter }.toTypedArray()
            if (waiters.compareAndSet(old, kept)) return
        }
    }

    /**
     * Calls [action] with the count now, and again each time it changes. For a watcher off
     * the frame path, which [serveFrameRequests] is not: this allocates on every change.
     */
    suspend fun collect(action: suspend (Long) -> Unit) {
        val waiter = FrameParking()
        add(waiter)
        try {
            var seen = value
            action(seen)
            while (true) {
                waiter.await { value != seen }
                val now = value
                if (now != seen) {
                    seen = now
                    action(now)
                }
            }
        } finally {
            remove(waiter)
        }
    }
}

/**
 * One place a coroutine parks until another thread wakes it, reused for every wait so
 * that waiting allocates nothing.
 *
 * The coroutine parks with [park] from inside `suspendCoroutineUninterceptedOrReturn`
 * and checks its condition again after parking: a wake that came between the check and the
 * park finds the coroutine there. [unpark] takes it back when the condition already holds;
 * where it cannot, someone is waking it and it stays suspended until they do.
 */
@OptIn(ExperimentalAtomicApi::class)
internal class FrameParking {
    private val parked = AtomicReference<Continuation<Unit>?>(null)

    fun park(continuation: Continuation<Unit>) = parked.store(continuation)

    fun unpark(continuation: Continuation<Unit>): Boolean = parked.compareAndSet(continuation, null)

    fun wake() {
        parked.exchange(null)?.resume(Unit)
    }

    fun cancel(cause: Throwable) {
        parked.exchange(null)?.resumeWithException(cause)
    }

    /** Waits until [done] holds and a wake comes. Allocates: for waits off the frame path. */
    suspend fun await(done: () -> Boolean) {
        suspendCancellableCoroutine { continuation ->
            park(continuation)
            if (done() && unpark(continuation)) continuation.resume(Unit)
        }
    }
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
 * Adds one and gives the new value, through the two operations every Kotlin version this
 * file is compiled with has, `load` and `compareAndSet`.
 */
@OptIn(ExperimentalAtomicApi::class)
private fun AtomicLong.increment(): Long {
    while (true) {
        val old = load()
        if (compareAndSet(old, old + 1)) return old + 1
    }
}

/** Called with a frame's time. An interface of its own so that the time is never boxed. */
internal fun interface FrameCallback {
    operator fun invoke(frameTimeNanos: Long)
}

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
 *
 * A pass whose frame comes at once allocates nothing here. The wait for a request parks in
 * one place made when the loop starts, times are plain nanoseconds, and the clock is taken
 * to have stopped by one timer that runs beside the loop for as long as it does, rather
 * than by a timeout made for every frame.
 */
internal suspend fun serveFrameRequests(
    requests: FrameRequestCounter,
    awaitFrame: suspend (onFrame: FrameCallback) -> Unit,
    serve: FrameCallback,
    stoppedAfterMillis: Long = STOPPED_CLOCK_MILLIS,
    alreadyServed: Long = requests.value,
) {
    coroutineScope {
        FrameLoop(this, requests, awaitFrame, serve, stoppedAfterMillis, alreadyServed).run()
    }
}

/**
 * The state of one [serveFrameRequests] loop. It is the frame callback each pass gives the
 * clock and the continuation a pass whose frame did not come at once resumes through, so a
 * pass makes none of either.
 *
 * Passes are numbered, and each is served once: by its frame, or on this thread once the
 * clock's wait has ended without one, which is what the timer ends it with when the clock
 * has stopped.
 */
@OptIn(ExperimentalAtomicApi::class, InternalCoroutinesApi::class)
private class FrameLoop(
    private val scope: CoroutineScope,
    private val requests: FrameRequestCounter,
    awaitFrame: suspend (onFrame: FrameCallback) -> Unit,
    private val serve: FrameCallback,
    private val stoppedAfterMillis: Long,
    private var applied: Long,
) : FrameCallback, Continuation<Unit> {
    private val awaitFrame: suspend FrameCallback.() -> Unit = awaitFrame
    private val origin = TimeSource.Monotonic.markNow()
    private val forRequest = FrameParking()
    private val forFrame = FrameParking()
    private val forTimer = FrameParking()

    /** The last pass started, the last one served, and the last one done with its frame. */
    private val started = AtomicLong(0L)
    private val served = AtomicLong(0L)
    private val settled = AtomicLong(0L)

    /** The pass waiting for a frame that has not come, or 0 for none, and since when. */
    private val waiting = AtomicLong(0L)
    private val waitingSince = AtomicLong(0L)

    /** What the frame clock's wait ended with, where it ended in an error. */
    private var frameFailure: Throwable? = null

    /** Waits the timer gave up on that have not ended yet. Their ends are nobody's to report. */
    private val staleWaits = AtomicLong(0L)

    private var lastFrameNanos = 0L
    private var lastFrameAt = 0L

    /**
     * The job the clock is waited on in. A wait the timer gives up on is cancelled through
     * it, so a stopped clock never holds more than one, and a new one is made then.
     */
    private lateinit var frameJob: CompletableJob
    private lateinit var frameContext: CoroutineContext
    private lateinit var baseContext: CoroutineContext

    override val context: CoroutineContext get() = frameContext

    private fun now(): Long = origin.elapsedNow().inWholeNanoseconds

    private fun newFrameJob() {
        frameJob = Job(baseContext[Job])
        frameContext = baseContext + frameJob
    }

    suspend fun run() {
        baseContext = coroutineContext
        newFrameJob()
        val job = baseContext[Job]
        val handle = job?.invokeOnCompletion(onCancelling = true, invokeImmediately = true) { cause ->
            val reason = cause ?: CancellationException("the frame loop has ended")
            forRequest.cancel(reason)
            forFrame.cancel(reason)
        }
        requests.add(forRequest)
        scope.launch { timer() }
        try {
            while (true) {
                job?.ensureActive()
                if (requests.value == applied) {
                    suspendCoroutineUninterceptedOrReturn<Unit> { continuation ->
                        val resumable = continuation.intercepted()
                        forRequest.park(resumable)
                        val stillIdle = requests.value == applied && job?.isActive != false
                        if (stillIdle || !forRequest.unpark(resumable)) COROUTINE_SUSPENDED else Unit
                    }
                    continue
                }
                applied = requests.value
                val pass = started.increment()
                waitingSince.store(now())
                waiting.store(pass)
                val result = awaitFrame.startCoroutineUninterceptedOrReturn(this, this)
                if (result === COROUTINE_SUSPENDED) {
                    // The clock has not answered yet. The timer is told, and the pass waits
                    // for the frame or for the timer to take the clock to have stopped.
                    forTimer.wake()
                    suspendCoroutineUninterceptedOrReturn<Unit> { continuation ->
                        val resumable = continuation.intercepted()
                        forFrame.park(resumable)
                        if (settled.load() < pass && job?.isActive != false) {
                            COROUTINE_SUSPENDED
                        } else if (forFrame.unpark(resumable)) {
                            Unit
                        } else {
                            COROUTINE_SUSPENDED
                        }
                    }
                    frameFailure?.let { failure ->
                        frameFailure = null
                        throw failure
                    }
                } else {
                    waiting.compareAndSet(pass, 0L)
                    settled.store(pass)
                }
                // The clock did not answer. The frame callback may have run in the instant
                // the timer gave up, so the pass is claimed rather than assumed, and the Host
                // is called once.
                if (served.compareAndSet(pass - 1, pass)) serveWithoutFrame()
            }
        } finally {
            requests.remove(forRequest)
            handle?.dispose()
            frameJob.cancel()
        }
    }

    /** The frame of the pass waiting for one. */
    override fun invoke(frameTimeNanos: Long) {
        val pass = started.load()
        if (!served.compareAndSet(pass - 1, pass)) return
        lastFrameNanos = frameTimeNanos
        lastFrameAt = now()
        HostFrameCount.counted()
        serve(frameTimeNanos)
    }

    /** The pass's time when the clock did not give it a frame: the clock's own, continued. */
    private fun serveWithoutFrame() {
        val at = now()
        val time = lastFrameNanos + (at - lastFrameAt)
        lastFrameNanos = time
        lastFrameAt = at
        HostFrameCount.counted()
        if (FRAME_PHASES) {
            activeFramePhases?.let { phases ->
                if (!phases.inFrame) phases.beginFrame(0)
                phases.markFallbackClock()
            }
        }
        serve(time)
    }

    /** The clock's wait ended after it suspended, with the frame or with an error. */
    override fun resumeWith(result: Result<Unit>) {
        // A wait the timer gave up on ends cancelled, and is nobody's to report.
        while (true) {
            val stale = staleWaits.load()
            if (stale == 0L) break
            if (staleWaits.compareAndSet(stale, stale - 1)) return
        }
        val pass = waiting.load()
        if (pass == 0L) return
        if (!waiting.compareAndSet(pass, 0L)) return
        result.exceptionOrNull()?.let { frameFailure = it }
        settled.store(pass)
        forFrame.wake()
    }

    /**
     * Takes the clock to have stopped when a pass has waited [stoppedAfterMillis] for its
     * frame, and serves it on this thread. Sleeps while a pass is waiting and parks when
     * none has been for a while, so a clock that answers at once never wakes it.
     */
    private suspend fun timer() {
        val stoppedAfter = stoppedAfterMillis * 1_000_000L
        var idleChecks = 0
        while (true) {
            val pass = waiting.load()
            if (pass == 0L) {
                if (idleChecks++ < 1) {
                    delay(maxOf(stoppedAfterMillis, 1L))
                    continue
                }
                idleChecks = 0
                suspendCancellableCoroutine { continuation ->
                    forTimer.park(continuation)
                    if (waiting.load() != 0L && forTimer.unpark(continuation)) continuation.resume(Unit)
                }
                continue
            }
            idleChecks = 0
            val remaining = stoppedAfter - (now() - waitingSince.load())
            if (remaining > 0L) {
                delay((remaining + 999_999L) / 1_000_000L)
                continue
            }
            if (!waiting.compareAndSet(pass, 0L)) continue
            // The clock did not answer. Its wait is cancelled, and the pass is handed back
            // to the loop, which serves it on this thread.
            val stale = frameJob
            newFrameJob()
            staleWaits.increment()
            stale.cancel()
            settled.store(pass)
            forFrame.wake()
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
