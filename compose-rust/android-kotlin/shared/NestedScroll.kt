package dev.darkpyonix.composerust.foundation

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.gestures.ScrollableState
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollDispatcher
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.PointerEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.node.CompositionLocalConsumerModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.currentValueOf
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.node.PointerInputModifierNode
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.Velocity
import dev.darkpyonix.composerust.protocol.NestedScrollPhase
import dev.darkpyonix.composerust.protocol.NestedScrollPointer
import dev.darkpyonix.composerust.protocol.NestedScrollSource as WireSource
import dev.darkpyonix.composerust.protocol.PropertyKind
import dev.darkpyonix.composerust.protocol.PropertyValue
import dev.darkpyonix.composerust.runtime.EventDispatcher
import dev.darkpyonix.composerust.ui.node.NodeTable
import androidx.compose.ui.input.nestedscroll.NestedScrollSource as ComposeSource
import androidx.compose.ui.input.pointer.PointerType as ComposePointerType
import dev.darkpyonix.composerust.ui.node.Node as HostNode

/**
 * Nested scroll for the nodes that subscribed to it.
 *
 * A subscribed node carries Compose's `Modifier.nestedScroll` with a connection that asks the
 * Host, on the same call, how much of each step it takes. The modifier sits in the node's own
 * chain, outside the scroll modifier of a node that scrolls, so a scroll container hears its
 * own scroll as well as every scroll inside it. Compose decides the order: `PreScroll` and
 * `PreFling` from the outermost subscriber in, `PostScroll` and `PostFling` from the innermost
 * out, each subscriber handed what the one before it left.
 *
 * Lengths go to the Host in physical pixels and velocities in pixels a second, the way Compose
 * hands them over, so nothing is divided here and multiplied again on the other side.
 */

/** The mask bit that asks for the scroll phases of a fling as well. */
internal const val NESTED_SCROLL_FLING_SCROLL = 1 shl 5

/** The bit of one phase in a subscription mask: the phase's wire tag, less one, as a shift. */
internal fun nestedScrollPhaseBit(phase: NestedScrollPhase): Int = when (phase) {
    NestedScrollPhase.PreScroll -> 1
    NestedScrollPhase.PostScroll -> 1 shl 1
    NestedScrollPhase.PreFling -> 1 shl 2
    NestedScrollPhase.PostFling -> 1 shl 3
    NestedScrollPhase.Settled -> 1 shl 4
}

/** The phases a node subscribed to, or 0 for a node that subscribed to none. */
internal fun HostNode.nestedScrollKinds(): Int =
    (property(PropertyKind.NestedScrollKinds) as? PropertyValue.Integer)?.value?.toInt() ?: 0

/** Whether a node has both halves of a nested scroll subscription: a handler and a phase. */
internal fun HostNode.subscribesToNestedScroll(): Boolean =
    handler(PropertyKind.OnNestedScroll) != null && nestedScrollKinds() != 0

/**
 * Whether `nodeId` or a node above it subscribes to nested scroll. Read in composition, so a
 * subscription that comes or goes above a scroll container recomposes the container.
 */
internal fun NodeTable.nestedScrollSubscriberAtOrAbove(nodeId: Int): Boolean {
    var current = nodeId
    var steps = 0
    while (current != NodeTable.ROOT_ID && steps++ <= 1024) {
        val entry = node(current) ?: return false
        if (entry.subscribesToNestedScroll()) return true
        current = entry.parentId
    }
    return false
}

/**
 * The part of the Host's answer that may be taken: the same direction as `available`, and no
 * more than it. A NaN, a step the other way or a step past what was there is cut rather than
 * refused, the way a scroll request past the end is.
 */
internal fun clampNestedScrollAnswer(answer: Float, available: Float): Float = when {
    answer.isNaN() || available == 0f -> 0f
    available > 0f -> answer.coerceIn(0f, available)
    else -> answer.coerceIn(available, 0f)
}

/** The x the Host took, from the low 32 bits of its answer. */
internal fun nestedScrollAnswerX(result: Long): Float = Float.fromBits(result.toInt())

/** The y the Host took, from the high 32 bits of its answer. */
internal fun nestedScrollAnswerY(result: Long): Float = Float.fromBits((result ushr 32).toInt())

