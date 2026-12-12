package dev.darkpyonix.composerust.test

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollSource as ComposeSource
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SkikoComposeUiTest
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.Density
import dev.darkpyonix.composerust.foundation.HostNestedScrollConnection
import dev.darkpyonix.composerust.protocol.HostEvent
import dev.darkpyonix.composerust.protocol.Mutation
import dev.darkpyonix.composerust.protocol.NestedScrollPhase
import dev.darkpyonix.composerust.protocol.NestedScrollPointer
import dev.darkpyonix.composerust.protocol.NestedScrollSource
import dev.darkpyonix.composerust.protocol.PointerKind
import dev.darkpyonix.composerust.protocol.PointerType
import dev.darkpyonix.composerust.protocol.WheelDeltaMode
import dev.darkpyonix.composerust.protocol.PropertyKind
import dev.darkpyonix.composerust.protocol.PropertyValue
import dev.darkpyonix.composerust.protocol.WidgetKind
import dev.darkpyonix.composerust.runtime.ComposeRustContent
import dev.darkpyonix.composerust.runtime.EventDispatcher
import dev.darkpyonix.composerust.runtime.HostConnection
import dev.darkpyonix.composerust.runtime.rememberComposeRustHost
import dev.darkpyonix.composerust.ui.node.NodeTable
import dev.darkpyonix.composerust.ui.node.nodeTestTag
import java.lang.management.ManagementFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail
import dev.darkpyonix.composerust.protocol.Modifier as ProtocolModifier

// Ids and handlers past the JVM's cache of small boxed integers, as a real tree's are, so a
// lookup that boxes one shows up as an allocation.
private const val OUTER = 1001
private const val INNER = 1002
private const val SCROLL = 1003
private const val CONTENT = 1004
private const val OUTER_HANDLER = 9001L
private const val INNER_HANDLER = 9002L
private const val SCROLL_HANDLER = 9003L

/** Inputs in one frame: 240 a second over 60 frames a second. */
private const val INPUTS_PER_FRAME = 4

/** Two seconds of frames. */
private const val FRAMES = 120

/** Frames played before anything is measured, so the JIT has compiled what is measured. */
private const val WARM_UP_FRAMES = 60

/** The wheel's bit in a pointer subscription: its wire tag, less one, as a shift. */
private const val WHEEL_BIT = 1L shl 6

/** The pre and post scroll phases' bits in a nested scroll subscription. */
private const val SCROLL_PHASES = 1L or 2L

/**
 * A nested scroll subscription that a held drag never sends anything for: fling steps, with no
 * phase to send them in. The node carries the same Compose modifiers as one subscribed to the
 * scroll phases, and the Host is never called.
 */
private const val QUIET_NESTED = 1L shl 5

/** A pointer subscription a trackpad's pan never sends anything for: the context menu. */
private const val QUIET_POINTER = 1L shl 7

/**
 * What a per-call figure may exceed the event record by: one object's alignment, the same
 * slack the nested scroll connection's own check allows.
 */
private const val SLACK = 8

/**
 * A Host that answers nothing and keeps nothing. It counts what it is sent in plain fields,
 * so it adds no allocation of its own to what is measured around it.
 */
private class CountingHost(private val tree: List<Mutation>) : HostConnection {
    var nested = 0
    var outerWheels = 0
    var innerWheels = 0

    override fun init(onMutation: (Mutation) -> Unit) = tree.forEach(onMutation)

    override fun dispatchEvent(event: HostEvent, onMutation: (Mutation) -> Unit): Long {
        when (event) {
            is HostEvent.NestedScroll -> nested++
            is HostEvent.Pointer -> if (event.kind == PointerKind.Wheel) {
                if (event.nodeId == OUTER) outerWheels++
                if (event.nodeId == INNER) innerWheels++
            }
            else -> Unit
        }
        return 0L
    }

    override fun renderFrame(frameTimeNanos: Long, onMutation: (Mutation) -> Unit) = Unit

    override fun shutdown() = Unit
}

private fun MutableList<Mutation>.sized(id: Int, widget: WidgetKind, width: Float, height: Float) {
    add(Mutation.Create(id, widget))
    add(Mutation.SetModifier(id, 0, ProtocolModifier.RequiredSize(width, height)))
}

/** A column of content far taller than two seconds of scrolling, inside `around`. */
private fun MutableList<Mutation>.column(around: Int) {
    sized(SCROLL, WidgetKind.ScrollColumn, 100f, 100f)
    sized(CONTENT, WidgetKind.Box, 100f, 100_000f)
    add(Mutation.Insert(SCROLL, CONTENT, 0))
    add(Mutation.Insert(around, SCROLL, 0))
}

