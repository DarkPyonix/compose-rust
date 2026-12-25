package dev.darkpyonix.composerust.runtime

import androidx.compose.runtime.staticCompositionLocalOf
import dev.darkpyonix.composerust.protocol.FRAME_PHASE_RECORD_SIZE
import dev.darkpyonix.composerust.protocol.FRAME_PHASE_RING_CAPACITY
import dev.darkpyonix.composerust.protocol.FRAME_PHASE_RING_HEADER_SIZE
import dev.darkpyonix.composerust.protocol.FramePhaseRecord
import kotlin.time.TimeSource

/**
 * The phases of a frame, in the order a frame runs them and a record stores them. They do
 * not overlap: a phase opened inside another takes its time out of the outer one, so the
 * Host's `render_frame`, called from inside recomposition, counts as host and not compose.
 */
internal enum class FramePhase { Host, Apply, Measure, Compose, Layout, Draw, Present }

/** The bits of a record's `flags`. */
internal object FramePhaseFlags {
    /** Drawn because the platform asked for it during a resize. */
    const val RESIZE_DRAW = 1 shl 0

    /** Drawn by the fallback path while the display clock was stopped. */
    const val FALLBACK_CLOCK = 1 shl 1

    /** Compose, layout, draw and present came from Android's FrameMetrics. */
    const val ANDROID_FRAME_METRICS = 1 shl 2

    /** Bit `NOT_MEASURED_SHIFT + phase.ordinal` marks the phase as not measured. */
    const val NOT_MEASURED_SHIFT = 8

    fun notMeasured(phase: FramePhase): Int = 1 shl (NOT_MEASURED_SHIFT + phase.ordinal)

    /**
     * What the scene does, which the renderer cannot see into until the scene reports its
     * phases through [attachScenePhases], and present, which some platforms do inside the
     * window toolkit. Each is marked not measured in a frame that did not open it.
     */
    val SCENE_AND_PRESENT = (1 shl FramePhase.Compose.ordinal) or (1 shl FramePhase.Layout.ordinal) or
        (1 shl FramePhase.Draw.ordinal) or (1 shl FramePhase.Present.ordinal)
}

/**
 * The FrameMetrics durations an Android frame reports, in nanoseconds. One instance is kept
 * and refilled for every frame, so receiving them allocates nothing.
 */
internal class FrameMetricsValues(
    var animationDuration: Long = 0,
    var layoutMeasureDuration: Long = 0,
    var drawDuration: Long = 0,
    var syncDuration: Long = 0,
    var commandIssueDuration: Long = 0,
    var swapBuffersDuration: Long = 0,
)

/**
 * Where the ring lives: memory the Host can read at [address] in the same process, or, where
 * the platform gives the renderer no such memory yet, an array with address 0.
 */
internal interface FramePhaseRingMemory {
    val address: Long
    fun putLong(at: Int, value: Long)
    fun putInt(at: Int, value: Int)
    fun getLong(at: Int): Long
    fun getInt(at: Int): Int
}

/** A ring in a plain array. The Host cannot read it; the renderer and its tests can. */
internal class ArrayRingMemory(bytes: Int) : FramePhaseRingMemory {
    private val data = ByteArray(bytes)
    override val address: Long get() = 0L

    override fun putLong(at: Int, value: Long) {
        for (index in 0 until 8) data[at + index] = (value ushr (8 * index)).toByte()
    }

    override fun putInt(at: Int, value: Int) {
        for (index in 0 until 4) data[at + index] = (value ushr (8 * index)).toByte()
    }

    override fun getLong(at: Int): Long {
        var value = 0L
        for (index in 0 until 8) value = value or ((data[at + index].toLong() and 0xFF) shl (8 * index))
        return value
    }

    override fun getInt(at: Int): Int {
        var value = 0
        for (index in 0 until 4) value = value or ((data[at + index].toInt() and 0xFF) shl (8 * index))
        return value
    }
}

private val monotonicOrigin = TimeSource.Monotonic.markNow()

/** The monotonic clock every platform records phases with, in nanoseconds. */
internal fun framePhaseMonotonicNanos(): Long = monotonicOrigin.elapsedNow().inWholeNanoseconds