/**
 * One subscribed node's connection to Compose's nested scroll.
 *
 * Compose's callbacks do not say what input a step came from, so the node also watches the
 * pointer events that reach it on their way in ([NestedScrollInputNode]): a press says which
 * pointer, a wheel says mouse, a trackpad's pan says trackpad. Those are the events that make
 * the scroll containers inside it move, so the last one seen is the input of the next step.
 */
internal class HostNestedScrollConnection(
    var host: HostNode,
    var dispatcher: EventDispatcher,
) : NestedScrollConnection {
    /** The input of the gesture under way, which a fling and its `Settled` carry too. */
    var pointerType: NestedScrollPointer = NestedScrollPointer.None

    /** Whether the input under way is a mouse wheel, which makes Compose's user input `Wheel`. */
    var wheel = false

    /** The source of the gesture's steps, which its fling phases and `Settled` report. */
    private var gestureSource: WireSource = WireSource.Drag

    /** Whether anything of this gesture was handed to this node, so a `Settled` belongs to it. */
    private var active = false

    private fun mask(): Int = host.nestedScrollKinds()

    private fun wants(phase: NestedScrollPhase): Boolean = mask() and nestedScrollPhaseBit(phase) != 0

    private fun wireSource(source: ComposeSource): WireSource = when {
        source == ComposeSource.SideEffect -> WireSource.Fling
        wheel -> WireSource.Wheel
        else -> WireSource.Drag
    }

    /** Sends one phase and answers what the Host took, as raw bits. 0 when nothing was sent. */
    private fun send(
        phase: NestedScrollPhase,
        source: WireSource,
        availableX: Float,
        availableY: Float,
        consumedX: Float,
        consumedY: Float,
    ): Long {
        // Read as the property itself, not `handler()`, whose nullable Long would box the id.
        val handler = host.property(PropertyKind.OnNestedScroll) as? PropertyValue.Integer ?: return 0L
        if (host.removed) return 0L
        // As fields, not a HostEvent: an event object per step was 56 bytes on every call.
        return dispatcher.dispatchNestedScroll(
            host.id, handler.value, phase, source, pointerType,
            availableX, availableY, consumedX, consumedY,
        )
    }

    /** A scroll step, both phases: what the Host took, cut to what was available. */
    private fun scroll(phase: NestedScrollPhase, consumed: Offset, available: Offset, source: ComposeSource): Offset {
        val wire = wireSource(source)
        // A fling's steps come every frame. A Host that did not ask for them is not called.
        if (wire == WireSource.Fling && mask() and NESTED_SCROLL_FLING_SCROLL == 0) return Offset.Zero
        if (wire != WireSource.Fling) gestureSource = wire
        active = true
        if (!wants(phase)) return Offset.Zero
        val result = send(phase, wire, available.x, available.y, consumed.x, consumed.y)
        if (result == 0L) return Offset.Zero
        return Offset(
            clampNestedScrollAnswer(nestedScrollAnswerX(result), available.x),
            clampNestedScrollAnswer(nestedScrollAnswerY(result), available.y),
        )
    }

    private fun fling(phase: NestedScrollPhase, consumed: Velocity, available: Velocity): Velocity {
        active = true
        if (!wants(phase)) return Velocity.Zero
        val result = send(phase, gestureSource, available.x, available.y, consumed.x, consumed.y)
        if (result == 0L) return Velocity.Zero
        return Velocity(
            clampNestedScrollAnswer(nestedScrollAnswerX(result), available.x),
            clampNestedScrollAnswer(nestedScrollAnswerY(result), available.y),
        )
    }

    override fun onPreScroll(available: Offset, source: ComposeSource): Offset =
        scroll(NestedScrollPhase.PreScroll, Offset.Zero, available, source)

    override fun onPostScroll(consumed: Offset, available: Offset, source: ComposeSource): Offset =
        scroll(NestedScrollPhase.PostScroll, consumed, available, source)

    override suspend fun onPreFling(available: Velocity): Velocity =
        fling(NestedScrollPhase.PreFling, Velocity.Zero, available)

    override suspend fun onPostFling(consumed: Velocity, available: Velocity): Velocity {
        val taken = fling(NestedScrollPhase.PostFling, consumed, available)
        // The finger is up and the fling it started is over: the gesture has settled.
        settle()
        return taken
    }

    /**
     * Tells the Host the gesture that was handing it steps is over, once, and forgets its
     * input. A gesture that never reached this node says nothing.
     */
    fun settle() {
        if (!active) return
        active = false
        if (wants(NestedScrollPhase.Settled)) send(NestedScrollPhase.Settled, gestureSource, 0f, 0f, 0f, 0f)
        pointerType = NestedScrollPointer.None
        wheel = false
        gestureSource = WireSource.Drag
    }

    /**
     * Settles a run of wheel events. With [hasNext] a wheel that came too late for the run has
     * already passed this node, so the steps it is about to make are still a mouse wheel's.
     */
    fun settleWheel(hasNext: Boolean) {
        settle()
        if (!hasNext) return
        wheel = true
        pointerType = NestedScrollPointer.Mouse
    }
}

