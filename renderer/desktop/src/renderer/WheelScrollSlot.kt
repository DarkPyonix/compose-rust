@file:OptIn(InternalFoundationApi::class)

package dev.darkpyonix.composerust.foundation

import androidx.compose.foundation.InternalFoundationApi
import androidx.compose.foundation.gestures.MouseWheelScrollRun
import androidx.compose.foundation.gestures.mouseWheelScrollDelta
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEvent
import androidx.compose.ui.node.CompositionLocalConsumerModifierNode
import androidx.compose.ui.unit.IntSize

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

        override fun onWheel(event: PointerEvent, delta: Offset) = run.onWheel(event, delta)

        override val isRunning: Boolean get() = run.isRunning
    }
}
