package dev.darkpyonix.composerust.foundation

import android.view.ViewConfiguration
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEvent
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.node.CompositionLocalConsumerModifierNode
import androidx.compose.ui.node.currentValueOf
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt

// Compose's mouse wheel rules on Android. The desktop's copy of this file reads them from the
// Compose fork; Android builds against Google's foundation, which keeps them internal, so they
// are written here, the same on both:
//
// - The step: Android's Compose scrolls a container by the wheel's scrollDelta times the
//   platform's scaled scroll factor, negated (AndroidConfig in AndroidScrollable.android.kt), so
//   this asks the same ViewConfiguration for the same factor.
// - The end of a run: the rule of the fork's MouseWheelScrollingLogic.kt (runMouseWheelScroll,
//   ScrollProgressTimeout = 50 ms), step by step. A delta below half a pixel on both axes starts
//   no run, and arriving as the next delta ends one. A leftover below the animation threshold
//   (6 dp) is applied at once, and the run waits 50 ms for the next delta. A larger one applies
//   the threshold at once and animates the rest at 1 dp per millisecond for at most 100 ms,
//   counted in frames; a delta that arrives meanwhile is added to the target and the step runs
//   again without a wait; when the animation ends the run waits 50 ms less its length, and not
//   at all when it took 50 ms or more. Android has no precise wheel and its smooth scrolling is
//   on, so no run is applied at once from its first delta.

private const val SCROLL_PROGRESS_TIMEOUT = 50L
private const val MAX_ANIMATION_DURATION = 100
private val ANIMATION_THRESHOLD = 6.dp
private val ANIMATION_SPEED = 1.dp

/** Android's wheel rules. */
internal val wheelScrollRule: WheelScrollRule? = object : WheelScrollRule {
    override fun pixels(node: CompositionLocalConsumerModifierNode, event: PointerEvent, bounds: IntSize): Offset =
        androidWheelPixels(ViewConfiguration.get(node.currentValueOf(LocalView).context), event)

    override fun follow(node: CompositionLocalConsumerModifierNode): WheelRun = AndroidWheelRun(node)
}

/** The step Android's Compose makes for `event`, from the platform's scroll factors. */
internal fun androidWheelPixels(configuration: ViewConfiguration, event: PointerEvent): Offset {
    if (event.type != PointerEventType.Scroll) return Offset.Zero
    var sum = Offset.Zero
    for (change in event.changes) sum += change.scrollDelta
    return Offset(
        sum.x * -configuration.scaledHorizontalScrollFactor,
        sum.y * -configuration.scaledVerticalScrollFactor,
    )
}

private fun Offset.isLow(): Boolean = abs(x) < 0.5f && abs(y) < 0.5f

private fun Offset.size(): Float = getDistance()

private fun Offset.normalized(): Offset {
    val size = size()
    return if (size == 0f) Offset.Zero else this / size
}

/** Follows a run of wheel events by the fork's rule; see the top of this file. */
internal class AndroidWheelRun(private val node: CompositionLocalConsumerModifierNode) : WheelRun {
    private val channel = Channel<Offset>(capacity = Channel.UNLIMITED)
    private var receiving: Job? = null

    override var isRunning: Boolean by mutableStateOf(false)
        private set

    override fun onWheel(event: PointerEvent, delta: Offset) {
        if (event.type != PointerEventType.Scroll) return
        val modifierNode = node.node
        if (!modifierNode.isAttached) return
        channel.trySend(delta)
        if (receiving != null) return
        receiving = modifierNode.coroutineScope.launch {
            try {
                while (isActive) {
                    val first = channel.receive()
                    val density = node.currentValueOf(LocalDensity)
                    follow(first, with(density) { ANIMATION_THRESHOLD.toPx() }, with(density) { ANIMATION_SPEED.toPx() })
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
            sum = (sum ?: Offset.Zero) + next
        }
    }

    /** The next delta within `SCROLL_PROGRESS_TIMEOUT - animationMillis`, or null: the run stopped. */
    private suspend fun awaitNext(animationMillis: Int): Offset? {
        val timeout = SCROLL_PROGRESS_TIMEOUT - animationMillis
        if (timeout <= 0) return null
        var next: Offset? = null
        coroutineScope {
            val timer = launch { delay(timeout) }
            val receiver = launch {
                next = channel.receive()
                timer.cancel()
            }
            timer.join()
            receiver.cancel()
        }
        return next
    }

    private suspend fun follow(first: Offset, threshold: Float, speed: Float) {
        var target = first + (sumPending() ?: Offset.Zero)
        if (target.isLow()) return
        isRunning = true
        try {
            var applied = Offset.Zero
            var again = true
            while (again) {
                again = false
                val leftover = target - applied
                if (leftover.size() < threshold) {
                    val next = awaitNext(0)
                    if (next != null) {
                        target = next
                        applied = Offset.Zero
                        again = !next.isLow()
                    }
                } else {
                    applied += leftover.normalized() * threshold
                    val from = applied
                    val millis = ((target - from).size() / speed).roundToInt().coerceAtMost(MAX_ANIMATION_DURATION)
                    val start = withFrameMillis { it }
                    var interrupted = false
                    while (true) {
                        val now = withFrameMillis { it }
                        val fraction = if (millis == 0) 1f else ((now - start).toFloat() / millis).coerceAtMost(1f)
                        applied = from + (target - from) * fraction
                        val more = sumPending()
                        if (more != null) {
                            target += more
                            interrupted = true
                            again = !(target - applied).isLow()
                            break
                        }
                        if (fraction >= 1f) break
                    }
                    if (!interrupted || !again) {
                        val next = awaitNext(millis)
                        if (next != null) {
                            target = next
                            applied = Offset.Zero
                            again = !next.isLow()
                        }
                    }
                }
            }
        } finally {
            isRunning = false
        }
    }
}
