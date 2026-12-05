package dev.darkpyonix.composerust.foundation

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEvent
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.node.CompositionLocalConsumerModifierNode
import androidx.compose.ui.node.currentValueOf
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp

// Compose's mouse wheel rules on iOS and iPadOS. The desktop's copy of this file reads them from
// the Compose fork; iOS builds against JetBrains' Compose, which keeps them internal.
// - The step: a mouse or trackpad wheel that UIKit hands Compose arrives as a Scroll event, and
//   JetBrains' iOS Compose scrolls a container by its scrollDelta times 64 dp, negated
//   (UiKitScrollConfig in UikitScrollable.ios.kt). This is that number.
// - The end of a run: the fork's rule, written out once for Android and iOS in WheelStopRule.kt.

/** The pixels of one wheel unit in JetBrains' iOS scroll config. */
private val IOS_WHEEL_UNIT = 64.dp

/** iOS's wheel rules. */
internal val wheelScrollRule: WheelScrollRule? = object : WheelScrollRule {
    override fun pixels(node: CompositionLocalConsumerModifierNode, event: PointerEvent, bounds: IntSize): Offset =
        if (event.type != PointerEventType.Scroll) {
            Offset.Zero
        } else {
            var sum = Offset.Zero
            for (change in event.changes) sum += change.scrollDelta
            iosWheelPixels(with(node.currentValueOf(LocalDensity)) { IOS_WHEEL_UNIT.toPx() }, sum)
        }

    override fun follow(node: CompositionLocalConsumerModifierNode, dispatch: (Offset) -> Offset): WheelRun =
        StopRuleWheelRun(node, dispatch)
}

/**
 * The step JetBrains' iOS Compose makes for a wheel event whose changes' scrollDelta add up to
 * `scrollDelta`, a wheel unit being `unitPixels`.
 */
internal fun iosWheelPixels(unitPixels: Float, scrollDelta: Offset): Offset = scrollDelta * -unitPixels
