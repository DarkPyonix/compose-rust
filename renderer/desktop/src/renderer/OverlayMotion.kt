package dev.darkpyonix.composerust.foundation

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.GraphicsContext
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionOnScreen
import androidx.compose.ui.platform.LocalGraphicsContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.toSize
import androidx.compose.ui.window.PopupPositionProvider
import dev.darkpyonix.composerust.design.OverlayKind
import dev.darkpyonix.composerust.design.OverlayMotion
import dev.darkpyonix.composerust.design.ResolvedTheme
import dev.darkpyonix.composerust.protocol.MotionRole
import dev.darkpyonix.composerust.ui.node.platformReducedMotion
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** The side of the window a sheet is attached to, and so the side it slides in from. */
enum class OverlayEdge { Start, Top, End, Bottom }

/**
 * What an overlay looks like part of the way in or out: how opaque it is, how large, and
 * how far it stands from its place as a fraction of its own size.
 */
internal data class OverlayFrame(val alpha: Float, val scale: Float, val slide: Float)

/**
 * The frame of an overlay that is [progress] of the way in, 0 being its first frame and 1
 * its resting look. A system asked to reduce motion changes the opacity and nothing else.
 */
internal fun overlayEnterFrame(motion: OverlayMotion, progress: Float, reducedMotion: Boolean): OverlayFrame {
    val t = progress.coerceIn(0f, 1f)
    if (reducedMotion) return OverlayFrame(t, 1f, 0f)
    return OverlayFrame(
        alpha = if (motion.slides) 1f else t,
        scale = motion.enterScale + (1f - motion.enterScale) * t,
        slide = if (motion.slides) 1f - t else 0f,
    )
}

/**
 * The frame of an overlay that is [progress] of the way out, starting from being [shown]
 * of the way in: one closed while it was still opening leaves from where it had got to.
 */
internal fun overlayExitFrame(motion: OverlayMotion, shown: Float, progress: Float, reducedMotion: Boolean): OverlayFrame {
    val from = overlayEnterFrame(motion, shown, reducedMotion)
    val t = progress.coerceIn(0f, 1f)
    if (reducedMotion) return OverlayFrame(from.alpha * (1f - t), 1f, 0f)
    return OverlayFrame(
        alpha = if (motion.slides) from.alpha else from.alpha * (1f - t),
        scale = from.scale + (motion.exitScale - from.scale) * t,
        slide = if (motion.slides) from.slide + (1f - from.slide) * t else 0f,
    )
}

/** How long an overlay takes to come in or go out, in milliseconds. */
internal fun overlayMillis(theme: ResolvedTheme, role: MotionRole, reducedMotion: Boolean): Int =
    // Read from the table rather than through the theme's motion, which answers no run at
    // all for a system asked to reduce motion. An overlay that appears inside one frame is
    // what this motion exists to end, so a reduced one still fades, at the quick length.
    theme.rules.motion.millis(if (reducedMotion) MotionRole.Quick else role).coerceAtLeast(0)

/** The offset, in px, of an overlay of [size] that stands [slide] of its own size outside [edge]. */
internal fun overlaySlideOffset(edge: OverlayEdge?, size: Size, slide: Float, layoutDirection: LayoutDirection): Offset {
    if (edge == null || slide == 0f) return Offset.Zero
    val startSign = if (layoutDirection == LayoutDirection.Ltr) -1f else 1f
    return when (edge) {
        OverlayEdge.Top -> Offset(0f, -size.height * slide)
        OverlayEdge.Bottom -> Offset(0f, size.height * slide)
        OverlayEdge.Start -> Offset(startSign * size.width * slide, 0f)
        OverlayEdge.End -> Offset(-startSign * size.width * slide, 0f)
    }
}

/**
 * The corner or edge of a popup that touches its anchor, as the point its opening grows
 * from: a menu under its button grows down from the button, one that had to open above
 * it grows up.
 */
