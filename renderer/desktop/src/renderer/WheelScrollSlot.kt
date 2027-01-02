@file:OptIn(InternalFoundationApi::class)

package dev.darkpyonix.composerust.foundation

import androidx.compose.foundation.InternalFoundationApi
import androidx.compose.foundation.gestures.MouseWheelScrollRun
import androidx.compose.foundation.gestures.mouseWheelScrollDelta
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEvent
import androidx.compose.ui.node.CompositionLocalConsumerModifierNode
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.unit.IntSize
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

// Compose's own mouse wheel rules, on the Compose fork this renderer is built with. The fork
// opens them as `mouseWheelScrollDelta` (how far one wheel event scrolls a container of a given
// size) and `MouseWheelScrollRun` (when a run of wheel events stops, by the rule a scrollable
// uses), both marked InternalFoundationApi, so this file is the one place that opts in.
// Android builds against Google's foundation and iOS against JetBrains' Compose, which have
// neither, so each has a file of its own under the same name (android/src/bridge/ and ios/src/)
// that takes the step from its platform and follows the run by WheelStopRule.kt.

/** The fork's wheel rules. */
internal val wheelScrollRule: WheelScrollRule? = object : WheelScrollRule {
    override fun pixels(node: CompositionLocalConsumerModifierNode, event: PointerEvent, bounds: IntSize): Offset =
        node.mouseWheelScrollDelta(event, bounds)

    override fun follow(node: CompositionLocalConsumerModifierNode, dispatch: (Offset) -> Offset): WheelRun = object : WheelRun {
        private val run = MouseWheelScrollRun(node, dispatch)

        // The fork's run says only whether it is running, as snapshot state, so its end is
        // watched for: once it has started, and then stopped.
        private var watching: Job? = null

        /** Whether the run being watched has been seen to start. */
        private var started = false

        /** Whether a wheel came after the watched run stopped and before that was noticed. */
        private var late = false

        override val hasNext: Boolean get() = late || run.isRunning

        override fun onWheel(event: PointerEvent, delta: Offset) {
            if (started && !run.isRunning) late = true
            run.onWheel(event, delta)
            if (watching?.isActive == true || !node.node.isAttached) return
            watching = node.node.coroutineScope.launch {
                do {
                    late = false
                    started = false
                    snapshotFlow { run.isRunning }.first { it }
                    started = true
                    snapshotFlow { run.isRunning }.first { !it }
                    val next = hasNext
                    onStopped?.invoke()
                } while (next)
                started = false
                watching = null
            }
        }

        override val isRunning: Boolean get() = run.isRunning

        override var onStopped: (() -> Unit)? = null
    }
}
