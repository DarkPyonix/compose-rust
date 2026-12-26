package dev.darkpyonix.composerust.foundation

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollSource as ComposeSource
import androidx.compose.ui.input.pointer.PointerEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.node.CompositionLocalConsumerModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.PointerInputModifierNode
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import dev.darkpyonix.composerust.protocol.HostEvent
import dev.darkpyonix.composerust.protocol.Mutation
import dev.darkpyonix.composerust.protocol.NestedScrollPhase
import dev.darkpyonix.composerust.protocol.NestedScrollPointer
import dev.darkpyonix.composerust.protocol.NestedScrollSource
import dev.darkpyonix.composerust.protocol.PropertyKind
import dev.darkpyonix.composerust.protocol.PropertyValue
import dev.darkpyonix.composerust.protocol.WidgetKind
import dev.darkpyonix.composerust.runtime.EventDispatcher
import dev.darkpyonix.composerust.ui.node.NodeTable
import kotlin.math.roundToInt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The stop rule written out for the targets whose Compose keeps it closed, run here on the
 * test clock, where a frame is 16 ms and the density is 1.
 */
@OptIn(ExperimentalTestApi::class)
class WheelStopRuleTest {
    /** What a run dispatched and when it stopped, on the test clock. */
    private class Heard {
        val steps = ArrayList<Pair<Long, Float>>()
        var stoppedAt = -1L

        /** Whether another wheel was waiting, each time a run stopped. */
        val nextAtStop = ArrayList<Boolean>()

        /** What input the connection says a step comes from, step by step. */
        val sources = ArrayList<NestedScrollSource>()
        val pointers = ArrayList<NestedScrollPointer>()

        /** Sends one more wheel from inside this step, and leaves the step unconsumed. */
        var wheelInStep = -1
        var now: () -> Long = { 0L }
    }

    private class FollowElement(private val heard: Heard) : ModifierNodeElement<FollowNode>() {
        override fun create() = FollowNode(heard)

        override fun update(node: FollowNode) = Unit

        override fun equals(other: Any?) = other is FollowElement && other.heard === heard

        override fun hashCode() = heard.hashCode()
    }

    /**
     * Feeds each wheel event to a run as a step of [WHEEL] pixels, consumed in full, and tells a
     * subscribed node's connection of each step, as a container inside that node does.
     */
    private class FollowNode(private val heard: Heard) :
        Modifier.Node(),
        PointerInputModifierNode,
        CompositionLocalConsumerModifierNode {
        private var event: PointerEvent? = null
        private val connection = subscribedConnection(heard)
        private val run: StopRuleWheelRun = StopRuleWheelRun(this, ::step).also {
            it.onStopped = {
                heard.stoppedAt = heard.now()
                heard.nextAtStop += it.hasNext
                connection.settleWheel(it.hasNext)
            }
        }

        private fun step(delta: Offset): Offset {
            heard.steps += heard.now() to delta.y
            connection.onPostScroll(delta, Offset.Zero, ComposeSource.UserInput)
            if (heard.steps.size != heard.wheelInStep) return delta
            wheel(event!!)
            return Offset.Zero
        }

        private fun wheel(pointerEvent: PointerEvent) {
            connection.wheel = true
            connection.pointerType = NestedScrollPointer.Mouse
            run.onWheel(pointerEvent, Offset(0f, WHEEL))
        }

        override fun onPointerEvent(pointerEvent: PointerEvent, pass: PointerEventPass, bounds: IntSize) {
            if (pass == PointerEventPass.Main && pointerEvent.type == PointerEventType.Scroll) {
                event = pointerEvent
                wheel(pointerEvent)
            }
        }

        override fun onCancelPointerInput() = Unit
    }

