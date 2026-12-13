package dev.darkpyonix.composerust.android

import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.Choreographer
import android.view.InputDevice
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.LocalOverscrollFactory
import androidx.compose.foundation.OverscrollEffect
import androidx.compose.foundation.OverscrollFactory
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MonotonicFrameClock
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.platform.AndroidUiDispatcher
import androidx.compose.ui.platform.ComposeView
import kotlinx.coroutines.CoroutineScope
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.nestedscroll.NestedScrollSource as ComposeSource
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getAllSemanticsNodes
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import dev.darkpyonix.composerust.protocol.HostEvent
import dev.darkpyonix.composerust.protocol.Mutation
import dev.darkpyonix.composerust.protocol.NestedScrollPhase
import dev.darkpyonix.composerust.protocol.NestedScrollPointer
import dev.darkpyonix.composerust.protocol.NestedScrollSource
import dev.darkpyonix.composerust.protocol.PointerKind
import dev.darkpyonix.composerust.protocol.PropertyKind
import dev.darkpyonix.composerust.protocol.PropertyValue
import dev.darkpyonix.composerust.protocol.WidgetKind
import dev.darkpyonix.composerust.runtime.ComposeRustContent
import dev.darkpyonix.composerust.runtime.HostConnection
import dev.darkpyonix.composerust.runtime.rememberComposeRustHost
import dev.darkpyonix.composerust.ui.node.nodeTestTag
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.math.abs
import kotlin.math.roundToInt
import dev.darkpyonix.composerust.protocol.Modifier as ProtocolModifier

private const val OUTER = 1
private const val SCROLL = 3
private const val CONTENT = 4
private const val OUTER_HANDLER = 81L
private const val SCROLL_HANDLER = 83L

/** The Host's answer that it took `x` and `y`: x in the low 32 bits, y in the high 32. */
private fun took(x: Float, y: Float): Long =
    (y.toRawBits().toLong() shl 32) or (x.toRawBits().toLong() and 0xffff_ffffL)

/**
 * A Host held in memory: the first batch on start, every event recorded in order with when it
 * arrived (System.nanoTime, the clock Choreographer's frame times are on) and the frame it
 * arrived in when a [FrameRecorder] is given, and an answer scripted per event.
 */
internal class RecordingHost(
    private val initial: List<Mutation>,
    private val frames: FrameRecorder? = null,
) : HostConnection {
    val events = mutableListOf<HostEvent>()
    val times = mutableListOf<Long>()
    val inFrame = mutableListOf<Long>()
    var answer: (HostEvent) -> Long = { 0L }

    override fun init(onMutation: (Mutation) -> Unit) = initial.forEach(onMutation)

    override fun dispatchEvent(event: HostEvent, onMutation: (Mutation) -> Unit): Long {
        events += event
        times += System.nanoTime()
        inFrame += frames?.current ?: -1L
        return answer(event)
    }

    override fun renderFrame(frameTimeNanos: Long, onMutation: (Mutation) -> Unit) = Unit

    override fun shutdown() = Unit

    fun nested(phase: NestedScrollPhase) =
        events.filterIsInstance<HostEvent.NestedScroll>().filter { it.phase == phase }
}

/**
 * Compose's frame clock with a note of each frame: its frame time, in the order frames came.
 * [current] is the frame whose work is running, set before any of that frame's callbacks, so
 * whatever a frame's work sends carries that frame, and what comes between frames (a timer)
 * carries the last one.
 */
internal class FrameRecorder(private val inner: MonotonicFrameClock) : MonotonicFrameClock {
    val frames = mutableListOf<Long>()
    var current = -1L
        private set

    override suspend fun <R> withFrameNanos(onFrame: (frameTimeNanos: Long) -> R): R =
        inner.withFrameNanos { time ->
            if (time != current) {
                current = time
                frames += time
            }
            onFrame(time)
        }
}

/** The platform's own overscroll effect, with a note of everything that reached it. */
private class WatchedOverscroll(private val platform: OverscrollEffect) : OverscrollEffect by platform {
    val reached = mutableListOf<Offset>()