/**
 * Records how long each frame spends in each phase into a ring of fixed 80-byte records the
 * Host reads, one record per frame of one window.
 *
 * Every phase boundary is one read of the monotonic clock, shared by the phase that ends and
 * the one that resumes, so the recorder's own cost lands between phases rather than in them.
 * The thread CPU clock is read twice a frame, at [beginFrame] and before the record is
 * written. Nothing here allocates once the ring exists.
 *
 * Phases opened between frames (the Host's `dispatch_event` for an input, and the batch it
 * returns) are added to the next frame.
 *
 * Used on the UI thread only, the thread the Host runs on.
 */
internal class FramePhaseRecorder(
    val capacity: Int = FRAME_PHASE_RING_CAPACITY,
    private val monotonicNanos: () -> Long = ::framePhaseMonotonicNanos,
    private val threadCpuNanos: () -> Long = ::framePhaseThreadCpuNanos,
    /**
     * Phases marked not measured in any frame that did not open them. 0 records every phase
     * as measured, at zero when it did not run.
     */
    private val unmeasuredUnlessOpened: Int = 0,
) {
    private val memory: FramePhaseRingMemory =
        allocateFramePhaseRing(FRAME_PHASE_RING_HEADER_SIZE + capacity * FRAME_PHASE_RECORD_SIZE)

    /** The ring's address for the Host, 0 where the platform keeps it out of the Host's reach. */
    val address: Long get() = memory.address

    /** Records written since the start. The record with index `i` is in slot `i % capacity`. */
    var written: Long = 0
        private set

    private val nanos = LongArray(PHASES)
    private val open = IntArray(MAX_DEPTH)
    private var depth = 0
    private var mark = 0L
    private var opened = 0

    private var frameOpen = false
    private var startNanos = 0L
    private var cpuStart = 0L
    private var windowId = 0
    private var frame = 0L
    private var hostCalls = 0
    private var measureCalls = 0
    private var mutations = 0
    private var flags = 0

    // Each window's clock tick count, for the frame numbers: a small table, searched in order.
    private val windowIds = IntArray(MAX_WINDOWS)
    private val windowTicks = LongArray(MAX_WINDOWS)
    private var windows = 0

    init {
        memory.putLong(0, 0L)
        memory.putInt(8, capacity)
        memory.putInt(12, FRAME_PHASE_RECORD_SIZE)
    }

    /** Whether a frame has begun and not yet been written. */
    val inFrame: Boolean get() = frameOpen

    /** The clock tick callback of window [windowId] has been entered. */
    fun beginFrame(windowId: Int) {
        startNanos = monotonicNanos()
        cpuStart = threadCpuNanos()
        this.windowId = if (windowIdOverride >= 0) windowIdOverride else windowId
        frame = nextTick(this.windowId)
        frameOpen = true
    }

    /**
     * Set by a window that calls [beginFrame] when its clock ticks and [endFrame] after it
     * presents. Where no window does, [tick] marks the frames.
     */
    var windowMarksFrames = false

    /** The window ID every record names, where the platform numbers its one window itself; -1 for none. */
    var windowIdOverride = -1

    /**
     * A frame tick seen from inside the scene's frame clock. Where the window marks its own
     * frames, one is open already and this does nothing. Elsewhere the tick is the only
     * boundary there is: it ends the frame before and begins this one.
     */
    fun tick(windowId: Int) {
        if (frameOpen) {
            if (windowMarksFrames) return
            endFrame()
        }
        beginFrame(windowId)
    }

    fun begin(phase: FramePhase) {
        val now = monotonicNanos()
        if (depth > 0) nanos[open[depth - 1]] += now - mark
        if (depth < MAX_DEPTH) open[depth] = phase.ordinal
        depth++
        mark = now
        opened = opened or (1 shl phase.ordinal)
        when (phase) {
            FramePhase.Host -> hostCalls++
            FramePhase.Measure -> measureCalls++
            else -> {}
        }
    }

    fun end(phase: FramePhase) {
        if (depth == 0) return
        val now = monotonicNanos()
        // Time since the last boundary belongs to the innermost open phase. A phase left open
        // inside this one (a call that threw before closing it) is closed with it.
        nanos[open[minOf(depth, MAX_DEPTH) - 1]] += now - mark
        mark = now
        while (depth > 0) {
            depth--
            if (depth >= MAX_DEPTH || open[depth] == phase.ordinal) break
        }
    }

    /**
     * The Host call that [FramePhase.Host] was opened for has returned and its batch is about
     * to be decoded: host ends and apply begins, at one clock read. Does nothing unless host
     * is the innermost open phase, so calling it once per mutation costs one comparison after
     * the first.
     */
    fun hostReturned() {
        if (depth == 0 || depth > MAX_DEPTH || open[depth - 1] != FramePhase.Host.ordinal) return
        val now = monotonicNanos()
        nanos[FramePhase.Host.ordinal] += now - mark
        open[depth - 1] = FramePhase.Apply.ordinal
        mark = now
        opened = opened or (1 shl FramePhase.Apply.ordinal)
    }

    fun countMutations(count: Int) {
        mutations += count
    }

    fun markResizeDraw() {
        flags = flags or FramePhaseFlags.RESIZE_DRAW
    }

    fun markFallbackClock() {
        flags = flags or FramePhaseFlags.FALLBACK_CLOCK
    }

    fun notMeasured(phase: FramePhase) {
        flags = flags or FramePhaseFlags.notMeasured(phase)
    }

    /** Writes the frame's record into the next slot, then raises `written`, in that order. */
    fun endFrame() {
        if (!frameOpen) beginFrame(windowId)
        val cpu = threadCpuNanos() - cpuStart
        var recordFlags = flags
        for (phase in 0 until PHASES) {
            val bit = 1 shl phase
            if (unmeasuredUnlessOpened and bit != 0 && opened and bit == 0) {
                recordFlags = recordFlags or (1 shl (FramePhaseFlags.NOT_MEASURED_SHIFT + phase))
            }
        }
        val at = FRAME_PHASE_RING_HEADER_SIZE + (written % capacity).toInt() * FRAME_PHASE_RECORD_SIZE
        memory.putLong(at, frame)
        memory.putLong(at + 8, startNanos)
        memory.putLong(at + 16, cpu)
        var field = at + FramePhaseRecord.U32_FIELDS_AT
        memory.putInt(field, windowId); field += 4
        memory.putInt(field, hostCalls); field += 4
        memory.putInt(field, measureCalls); field += 4
        memory.putInt(field, mutations); field += 4
        for (phase in 0 until PHASES) {
            memory.putInt(field, unsigned32(nanos[phase])); field += 4
        }
        memory.putInt(field, recordFlags)
        memory.putLong(at + 72, 0L)
        written++
        memory.putLong(0, written)

        nanos.fill(0L)
        // A phase still open (the frame ended inside a Host call) keeps its place and counts
        // into the next frame from here.
        opened = 0
        for (index in 0 until minOf(depth, MAX_DEPTH)) opened = opened or (1 shl open[index])
        hostCalls = 0
        measureCalls = 0
        mutations = 0
        flags = 0
        frameOpen = false
    }

    /**
     * Writes an Android frame from the FrameMetrics it reported: compose is the animation
     * callback less the host, apply and measure time the renderer measured inside it, and
     * layout, draw and present are the metrics' own. Called on the UI thread once they
     * arrive, which is after the frame has ended.
     */
    fun recordAndroidFrameMetrics(values: FrameMetricsValues) {
        if (!frameOpen) beginFrame(windowId)
        val inside = nanos[FramePhase.Host.ordinal] + nanos[FramePhase.Apply.ordinal] + nanos[FramePhase.Measure.ordinal]
        nanos[FramePhase.Compose.ordinal] = maxOf(0L, values.animationDuration - inside)
        nanos[FramePhase.Layout.ordinal] = values.layoutMeasureDuration
        nanos[FramePhase.Draw.ordinal] = values.drawDuration + values.syncDuration
        nanos[FramePhase.Present.ordinal] = values.commandIssueDuration + values.swapBuffersDuration
        opened = opened or ALL_PHASES
        flags = flags or FramePhaseFlags.ANDROID_FRAME_METRICS
        endFrame()
    }

    /** Reads back the record with index [index], which has to be one of the last [capacity]. */
    fun record(index: Long): FramePhaseRecord {
        require(index in maxOf(0L, written - capacity) until written) { "record $index is not in the ring" }
        val at = FRAME_PHASE_RING_HEADER_SIZE + (index % capacity).toInt() * FRAME_PHASE_RECORD_SIZE
        val word = { n: Int -> memory.getInt(at + FramePhaseRecord.U32_FIELDS_AT + 4 * n) }
        return FramePhaseRecord(
            frame = memory.getLong(at),
            startNanos = memory.getLong(at + 8),
            cpuNanos = memory.getLong(at + 16),
            windowId = word(0),
            hostCalls = word(1),
            measureCalls = word(2),
            mutations = word(3),
            hostNanos = word(4),
            applyNanos = word(5),
            measureNanos = word(6),
            composeNanos = word(7),
            layoutNanos = word(8),
            drawNanos = word(9),
            presentNanos = word(10),
            flags = word(11),
            reserved = memory.getLong(at + 72),
        )
    }

    private fun nextTick(windowId: Int): Long {
        for (index in 0 until windows) {
            if (windowIds[index] == windowId) return ++windowTicks[index]
        }
        val slot = if (windows < MAX_WINDOWS) windows++ else MAX_WINDOWS - 1
        windowIds[slot] = windowId
        windowTicks[slot] = 1
        return 1
    }

    private fun unsigned32(value: Long): Int = value.coerceIn(0L, 0xFFFF_FFFFL).toInt()

    private companion object {
        const val PHASES = 7
        const val ALL_PHASES = (1 shl PHASES) - 1
        const val MAX_DEPTH = 16
        const val MAX_WINDOWS = 16
    }
}