/**
 * How many nodes of one table carry the nested scroll pieces: a subscriber's connection, and a
 * scroll container's edge wheel. A tree with no subscriber carries neither.
 */
internal class NestedScrollRegistry {
    var connections = 0
        internal set
    var edgeWheels = 0
        internal set

    /**
     * The scroll container the latest wheel event reached, innermost, so a wheel run's follower
     * knows what the container would consume of each step.
     */
    internal var wheelContainer: EdgeWheelNode? = null
}

/**
 * The modifier of a node that subscribes to nested scroll. Call it only for such a node.
 *
 * The connection is kept across compositions, so a gesture under way keeps its input when the
 * node recomposes, and the chain stays equal when nothing about the subscription changed.
 */
@Composable
internal fun hostNestedScroll(node: HostNode, table: NodeTable, dispatcher: EventDispatcher): Modifier {
    val connection = remember(node.id, table) {
        HostNestedScrollConnection(node, dispatcher)
    }
    connection.host = node
    connection.dispatcher = dispatcher
    return remember(connection) {
        NestedScrollInputElement(connection, table.nestedScroll).nestedScroll(connection)
    }
}

private data class NestedScrollInputElement(
    val connection: HostNestedScrollConnection,
    val registry: NestedScrollRegistry,
) : ModifierNodeElement<NestedScrollInputNode>() {
    override fun create() = NestedScrollInputNode(connection, registry)

    override fun update(node: NestedScrollInputNode) {
        node.connection = connection
        if (node.registry !== registry) {
            node.registry.connections--
            registry.connections++
            node.registry = registry
        }
    }
}

/**
 * Watches, without taking anything, the pointer events that pass a subscribed node on their way
 * in, to know what input the next scroll step comes from. A mouse wheel has no release, so
 * this is also where the end of a run of wheel events is waited for, by Compose's own rule.
 */