/**
 * A box around a column, both subscribed to nested scroll: to both scroll phases when
 * `sending`, else to a mask the drag never sends for.
 *
 * The scene that sends nothing is subscribed too, so the two carry the same Compose modifiers.
 * Compose's hit path copies each pointer change and builds a `PointerEvent` for every pointer
 * input node an event passes, a subscriber's included; against a scene with no subscriber that
 * would be counted as the Renderer's, and none of it is.
 */
private fun nestedScene(sending: Boolean) = buildList {
    sized(OUTER, WidgetKind.Box, 100f, 100f)
    column(OUTER)
    val mask = if (sending) SCROLL_PHASES else QUIET_NESTED
    subscribeNested(OUTER, OUTER_HANDLER, mask)
    subscribeNested(SCROLL, SCROLL_HANDLER, mask)
}

/**
 * Two boxes, one inside the other, around a column; both boxes subscribe to pointer events,
 * to the wheel when `sending`, else to a kind a pan never produces, for the reason
 * [nestedScene] gives.
 */
private fun wheelScene(sending: Boolean) = buildList {
    sized(OUTER, WidgetKind.Box, 100f, 100f)
    sized(INNER, WidgetKind.Box, 100f, 100f)
    add(Mutation.Insert(OUTER, INNER, 0))
    column(INNER)
    val kinds = if (sending) WHEEL_BIT else QUIET_POINTER
    for ((id, handler) in listOf(OUTER to OUTER_HANDLER, INNER to INNER_HANDLER)) {
        add(Mutation.SetProp(id, PropertyKind.OnPointer, PropertyValue.Integer(handler)))
        add(Mutation.SetProp(id, PropertyKind.PointerKinds, PropertyValue.Integer(kinds)))
    }
}

/**
 * What scrolling costs the Renderer while it lasts: how many calls a frame makes, that no
 * input is sent twice, and what the Renderer allocates for them. The Host's side of the same
 * scenes is measured in the Host's own tests.
 */
@OptIn(ExperimentalTestApi::class)
class ScrollInputCostTest {
    private val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean

    /** Kept in a field so building a record cannot be optimised away while it is measured. */
    private var recordSink: HostEvent? = null

    /**
     * What one event record costs, measured rather than worked out from the runtime's object
     * layout, the way `BoundaryCostTest` measures a string.
     *
     * The record is the one thing a call has to build: the protocol's events are immutable
     * values handed to the Host, so a call that sends one makes one. Everything else on the
     * path, the dispatch transaction included, is meant to allocate nothing.
     */
    private fun bytesPerRecord(make: () -> HostEvent): Long {
        repeat(50_000) { recordSink = make() }
        val before = threads.currentThreadAllocatedBytes
        repeat(200_000) { recordSink = make() }
        return (threads.currentThreadAllocatedBytes - before) / 200_000
    }