/**
 * The recorder of a renderer built with `framePhases`, made once when it is first used, and
 * null in any other renderer, where every use below is compiled away.
 */
internal val framePhases: FramePhaseRecorder? =
    if (FRAME_PHASES) FramePhaseRecorder(unmeasuredUnlessOpened = FramePhaseFlags.SCENE_AND_PRESENT) else null

/**
 * The recorder the code outside a composition reports to: the Host connections, the measure
 * entry point and the platform windows. [ComposeRustContent] points it at the recorder its
 * composition provides.
 */
internal var activeFramePhases: FramePhaseRecorder? = framePhases

/** The recorder a composition's frames are recorded with. */
internal val LocalFramePhaseRecorder = staticCompositionLocalOf<FramePhaseRecorder?> { framePhases }

// What a window that draws its own frames calls. Inline and behind the build constant, so a
// renderer built without frame phases has nothing of them at the call site.

/** The window's clock has ticked: the frame begins, if nothing began it already. */
@Suppress("NOTHING_TO_INLINE")
internal inline fun framePhaseWindowTick(windowId: Int) {
    if (FRAME_PHASES) {
        activeFramePhases?.let { phases ->
            phases.windowMarksFrames = true
            if (!phases.inFrame) phases.beginFrame(windowId)
        }
    }
}

