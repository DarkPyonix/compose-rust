package dev.darkpyonix.composerust.design

import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderColors
import androidx.compose.material3.SliderState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier

// Material 3's slider with a thumb of the caller's, on the Compose this renderer is built with
// (1.13.0-rc01). There the slider that takes a thumb takes its value as a SliderState and its
// change as onValueChange, and the value-and-thumb overload is gone. Android builds against
// Google's Material 3, which still has that overload and not this one, so Android has a file
// of its own under the same name (android/src/bridge/SliderSlot.kt). The state is kept the way
// Material's own value overload keeps it: one per steps and range, given the value every time.
@Composable
internal fun SliderWithThumb(
    value: Float,
    onValueChange: (Float) -> Unit,
    modifier: Modifier,
    enabled: Boolean,
    valueRange: ClosedFloatingPointRange<Float>,
    steps: Int,
    colors: SliderColors,
    interactionSource: MutableInteractionSource,
    thumb: @Composable () -> Unit,
) {
    val state = remember(steps, valueRange) { SliderState(value, steps, valueRange) }
    state.value = value
    Slider(
        state = state,
        onValueChange = onValueChange,
        modifier = modifier,
        enabled = enabled,
        colors = colors,
        interactionSource = interactionSource,
        thumb = { thumb() },
    )
}