internal fun anchoredOrigin(anchor: IntRect, popup: IntRect): TransformOrigin {
    val y = when {
        popup.top >= anchor.bottom -> 0f
        popup.bottom <= anchor.top -> 1f
        else -> 0.5f
    }
    val x = when {
        popup.left >= anchor.right -> 0f
        popup.right <= anchor.left -> 1f
        kotlin.math.abs(popup.left - anchor.left) <= kotlin.math.abs(popup.right - anchor.right) -> 0f
        else -> 1f
    }
    return TransformOrigin(x, y)
}

/** Where an anchored popup's opening grows from, written by its position provider. */
@Stable
internal class OverlayOrigin {
    var value by mutableStateOf(TransformOrigin(0f, 0f))
}

/**
 * [inner] unchanged, with the side of the popup that ended up against the anchor written
 * to [origin] each time the popup is placed.
 */
internal class OriginReportingPositionProvider(
    private val inner: PopupPositionProvider,
    private val origin: OverlayOrigin,
) : PopupPositionProvider {
    override fun calculatePosition(
        anchorBounds: IntRect,
        windowSize: IntSize,
        layoutDirection: LayoutDirection,
        popupContentSize: IntSize,
    ): IntOffset {
        val at = inner.calculatePosition(anchorBounds, windowSize, layoutDirection, popupContentSize)
        val found = anchoredOrigin(anchorBounds, IntRect(at, popupContentSize))
        if (found != origin.value) origin.value = found
        return at
    }
}

/** A position provider that reports where the popup's opening grows from, kept across compositions. */
@Composable
internal fun rememberOriginReporting(inner: PopupPositionProvider, origin: OverlayOrigin): PopupPositionProvider =
    remember(inner, origin) { OriginReportingPositionProvider(inner, origin) }

/** An overlay that has closed and is still being drawn on its way out. */
@Stable
internal class LeavingOverlay(
    val key: Any,
    val layer: GraphicsLayer?,
    val scrim: Color,
    val placeOnScreen: Offset,
    val size: Size,
    val motion: OverlayMotion,
    val shown: Float,
    val origin: TransformOrigin,
    val edge: OverlayEdge?,
    val reducedMotion: Boolean,
) {
    val progress = Animatable(0f)

    /** How far in it is counted as being, for an overlay that opens again in its place. */
    fun shownNow(): Float = (shown * (1f - progress.value)).coerceIn(0f, 1f)
}

/**
 * The overlays of one window that have closed and are fading out.
 *
 * A closed overlay is gone at once: its popup, its focus, its place in the accessibility
 * tree and, when the Host removed it, its nodes. What stays is the last picture it drew,
 * which the window's content draws over itself until the motion ends. Nothing here can be
 * pressed or focused, because nothing here is a node.
 */