internal class NestedScrollInputNode(
    var connection: HostNestedScrollConnection,
    var registry: NestedScrollRegistry,
) : Modifier.Node(), PointerInputModifierNode, CompositionLocalConsumerModifierNode {
    override fun onAttach() {
        registry.connections++
    }

    /** Follows the wheel events that pass this node by Compose's rule for ending a wheel run. */
    private var wheelFollower: WheelRun? = null

    /**
     * How far the container under the wheel can still go each way in the run under way, in
     * pixels: read from the container when the run takes its first step and then reduced by
     * what the run takes, so the run splits a step at the edge where Compose's own run does,
     * whatever the container's state shows while Compose moves it alongside.
     */
    private var runRoomPositive = 0f
    private var runRoomNegative = 0f
    private var runRoomRead = false

    private fun dispatchWheel(step: Offset): Offset {
        val container = registry.wheelContainer ?: return step
        if (!runRoomRead) {
            runRoomPositive = container.roomToward(1f)
            runRoomNegative = container.roomToward(-1f)
            runRoomRead = true
        }
        val along = if (container.vertical) step.y else step.x
        val taken = when {
            along > 0f -> minOf(along, runRoomPositive).also { runRoomPositive -= it; runRoomNegative += it }
            along < 0f -> maxOf(along, -runRoomNegative).also { runRoomNegative += it; runRoomPositive -= it }
            else -> 0f
        }
        return if (container.vertical) Offset(step.x, taken) else Offset(taken, step.y)
    }

    override fun onPointerEvent(pointerEvent: PointerEvent, pass: PointerEventPass, bounds: IntSize) {
        if (pass != PointerEventPass.Initial) return
        val changes = pointerEvent.changes
        if (changes.isEmpty()) return
        val change = changes[0]
        when (pointerEvent.type) {
            PointerEventType.Press -> {
                connection.wheel = false
                connection.pointerType = when (change.type) {
                    ComposePointerType.Touch -> NestedScrollPointer.Touch
                    ComposePointerType.Stylus, ComposePointerType.Eraser -> NestedScrollPointer.Pen
                    else -> NestedScrollPointer.Mouse
                }
            }
            PointerEventType.Scroll -> {
                connection.wheel = true
                connection.pointerType = NestedScrollPointer.Mouse
                followWheel(pointerEvent, bounds)
            }
            PointerEventType.PanStart, PointerEventType.PanMove -> {
                connection.wheel = false
                connection.pointerType = NestedScrollPointer.Trackpad
            }
            else -> Unit
        }
    }

    /**
     * Feeds one wheel event to the follower and settles the run when Compose's wheel scroll
     * would stop it: once the follower's run has started and then stopped. A wheel too small to
     * start a run starts none in Compose either, and the waiting carries over to the next one.
     */
    private fun followWheel(event: PointerEvent, bounds: IntSize) {
        val rule = wheelScrollRule ?: return
        if (!isAttached) return
        val follower = wheelFollower ?: rule.follow(this, ::dispatchWheel).also {
            it.onStopped = { if (isAttached && connection.wheel) connection.settleWheel(it.hasNext) }
            wheelFollower = it
        }
        // A wheel outside a run starts a new one, which reads the container's room afresh.
        if (!follower.isRunning) runRoomRead = false
        follower.onWheel(event, rule.pixels(this, event, bounds))
    }

    override fun onCancelPointerInput() = Unit

    override fun onDetach() {
        registry.connections--
        wheelFollower?.onStopped = null
        wheelFollower = null
    }
}

/**
 * Compose's own rules for a mouse wheel over a scroll container: how many pixels one wheel
 * event moves it, and when a run of wheel events has ended. Both are decided inside Compose's
 * wheel scrolling and are not public in Compose itself; the Compose fork opens them, and
 * `wheelScrollRule` in WheelScrollSlot.kt reads them. Android and iOS build against a Compose
 * that keeps them closed, so their WheelScrollSlot.kt takes the step from the same platform
 * numbers their Compose scrolls by and follows the run with the fork's rule (WheelStopRule.kt).
 */
internal interface WheelScrollRule {
    /**
     * The step `event`, a wheel event, makes in a container of `bounds` pixels at `node`, signed
     * as Compose signs a scroll: positive moves the content down or right. The same number
     * Compose's wheel scroll would hand the container's nested scroll.
     */
    fun pixels(node: CompositionLocalConsumerModifierNode, event: PointerEvent, bounds: IntSize): Offset

    /**
     * A follower of the wheel events that reach `node`, by the rule that ends a wheel scroll.
     * `dispatch` applies a step the way the scroll container under the wheel would and returns
     * what it consumed: a step the container cannot take in full ends the run's animation, as
     * it ends a scrollable's.
     */
    fun follow(node: CompositionLocalConsumerModifierNode, dispatch: (Offset) -> Offset): WheelRun
}

/** Follows a run of wheel events the way Compose's wheel scroll does. */
internal interface WheelRun {
    /** Feeds one wheel event and the step it makes. */
    fun onWheel(event: PointerEvent, delta: Offset)

    /** True while a run is in progress. */
    val isRunning: Boolean

    /**
     * Read when a run has stopped: whether a wheel has come that the stopped run did not take.
     * That wheel starts a run of its own, and no further event will say what input it is.
     */
    val hasNext: Boolean

    /**
     * Called each time a run that started has stopped, at the moment it stops. A call and not
     * a state to watch: a watcher hears of a state's change only once the snapshot system has
     * passed it on, which on Android is a frame after the run's last step.
     */
    var onStopped: (() -> Unit)?
}

