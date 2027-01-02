package dev.darkpyonix.composerust.foundation

import android.view.ViewConfiguration
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEvent
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.node.CompositionLocalConsumerModifierNode
import androidx.compose.ui.node.currentValueOf
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.IntSize

// Compose's mouse wheel rules on Android. The desktop's copy of this file reads them from the
// Compose fork; Android builds against Google's foundation, which keeps them internal.
// - The step: Android's Compose scrolls a container by the wheel's scrollDelta times the
//   platform's scaled scroll factor, negated (AndroidConfig in AndroidScrollable.android.kt), so
//   this asks the same ViewConfiguration for the same factor.
// - The end of a run: the fork's rule, written out once for Android and iOS in WheelStopRule.kt.

/** Android's wheel rules. */
internal val wheelScrollRule: WheelScrollRule? = object : WheelScrollRule {
    override fun pixels(node: CompositionLocalConsumerModifierNode, event: PointerEvent, bounds: IntSize): Offset =
        androidWheelPixels(ViewConfiguration.get(node.currentValueOf(LocalView).context), event)

    override fun follow(node: CompositionLocalConsumerModifierNode, dispatch: (Offset) -> Offset): WheelRun =
        StopRuleWheelRun(node, dispatch)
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