@Stable
internal class LeavingOverlays(
    private val scope: CoroutineScope,
    private val graphics: GraphicsContext,
) {
    private val leaving = mutableStateListOf<LeavingOverlay>()

    /** Where the window's content is on the screen, so a picture taken in a popup lands in the same place. */
    var rootOnScreen: Offset = Offset.Zero

    val count: Int get() = leaving.size

    /** A layer for an open overlay to record what it draws into. Handed back through [leave] or [discard]. */
    fun newLayer(): GraphicsLayer = graphics.createGraphicsLayer()

    fun discard(layer: GraphicsLayer) = graphics.releaseGraphicsLayer(layer)

    /**
     * How far in the overlay with this key was when it opens again while still leaving,
     * or 0 when it is not here. The leaving picture is let go: the overlay draws itself
     * again from that point.
     */
    fun takeBack(key: Any): Float {
        var shown = 0f
        val each = leaving.iterator()
        while (each.hasNext()) {
            val entry = each.next()
            if (entry.key == key) {
                shown = maxOf(shown, entry.shownNow())
                each.remove()
                entry.layer?.let(::discard)
            }
        }
        return shown
    }

    /** Starts [entry] on its way out, and lets go of its picture when it has gone. */
    fun leave(entry: LeavingOverlay, millis: Int, theme: ResolvedTheme) {
        if (millis <= 0 || entry.shown <= 0f) {
            entry.layer?.let(::discard)
            return
        }
        leaving += entry
        scope.launch {
            try {
                entry.progress.animateTo(1f, tween(millis, easing = theme.rules.motion.easing(entry.motion.exitRole)))
            } finally {
                if (leaving.remove(entry)) entry.layer?.let(::discard)
            }
        }
    }

    /** Lets go of everything at once, for a window that is closing. */
    fun clear() {
        leaving.forEach { it.layer?.let(::discard) }
        leaving.clear()
    }

    fun draw(scope: DrawScope) = with(scope) {
        for (index in leaving.indices) {
            val entry = leaving[index]
            val frame = overlayExitFrame(entry.motion, entry.shown, entry.progress.value, entry.reducedMotion)
            val layer = entry.layer
            if (layer == null) {
                // A scrim: the dimming of the whole window, going back to nothing.
                drawRect(entry.scrim.copy(alpha = entry.scrim.alpha * frame.alpha))
                continue
            }
            val slide = overlaySlideOffset(entry.edge, entry.size, frame.slide, layoutDirection)
            val place = entry.placeOnScreen - rootOnScreen + slide
            layer.alpha = frame.alpha
            layer.scaleX = frame.scale
            layer.scaleY = frame.scale
            layer.pivotOffset = Offset(entry.size.width * entry.origin.pivotFractionX, entry.size.height * entry.origin.pivotFractionY)
            translate(place.x, place.y) { drawLayer(layer) }
        }
    }
}

/** The closing overlays of the window being composed, or null outside a window's content. */
internal val LocalLeavingOverlays = staticCompositionLocalOf<LeavingOverlays?> { null }

@Composable
internal fun rememberLeavingOverlays(): LeavingOverlays {
    val scope = rememberCoroutineScope()
    val graphics = LocalGraphicsContext.current
    val leaving = remember(scope, graphics) { LeavingOverlays(scope, graphics) }
    DisposableEffect(leaving) { onDispose { leaving.clear() } }
    return leaving
}

/** Draws the window's closing overlays over its content. */
internal fun Modifier.leavingOverlays(leaving: LeavingOverlays): Modifier =
    onGloballyPositioned { leaving.rootOnScreen = it.positionOnScreen() }
        .drawWithContent {
            drawContent()
            leaving.draw(this)
        }

/**
 * Brings an overlay's surface in when it opens and leaves its last picture to fade out
 * when it closes, with the motion the design system answers for [kind].
 *
 * The first frame is drawn at the motion's start, so the finished surface is never seen
 * before it moves. Only drawing changes: the surface is laid out where it will rest from
 * the start. [key] names the overlay, so one that opens again while it is still leaving
 * carries on from where the leaving one had got to.
 */