    @Test
    fun fr80_a_wheel_that_joins_a_run_animates_on_from_the_frame_it_joined_in() = runComposeUiTest {
        val heard = Heard()
        heard.now = { mainClock.currentTime }
        mainClock.autoAdvance = false
        setContent { Box(Modifier.size(100.dp).testTag(TAG).then(FollowElement(heard))) }
        fun wheel() = onNodeWithTag(TAG).performMouseInput { scroll(1f) }

        wheel()
        repeat(3) { mainClock.advanceTimeByFrame() }
        wheel()
        repeat(20) { mainClock.advanceTimeByFrame() }

        val steps = heard.steps
        assertEquals(2 * WHEEL, steps.sumOf { it.second.toDouble() }.toFloat(), 0.01f, "both wheels were scrolled in full: $steps")
        // Each wheel's first part is the threshold, at once; the second such step is the join.
        val joins = steps.indices.filter { it > 0 && steps[it].second == THRESHOLD }
        assertEquals(1, joins.size, "one wheel joined the run: $steps")
        val joinedAt = steps[joins.single()].first
        val after = steps.drop(joins.single() + 1)
        val millis = after.sumOf { it.second.toDouble() }.roundToInt().coerceAtMost(100)
        assertTrue(millis > 50, "the animation is long enough for the run to end with it: $millis ms, $steps")
        // Compose animates one state on, so the frame after the join has already moved a
        // frame's worth. Counting from that frame instead ends the run a frame late.
        assertEquals(joinedAt + FRAME, after.first().first, "the frame after the join moves: $steps")
        assertEquals(FRAME.toFloat(), after.first().second, 0.01f, "by one frame at 1 dp a millisecond: $steps")
        val end = after.last().first
        assertTrue(end - joinedAt >= millis && end - joinedAt - FRAME < millis, "the animation ends $millis ms after the join: $steps")
        assertEquals(end, heard.stoppedAt, "the run stops in the frame of its last step: $steps")
    }

    /**
     * A run whose animation took over 50 ms ends with it and waits for nothing. A wheel that
     * came after the run last looked for one starts the next run, and is still a mouse wheel.
     */
    @Test
    fun fr80_a_wheel_that_comes_as_a_run_ends_is_still_a_wheel() = runComposeUiTest {
        val heard = Heard()
        heard.now = { mainClock.currentTime }
        // The first animated step: the run ends in it without looking for another wheel.
        heard.wheelInStep = 2
        mainClock.autoAdvance = false
        setContent { Box(Modifier.size(100.dp).testTag(TAG).then(FollowElement(heard))) }

        onNodeWithTag(TAG).performMouseInput { scroll(1f) }
        repeat(20) { mainClock.advanceTimeByFrame() }

        assertEquals(listOf(true, false), heard.nextAtStop, "the first run stopped with a wheel waiting: ${heard.steps}")
        val second = heard.steps.drop(2).sumOf { it.second.toDouble() }.toFloat()
        assertEquals(WHEEL, second, 0.01f, "the waiting wheel was scrolled in full: ${heard.steps}")
        assertTrue(heard.sources.all { it == NestedScrollSource.Wheel }, "every step is a wheel's: ${heard.sources}")
        assertTrue(heard.pointers.all { it == NestedScrollPointer.Mouse }, "every step is a mouse's: ${heard.pointers}")
        assertEquals(heard.steps.size + 2, heard.sources.size, "each step and both ends were reported")
    }

    private companion object {
        /** The connection of a node that subscribed to steps and ends, writing down what it says. */
        fun subscribedConnection(heard: Heard): HostNestedScrollConnection {
            val table = NodeTable()
            table.apply(Mutation.Create(SUBSCRIBER, WidgetKind.Box))
            table.apply(Mutation.SetProp(SUBSCRIBER, PropertyKind.OnNestedScroll, PropertyValue.Integer(1L)))
            val kinds = nestedScrollPhaseBit(NestedScrollPhase.PostScroll) or nestedScrollPhaseBit(NestedScrollPhase.Settled)
            table.apply(Mutation.SetProp(SUBSCRIBER, PropertyKind.NestedScrollKinds, PropertyValue.Integer(kinds.toLong())))
            val dispatcher = object : EventDispatcher {
                override fun dispatch(event: HostEvent): Boolean = false

                override fun dispatchForResult(event: HostEvent): Long = 0L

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
                    heard.sources += source
                    heard.pointers += pointerType
                    return 0L
                }
            }
            return HostNestedScrollConnection(table.node(SUBSCRIBER)!!, dispatcher)
        }

        const val SUBSCRIBER = 1
        const val TAG = "follow"
        const val WHEEL = 64f
        const val THRESHOLD = 6f
        const val FRAME = 16L
    }
}
