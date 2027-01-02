package dev.darkpyonix.composerust.design

import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderColors
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

// Material 3's slider with a thumb of the caller's, on Google's Material 3 that Android builds
// against. There the slider that takes a thumb takes its value directly, and the slot is
// experimental. The desktop renderers build against the Compose fork's Material 3, where that
// overload is gone; their copy is desktop/src/renderer/SliderSlot.kt.
@OptIn(ExperimentalMaterial3Api::class)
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
    Slider(
        value = value,
        onValueChange = onValueChange,
        modifier = modifier,
        enabled = enabled,
        valueRange = valueRange,
        steps = steps,
        colors = colors,
        interactionSource = interactionSource,
        thumb = { thumb() },
    )
}