internal fun Modifier.overlayMotion(
    key: Any,
    kind: OverlayKind,
    theme: ResolvedTheme,
    origin: OverlayOrigin? = null,
    edge: OverlayEdge? = null,
): Modifier = composed {
    val leaving = LocalLeavingOverlays.current
    val motion = theme.rules.overlayMotion(kind, theme)
    val reducedMotion = platformReducedMotion()
    val layoutDirection = LocalLayoutDirection.current
    val progress = remember(key) { Animatable(leaving?.takeBack(key) ?: 0f) }
    val layer = remember(key, leaving) { leaving?.newLayer() }
    val place = remember(key) { arrayOf(Offset.Zero) }
    val size = remember(key) { arrayOf(Size.Zero) }
    val drawn = remember(key) { CompletableDeferred<Unit>() }
    LaunchedEffect(key, motion, reducedMotion) {
        // From the first picture, not from the composition: a surface in a window of its
        // own is composed some frames before that window is on screen, and a motion timed
        // from the composition was over by then, so the surface came up whole.
        drawn.await()
        val millis = overlayMillis(theme, motion.enterRole, reducedMotion)
        val left = ((1f - progress.value) * millis).toInt()
        if (left <= 0) progress.snapTo(1f) else progress.animateTo(1f, tween(left, easing = theme.rules.motion.easing(motion.enterRole)))
    }
    DisposableEffect(key, leaving, layer) {
        onDispose {
            if (leaving != null && layer != null) {
                leaving.leave(
                    LeavingOverlay(
                        key = key,
                        layer = layer,
                        scrim = Color.Transparent,
                        placeOnScreen = place[0],
                        size = size[0],
                        motion = motion,
                        shown = progress.value,
                        origin = origin?.value ?: TransformOrigin.Center,
                        edge = edge,
                        reducedMotion = reducedMotion,
                    ),
                    overlayMillis(theme, motion.exitRole, reducedMotion),
                    theme,
                )
            }
        }
    }
    this
        .onGloballyPositioned {
            place[0] = it.positionOnScreen()
            size[0] = it.size.toSize()
        }
        // Outside the layer, which is not drawn at all while it is fully transparent.
        .drawWithContent {
            drawn.complete(Unit)
            drawContent()
        }
        .graphicsLayer {
            val frame = overlayEnterFrame(motion, progress.value, reducedMotion)
            alpha = frame.alpha
            scaleX = frame.scale
            scaleY = frame.scale
            transformOrigin = origin?.value ?: TransformOrigin.Center
            val slide = overlaySlideOffset(edge, this.size, frame.slide, layoutDirection)
            translationX = slide.x
            translationY = slide.y
        }
        .drawWithContent {
            if (layer == null) {
                drawContent()
            } else {
                // Recorded as it is drawn, so the picture that stays behind when the
                // overlay closes is the last one it showed.
                layer.record { this@drawWithContent.drawContent() }
                drawLayer(layer)
            }
        }
}

/**
 * Draws the dimming behind a modal overlay, fading in as the overlay opens and left to fade
 * out when it closes. In place of a plain background, which would be at full strength on
 * the first frame.
 */
internal fun Modifier.overlayScrim(key: Any, scrim: Color, kind: OverlayKind, theme: ResolvedTheme): Modifier = composed {
    val leaving = LocalLeavingOverlays.current
    val motion = theme.rules.overlayMotion(kind, theme)
    val reducedMotion = platformReducedMotion()
    val scrimKey = remember(key) { ScrimKey(key) }
    val progress = remember(key) { Animatable(leaving?.takeBack(scrimKey) ?: 0f) }
    val drawn = remember(key) { CompletableDeferred<Unit>() }
    LaunchedEffect(key, motion, reducedMotion) {
        // From the first picture, as the surface in front of it starts.
        drawn.await()
        val millis = overlayMillis(theme, motion.enterRole, reducedMotion)
        val left = ((1f - progress.value) * millis).toInt()
        if (left <= 0) progress.snapTo(1f) else progress.animateTo(1f, tween(left, easing = theme.rules.motion.easing(motion.enterRole)))
    }
    DisposableEffect(key, leaving, scrim) {
        onDispose {
            if (leaving != null && scrim.alpha > 0f) {
                leaving.leave(
                    LeavingOverlay(
                        key = scrimKey,
                        layer = null,
                        scrim = scrim,
                        placeOnScreen = Offset.Zero,
                        size = Size.Zero,
                        // A scrim only ever fades, whatever the surface in front of it does.
                        motion = motion.copy(enterScale = 1f, exitScale = 1f, slides = false),
                        shown = progress.value,
                        origin = TransformOrigin.Center,
                        edge = null,
                        reducedMotion = reducedMotion,
                    ),
                    overlayMillis(theme, motion.exitRole, reducedMotion),
                    theme,
                )
            }
        }
    }
    drawWithContent {
        drawn.complete(Unit)
        drawRect(scrim.copy(alpha = scrim.alpha * progress.value))
        drawContent()
    }
}

/** The key of an overlay's scrim, apart from the key of its surface. */
private data class ScrimKey(val overlay: Any)
