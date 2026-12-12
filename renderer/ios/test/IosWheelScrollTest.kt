package dev.darkpyonix.composerust.foundation

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import kotlin.test.Test
import kotlin.test.assertEquals

/** The wheel step on iOS and iPadOS: the number JetBrains' iOS Compose scrolls a container by. */
class IosWheelScrollTest {
    @Test
    fun fr80_ios_wheel_step_is_the_uikit_scroll_config_unit() {
        // UiKitScrollConfig: scrollDelta times 64 dp, negated. At three pixels to the dp a
        // scrollDelta of -1 is 192 pixels, and one of 0.5 across is -96.
        val unit = with(Density(3f)) { 64.dp.toPx() }
        assertEquals(Offset(0f, 192f), iosWheelPixels(unit, Offset(0f, -1f)))
        assertEquals(Offset(-96f, 0f), iosWheelPixels(unit, Offset(0.5f, 0f)))
        assertEquals(Offset.Zero, iosWheelPixels(unit, Offset.Zero))
    }
}