/** The frame is drawn because the platform asked for it while the window was resized. */
@Suppress("NOTHING_TO_INLINE")
internal inline fun framePhaseResizeDraw() {
    if (FRAME_PHASES) activeFramePhases?.let { phases -> if (phases.inFrame) phases.markResizeDraw() }
}

/** Opens a phase that ends in another function than it began in, with [framePhaseEnd]. */
@Suppress("NOTHING_TO_INLINE")
internal inline fun framePhaseBegin(phase: FramePhase) {
    if (FRAME_PHASES) activeFramePhases?.begin(phase)
}

/** Closes what [framePhaseBegin] opened. */
@Suppress("NOTHING_TO_INLINE")
internal inline fun framePhaseEnd(phase: FramePhase) {
    if (FRAME_PHASES) activeFramePhases?.end(phase)
}

/** Runs [work] as one phase of the frame, or as more of a phase that already ran in it. */
internal inline fun <T> framePhase(phase: FramePhase, work: () -> T): T {
    val phases = if (FRAME_PHASES) activeFramePhases else null
    if (FRAME_PHASES) phases?.begin(phase)
    try {
        return work()
    } finally {
        if (FRAME_PHASES) phases?.end(phase)
    }
}

/** Runs the call that hands the drawn buffer to the display, as the present phase. */
internal inline fun <T> framePhasePresent(present: () -> T): T = framePhase(FramePhase.Present, present)

/** The frame is presented, or there was nothing to draw: its record is written. */
@Suppress("NOTHING_TO_INLINE")
internal inline fun framePhaseFrameDone() {
    if (FRAME_PHASES) activeFramePhases?.let { phases -> if (phases.inFrame) phases.endFrame() }
}
