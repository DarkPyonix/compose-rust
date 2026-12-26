package dev.darkpyonix.composerust.foundation

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEvent
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.node.CompositionLocalConsumerModifierNode
import androidx.compose.ui.node.currentValueOf
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt

// The rule Compose's wheel scroll uses to end a run of wheel events, for the renderers whose
// Compose does not open it: Android (Google's foundation) and iOS (JetBrains' foundation). The
// desktop reads the same rule from the Compose fork (MouseWheelScrollRun), so a wheel run ends
// at the same moment on every target. This is the fork's runMouseWheelScroll and
// animateMouseWheelScroll (MouseWheelScrollingLogic.kt), step by step:
//
// - The first delta, with every delta already queued, starts a run unless it is below half a
//   pixel on both axes.
// - A step's leftover is the target less what the animation has reached. Below the animation
//   threshold (6 dp) it is dispatched at once, and the run waits 50 ms for the next delta.
// - Otherwise the threshold is dispatched at once and the rest is animated linearly at 1 dp per
//   millisecond, for at most 100 ms, frame by frame. Each frame dispatches what the animation
//   moved; a frame that is not consumed in full ends the animation. Each frame also adds every
//   delta queued since to the target, and ends the animation; the step then runs again at once
//   when the target is not within half a pixel of where the animation is.
// - An animation counts its time from its first frame. One that runs again at once counts from
//   the frame the one before it ended in (the fork animates one state with
//   `sequentialAnimation`), so the frame after a delta joined already moves.
// - When the animation ended any other way, the run waits 50 ms less the animation's length,
//   and not at all when that is 0 or less.
// - A delta that arrives in a wait replaces the target and starts the animation over from
//   zero; one below half a pixel ends the run. A wait that runs out ends the run.
// These targets have no precise wheel and keep smooth scrolling on, as the fork's native
// configs do, so no run is applied at once from its first delta.

private const val SCROLL_PROGRESS_TIMEOUT = 50L
private const val MAX_ANIMATION_DURATION = 100
private const val NANOS_PER_MILLI = 1_000_000.0
private const val NO_FRAME = Long.MIN_VALUE
private val ANIMATION_THRESHOLD = 6.dp
private val ANIMATION_SPEED = 1.dp

private fun Offset.isLowWheelDelta(): Boolean = abs(x) < 0.5f && abs(y) < 0.5f

private fun Offset.normalizedWheelDelta(): Offset {
    val size = getDistance()
    return if (size == 0f) Offset.Zero else this / size
}

/**
 * Follows a run of wheel events at `node` by the rule above. `dispatch` applies a delta the way
 * the scroll container would and returns the part it consumed.
 */
internal class StopRuleWheelRun(
    private val node: CompositionLocalConsumerModifierNode,
    private val dispatch: (Offset) -> Offset,
) : WheelRun {
    private val channel = Channel<Offset>(capacity = Channel.UNLIMITED)
    private var receiving: Job? = null

    /** The wheels sent to [channel] that no run has taken yet. */
    private var queued = 0

    override val hasNext: Boolean get() = queued > 0

    override var isRunning: Boolean by mutableStateOf(false)
        private set

    override var onStopped: (() -> Unit)? = null

    override fun onWheel(event: PointerEvent, delta: Offset) {
        if (event.type != PointerEventType.Scroll) return
        val modifierNode = node.node
        if (!modifierNode.isAttached) return
        if (channel.trySend(delta).isSuccess) queued++
        if (receiving != null) return
        receiving = modifierNode.coroutineScope.launch {
            try {
                while (isActive) {
                    val first = channel.receive()
                    queued--
                    val density = node.currentValueOf(LocalDensity)
                    run(first, with(density) { ANIMATION_THRESHOLD.toPx() }, with(density) { ANIMATION_SPEED.toPx() })
                }
            } finally {
                receiving = null
                isRunning = false
            }
        }
    }

    private fun sumPending(): Offset? {
        var sum: Offset? = null
        while (true) {
            val next = channel.tryReceive().getOrNull() ?: return sum
            queued--
            sum = (sum ?: Offset.Zero) + next
        }
    }

    /** The next delta within 50 ms less `animationMillis`, or null when the run has stopped. */
    private suspend fun awaitNext(animationMillis: Int): Offset? {
        val timeout = SCROLL_PROGRESS_TIMEOUT - animationMillis
        if (timeout <= 0) return null
        var next: Offset? = null
        coroutineScope {
            val timer = launch { delay(timeout) }
            val receiver = launch {
                next = channel.receive()
                queued--
                timer.cancel()
            }
            timer.join()
            receiver.cancel()
        }
        return next
    }

    private suspend fun run(first: Offset, threshold: Float, speed: Float) {
        var target = first + (sumPending() ?: Offset.Zero)
        if (target.isLowWheelDelta()) return
        // Where the animation has reached, from the start of the current target.
        var animated = Offset.Zero
        // The frame the last animation ended in, for the one that runs again at once to count
        // from; none before the first animation and after a wait.
        var lastFrame = NO_FRAME

        suspend fun waitNext(animationMillis: Int): Boolean {
            val next = awaitNext(animationMillis) ?: return false
            target = next
            animated = Offset.Zero
            lastFrame = NO_FRAME
            return !next.isLowWheelDelta()
        }

        isRunning = true
        try {
            var required = true
            while (required) {
                required = false
                val leftover = target - animated
                if (leftover.getDistance() < threshold) {
                    dispatch(leftover)
                    required = waitNext(0)
                } else {
                    val instant = leftover.normalizedWheelDelta() * threshold
                    dispatch(instant)
                    val from = animated + instant
                    animated = from
                    val goal = target
                    val millis = ((goal - from).getDistance() / speed).roundToInt().coerceAtMost(MAX_ANIMATION_DURATION)
                    var last = from
                    // Counting on from the last animation's frame, that frame is this one's
                    // first, at no time passed, and is not waited for again.
                    var start = lastFrame

                    // One frame of the animation; true when the animation ends in it.
                    fun frame(now: Long): Boolean {
                        if (start == NO_FRAME) start = now
                        lastFrame = now
                        val fraction =
                            if (millis == 0) 1f else ((now - start) / (millis * NANOS_PER_MILLI)).toFloat().coerceAtMost(1f)
                        animated = from + (goal - from) * fraction
                        val delta = animated - last
                        if (!delta.isLowWheelDelta()) {
                            val consumed = dispatch(delta)
                            // Not consumed in full: the container is at its edge, the animation ends.
                            if (!(delta - consumed).isLowWheelDelta()) return true
                            last += delta
                        }
                        val more = sumPending()
                        if (more != null) {
                            target += more
                            required = !(target - last).isLowWheelDelta()
                            return true
                        }
                        return fraction >= 1f
                    }

                    // Each frame's work runs inside the frame callback, as the fork's does. A
                    // wheel that arrives later in the same frame is then seen a frame later by
                    // both; read after the callback returned, it joined this run a frame
                    // before it joined Compose's.
                    var ended = start != NO_FRAME && frame(start)
                    while (!ended) ended = withFrameNanos { frame(it) }
                    if (!required) required = waitNext(millis)
                }
            }
        } finally {
            isRunning = false
            onStopped?.invoke()
        }
    }
}