    private fun ComposeUiTest.show(connection: HostConnection) {
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f)) {
                ComposeRustContent(rememberComposeRustHost(connection))
            }
        }
        waitForIdle()
        // The Host's tree arrives once the Host starts, after the first composition, and is
        // composed on the next frame. Compose's test clock runs no frame while it is frozen,
        // so a test that froze it plays that one frame itself.
        if (!mainClock.autoAdvance) mainClock.advanceTimeByFrame()
    }

    /** One frame of a finger's drag: four moves, then the frame. */
    private fun ComposeUiTest.dragFrame() {
        onNodeWithTag(nodeTestTag(SCROLL)).performTouchInput {
            repeat(INPUTS_PER_FRAME) { moveBy(Offset(0f, -3f), delayMillis = 4L) }
        }
        mainClock.advanceTimeByFrame()
    }

    /**
     * Bytes per call the nested scroll connection itself allocates: one input through two
     * subscribed nodes, four calls, against a dispatcher that answers at once and keeps
     * nothing. Averaged over many inputs after a warm-up, so it is what the compiled code
     * allocates and not what the interpreter did on the way.
     */
    private fun connectionBytesPerCall(): Long {
        val table = NodeTable()
        for ((id, handler) in listOf(OUTER to OUTER_HANDLER, INNER to INNER_HANDLER)) {
            table.apply(Mutation.Create(id, WidgetKind.Box))
            table.apply(Mutation.SetProp(id, PropertyKind.OnNestedScroll, PropertyValue.Integer(handler)))
            table.apply(Mutation.SetProp(id, PropertyKind.NestedScrollKinds, PropertyValue.Integer(SCROLL_PHASES)))
        }
        val dispatcher = object : EventDispatcher {
            var calls = 0L

            override fun dispatch(event: HostEvent): Boolean = false

            override fun dispatchForResult(event: HostEvent): Long = fail("a nested scroll step is sent as fields, not as $event")

            override fun dispatchNestedScroll(
                nodeId: Int,
                handlerId: Long,
                phase: NestedScrollPhase,
                source: NestedScrollSource,
                pointerType: NestedScrollPointer,
                availableX: Float,
                availableY: Float,
                consumedX: Float,
                consumedY: Float,
            ): Long {
                calls++
                return took(0f, -1f)
            }
        }
        val outer = HostNestedScrollConnection(table.node(OUTER)!!, dispatcher)
        val inner = HostNestedScrollConnection(table.node(INNER)!!, dispatcher)
        val step = Offset(0f, -6f)
        fun input() {
            val outerPre = outer.onPreScroll(step, ComposeSource.UserInput)
            val innerPre = inner.onPreScroll(step - outerPre, ComposeSource.UserInput)
            val left = step - outerPre - innerPre
            val innerPost = inner.onPostScroll(Offset.Zero, left, ComposeSource.UserInput)
            outer.onPostScroll(innerPost, left - innerPost, ComposeSource.UserInput)
        }
        repeat(50_000) { input() }
        val calls = dispatcher.calls
        val before = threads.currentThreadAllocatedBytes
        repeat(200_000) { input() }
        val bytes = threads.currentThreadAllocatedBytes - before
        return bytes / (dispatcher.calls - calls)
    }

    /**
     * A drag at 240 inputs a second through a box and the column inside it, both subscribed to
     * both scroll phases. No frame makes more than four inputs, two phases and two nodes of
     * calls, 16; the connection allocates nothing; and what the whole path allocates per call,
     * the dispatch transaction included, is the event record and nothing more. It is measured
     * against the same scene subscribed to nothing the drag sends, so what Compose spends on
     * the subscribers' modifiers is on both sides.
     */
    @Test
    fun fr80_nfr9_nested_scroll_calls_per_frame_are_bounded() {
        val machinery = connectionBytesPerCall()
        assertTrue(machinery < 8, "the nested scroll connection allocated $machinery bytes per call")

        val bytes = LongArray(2)
        // How often the global snapshot was advanced while the bytes were counted: each
        // advance builds a snapshot and tells its observers, so it says where bytes went.
        val advances = IntArray(2)
        var calls = 0
        for (subscribed in listOf(false, true)) {
            runComposeUiTest {
                mainClock.autoAdvance = false
                val host = CountingHost(nestedScene(sending = subscribed))
                show(host)
                onNodeWithTag(nodeTestTag(SCROLL)).performTouchInput { down(center) }
                repeat(WARM_UP_FRAMES) { dragFrame() }
                val first = host.nested
                var before = first
                var worst = 0
                var advanced = 0
                val observer = Snapshot.registerApplyObserver { _, _ -> advanced++ }
                val start = threads.currentThreadAllocatedBytes
                repeat(FRAMES) {
                    dragFrame()
                    val made = host.nested - before
                    if (made > worst) worst = made
                    before = host.nested
                }
                bytes[if (subscribed) 1 else 0] = threads.currentThreadAllocatedBytes - start
                observer.dispose()
                advances[if (subscribed) 1 else 0] = advanced
                onNodeWithTag(nodeTestTag(SCROLL)).performTouchInput { up() }
                if (worst > INPUTS_PER_FRAME * 2 * 2) fail("a frame made $worst nested scroll calls, more than 16")
                if (subscribed) {
                    calls = host.nested - first
                    assertTrue(calls > 0, "the drag reached the subscribers")
                    println("nested scroll: $calls calls in $FRAMES frames, at most $worst in one")
                } else {
                    assertEquals(0, host.nested, "a scene subscribed to fling steps alone sends nothing while dragged")
                }
            }
        }
        val perCall = (bytes[1] - bytes[0]) / calls
        val record = bytesPerRecord {
            HostEvent.NestedScroll(
                nodeId = OUTER,
                handlerId = OUTER_HANDLER,
                phase = NestedScrollPhase.PreScroll,
                source = NestedScrollSource.Drag,
                pointerType = NestedScrollPointer.Touch,
                availableX = 0f,
                availableY = -3f,
                consumedX = 0f,
                consumedY = 0f,
            )
        }
        println(
            "nested scroll: the Renderer allocated $perCall bytes per call on the whole path, " +
                "${bytes[1]} bytes against ${bytes[0]} sending nothing; one event record is ${record}B; " +
                "the global snapshot advanced ${advances[1]} times against ${advances[0]}",
        )
        assertTrue(
            perCall <= record + SLACK,
            "a nested scroll call allocated $perCall bytes on the Renderer's whole path, and the " +
                "event record it sends is ${record}B. The rest of the path, the dispatch " +
                "transaction included, is meant to allocate nothing in steady state. The global " +
                "snapshot advanced ${advances[1]} times in $calls calls, against ${advances[0]} sending nothing.",
        )
    }

    /**
     * A trackpad's pan at 240 moves a second over two wheel subscribers, one inside the other,
     * around a column. Each move reaches each subscriber exactly once, so no frame makes more
     * than four moves and two nodes of calls, 8, and none is sent twice. What the whole path
     * allocates per call is the event record and nothing more, measured against the same scene
     * subscribed to a kind a pan never produces.
     */
    @OptIn(InternalComposeUiApi::class)
    @Test
    fun fr46_nfr9_trackpad_wheel_calls_per_frame_are_bounded() {
        val bytes = LongArray(2)
        var calls = 0
        for (subscribed in listOf(false, true)) {
            runComposeUiTest {
                mainClock.autoAdvance = false
                val host = CountingHost(wheelScene(sending = subscribed))
                show(host)
                val at = onNodeWithTag(nodeTestTag(SCROLL)).fetchSemanticsNode().boundsInRoot.center
                val scene = (this as SkikoComposeUiTest).scene
                val move = Offset(0f, 3f)
                var moves = 0
                var twice = 0
                var worst = 0
                fun frame() {
                    val outerBefore = host.outerWheels
                    val innerBefore = host.innerWheels
                    runOnIdle {
                        repeat(INPUTS_PER_FRAME) {
                            val outer = host.outerWheels
                            val inner = host.innerWheels
                            scene.sendPointerEvent(PointerEventType.PanMove, at, panGestureOffset = move)
                            moves++
                            if (host.outerWheels - outer > 1 || host.innerWheels - inner > 1) twice++
                        }
                    }
                    mainClock.advanceTimeByFrame()
                    val made = host.outerWheels - outerBefore + host.innerWheels - innerBefore
                    if (made > worst) worst = made
                }
                runOnIdle { scene.sendPointerEvent(PointerEventType.PanStart, at) }
                repeat(WARM_UP_FRAMES) { frame() }
                val first = host.outerWheels + host.innerWheels
                val firstMoves = moves
                val start = threads.currentThreadAllocatedBytes
                repeat(FRAMES) { frame() }
                bytes[if (subscribed) 1 else 0] = threads.currentThreadAllocatedBytes - start
                runOnIdle { scene.sendPointerEvent(PointerEventType.PanEnd, at) }
                if (twice > 0) fail("$twice trackpad moves reached one subscriber twice")
                if (worst > INPUTS_PER_FRAME * 2) fail("a frame made $worst wheel calls, more than 8")
                if (subscribed) {
                    calls = host.outerWheels + host.innerWheels - first
                    assertEquals(2 * (moves - firstMoves), calls, "each move reaches each subscriber once")
                    println("trackpad wheel: $calls calls in $FRAMES frames, at most $worst in one")
                } else {
                    assertEquals(0, host.outerWheels + host.innerWheels, "a scene not subscribed to the wheel sends no wheel")
                }
            }
        }
        val perCall = (bytes[1] - bytes[0]) / calls
        val record = bytesPerRecord {
            HostEvent.Pointer(
                nodeId = OUTER,
                handlerId = OUTER_HANDLER,
                kind = PointerKind.Wheel,
                pointerId = 1,
                pointerType = PointerType.Mouse,
                x = 50f,
                y = 50f,
                buttons = 0,
                button = 0,
                modifiers = 0,
                clickCount = 0,
                deltaX = 0f,
                deltaY = 3f,
                deltaMode = WheelDeltaMode.Pixel,
                timestampNanos = 1_000_000L,
            )
        }
        println(
            "trackpad wheel: the Renderer allocated $perCall bytes per call on the whole path, " +
                "${bytes[1]} bytes against ${bytes[0]} sending nothing; one event record is ${record}B",
        )
        assertTrue(
            perCall <= record + SLACK,
            "a trackpad wheel call allocated $perCall bytes on the Renderer's whole path, and the " +
                "event record it sends is ${record}B. The rest of the path, the dispatch " +
                "transaction included, is meant to allocate nothing in steady state.",
        )
    }
}