/**
 * The part of a scroll container that hands a nested scroll subscriber above it the wheel
 * the container itself could not use because it is at the edge on that axis. Compose's wheel
 * scroll does not consume such a wheel and sends it nowhere, so a pull past the edge with a
 * mouse would otherwise reach no `PostScroll`.
 *
 * Placed outside the container's scroll modifier, so it sees the wheel after the container did
 * and only when the container left it. Nothing is placed without a subscriber at or above the
 * container, or where the Compose the renderer builds against has no wheel rules.
 */
@Composable
internal fun Modifier.edgeWheel(
    node: HostNode,
    table: NodeTable,
    state: ScrollableState,
    vertical: Boolean,
): Modifier {
    val rule = wheelScrollRule ?: return this
    if (!table.nestedScrollSubscriberAtOrAbove(node.id)) return this
    val dispatcher = remember(node.id) { NestedScrollDispatcher() }
    return this
        .nestedScroll(EdgeWheelConnection, dispatcher)
        .then(EdgeWheelElement(rule, dispatcher, state, vertical, table.nestedScroll))
}

/** The edge filler's own connection: it never takes anything, it only dispatches. */
private object EdgeWheelConnection : NestedScrollConnection

private data class EdgeWheelElement(
    val rule: WheelScrollRule,
    val dispatcher: NestedScrollDispatcher,
    val state: ScrollableState,
    val vertical: Boolean,
    val registry: NestedScrollRegistry,
) : ModifierNodeElement<EdgeWheelNode>() {
    override fun create() = EdgeWheelNode(rule, dispatcher, state, vertical, registry)

    override fun update(node: EdgeWheelNode) {
        node.rule = rule
        node.dispatcher = dispatcher
        node.state = state
        node.vertical = vertical
        if (node.registry !== registry) {
            node.registry.edgeWheels--
            registry.edgeWheels++
            node.registry = registry
        }
    }
}

internal class EdgeWheelNode(
    var rule: WheelScrollRule,
    var dispatcher: NestedScrollDispatcher,
    var state: ScrollableState,
    var vertical: Boolean,
    var registry: NestedScrollRegistry,
) : Modifier.Node(), PointerInputModifierNode, CompositionLocalConsumerModifierNode {
    override fun onAttach() {
        registry.edgeWheels++
    }

    override fun onDetach() {
        registry.edgeWheels--
        if (registry.wheelContainer === this) registry.wheelContainer = null
    }

    /**
     * Whether a step of positive sign (content moving down or right on the screen) scrolls this
     * container forward, towards its last item. Compose's own rule
     * (ScrollableDefaults.reverseDirection): a container scrolls backward on a positive step,
     * unless its layout is reversed, and a horizontal one the other way again right to left.
     */
    private fun positiveIsForward(): Boolean {
        val reversed = when (val scrolled = state) {
            is LazyListState -> scrolled.layoutInfo.reverseLayout
            is LazyGridState -> scrolled.layoutInfo.reverseLayout
            else -> false
        }
        return positiveScrollsForward(reversed, vertical, currentValueOf(LocalLayoutDirection))
    }

    /** How far this container can still go for a step of `along`'s sign on its axis, in pixels. */
    fun roomToward(along: Float): Float {
        if (along == 0f) return 0f
        val forward = (along > 0f) == positiveIsForward()
        return scrollRoom(state, vertical, forward)
    }

    override fun onPointerEvent(pointerEvent: PointerEvent, pass: PointerEventPass, bounds: IntSize) {
        // The Initial pass runs from the outside in, so the last container to see it is the
        // innermost one under the wheel.
        if (pass == PointerEventPass.Initial && pointerEvent.type == PointerEventType.Scroll) {
            registry.wheelContainer = this
            return
        }
        if (pass != PointerEventPass.Main || pointerEvent.type != PointerEventType.Scroll) return
        val changes = pointerEvent.changes
        if (changes.isEmpty()) return
        val change = changes[0]
        if (change.isConsumed) return
        val step = rule.pixels(this, pointerEvent, bounds)
        // Only the container's own axis, and only towards an edge it cannot pass.
        val along = if (vertical) step.y else step.x
        if (along == 0f || roomToward(along) > 0f) return
        val available = if (vertical) Offset(0f, along) else Offset(along, 0f)
        val before = dispatcher.dispatchPreScroll(available, ComposeSource.UserInput)
        val left = available - before
        val after = dispatcher.dispatchPostScroll(Offset.Zero, left, ComposeSource.UserInput)
        // Taken by any subscriber: the wheel is spent, and no container further out moves.
        if (before != Offset.Zero || after != Offset.Zero) {
            for (index in changes.indices) changes[index].consume()
        }
    }

    override fun onCancelPointerInput() = Unit
}

