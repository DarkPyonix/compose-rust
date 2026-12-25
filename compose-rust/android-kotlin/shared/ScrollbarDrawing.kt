package dev.darkpyonix.composerust.ui.node

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ScrollState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.unit.Dp
import dev.darkpyonix.composerust.design.ResolvedTheme
import dev.darkpyonix.composerust.protocol.PropertyKind
import dev.darkpyonix.composerust.protocol.ScrollbarWidth
import dev.darkpyonix.composerust.ui.role

/** How long the bar takes to fade in and out, in milliseconds. */
private const val SCROLLBAR_FADE_MILLIS = 150

/** How long the bar stays after the content stops, before it starts to fade. */
private const val SCROLLBAR_LINGER_MILLIS = 500

/**
 * Where the thumb of a scrollbar sits along a viewport [viewport] pixels long showing
 * content that scrolls [maxValue] pixels further, at scroll position [value].
 *
 * Returns the thumb's start and length in pixels, or null when the content fits and there
 * is nothing to scroll, which is when no bar is drawn.
 */
internal fun scrollbarThumb(viewport: Float, value: Int, maxValue: Int): Pair<Float, Float>? {
    if (viewport <= 0f || maxValue <= 0 || maxValue == Int.MAX_VALUE) return null
    val content = viewport + maxValue
    val length = viewport * viewport / content
    val travel = viewport - length
    val start = travel * (value.coerceIn(0, maxValue).toFloat() / maxValue)
    return start to length
}

/** The thickness a [width] asks for out of the design system's [tokenThickness], or null for none. */
internal fun scrollbarThickness(width: ScrollbarWidth?, tokenThickness: Dp): Dp? = when (width) {
    ScrollbarWidth.None -> null
    ScrollbarWidth.Thin -> tokenThickness / 2
    else -> tokenThickness
}

/**
 * Draws a scroll container's scrollbar over the viewport this modifier is applied to.
 *
 * It belongs outside `verticalScroll` or `horizontalScroll` in the chain, so it measures
 * the viewport rather than the content. The bar lies along the end edge of the cross axis
 * at the design system's scrollbar thickness, halved for `Thin`, in the design system's
 * colour. A system without a persistent scrollbar shows it only while the content scrolls.
 */
@Composable
internal fun Modifier.hostScrollbar(node: Node, theme: ResolvedTheme, state: ScrollState, vertical: Boolean): Modifier {
    val style = theme.rules.scroll(theme)
    val thickness = scrollbarThickness(
        node.role(PropertyKind.ScrollbarWidth, ScrollbarWidth.entries.toTypedArray()),
        style.scrollbarThickness,
    ) ?: return this
    val shown = style.persistentScrollbar || state.isScrollInProgress
    val alpha by animateFloatAsState(
        targetValue = if (shown) 1f else 0f,
        animationSpec = if (shown) {
            tween(SCROLLBAR_FADE_MILLIS)
        } else {
            tween(SCROLLBAR_FADE_MILLIS, delayMillis = SCROLLBAR_LINGER_MILLIS)
        },
        label = "scrollbar",
    )
    val color = style.scrollbarColor
    return drawWithContent {
        drawContent()
        if (alpha <= 0f) return@drawWithContent
        val along = if (vertical) size.height else size.width
        val (start, length) = scrollbarThumb(along, state.value, state.maxValue) ?: return@drawWithContent
        val cross = thickness.toPx()
        val radius = CornerRadius(cross / 2, cross / 2)
        if (vertical) {
            drawRoundRect(color, Offset(size.width - cross, start), Size(cross, length), radius, alpha = alpha)
        } else {
            drawRoundRect(color, Offset(start, size.height - cross), Size(length, cross), radius, alpha = alpha)
        }
    }
}