    override fun applyToScroll(delta: Offset, source: ComposeSource, performScroll: (Offset) -> Offset): Offset =
        platform.applyToScroll(delta, source) { offered ->
            val consumed = performScroll(offered)
            val left = offered - consumed
            if (left != Offset.Zero) reached += left
            consumed
        }

    override suspend fun applyToFling(velocity: Velocity, performFling: suspend (Velocity) -> Velocity) =
        platform.applyToFling(velocity, performFling)
}

private class WatchedFactory(private val platform: OverscrollFactory?) : OverscrollFactory {
    val effects = mutableListOf<WatchedOverscroll>()

    override fun createOverscrollEffect(): OverscrollEffect {
        val inner = platform?.createOverscrollEffect() ?: return NoOverscroll
        return WatchedOverscroll(inner).also { effects += it }
    }

    override fun hashCode(): Int = System.identityHashCode(this)

    override fun equals(other: Any?): Boolean = this === other
}

private object NoOverscroll : OverscrollEffect {
    override fun applyToScroll(delta: Offset, source: ComposeSource, performScroll: (Offset) -> Offset) = performScroll(delta)

    override suspend fun applyToFling(velocity: Velocity, performFling: suspend (Velocity) -> Velocity) {
        performFling(velocity)
    }

    override val isInProgress: Boolean get() = false
}

private fun scrollingColumn(): List<Mutation> = listOf(
    Mutation.Create(SCROLL, WidgetKind.ScrollColumn),
    Mutation.SetModifier(SCROLL, 0, ProtocolModifier.RequiredSize(200f, 200f)),
    Mutation.SetProp(SCROLL, PropertyKind.OnNestedScroll, PropertyValue.Integer(SCROLL_HANDLER)),
    Mutation.SetProp(SCROLL, PropertyKind.NestedScrollKinds, PropertyValue.Integer(1L or 2L or 16L)),
    Mutation.Create(CONTENT, WidgetKind.Box),
    Mutation.SetModifier(CONTENT, 0, ProtocolModifier.RequiredSize(200f, 800f)),
    Mutation.Insert(SCROLL, CONTENT, 0),
)

/** A column at offset 0 that hears its PostScroll and Settled, `inside` dp of content tall. */
private fun wheelColumn(inside: Float = 800f): List<Mutation> = listOf(
    Mutation.Create(SCROLL, WidgetKind.ScrollColumn),
    Mutation.SetModifier(SCROLL, 0, ProtocolModifier.RequiredSize(200f, 200f)),
    Mutation.SetProp(SCROLL, PropertyKind.OnNestedScroll, PropertyValue.Integer(SCROLL_HANDLER)),
    Mutation.SetProp(SCROLL, PropertyKind.NestedScrollKinds, PropertyValue.Integer(2L or 16L)),
    Mutation.Create(CONTENT, WidgetKind.Box),
    Mutation.SetModifier(CONTENT, 0, ProtocolModifier.RequiredSize(200f, inside)),
    Mutation.Insert(SCROLL, CONTENT, 0),
)

/**
 * The Android renderer's scrolling cases, run on a device or emulator with real touch and
 * mouse wheel events dispatched to this Activity's window, so Compose's own Android input
 * path, resources and frame clock are the real ones.
 *
 * Each case keeps the name of the test it is, so a failing line leads to its requirement.
 * Every line goes to logcat as "scroll probe: ..." under DxcScrollProbe; the last is
 * "scroll probe: ok" or "scroll probe: N failed".
 *
 * No case waits on wall time. A case waits a number of frames, or for an event with a bound
 * in frames, and a check of when something happens counts frames of Compose's own clock, so
 * every case holds however slow the device is.
 */
class ScrollProbeActivity : ComponentActivity() {
    private val scope = MainScope()
    private val failures = ArrayList<String>()
    private var case = ""

    private fun log(line: String) = Log.i(TAG, "scroll probe: $line")

