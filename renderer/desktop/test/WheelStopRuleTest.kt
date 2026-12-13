package dev.darkpyonix.composerust.foundation

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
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
        var now: () -> Long = { 0L }
    }

    private class FollowElement(private val heard: Heard) : ModifierNodeElement<FollowNode>() {
        override fun create() = FollowNode(heard)

        override fun update(node: FollowNode) = Unit

        override fun equals(other: Any?) = other is FollowElement && other.heard === heard

        override fun hashCode() = heard.hashCode()
    }

    /** Feeds each wheel event to a run as a step of [WHEEL] pixels, consumed in full. */
    private class FollowNode(private val heard: Heard) :
        Modifier.Node(),
        PointerInputModifierNode,
        CompositionLocalConsumerModifierNode {
        private val run = StopRuleWheelRun(this) { delta ->
            heard.steps += heard.now() to delta.y
            delta
        }.also { it.onStopped = { heard.stoppedAt = heard.now() } }

        override fun onPointerEvent(pointerEvent: PointerEvent, pass: PointerEventPass, bounds: IntSize) {
            if (pass == PointerEventPass.Main && pointerEvent.type == PointerEventType.Scroll) {
                run.onWheel(pointerEvent, Offset(0f, WHEEL))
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

    private companion object {
        const val TAG = "follow"
        const val WHEEL = 64f
        const val THRESHOLD = 6f
        const val FRAME = 16L
    }
}