/**
 * Whether a positive step on the screen scrolls a container forward: Compose's
 * ScrollableDefaults.reverseDirection with the layout's reverseLayout as reverseScrolling.
 */
internal fun positiveScrollsForward(reversed: Boolean, vertical: Boolean, direction: LayoutDirection): Boolean =
    reversed != (!vertical && direction == LayoutDirection.Rtl)

/** A scrollable that can say how far it can still go each way, in pixels. */
internal interface ScrollRoom {
    fun roomBackward(): Float
    fun roomForward(): Float
}

/**
 * How far `state` can still scroll one way, in pixels, for each scrollable the renderer uses.
 * A ScrollState knows its value and its maximum. A lazy list or grid knows it only once its
 * first or last item is laid out, which is when an edge is near; until then the room is more
 * than any wheel step. Item offsets are measured along the layout's own direction from where
 * the content starts after `beforeContentPadding`, whether or not the layout is reversed: at
 * the start the first item sits at 0, and at the end the last item ends at
 * `viewportEndOffset - afterContentPadding`, which is where Compose's own scroll bounds put
 * both paddings. Which way a step on the screen goes is the caller's (positiveIsForward).
 */
internal fun scrollRoom(state: ScrollableState, vertical: Boolean, forward: Boolean): Float {
    if (forward && !state.canScrollForward) return 0f
    if (!forward && !state.canScrollBackward) return 0f
    return when (state) {
        is ScrollRoom -> if (forward) state.roomForward() else state.roomBackward()
        is ScrollState -> if (forward) (state.maxValue - state.value).toFloat() else state.value.toFloat()
        is LazyListState -> {
            val info = state.layoutInfo
            val items = info.visibleItemsInfo
            if (items.isEmpty()) return Float.POSITIVE_INFINITY
            if (forward) {
                val last = items.last()
                if (last.index != info.totalItemsCount - 1) return Float.POSITIVE_INFINITY
                (last.offset + last.size - (info.viewportEndOffset - info.afterContentPadding)).coerceAtLeast(0).toFloat()
            } else {
                val first = items.first()
                if (first.index != 0) return Float.POSITIVE_INFINITY
                (-first.offset).coerceAtLeast(0).toFloat()
            }
        }
        is LazyGridState -> {
            val info = state.layoutInfo
            val items = info.visibleItemsInfo
            if (items.isEmpty()) return Float.POSITIVE_INFINITY
            fun start(item: androidx.compose.foundation.lazy.grid.LazyGridItemInfo) =
                if (vertical) item.offset.y else item.offset.x
            fun length(item: androidx.compose.foundation.lazy.grid.LazyGridItemInfo) =
                if (vertical) item.size.height else item.size.width
            if (forward) {
                if (items.none { it.index == info.totalItemsCount - 1 }) return Float.POSITIVE_INFINITY
                val end = items.maxOf { start(it) + length(it) }
                (end - (info.viewportEndOffset - info.afterContentPadding)).coerceAtLeast(0).toFloat()
            } else {
                if (items.none { it.index == 0 }) return Float.POSITIVE_INFINITY
                (-items.minOf { start(it) }).coerceAtLeast(0).toFloat()
            }
        }
        else -> Float.POSITIVE_INFINITY
    }
}

/**
 * The node a code editor's surface is drawn for, so the surface, which knows nothing of nodes,
 * can put the scroll pieces a node's scroll container gets around its own scroll modifiers.
 * Provided by the renderer around the surface; null where a surface is drawn without a node.
 */
internal class ScrollHost(val node: HostNode, val table: NodeTable)

internal val LocalScrollHost = staticCompositionLocalOf<ScrollHost?> { null }

/** [edgeWheel] for a code editor's surface, through the node [LocalScrollHost] names. */
@Composable
internal fun Modifier.editorEdgeWheel(state: ScrollableState, vertical: Boolean): Modifier {
    val host = LocalScrollHost.current ?: return this
    return edgeWheel(host.node, host.table, state, vertical)
}