    private fun check(ok: Boolean, what: String) {
        if (ok) {
            log("pass: $case: $what")
        } else {
            failures += "$case: $what"
            log("FAIL: $case: $what")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        scope.launch {
            val cases = listOf<Pair<String, suspend () -> Unit>>(
                "fr80_android_touch_pull_reaches_post_scroll" to ::fr80_android_touch_pull_reaches_post_scroll,
                "fr46_android_ancestor_keeps_moves_while_a_child_scroll_drags" to
                    ::fr46_android_ancestor_keeps_moves_while_a_child_scroll_drags,
                "fr80_android_wheel_step_is_the_platform_scroll_factor" to
                    ::fr80_android_wheel_step_is_the_platform_scroll_factor,
                "fr80_android_wheel_settles_after_the_stop_rule" to ::fr80_android_wheel_settles_after_the_stop_rule,
                "fr80_android_wheel_reaching_the_edge_mid_animation_settles_by_the_stop_rule" to
                    ::fr80_android_wheel_reaching_the_edge_mid_animation_settles_by_the_stop_rule,
                "fr80_android_wheel_cancels_on_the_frame_that_crosses_the_edge" to
                    ::fr80_android_wheel_cancels_on_the_frame_that_crosses_the_edge,
            )
            for ((name, run) in cases) {
                case = name
                log("start: $name")
                try {
                    run()
                } catch (error: Throwable) {
                    check(false, "ran to the end ($error)")
                }
            }
            log(if (failures.isEmpty()) "ok" else "${failures.size} failed")
        }
    }

    override fun onDestroy() {
        clocks.forEach { it() }
        scope.cancel()
        super.onDestroy()
    }

    // ---- The harness: frames, nodes and input on this Activity's window. ----

    private suspend fun awaitFrame(): Long = suspendCancellableCoroutine { continuation ->
        Choreographer.getInstance().postFrameCallback { continuation.resume(it) }
    }

    /** A few frames, for composition, layout and what the last input started to settle. */
    private suspend fun idle(frames: Int = 5) = repeat(frames) { awaitFrame() }

    /** Shows `content` as the whole window and waits until the Host's tree is laid out. */
    private suspend fun show(content: @Composable () -> Unit) {
        setContent(content = content)
        idle()
        check(bounds(SCROLL) != null || bounds(OUTER) != null, "the Host's tree is laid out")
    }

    /**
     * Frames until a Settled arrives, then a few more, so a second one would show. Bounded in
     * frames, not time: a slow device takes longer and still gets the same frames.
     */
    private suspend fun untilSettled(host: RecordingHost) {
        var frames = 0
        while (host.nested(NestedScrollPhase.Settled).isEmpty() && frames++ < 600) awaitFrame()
        idle(10)
    }

    private fun roots(): List<ViewRootForTest> {
        val found = ArrayList<ViewRootForTest>()
        fun walk(view: android.view.View) {
            if (view is ViewRootForTest) found += view
            if (view is ViewGroup) for (index in 0 until view.childCount) walk(view.getChildAt(index))
        }
        walk(window.decorView)
        return found
    }

    /** Where node `id` is in the window, in pixels, or null when it is not laid out. */
    private fun bounds(id: Int): Rect? {
        val tag = nodeTestTag(id)
        for (root in roots()) {
            val node = root.semanticsOwner.getAllSemanticsNodes(mergingEnabled = false)
                .firstOrNull { it.config.getOrNull(SemanticsProperties.TestTag) == tag }
            if (node != null) return node.boundsInWindow
        }
        return null
    }

    /**
     * Where node `id`'s own top edge is in the window, whether or not it shows. Not the top of
     * [bounds]: those are the part that shows, and the top of a column's content stays at the
     * column's top however far the content has scrolled under it.
     */
    private fun top(id: Int): Float {
        val tag = nodeTestTag(id)
        for (root in roots()) {
            val node = root.semanticsOwner.getAllSemanticsNodes(mergingEnabled = false)
                .firstOrNull { it.config.getOrNull(SemanticsProperties.TestTag) == tag }
            if (node != null) return node.positionInWindow.y
        }
        return Float.NaN
    }

    private var downTime = 0L
    private var eventTime = 0L

    private fun touch(action: Int, at: Offset) {
        // A finger: an event made without pointer properties has no tool type, and Compose
        // reads that as an unknown pointer, not as touch.
        val finger = MotionEvent.PointerProperties().apply {
            id = 0
            toolType = MotionEvent.TOOL_TYPE_FINGER
        }
        val where = MotionEvent.PointerCoords().apply {
            x = at.x
            y = at.y
            pressure = 1f
            size = 1f
        }
        val event = MotionEvent.obtain(
            downTime, eventTime, action, 1, arrayOf(finger), arrayOf(where),
            0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0,
        )
        window.decorView.dispatchTouchEvent(event)
        event.recycle()
    }

    /** A finger put down at `at` and moved `steps` times by `step`, a frame between moves. */
    private suspend fun drag(at: Offset, step: Offset, steps: Int, lift: Boolean = true): Offset {
        downTime = SystemClock.uptimeMillis()
        eventTime = downTime
        touch(MotionEvent.ACTION_DOWN, at)
        var position = at
        repeat(steps) {
            awaitFrame()
            eventTime = SystemClock.uptimeMillis()
            position += step
            touch(MotionEvent.ACTION_MOVE, position)
        }
        if (lift) lift(position)
        return position
    }

    private suspend fun lift(at: Offset) {
        awaitFrame()
        eventTime = SystemClock.uptimeMillis()
        touch(MotionEvent.ACTION_UP, at)
    }

    /**
     * One mouse wheel event at `at`. `delta` is Compose's: positive scrolls the content down
     * the way a wheel turned towards the user does, which Android's vertical scroll axis
     * gives as negative.
     */
    private fun wheel(at: Offset, delta: Float) {
        val now = SystemClock.uptimeMillis()
        val properties = MotionEvent.PointerProperties().apply {
            id = 0
            toolType = MotionEvent.TOOL_TYPE_MOUSE
        }
        fun send(action: Int, scroll: Float) {
            val coords = MotionEvent.PointerCoords().apply {
                x = at.x
                y = at.y
                setAxisValue(MotionEvent.AXIS_VSCROLL, scroll)
            }
            val event = MotionEvent.obtain(
                now, now, action, 1, arrayOf(properties), arrayOf(coords), 0, 0, 1f, 1f, 0, 0,
                InputDevice.SOURCE_MOUSE, 0,
            )
            window.decorView.dispatchGenericMotionEvent(event)
            event.recycle()
        }
        send(MotionEvent.ACTION_HOVER_MOVE, 0f)
        send(MotionEvent.ACTION_SCROLL, -delta)
    }

    // ---- The cases. ----

    private suspend fun fr80_android_touch_pull_reaches_post_scroll() {
        val host = RecordingHost(scrollingColumn())
        host.answer = { event ->
            if (event is HostEvent.NestedScroll && event.phase == NestedScrollPhase.PostScroll) {
                took(event.availableX, event.availableY)
            } else {
                0L
            }
        }
        lateinit var factory: WatchedFactory
        show {
            factory = WatchedFactory(LocalOverscrollFactory.current)
            CompositionLocalProvider(LocalOverscrollFactory provides factory) {
                ComposeRustContent(rememberComposeRustHost(host))
            }
        }
        val before = top(CONTENT)
        // A finger pulling down at the top of the column.
        val at = drag(bounds(SCROLL)!!.center, Offset(0f, 20f), 12, lift = false)
        idle()
        val pulls = host.nested(NestedScrollPhase.PostScroll).filter { it.availableY > 0f }
        check(pulls.isNotEmpty(), "the pull reaches PostScroll on Android's touch path")
        check(pulls.all { it.source == NestedScrollSource.Drag && it.pointerType == NestedScrollPointer.Touch }, "$pulls")
        check(before == top(CONTENT), "the content does not move: $before, then ${top(CONTENT)}")
        // What the Host took never reached the stretch, so no stretch shows.
        check(factory.effects.isNotEmpty(), "the column uses the platform's overscroll effect")
        check(factory.effects.all { it.reached.isEmpty() && !it.isInProgress }, "the stretch got nothing")
        lift(at)
        idle()
    }

    private suspend fun fr46_android_ancestor_keeps_moves_while_a_child_scroll_drags() {
        // Down, Move, Up and Cancel: the wire tags less one, as shifts.
        val mask = (1L shl 3) or 1L or (1L shl 4) or (1L shl 5)
        val tree = listOf(
            Mutation.Create(OUTER, WidgetKind.Box),
            Mutation.SetModifier(OUTER, 0, ProtocolModifier.RequiredSize(200f, 200f)),
            Mutation.SetProp(OUTER, PropertyKind.OnPointer, PropertyValue.Integer(OUTER_HANDLER)),
            Mutation.SetProp(OUTER, PropertyKind.PointerKinds, PropertyValue.Integer(mask)),
            Mutation.Create(SCROLL, WidgetKind.ScrollColumn),
            Mutation.SetModifier(SCROLL, 0, ProtocolModifier.RequiredSize(200f, 200f)),
            Mutation.Create(CONTENT, WidgetKind.Box),
            Mutation.SetModifier(CONTENT, 0, ProtocolModifier.RequiredSize(200f, 800f)),
            Mutation.Insert(SCROLL, CONTENT, 0),
            Mutation.Insert(OUTER, SCROLL, 0),
        )
        val host = RecordingHost(tree)
        show { ComposeRustContent(rememberComposeRustHost(host)) }
        val before = top(CONTENT)
        drag(bounds(OUTER)!!.center, Offset(0f, -25f), 10)
        idle(30)
        check(top(CONTENT) < before, "the column took the drag and scrolled")
        val kinds = host.events.filterIsInstance<HostEvent.Pointer>().filter { it.nodeId == OUTER }.map { it.kind }
        check(kinds.firstOrNull() == PointerKind.Down, "the press starts with a Down: $kinds")
        check(kinds.lastOrNull() == PointerKind.Up, "the press ends with an Up: $kinds")
        check(PointerKind.Cancel !in kinds, "a scroll taking the drag is no cancel: $kinds")
        check(kinds.count { it == PointerKind.Move } >= 5, "the moves keep coming while the column scrolls: $kinds")
    }

    private suspend fun fr80_android_wheel_step_is_the_platform_scroll_factor() {
        val host = RecordingHost(wheelColumn())
        show { ComposeRustContent(rememberComposeRustHost(host)) }
        val configuration = ViewConfiguration.get(this)
        // Up at the top: the column cannot go that way, so the whole step is a pull past it.
        wheel(bounds(SCROLL)!!.center, -1f)
        untilSettled(host)
        val pulls = host.nested(NestedScrollPhase.PostScroll).filter { it.availableY > 0f }
        check(pulls.isNotEmpty(), "a wheel up at the top is a pull past the edge")
        check(pulls.all { it.source == NestedScrollSource.Wheel && it.pointerType == NestedScrollPointer.Mouse }, "$pulls")
        val pulled = pulls.sumOf { it.availableY.toDouble() }.toFloat()
        val factor = configuration.scaledVerticalScrollFactor
        check(abs(pulled - factor) < 0.5f, "one wheel step pulls $factor pixels, the platform's factor; it pulled $pulled")
    }

    private suspend fun fr80_android_wheel_settles_after_the_stop_rule() {
        // Counted in frames of Compose's own clock, as the crossing case below is: the second
        // wheel goes in on the frame after the first, while the first step is still animating,
        // and Settled must come in the frame the stop rule's wait after the run's last step
        // ends in, and in no frame before it.
        val clock = FrameRecorder(AndroidUiDispatcher.CurrentThread[MonotonicFrameClock]!!)
        val host = RecordingHost(wheelColumn(), clock)
        lateinit var density: Density
        showOnClock(clock) {
            density = LocalDensity.current
            LaunchedEffect(Unit) { while (true) withFrameNanos { } }
            ComposeRustContent(rememberComposeRustHost(host))
        }
        val at = bounds(SCROLL)!!.center
        wheel(at, 1f)
        clock.withFrameNanos { }
        check(host.nested(NestedScrollPhase.Settled).isEmpty(), "no Settled while the run goes on")
        val second = System.nanoTime()
        wheel(at, 1f)
        untilSettled(host)
        val events = host.events
        val settled = events.indices.filter { (events[it] as? HostEvent.NestedScroll)?.phase == NestedScrollPhase.Settled }
        check(settled.size == 1, "one Settled for the one run: $events")
        check(settled.singleOrNull()?.let { (events[it] as HostEvent.NestedScroll).source } == NestedScrollSource.Wheel, "Settled says Wheel")
        check(
            settled.singleOrNull()?.let { (events[it] as HostEvent.NestedScroll).pointerType } == NestedScrollPointer.Mouse,
            "Settled says Mouse",
        )
        if (settled.size != 1) return
        // The steps the run sent, each with the frame it was sent in.
        val steps = events.indices.filter { (events[it] as? HostEvent.NestedScroll)?.phase == NestedScrollPhase.PostScroll }
        // The second wheel joins the run where the run finds it, inside a frame of the first
        // step's animation: that frame sends the animation's step and then the new step's
        // first part, so it is the first frame after the wheel with two steps in it.
        val joined = steps.filter { host.times[it] > second }.groupBy { host.inFrame[it] }.values.firstOrNull { it.size >= 2 }
        check(joined != null, "the second wheel joined the run while its first step animated: $events")
        if (joined == null) return
        // The last animation runs from just after the joined frame's first part to the end of
        // both steps; its length in ms is the fork's rule on that distance.
        val first = joined[1]
        val distance = steps.filter { it > first }.sumOf { abs((events[it] as HostEvent.NestedScroll).consumedY).toDouble() }.toFloat()
        val speed = with(density) { 1.dp.toPx() }
        val animation = (distance / speed).roundToInt().coerceAtMost(100)
        val wait = maxOf(0L, 50L - animation)
        val last = steps.last()
        val frames = clock.frames
        val expected = if (wait == 0L) {
            frames.indexOf(host.inFrame[last])
        } else {
            val due = host.times[last] + wait * 1_000_000L
            frames.indexOfLast { it <= due }
        }
        val actual = frames.indexOf(host.inFrame[settled.single()])
        check(actual >= expected, "no Settled before the frame the stop rule's wait ends in: frame $actual, $expected expected")
        // The wait is counted from the end of the animation, and the animation's last frame
        // sends a step only when half a pixel or more is left for it. When the frame before
        // came a moment short of the animation's length, the last frame has less than that to
        // move, sends nothing and ends the run: Settled is then one frame after the last step.
        // With no wait that is the latest it can be; with a wait, the frame the wait ends in.
        val latest = if (wait == 0L) expected + 1 else expected
        check(
            actual <= latest,
            "Settled came in frame $actual, the stop rule's $wait ms after the last step ends in frame $expected " +
                "(the last animation took $animation ms; Settled was sent " +
                "${(host.times[settled.single()] - host.times[last]) / 1_000_000.0} ms after the last step, and the " +
                "frames from the last step's on began ${frames.drop(expected).take(3).map { (it - frames[expected]) / 1_000_000.0 }} ms apart; " +
                "each step as frame, frame time and when it was sent, in ms from the first: " +
                (steps + settled).map { index ->
                    val frame = frames.indexOf(host.inFrame[index])
                    val event = events[index] as HostEvent.NestedScroll
                    "${event.phase} ${event.consumedY} in $frame at ${(host.inFrame[index] - host.inFrame[steps[0]]) / 1_000_000.0}" +
                        " sent ${(host.times[index] - host.times[steps[0]]) / 1_000_000.0}"
                } + ")",
        )
    }

    private suspend fun fr80_android_wheel_reaching_the_edge_mid_animation_settles_by_the_stop_rule() {
        // Ten dp to scroll, and a wheel step much longer: the step's animation reaches the end
        // of the column part way, the frame there is not consumed in full, and the animation
        // ends. The rest is a push past the end, and the run stops by the wait after it.
        val host = RecordingHost(wheelColumn(inside = 210f))
        show { ComposeRustContent(rememberComposeRustHost(host)) }
        wheel(bounds(SCROLL)!!.center, 1f)
        awaitFrame()
        check(host.nested(NestedScrollPhase.Settled).isEmpty(), "no Settled at the first frame of the step")
        untilSettled(host)
        val pushes = host.nested(NestedScrollPhase.PostScroll).filter { it.availableY < 0f }
        check(pushes.isNotEmpty(), "what the column could not take went on as PostScroll")
        check(pushes.all { it.source == NestedScrollSource.Wheel }, "$pushes")
        check(host.nested(NestedScrollPhase.Settled).size == 1, "one Settled once the run stopped")
        val settledAt = host.events.indexOfFirst { it is HostEvent.NestedScroll && it.phase == NestedScrollPhase.Settled }
        val lastPush = host.events.indexOfLast { it is HostEvent.NestedScroll && it.phase == NestedScrollPhase.PostScroll }
        check(settledAt > lastPush, "Settled comes after the last push, not in the middle of the step")
    }

    private suspend fun fr80_android_wheel_cancels_on_the_frame_that_crosses_the_edge() {
        // Ten dp to scroll and one wheel step much longer. Compose's run splits the frame that
        // reaches the end: the part that fits scrolls the column and the rest is PostScroll, in
        // that one frame, and its animation ends there. The follower must end its animation on
        // the same frame, so the stop wait starts there and Settled comes in the frame that wait
        // ends in, not one frame later.
        //
        // Counted in frames, not milliseconds, so a slow emulator cannot fail it: every event is
        // marked with the frame of Compose's own clock it was sent in, the content keeps a frame
        // coming every vsync, and the frame Settled must be in is read from the frame times
        // that were recorded. The wait is a timer on the main thread, which runs between
        // frames in the order of its due time, so Settled belongs to the last frame that
        // started at or before the crossing plus the wait.
        val clock = FrameRecorder(AndroidUiDispatcher.CurrentThread[MonotonicFrameClock]!!)
        val host = RecordingHost(wheelColumn(inside = 210f), clock)
        lateinit var density: Density
        showOnClock(clock) {
            density = LocalDensity.current
            LaunchedEffect(Unit) { while (true) withFrameNanos { } }
            ComposeRustContent(rememberComposeRustHost(host))
        }
        val configuration = ViewConfiguration.get(this)
        wheel(bounds(SCROLL)!!.center, 1f)
        untilSettled(host)
        val events = host.events
        val crossing = events.indices.firstOrNull { index ->
            val event = events[index]
            event is HostEvent.NestedScroll && event.phase == NestedScrollPhase.PostScroll &&
                event.consumedY < 0f && event.availableY < 0f
        }
        check(crossing != null, "one frame both scrolled the column to its end and pushed past it: $events")
        val settled = events.indices.filter { (events[it] as? HostEvent.NestedScroll)?.phase == NestedScrollPhase.Settled }
        check(settled.size == 1, "one Settled: $events")
        if (crossing == null || settled.size != 1) return
        check(host.inFrame[crossing] >= 0, "the crossing was sent inside a frame")
        // The animation the step started, as the fork's rule times it.
        val step = configuration.scaledVerticalScrollFactor
        val threshold = with(density) { 6.dp.toPx() }
        val speed = with(density) { 1.dp.toPx() }
        val animation = ((step - threshold) / speed).roundToInt().coerceAtMost(100)
        val wait = maxOf(0L, 50L - animation)
        val due = host.times[crossing] + wait * 1_000_000L
        val frames = clock.frames
        val crossingFrame = frames.indexOf(host.inFrame[crossing])
        val expected = frames.indexOfLast { it <= due }
        val actual = frames.indexOf(host.inFrame[settled.single()])
        check(
            actual == expected,
            "Settled came ${actual - crossingFrame} frames after the crossing frame, " +
                "the stop rule's $wait ms from it ends ${expected - crossingFrame} frames after " +
                "(the animation took $animation ms; frame times ${frames.drop(crossingFrame).take(8)})",
        )
    }

    /** [show], with the content's composition, effects and nodes on `clock`. */
    private suspend fun showOnClock(clock: MonotonicFrameClock, content: @Composable () -> Unit) {
        val context = AndroidUiDispatcher.CurrentThread + clock
        val recomposer = Recomposer(context)
        val recomposing = CoroutineScope(context).launch { recomposer.runRecomposeAndApplyChanges() }
        val view = ComposeView(this)
        view.setParentCompositionContext(recomposer)
        view.setContent(content)
        setContentView(view)
        idle()
        check(bounds(SCROLL) != null, "the Host's tree is laid out")
        clocks += { recomposer.cancel(); recomposing.cancel() }
    }

    /** What stops each composition [showOnClock] started, run when the probe ends. */
    private val clocks = mutableListOf<() -> Unit>()

    private companion object {
        const val TAG = "DxcScrollProbe"
    }
}
