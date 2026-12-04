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
// Android builds against Google's foundation, which has neither, so Android has a file of its
// own under the same name (android/src/bridge/WheelScrollSlot.kt).

/** The fork's wheel rules. */
internal val wheelScrollRule: WheelScrollRule? = object : WheelScrollRule {
    override fun pixels(node: CompositionLocalConsumerModifierNode, event: PointerEvent, bounds: IntSize): Offset =
        node.mouseWheelScrollDelta(event, bounds)

    override fun follow(node: CompositionLocalConsumerModifierNode): WheelRun = object : WheelRun {
        // Every delta counts as consumed: only the moment the run stops is read.
        private val run = MouseWheelScrollRun(node)

        override fun onWheel(event: PointerEvent, delta: Offset) = run.onWheel(event, delta)

        override val isRunning: Boolean get() = run.isRunning
    }
}
