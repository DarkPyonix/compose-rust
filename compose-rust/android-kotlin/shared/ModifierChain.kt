package dev.darkpyonix.composerust.ui

import androidx.compose.animation.animateContentSize
import dev.darkpyonix.composerust.ui.node.SpringTiming
import dev.darkpyonix.composerust.ui.node.WebAnimationTiming
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.PointerEventPass
import dev.darkpyonix.composerust.runtime.LocalWindowDragExclusion
import dev.darkpyonix.composerust.runtime.LocalWindowDrag
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.VectorConverter
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.Color
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.Job
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.FocusInteraction
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.Role
import dev.darkpyonix.composerust.protocol.BackgroundRepeat
import dev.darkpyonix.composerust.protocol.ColorRole
import androidx.compose.foundation.layout.absoluteOffset
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.composed
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.constrainWidth
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalDensity
import dev.darkpyonix.composerust.protocol.WindowHeightClass
import dev.darkpyonix.composerust.protocol.WindowSizeClass
import dev.darkpyonix.composerust.runtime.windowHeightClassOf
import dev.darkpyonix.composerust.runtime.windowSizeClassOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.isSpecified
import androidx.compose.ui.layout.IntrinsicMeasurable
import androidx.compose.ui.layout.IntrinsicMeasureScope
import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.layout.MeasureResult
import androidx.compose.ui.layout.MeasureScope
import androidx.compose.ui.node.LayoutModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.invalidateMeasurement
import androidx.compose.ui.unit.IntOffset
import dev.darkpyonix.composerust.ui.node.NodeModifiers
import dev.darkpyonix.composerust.ui.node.RenderNodeObserver
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import dev.darkpyonix.composerust.foundation.LocalOverlayFocusStack
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.isSpecified
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.ClipOp
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.addOutline
import androidx.compose.ui.graphics.PathOperation
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.constrainWidth
import kotlin.math.ceil
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import kotlin.math.floor
import kotlin.math.max
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.isSpecified
import dev.darkpyonix.composerust.protocol.HostEvent
import dev.darkpyonix.composerust.protocol.Modifier as ProtocolModifier
import dev.darkpyonix.composerust.design.PressLook
import dev.darkpyonix.composerust.design.ResolvedTheme
import dev.darkpyonix.composerust.design.glassLift
import dev.darkpyonix.composerust.design.glassSurface
import dev.darkpyonix.composerust.foundation.hostBackdrop
import dev.darkpyonix.composerust.runtime.EventDispatcher
import dev.darkpyonix.composerust.ui.node.TableError
import dev.darkpyonix.composerust.ui.node.blurredShadow

/**
 * How many modifiers at the start of this list say where the node is: the last one that moves
 * or turns it, and the sizes and empty places before that. Everything else a node has goes
 * inside these, so that it is about the box the node is drawn in.
 *
 * Only a run from the start counts, because list order is chain order: a transform after a
 * padding turns the padded box and stays where it is. A transform is taken only with every
 * other one, so that an animation plays on the first of them and no other. A size stays with
 * the size motion that has to be outside it.
 */
internal fun List<ProtocolModifier>.placementCount(): Int {
    var end = 0
    var beforeTransforms = 0
    var transforms = 0
    for ((index, value) in withIndex()) {
        when (value) {
            is ProtocolModifier.Offset -> end = index + 1
            is ProtocolModifier.Transform, is ProtocolModifier.Transform3D -> {
                if (transforms++ == 0) beforeTransforms = end
                end = index + 1
            }
            is ProtocolModifier.Empty, is ProtocolModifier.Weight, is ProtocolModifier.WeightUnfilled -> Unit
            is ProtocolModifier.RequiredSize, is ProtocolModifier.Size,
            is ProtocolModifier.Width, is ProtocolModifier.Height,
            -> if (any { it is ProtocolModifier.SizeMotion }) break
            else -> break
        }
    }
    val isEvery = transforms == count { it is ProtocolModifier.Transform || it is ProtocolModifier.Transform3D }
    return if (transforms == 0 || isEvery) end else beforeTransforms
}

/**
 * Puts a node where the first [count] of [modifiers] say, as [placementCount] counts them.
 * [toComposeModifier] is given the rest of the list.
 */
internal fun Modifier.placed(
    modifiers: List<ProtocolModifier>,
    count: Int,
    nodeId: Int,
    dispatcher: EventDispatcher,
    theme: ResolvedTheme,
    roundWidthUp: Boolean,
    slots: NodeModifiers?,
    animated: () -> dev.darkpyonix.composerust.ui.node.AnimatedNode?,
): Modifier {
    if (count == 0) return this
    return then(
        modifiers.take(count)
            .toComposeModifier(nodeId, dispatcher, theme, animated = animated, slots = slots, roundWidthUp = roundWidthUp),
    )
}

/**
 * The modifier of this list a pointer subscription goes just inside of, or -1 for it to go
 * ahead of all of them: the last that moves, turns or sizes the node past its parent's room,
 * where Compose has already taken the pointer back through it, or the last that cuts the
 * node's corners, so that the part cut away hears nothing. A cut after a padding is of a
 * smaller box, and the padding belongs to the node.
 */
private fun List<ProtocolModifier>.pointerPlace(): Int {
    val padding = indexOfFirst { it.isPadding() }.let { if (it < 0) size else it }
    var place = -1
    for ((index, value) in withIndex()) {
        val moves = value is ProtocolModifier.Transform || value is ProtocolModifier.Transform3D ||
            value is ProtocolModifier.Offset || value is ProtocolModifier.RequiredSize
        val cuts = (value is ProtocolModifier.Clip && value.enabled) || value is ProtocolModifier.Shape ||
            value is ProtocolModifier.ShapeRole
        if (moves || (cuts && index < padding)) place = index
    }
    return place
}

/**
 * The surface a widget is drawn on by its design system, for a widget that has one: a card, a
 * button, a field. A node without one is drawn by its modifiers alone.
 */
internal data class NodeSurface(
    /** The outline the surface is drawn in: the node's own corners, or the design system's. */
    val shape: Shape,
    /** The colour a press is drawn in, unless the node names one. Null for the reading ink. */
    val ink: Color? = null,
    /**
     * Whether the node's chain draws the press. A widget whose press is a fade of all of it
     * fades its chain with it and needs nothing drawn.
     */
    val drawsPress: Boolean = true,
)

/**
 * Where in this list the node's surface is drawn, which is the box its press, hover, focus
 * ring and overlay cover: the index of the modifier that draws it, the size of the list for
 * a widget that draws it inside all of them ([inside]), or null for a node that draws
 * nothing to keep to.
 *
 * A fill is the surface before anything else, because it is what a press is seen against. A
 * node with no fill has the outline it draws, and one with neither has the corner it cuts.
 */
private fun List<ProtocolModifier>.surfacePlace(inside: Boolean): Int? {
    if (any { it is ProtocolModifier.Material || it is ProtocolModifier.Backdrop }) return 0
    val filled = indexOfFirst { it is ProtocolModifier.Background || it is ProtocolModifier.BackgroundBrush }
    if (filled >= 0) return filled
    if (inside) return size
    val outlined = indexOfFirst {
        (it is ProtocolModifier.Border && it.width > 0f) || it is ProtocolModifier.BorderEach ||
            (it is ProtocolModifier.Elevation && it.value > 0f) || it is ProtocolModifier.Shadow
    }
    if (outlined >= 0) return outlined
    return indexOfFirst {
        it is ProtocolModifier.Shape || it is ProtocolModifier.ShapeRole ||
            (it is ProtocolModifier.Clip && it.enabled)
    }.takeIf { it >= 0 }
}

/** Whether what comes after this modifier, padding aside, has a box other than the one before it. */
private fun ProtocolModifier.changesTheBox(): Boolean =
    this is ProtocolModifier.Offset || this is ProtocolModifier.RequiredSize ||
    this is ProtocolModifier.Transform || this is ProtocolModifier.Transform3D ||
    this is ProtocolModifier.Motion || this is ProtocolModifier.UnboundedWidth

private fun ProtocolModifier.isPadding(): Boolean = this is ProtocolModifier.Padding ||
    this is ProtocolModifier.PaddingEach || this is ProtocolModifier.PaddingRole

/**
 * Rebuilds a Compose `Modifier` chain from the Host's modifier value list.
 *
 * List order is chain order, so `[Padding(16), FillMaxWidth]` and the reverse differ exactly
 * as they do in hand-written Compose.
 *
 * Roles are resolved here against the active design system's token table:
 * the Host sent a role, the Renderer decides what it measures.
 *
 * This is the one place that decides where a node's surface is and what shape it has. Its
 * fill, border, shadow and clip, and the press, hover, focus ring and overlay laid over them,
 * all take that answer, so no order of modifiers can make them differ.
 */
internal fun List<ProtocolModifier>.toComposeModifier(
    nodeId: Int,
    dispatcher: EventDispatcher,
    theme: ResolvedTheme,
    animated: (() -> dev.darkpyonix.composerust.ui.node.AnimatedNode?)? = null,
    clickHandler: Long? = null,
    enabled: Boolean = true,
    /** The surface the node's widget draws inside this chain, for a widget that has one. */
    widgetSurface: NodeSurface? = null,
    pressColor: Color = theme.color(ColorRole.OnSurface),
    allowPadding: Boolean = true,
    pointerEvents: Modifier? = null,
    motionFinished: ((initialValue: IntSize, targetValue: IntSize) -> Unit)? = null,
    slots: NodeModifiers? = null,
    /** The slot of [slots] this list starts at, where it is the part of them from there on. */
    firstSlot: Int = 0,
    /**
     * The press of a node that can be pressed, or null. Its scale is applied here, outside
     * everything the node draws, so its fill, border and shadow shrink with its content and
     * the tint laid over them still covers them exactly.
     */
    press: NodePress? = null,
    /** Whether this is the menu entry the keyboard is on, which is marked on its surface. */
    keyboardEntry: Boolean = false,
    /**
     * Whether a width is rounded up to whole device pixels rather than to the nearest: a
     * text's. A Host gives a text the unrounded width it measured, and that width rounded
     * down would wrap its last word onto a line of its own.
     */
    roundWidthUp: Boolean = false,
): Modifier {
    // Where this list is a node's own slots, a value that is only drawn, placed or measured
    // is read from its slot there, when it is needed, rather than taken into the chain now.
    // A new value then reaches the screen without the chain being built again: the slot
    // writes nothing a composition reads unless what the chain is built with changes.
    // The last Shape or ShapeRole in the list is what clips, what the border
    // follows and what the background fills, whatever their order in the chain.
    val shape = widgetSurface?.shape ?: resolvedShape(theme)
    val feedback = lastOrNull { it is ProtocolModifier.PressFeedback } as? ProtocolModifier.PressFeedback
    val hoverStyle = lastOrNull { it is ProtocolModifier.HoverStyle } as? ProtocolModifier.HoverStyle
    val focusRing = lastOrNull { it is ProtocolModifier.FocusRing } as? ProtocolModifier.FocusRing
    val pressStyle = lastOrNull { it is ProtocolModifier.PressStyle } as? ProtocolModifier.PressStyle
    val borderDash = (lastOrNull { it is ProtocolModifier.BorderDash } as? ProtocolModifier.BorderDash)
        ?.takeIf { it.dashDp > 0f && it.gapDp > 0f && it.dashDp.isFinite() && it.gapDp.isFinite() }
    // What this node's surface is made of is its surface, so it is drawn round the whole
    // node the way a background is: under the padding, and outside the clip so a surface
    // that floats can cast its lift beyond its own edge. Taken at its place in the list it
    // came last, after the padding and the clip, and a glass composer was drawn as a
    // capsule inside its own padding with the lift cut off at the edge.
    val material = lastOrNull { it is ProtocolModifier.Material } as ProtocolModifier.Material?
    // The application's own blur is a surface too, and where a node has both it is the one
    // that is drawn: it was chosen for this node, and the material was left to the system.
    val backdrop = lastOrNull { it is ProtocolModifier.Backdrop } as ProtocolModifier.Backdrop?
    val surface = if (backdrop != null) {
        Modifier.hostBackdrop(backdrop.blurDp, backdrop.saturation, theme.color(backdrop.tint), shape)
    } else if (material == null) {
        Modifier
    } else {
        // Resolved by the running design system, which answers with blur where it blurs
        // and with a lifted or flat fill where it does not. Glass floats, so it lifts off
        // what is behind it before it is painted: a glass capsule on a page of its own
        // colour is otherwise a rim and nothing else.
        Modifier.composed {
            val resolved = theme.rules.material(material.role, theme)
            glassLift(resolved, shape).glassSurface(resolved, shape)
        }
    }
    // The corners an HTML box asked for, which its background, border, shadow and clip all
    // follow. Null where the node named no corners of its own.
    val corners = cornerEachShape()
    // How those corners curve, or null for plain arcs (or the design system's own curve).
    // The background, border, shadow, clip and press feedback all draw the same outline.
    val curve = cornerCurve()
    // The first opacity, background, transform and border of a node are where an animation the
    // Renderer plays on it is drawn. They read the animated value in the draw phase, so
    // the animation never recomposes or remeasures the node.
    var alphaSeen = false
    var backgroundSeen = false
    var transformSeen = false
    var transform3DSeen = false
    var borderSeen = false
    // What is laid over the node's surface is attached once, in the box that surface is drawn
    // in: after it, and ahead of the first modifier that makes the box a different one. A
    // node that draws no surface has the box outside its padding, which is its own room.
    val place = surfacePlace(inside = widgetSurface != null)
    val naturalWidth = any { it is ProtocolModifier.UnboundedWidth }
    val surfaceEnd = indices.firstOrNull { index ->
        val value = this[index]
        when {
            value.isPadding() -> allowPadding && index >= (place ?: 0)
            place == null || index < place -> false
            // The size report brings the natural width in ahead of it.
            value is ProtocolModifier.ObserveSize -> naturalWidth
            else -> value.changesTheBox()
        }
    } ?: size
    // A paint laid over the node, in the same outline its background fills. It draws after
    // the content inside it and only draws, so the node keeps its size.
    val overlay = lastOrNull { it is ProtocolModifier.Overlay } as ProtocolModifier.Overlay?
    val onClick = (lastOrNull { it is ProtocolModifier.Clickable } as ProtocolModifier.Clickable?)?.handlerId
        ?: clickHandler
    fun overSurface(chain: Modifier): Modifier {
        val marked = if (keyboardEntry) {
            // An entry that draws no surface has no corners to follow, and gets a menu's own.
            chain.keyboardEntryMark(theme, if (place == null) RoundedCornerShape(6.dp) else shape)
        } else {
            chain
        }
        val pressed = when {
            press == null -> marked
            onClick != null -> marked.pressable(
                nodeId, onClick, enabled, dispatcher, theme, shape, press, feedback, pressColor,
                hoverStyle, focusRing, pressStyle, role = declaredRole(),
            )
            // The widget hears the press inside this chain, and it is drawn here.
            else -> marked.pressDrawn(
                press, enabled, theme, shape, pressColor, feedback, hoverStyle, focusRing, pressStyle, scaled = press,
            )
        }
        if (overlay == null) return pressed
        return theme.brush(overlay.paint)?.let { brush -> pressed.overlayPaint(brush, shape) }
            ?: pressed.composed { reportUnknownBrush(nodeId, overlay.paint, dispatcher) }
    }
    // A node that asks for its natural width is measured with no maximum width, and still
    // takes only the width its parent offered. What comes after this in the chain, the size
    // report included, sees the natural width; the parent sees the clamped one. The content
    // is placed at the start edge and may be wider than the slot, so the clip goes ahead of
    // the layout: only the measurement is unbounded, and nothing is drawn or hit outside
    // the slot.
    var unboundedWidthAttached = !any { it is ProtocolModifier.UnboundedWidth }
    fun attachUnboundedWidthIfNeeded(chain: Modifier): Modifier {
        if (unboundedWidthAttached) return chain
        unboundedWidthAttached = true
        return chain.clipToBounds().layout { measurable, constraints ->
            val childConstraints = constraints.copy(
                minWidth = 0,
                maxWidth = Constraints.Infinity,
            )
            val placeable = measurable.measure(childConstraints)
            val width = placeable.width.coerceIn(constraints.minWidth, constraints.maxWidth)
            val height = placeable.height.coerceIn(constraints.minHeight, constraints.maxHeight)
            layout(width, height) {
                placeable.placeRelative(0, 0)
            }
        }
    }
    // A node's pointer subscription listens over the whole node, in the node's own box before
    // it was turned or moved.
    val pointerAfter = if (pointerEvents == null) -1 else pointerPlace()
    // A hover that fades the node fades all of it, its surface included, so it goes
    // outside everything else this node draws.
    val hoverFade = hoverStyle?.contentAlpha
        ?.takeIf { it.isFinite() && it != 1f }
        ?.let { alpha -> Modifier.hoverFade(enabled, alpha.coerceIn(0f, 1f)) }
        ?: Modifier
    // An alpha mask covers everything the node draws, its surface, shadow, background,
    // border and children, as one composited group, so it goes outside all of them whatever
    // slot it came in. It goes inside the node's transform, opacity and offset, the way CSS
    // masks an element in its own box: the mask turns and moves with the node, and fading
    // the masked group is the same as masking the faded one.
    val mask = (lastOrNull { it is ProtocolModifier.Mask } as ProtocolModifier.Mask?)
        ?.takeIf { maskFlagsAreKnown(it.flags) }
    val maskLayer = if (mask == null) {
        Modifier
    } else {
        val maskPaint = dev.darkpyonix.composerust.protocol.Paint.Asset(mask.brush)
        theme.brush(maskPaint)?.let { brush -> Modifier.alphaMask(brush, mask) }
            ?: Modifier.composed {
                reportUnknownBrush(nodeId, maskPaint, dispatcher, "so node $nodeId was drawn without its mask")
            }
    }
    val maskAfter = if (mask == null) {
        -1
    } else {
        indexOfLast {
            it is ProtocolModifier.Transform || it is ProtocolModifier.Transform3D ||
                it is ProtocolModifier.Alpha || it is ProtocolModifier.Offset
        }
    }
    // A size motion moves the node's own bounds and keeps what is inside them where it was
    // laid out, so it goes outside every size the node was given, where it can see the
    // size they ask for and report a different one. The surface is outside it and follows
    // the moving bounds; everything else is cut by them.
    val sizeMotion = lastOrNull { it is ProtocolModifier.SizeMotion } as ProtocolModifier.SizeMotion?
    val sizeMotionLayer = if (sizeMotion == null || sizeMotionProblem(sizeMotion) != null) {
        Modifier
    } else {
        Modifier.sizeMotion(
            sizeMotion,
            theme,
            targetWidthDp = sizeMotionTarget(width = true),
            targetHeightDp = sizeMotionTarget(width = false),
            clipShape = corners ?: shape,
            finished = motionFinished,
        )
    }
    val pressLayer = if (press == null) {
        Modifier
    } else {
        // Read in the draw pass, so a press redraws the node and does not recompose it.
        Modifier.graphicsLayer {
            val scale = press.running?.value ?: 1f
            scaleX = scale
            scaleY = scale
        }
    }
    val outermost = pressLayer.then(hoverFade).then(if (mask != null && maskAfter < 0) maskLayer else Modifier).then(
        if (pointerEvents != null && pointerAfter < 0) pointerEvents.then(surface) else surface,
    ).then(sizeMotionLayer)
    val folded = foldIndexed(outermost) { index, outside, value ->
        val chain = if (index == surfaceEnd) overSurface(outside) else outside
        val slot = firstSlot + index
        val next = when (value) {
            is ProtocolModifier.WindowDrag -> chain.composed {
                val drag = LocalWindowDrag.current
                val exclusion = LocalWindowDragExclusion.current
                pointerInput(value.enabled, drag, exclusion) {
                    awaitEachGesture {
                        if (value.enabled) {
                            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Final)
                            // A no-drag node under the press has marked it already (children see the
                            // Main pass first), so the window stays where it is.
                            val excludedHere = exclusion?.isMarked(down.id.value, down.uptimeMillis) == true
                            if (!down.isConsumed && !excludedHere) {
                                down.consume()
                                drag()
                            }
                        } else {
                            // Mark this down for the strip without consuming it, so ancestors can click.
                            val excluded = awaitFirstDown(requireUnconsumed = false)
                            exclusion?.mark(excluded.id.value, excluded.uptimeMillis)
                            // Forget the press once it ends, so a later press that happens to
                            // share an id and a timestamp is not taken for this one.
                            waitForUpOrCancellation()
                            exclusion?.clear()
                        }
                    }
                }
            }
            is ProtocolModifier.PressFeedback -> chain
            // Drawn as the node's surface, through `surface` above.
            is ProtocolModifier.Backdrop -> chain
            // Laid over everything the node draws, through `maskLayer` above.
            is ProtocolModifier.Mask -> chain
            // Read through `hoverStyle`, `focusRing` and `pressStyle` above: they change how
            // the press, the hover and the focus are drawn, and on their own draw nothing.
            is ProtocolModifier.HoverStyle -> chain
            is ProtocolModifier.FocusRing -> chain
            is ProtocolModifier.PressStyle -> chain
            // Applied with the node's accessible name in one place, `accessibility`.
            is ProtocolModifier.Semantics -> chain
            // Read through `shape` and `curve` above: it bends the corners the other
            // modifiers draw, and on its own draws nothing.
            is ProtocolModifier.CornerCurve -> chain
            // Applied round the whole node where it is rendered, outside every other
            // modifier, so the area it grows is centred on the box the node is drawn in.
            is ProtocolModifier.MinTouchTarget -> chain
            // Laid over the node's surface, through `overSurface` above.
            is ProtocolModifier.Overlay -> chain
            // Applied round the whole node where it is rendered, outside every other modifier,
            // so its background, border and clip stay with it while the rest scrolls.
            is ProtocolModifier.Sticky -> chain
            is ProtocolModifier.Empty -> chain
            is ProtocolModifier.Padding ->
                if (allowPadding) chain.padding(value.value.dp) else chain
            is ProtocolModifier.MatchParentSize -> chain
            is ProtocolModifier.FillMaxWidth -> chain.fillMaxWidth()
            is ProtocolModifier.FillMaxHeight -> chain.fillMaxHeight()
            is ProtocolModifier.Width ->
                when {
                    slots != null -> chain.then(SlotSizeElement(slots, slot, roundWidthUp))
                    roundWidthUp -> chain.widthRoundedUp(value.value.dp)
                    else -> chain.sizedByHost(width = value.value.dp)
                }
            is ProtocolModifier.Height ->
                if (slots != null) {
                    chain.then(SlotSizeElement(slots, slot, roundWidthUp))
                } else {
                    chain.sizedByHost(height = value.value.dp)
                }
            is ProtocolModifier.Size ->
                when {
                    slots != null -> chain.then(SlotSizeElement(slots, slot, roundWidthUp))
                    roundWidthUp -> chain.widthRoundedUp(value.width.dp).sizedByHost(height = value.height.dp)
                    else -> chain.sizedByHost(value.width.dp, value.height.dp)
                }
            is ProtocolModifier.SizeIn -> chain.sizedByHostIn(
                minWidth = if (value.minWidth.isNaN()) Dp.Unspecified else value.minWidth.dp,
                maxWidth = if (value.maxWidth.isNaN()) Dp.Unspecified else value.maxWidth.dp,
                minHeight = if (value.minHeight.isNaN()) Dp.Unspecified else value.minHeight.dp,
                maxHeight = if (value.maxHeight.isNaN()) Dp.Unspecified else value.maxHeight.dp,
            )
            is ProtocolModifier.AspectRatio ->
                if (value.ratio > 0f && !value.ratio.isNaN()) {
                    chain.aspectRatio(value.ratio, value.matchHeightConstraintsFirst)
                } else {
                    chain
                }
            // A gradient where the paint named one, a flat colour otherwise. A paint
            // that names a brush nobody registered is reported and left unpainted: a
            // guess would leave a screen subtly wrong with nothing to read about why.
            is ProtocolModifier.Background -> theme.brush(value.paint)?.let { brush ->
                val holder = if (!backgroundSeen) animated?.invoke() else null
                backgroundSeen = true
                when {
                    slots != null && value.paint is dev.darkpyonix.composerust.protocol.Paint.Literal ->
                        chain.slotBackground(slots, slot, shape, holder, nodeId)
                    holder == null -> chain.background(brush, shape)
                    else -> chain.animatedBackground(brush, shape, holder, nodeId)
                }
            } ?: chain.composed { reportUnknownBrush(nodeId, value.paint, dispatcher) }
            // Heard and drawn over the node's surface, through `overSurface` above, wherever
            // it stands in the list.
            is ProtocolModifier.Clickable -> chain

            is ProtocolModifier.PaddingEach ->
                if (allowPadding) {
                    chain.padding(value.start.dp, value.top.dp, value.end.dp, value.bottom.dp)
                } else {
                    chain
                }
            is ProtocolModifier.PaddingRole ->
                if (allowPadding) {
                    chain.padding(theme.space(value.role))
                } else {
                    chain
                }
            is ProtocolModifier.Shape -> chain.clip(shape)
            is ProtocolModifier.ShapeRole -> chain.clip(shape)
            // Read through `borderDash` above; on its own it draws nothing.
            is ProtocolModifier.BorderDash -> chain
            // Compose treats 0.dp in Modifier.border as Dp.Hairline (1 px); a non-positive
            // width means no border.
            is ProtocolModifier.Border -> if (value.width <= 0f || !value.width.isFinite()) {
                chain
            } else {
                theme.brush(value.paint)?.let { brush ->
                val holder = if (!borderSeen) animated?.invoke() else null
                borderSeen = true
                // A literal colour in the node's own slot is read while drawing, so a new one
                // only draws the border again.
                val literal = slots != null && value.paint is dev.darkpyonix.composerust.protocol.Paint.Literal
                val slotColour: (() -> Color)? = if (literal) {
                    { (slots!!.live(slot) as? ProtocolModifier.Border)?.paint.literalColour() }
                } else {
                    null
                }
                fun drawn(base: Modifier, paint: Brush): Modifier = when {
                    borderDash != null -> base.dashedBorder(
                        value.width.dp,
                        paint,
                        shape,
                        borderDash.dashDp.dp,
                        borderDash.gapDp.dp,
                        holder,
                        if (paint === brush) slotColour else null,
                        nodeId,
                    )
                    // The paint given is the hover's while the mouse is over the node, which
                    // the slot's colour must not cover.
                    slotColour != null && paint === brush ->
                        base.animatedBorder(value.width.dp, paint, shape, holder, nodeId, slotColour)
                    // Compose's own border until an animation first plays on this one, then the
                    // layer that can repaint it in the draw phase.
                    holder != null && holder.borderAnimated.value ->
                        base.animatedBorder(value.width.dp, paint, shape, holder, nodeId)
                    else -> base.border(value.width.dp, paint, shape)
                }
                // A hover style that names a border colour swaps this border's paint while
                // the mouse is over the node, and gives it back when the mouse leaves.
                val hoverBrush = hoverStyle?.border?.let { theme.brush(it) }
                if (hoverBrush == null) {
                    drawn(chain, brush)
                } else {
                    chain.composed {
                        val source = remember { MutableInteractionSource() }
                        val hovered by source.collectIsHoveredAsState()
                        drawn(Modifier.hoverable(source, enabled), if (hovered && enabled) hoverBrush else brush)
                    }
                }
            } ?: chain.composed { reportUnknownBrush(nodeId, value.paint, dispatcher) }
            }
            is ProtocolModifier.Elevation ->
                theme.rules.elevation(chain, value.value.dp, shape, theme)

            // Attached once: here, or ahead of the size report if that comes first in the
            // list, so the report is always of the width measured without a maximum.
            is ProtocolModifier.UnboundedWidth ->
                attachUnboundedWidthIfNeeded(chain)

            // Only a node that asked is measured. Nothing is attached to a node without
            // this modifier, so a tree that observes nothing is laid out exactly as it
            // was before any of this existed.
            is ProtocolModifier.ObserveSize -> {
                val base = attachUnboundedWidthIfNeeded(chain)
                if (value.everyDp) base.reportEveryDpTo(nodeId, dispatcher) else base.reportSizeTo(nodeId, dispatcher)
            }

            // How important this node's changes are. What that means in milliseconds and
            // along which curve is the running design system's answer, and a system the
            // user has asked to hold still answers every role with no run at all.
            //
            // A node with a motion handler is told when a run reaches its target. Compose
            // calls the listener only for a run that finished, never for one a newer target
            // interrupted, and never for the first layout, which has nothing to animate. A
            // node without the handler passes no listener, which is the modifier it always had.
            //
            // A node that also has a size motion has its size moved by that, outside the
            // chain, and reports through it, so the two never run on one size.
            is ProtocolModifier.Motion ->
                if (sizeMotion != null) {
                    chain
                } else {
                    chain.animateContentSize(theme.motion(value.role), finishedListener = motionFinished)
                }

            // Applied outside the chain, through `sizeMotionLayer` above.
            is ProtocolModifier.SizeMotion -> chain

            // What this node's surface is made of, drawn above at the outside of the chain.
            is ProtocolModifier.Material -> chain

            // Weight is parent data: it is applied by the Column or Row that owns this node,
            // not here. See `weightOf` and `Children` in RenderNode.kt.
            is ProtocolModifier.Weight, is ProtocolModifier.WeightUnfilled -> chain

            // The elements an HTML and CSS screen is drawn with. The Host's layout engine has
            // already decided where every box goes and how big it is, so these place and
            // size without negotiating, and the decoration follows CSS rather than the
            // design system: a page's author chose these colours and radii.
            //
            // Absolute, not relative to the reading direction: the Host's coordinates are
            // the screen's, and a right-to-left page has already been laid out as one.
            is ProtocolModifier.Offset -> if (slots == null) {
                chain.absoluteOffset(value.x.dp, value.y.dp)
            } else {
                // Read while placing, so a new offset moves the node and measures nothing.
                chain.absoluteOffset {
                    val shown = slots.live(slot) as? ProtocolModifier.Offset ?: value
                    IntOffset(shown.x.dp.roundToPx(), shown.y.dp.roundToPx())
                }
            }
            is ProtocolModifier.RequiredSize -> chain.sizedByHost(value.width.dp, value.height.dp, required = true)
            is ProtocolModifier.BorderEach -> {
                val paints = listOf(value.topPaint, value.rightPaint, value.bottomPaint, value.leftPaint)
                val brushes = paints.map { theme.brush(it) }
                val missing = paints.indices.firstOrNull { brushes[it] == null }
                if (missing != null) {
                    chain.composed { reportUnknownBrush(nodeId, paints[missing], dispatcher) }
                } else {
                    val holder = if (!borderSeen) animated?.invoke() else null
                    borderSeen = true
                    chain.borderEach(value, brushes.map { it!! }, corners, curve ?: 0f, holder)
                }
            }

            // Read by the background, the border, the shadow and the clip, through `corners`
            // above. On its own it draws nothing and cuts nothing, as in CSS, where a radius
            // with no overflow rule rounds the decoration and leaves the content alone.
            is ProtocolModifier.CornerEach -> chain
            is ProtocolModifier.Shadow -> theme.brush(value.paint)?.let { brush ->
                chain.boxShadow(value, brush, corners, shape, curve ?: 0f)
            } ?: chain.composed { reportUnknownBrush(nodeId, value.paint, dispatcher) }

            // CSS `background-image` with its position, size and repeat: one brush laid into
            // a rectangle and repeated across the node, cut to the node's outline. Drawn
            // where it sits in the chain, so a layer after the background colour lies over it.
            is ProtocolModifier.BackgroundBrush -> theme.brush(value.paint)?.let { brush ->
                chain.backgroundBrush(value, brush, corners?.withCornerCurve(curve) ?: shape)
            } ?: chain.composed { reportUnknownBrush(nodeId, value.paint, dispatcher) }

            // `overflow: hidden`: the rounded box where the node has corners, its rectangle
            // where it has none.
            is ProtocolModifier.Clip ->
                if (value.enabled) chain.clip(corners?.withCornerCurve(curve) ?: shape) else chain

            // CSS `transform`: drawn through layers, so the layout is untouched and a
            // pointer is tested against the shape that is drawn.
            is ProtocolModifier.Transform -> {
                val holder = if (!transformSeen) animated?.invoke() else null
                transformSeen = true
                chain.affineTransform(
                    value.originX,
                    value.originY,
                    AffineParts.isOneLayer(value.a, value.b, value.c, value.d) &&
                        holder?.twoLayers?.value != true,
                ) { matrix ->
                    // Read so a layer redraws when an animation writes a new matrix.
                    val shown = holder != null && holder.transformVersion.intValue >= 0 && holder.transformShown
                    if (shown) {
                        holder!!.matrix.copyInto(matrix)
                    } else {
                        // The slot's current matrix, read in the layer phase.
                        val current = slots?.live(slot) as? ProtocolModifier.Transform ?: value
                        matrix[0] = current.a
                        matrix[1] = current.b
                        matrix[2] = current.c
                        matrix[3] = current.d
                        matrix[4] = current.e
                        matrix[5] = current.f
                    }
                }
            }

            // CSS 3D `transform`: one matrix, drawn through the layers that reproduce it
            // exactly, so the layout is untouched and a pointer is tested against the shape
            // that is drawn. The plan is worked out here, once for each value of the record.
            is ProtocolModifier.Transform3D -> {
                val holder = if (!transform3DSeen) animated?.invoke() else null
                transform3DSeen = true
                // A matrix the Host can change is read from its slot in the layer phase, the
                // same way an animation's is, and solved again once per new value. The layers
                // are the changing kind from the start: switching to them on the first change
                // would build the chain again and measure the node again. A chain built
                // without slots has a fixed matrix and keeps the fewest layers.
                val changing = slots != null
                val base = floatArrayOf(value.m0, value.m1, value.m2, value.m3, value.m4, value.m5, value.m6, value.m7, value.m8, value.m9, value.m10, value.m11, value.m12, value.m13, value.m14, value.m15)
                if (holder != null && holder.transform3DAnimated.value) {
                    // An animation plays on this matrix: the layers read what it shows in
                    // the layer phase and solve it again there, once per new value, so the
                    // node is neither composed nor measured again while it plays. The
                    // origin and backface-visibility stay the modifier's.
                    val plan = Transform3DPlan()
                    var solvedVersion = Int.MIN_VALUE
                    var solvedFor: ProtocolModifier? = null
                    chain.changingPerspectiveTransform(value.originX, value.originY) {
                        val version = holder.transform3DVersion.intValue
                        val current = if (changing) slots!!.live(slot) else value
                        if (version != solvedVersion || current !== solvedFor) {
                            solvedVersion = version
                            solvedFor = current
                            val matrix = if (holder.transform3DShown) {
                                holder.matrix3D
                            } else {
                                (current as? ProtocolModifier.Transform3D)?.let { matrixOf(it, base) } ?: base
                            }
                            plan.solve(matrix, value.backfaceHidden)
                        }
                        plan
                    }
                } else if (changing) {
                    val plan = Transform3DPlan()
                    var solvedFor: ProtocolModifier? = null
                    chain.changingPerspectiveTransform(value.originX, value.originY) {
                        val current = slots!!.live(slot)
                        if (current !== solvedFor) {
                            solvedFor = current
                            plan.solve(
                                (current as? ProtocolModifier.Transform3D)?.let { matrixOf(it, base) } ?: base,
                                value.backfaceHidden,
                            )
                        }
                        plan
                    }
                } else {
                    val plan = Transform3DPlan()
                    plan.solve(base, value.backfaceHidden)
                    chain.perspectiveTransform(plan, value.originX, value.originY)
                }
            }

            // The node and everything in it are drawn into one layer first, and the layer is
            // faded once. Fading each child separately would show where they overlap, which
            // CSS `opacity` does not.
            is ProtocolModifier.Alpha -> {
                val holder = if (!alphaSeen) animated?.invoke() else null
                alphaSeen = true
                // The slot's current opacity is read while drawing.
                fun current(): Float = (slots?.live(slot) as? ProtocolModifier.Alpha)?.value ?: value.value
                if (holder == null) {
                    chain.groupAlpha { current() }
                } else {
                    chain.groupAlpha {
                        val shown = holder.alpha.floatValue
                        if (shown.isNaN()) current() else shown
                    }
                }
            }
        }
        val masked = if (index == maskAfter) next.then(maskLayer) else next
        if (index == pointerAfter && pointerEvents != null) masked.then(pointerEvents) else masked
    }
    val whole = attachUnboundedWidthIfNeeded(folded)
    return if (surfaceEnd == size) overSurface(whole) else whole
}

/** The sixteen values of [value], written into [into]. */
private fun matrixOf(value: ProtocolModifier.Transform3D, into: FloatArray): FloatArray {
    into[0] = value.m0; into[1] = value.m1; into[2] = value.m2; into[3] = value.m3
    into[4] = value.m4; into[5] = value.m5; into[6] = value.m6; into[7] = value.m7
    into[8] = value.m8; into[9] = value.m9; into[10] = value.m10; into[11] = value.m11
    into[12] = value.m12; into[13] = value.m13; into[14] = value.m14; into[15] = value.m15
    return into
}

/**
 * A paint over the node and everything drawn inside it, filling [shape] at the node's size.
 * Drawn after the content and never measured, so it neither hides behind a child nor moves
 * anything.
 */
private fun Modifier.overlayPaint(brush: Brush, shape: Shape): Modifier = drawWithCache {
    val outline = if (shape === RectangleShape) null else shape.createOutline(size, layoutDirection, this)
    onDrawWithContent {
        drawContent()
        if (outline == null) drawRect(brush) else drawOutline(outline, brush)
    }
}

/**
 * One background layer: [brush] laid into the rectangle [value] names and repeated across
 * the node the way its repeat says, cut to [outline].
 *
 * Each copy is the brush drawn into a rectangle of its own, so a gradient is measured
 * against one tile, as CSS measures a `background-image` against its `background-size`.
 * A repeat runs both ways from the rectangle until it is past the node's edges, and only
 * the copies that reach into the node are drawn. Drawn behind the content, as a background.
 */
private fun Modifier.backgroundBrush(
    value: ProtocolModifier.BackgroundBrush,
    brush: Brush,
    outline: Shape,
): Modifier = drawWithCache {
    val cut = if (outline === RectangleShape) null else outline.createOutline(size, layoutDirection, this)
    val clip = cut?.let { Path().apply { addOutline(it) } }
    val left = value.x.dp.toPx()
    val top = value.y.dp.toPx()
    val tile = Size(value.width.dp.toPx(), value.height.dp.toPx())
    val stepX = value.tile_width.dp.toPx()
    val stepY = value.tile_height.dp.toPx()
    val acrossX = value.repeat == BackgroundRepeat.Repeat || value.repeat == BackgroundRepeat.RepeatX
    val acrossY = value.repeat == BackgroundRepeat.Repeat || value.repeat == BackgroundRepeat.RepeatY
    // The copies that reach into the node, counted from the one at the rectangle.
    val columns = if (acrossX) copiesAcross(left, tile.width, stepX, size.width) else 0..0
    val rows = if (acrossY) copiesAcross(top, tile.height, stepY, size.height) else 0..0
    onDrawBehind {
        if (tile.width <= 0f || tile.height <= 0f) return@onDrawBehind
        val paintCopies: androidx.compose.ui.graphics.drawscope.DrawScope.() -> Unit = {
            for (row in rows) {
                for (column in columns) {
                    // The drawing area is made the tile's own, because a brush is
                    // measured against the area it is drawn in, not the rectangle.
                    withTransform({
                        translate(left + column * stepX, top + row * stepY)
                        inset(0f, 0f, size.width - tile.width, size.height - tile.height)
                    }) {
                        drawRect(brush)
                    }
                }
            }
        }
        if (clip == null) {
            clipRect { paintCopies() }
        } else {
            clipPath(clip) { paintCopies() }
        }
    }
}

/**
 * Which copies of a tile [length] long, placed every [step] from [start], reach into a span
 * from 0 to [extent]: copy 0 is the one at [start], and the range runs both ways from it.
 */
private fun copiesAcross(start: Float, length: Float, step: Float, extent: Float): IntRange {
    if (step <= 0f || length <= 0f) return 0..0
    // A copy n covers start + n * step to start + n * step + length.
    val first = kotlin.math.ceil((-length - start) / step).toInt()
    val last = kotlin.math.floor((extent - start) / step).toInt()
    return if (first > last) 0..-1 else first..last
}

/**
 * A background that an animation can repaint without recomposing the node: the same fill
 * `Modifier.background` draws, with the animated colour read in the draw phase in its
 * place while one plays.
 */
private fun Modifier.animatedBackground(
    brush: Brush,
    shape: Shape,
    holder: dev.darkpyonix.composerust.ui.node.AnimatedNode,
    nodeId: Int,
): Modifier = drawWithCache {
    RenderNodeObserver.onBuildDrawCache?.invoke(nodeId)
    val outline = if (shape === RectangleShape) null else shape.createOutline(size, layoutDirection, this)
    onDrawBehind {
        val shown = holder.backgroundOverride()
        when {
            shown != null && outline == null -> drawRect(color = shown)
            shown != null -> drawOutline(outline!!, color = shown)
            outline == null -> drawRect(brush)
            else -> drawOutline(outline, brush)
        }
    }
}

/**
 * A uniform border that an animation can repaint without recomposing the node: a stroke of
 * [width] along the inside of the node's [shape], drawn over the content as
 * `Modifier.border` draws it, in the animated colour while one plays.
 */
private fun Modifier.animatedBorder(
    width: Dp,
    brush: Brush,
    shape: Shape,
    holder: dev.darkpyonix.composerust.ui.node.AnimatedNode?,
    nodeId: Int,
    colour: (() -> Color)? = null,
): Modifier = drawWithCache {
    RenderNodeObserver.onBuildDrawCache?.invoke(nodeId)
    val stroke = width.toPx().coerceIn(0f, minOf(size.width, size.height) / 2f)
    val half = stroke / 2f
    val inner = Size((size.width - stroke).coerceAtLeast(0f), (size.height - stroke).coerceAtLeast(0f))
    val outline = shape.createOutline(inner, layoutDirection, this)
    val style = Stroke(stroke)
    onDrawWithContent {
        drawContent()
        if (stroke > 0f) {
            val shown = holder?.borderOverride()
            val own = colour?.invoke() ?: Color.Unspecified
            translate(half, half) {
                if (shown != null) {
                    drawOutline(outline, color = shown, style = style)
                } else if (own.isSpecified) {
                    drawOutline(outline, color = own, style = style)
                } else {
                    drawOutline(outline, brush, style = style)
                }
            }
        }
    }
}

/**
 * A uniform border drawn as a repeating pattern of [dash] and [gap] along the inside of the
 * node's [shape], over the content, honoring any animated colour on [holder].
 */
private fun Modifier.dashedBorder(
    width: Dp,
    brush: Brush,
    shape: Shape,
    dash: Dp,
    gap: Dp,
    holder: dev.darkpyonix.composerust.ui.node.AnimatedNode? = null,
    colour: (() -> Color)? = null,
    nodeId: Int = 0,
): Modifier = drawWithCache {
    RenderNodeObserver.onBuildDrawCache?.invoke(nodeId)
    val stroke = width.toPx().coerceIn(0f, minOf(size.width, size.height) / 2f)
    val half = stroke / 2f
    val inner = Size((size.width - stroke).coerceAtLeast(0f), (size.height - stroke).coerceAtLeast(0f))
    val outline = shape.createOutline(inner, layoutDirection, this)
    val dashPx = dash.toPx()
    val gapPx = gap.toPx()
    val effect = if (dashPx > 0f && gapPx > 0f) {
        PathEffect.dashPathEffect(floatArrayOf(dashPx, gapPx), 0f)
    } else {
        null
    }
    val style = Stroke(width = stroke, pathEffect = effect)
    onDrawWithContent {
        drawContent()
        if (stroke > 0f) {
            val shown = holder?.borderOverride()
            val own = colour?.invoke() ?: Color.Unspecified
            translate(half, half) {
                if (shown != null) {
                    drawOutline(outline, color = shown, style = style)
                } else if (own.isSpecified) {
                    drawOutline(outline, color = own, style = style)
                } else {
                    drawOutline(outline, brush, style = style)
                }
            }
        }
    }
}

/**
 * A background filled with the literal colour in slot [index] of [slots], read while
 * drawing, so a new colour draws the node again and builds nothing. An animation playing
 * on the background shows its own colour instead, as [animatedBackground] does.
 */
private fun Modifier.slotBackground(
    slots: NodeModifiers,
    index: Int,
    shape: Shape,
    holder: dev.darkpyonix.composerust.ui.node.AnimatedNode?,
    nodeId: Int,
): Modifier = drawWithCache {
    RenderNodeObserver.onBuildDrawCache?.invoke(nodeId)
    val outline = if (shape === RectangleShape) null else shape.createOutline(size, layoutDirection, this)
    onDrawBehind {
        val shown = holder?.backgroundOverride()
        val colour = shown ?: (slots.live(index) as? ProtocolModifier.Background)?.paint.literalColour()
        if (outline == null) drawRect(color = colour) else drawOutline(outline, color = colour)
    }
}

/** The colour a literal paint names, or unspecified for any other paint. */
private fun dev.darkpyonix.composerust.protocol.Paint?.literalColour(): Color =
    if (this is dev.darkpyonix.composerust.protocol.Paint.Literal) Color(argb) else Color.Unspecified

/**
 * A width, a height or both, read from slot [index] of [slots] while measuring, so a new
 * size measures the node again and composes nothing. It sizes the way `Modifier.width`,
 * `height` and `size` do: the size asked for, within what the parent allows, and a size
 * that is not a number leaves that axis to the parent. A size longer than a layout
 * constraint can say is taken whole, as [longSize] takes it.
 */
private class SlotSizeElement(
    val slots: NodeModifiers,
    val index: Int,
    /** A text's width, whose device pixels are rounded up; see [widthRoundedUp]. */
    val roundWidthUp: Boolean,
) : ModifierNodeElement<SlotSizeNode>() {
    override fun create() = SlotSizeNode(slots, index, roundWidthUp)

    override fun update(node: SlotSizeNode) {
        node.slots = slots
        node.index = index
        node.roundWidthUp = roundWidthUp
        node.invalidateMeasurement()
    }

    override fun equals(other: Any?): Boolean =
        other is SlotSizeElement && other.slots === slots && other.index == index && other.roundWidthUp == roundWidthUp

    override fun hashCode(): Int = index
}

private class SlotSizeNode(
    var slots: NodeModifiers,
    var index: Int,
    var roundWidthUp: Boolean,
) : Modifier.Node(), LayoutModifierNode {
    private fun Density.widthPx(dp: Float): Int = if (roundWidthUp) widthPxRoundedUp(dp) else dp.dp.roundToPx()

    private fun widthDp(): Float = when (val value = slots.live(index)) {
        is ProtocolModifier.Width -> value.value
        is ProtocolModifier.Size -> value.width
        else -> Float.NaN
    }

    private fun heightDp(): Float = when (val value = slots.live(index)) {
        is ProtocolModifier.Height -> value.value
        is ProtocolModifier.Size -> value.height
        else -> Float.NaN
    }

    /** [dp], which is [px] pixels, within [min] and [max], or -1 where it leaves the axis to the parent. */
    private inline fun fixed(dp: Float, min: Int, max: Int, px: () -> Int): Int = when {
        dp.isNaN() -> -1
        dp.isInfinite() -> if (max == Constraints.Infinity) -1 else max
        else -> px().coerceIn(0, LONGEST_SIDE).coerceIn(min, max)
    }

    override fun MeasureScope.measure(measurable: Measurable, constraints: Constraints): MeasureResult {
        val widthDp = widthDp()
        val heightDp = heightDp()
        val width = fixed(widthDp, constraints.minWidth, constraints.maxWidth) { widthPx(widthDp) }
        val height = fixed(heightDp, constraints.minHeight, constraints.maxHeight) { heightDp.dp.roundToPx() }
        // As much of the size as a constraint can say, which is all of it but for a side of
        // tens of thousands of pixels. The node still takes the whole of that side.
        val child = Constraints.fitPrioritizingWidth(
            minWidth = if (width < 0) constraints.minWidth else width,
            maxWidth = if (width < 0) constraints.maxWidth else width,
            minHeight = if (height < 0) constraints.minHeight else height,
            maxHeight = if (height < 0) constraints.maxHeight else height,
        )
        val placeable = measurable.measure(child)
        return layout(maxOf(width, placeable.width), maxOf(height, placeable.height)) { placeable.placeRelative(0, 0) }
    }

    private fun IntrinsicMeasureScope.ownWidth(): Int {
        val dp = widthDp()
        return if (dp.isNaN() || dp.isInfinite()) -1 else widthPx(dp).coerceIn(0, LONGEST_SIDE)
    }

    private fun IntrinsicMeasureScope.ownHeight(): Int {
        val dp = heightDp()
        return if (dp.isNaN() || dp.isInfinite()) -1 else dp.dp.roundToPx().coerceIn(0, LONGEST_SIDE)
    }

    override fun IntrinsicMeasureScope.minIntrinsicWidth(measurable: IntrinsicMeasurable, height: Int): Int =
        ownWidth().takeIf { it >= 0 } ?: measurable.minIntrinsicWidth(ownHeight().takeIf { it >= 0 } ?: height)

    override fun IntrinsicMeasureScope.maxIntrinsicWidth(measurable: IntrinsicMeasurable, height: Int): Int =
        ownWidth().takeIf { it >= 0 } ?: measurable.maxIntrinsicWidth(ownHeight().takeIf { it >= 0 } ?: height)

    override fun IntrinsicMeasureScope.minIntrinsicHeight(measurable: IntrinsicMeasurable, width: Int): Int =
        ownHeight().takeIf { it >= 0 } ?: measurable.minIntrinsicHeight(ownWidth().takeIf { it >= 0 } ?: width)

    override fun IntrinsicMeasureScope.maxIntrinsicHeight(measurable: IntrinsicMeasurable, width: Int): Int =
        ownHeight().takeIf { it >= 0 } ?: measurable.maxIntrinsicHeight(ownWidth().takeIf { it >= 0 } ?: width)
}

/**
 * Fades this node and everything drawn inside it as one group, the way CSS `opacity` does.
 *
 * The content is drawn into a layer of its own and the layer is drawn once at [alpha], so
 * where two children overlap the overlap is no darker than either of them. The layer has
 * no edge of its own: a child that overflows the node, or content a transform has turned
 * past the node's rectangle, is faded rather than cut off. A Compose layer with an
 * offscreen buffer would cut it at the node's bounds, which CSS never does.
 *
 * [alpha] is read while drawing, so a value that changes every frame only redraws.
 */
internal fun Modifier.groupAlpha(alpha: () -> Float): Modifier {
    val paint = Paint()
    return drawWithContent {
        val opacity = alpha().coerceIn(0f, 1f)
        when {
            opacity >= 1f -> drawContent()
            opacity <= 0f -> Unit
            else -> {
                paint.alpha = opacity
                drawContext.canvas.saveLayer(UNBOUNDED_GROUP, paint)
                drawContent()
                drawContext.canvas.restore()
            }
        }
    }
}

/**
 * A layer as large as anything a screen can draw. The layer that is allocated is only as
 * large as what is visible, because drawing is limited to the clip before it starts.
 */
private val UNBOUNDED_GROUP = Rect(-1e7f, -1e7f, 1e7f, 1e7f)

/**
 * Says that a paint named a brush that is not registered, and paints nothing.
 *
 * Once per node and per id, the same way a missing picture is reported. The node keeps
 * its place in the layout: a surface that vanished would take its children with it.
 */
@Composable
private fun Modifier.reportUnknownBrush(
    nodeId: Int,
    paint: dev.darkpyonix.composerust.protocol.Paint,
    dispatcher: EventDispatcher,
    /** What became of the node for want of the brush, as the end of the report's sentence. */
    consequence: String = "so node $nodeId was not painted",
): Modifier {
    val assetId = (paint as? dev.darkpyonix.composerust.protocol.Paint.Asset)?.assetId ?: return this
    LaunchedEffect(nodeId, assetId) {
        dispatcher.dispatch(
            HostEvent.ProtocolError(
                nodeId = nodeId,
                handlerId = 0,
                code = TableError.UNKNOWN_ASSET,
                message = "brush $assetId is not registered, $consequence",
            ),
        )
    }
    return this
}

/**
 * The shape this node's clip, border, background, shadow and press feedback all use: its
 * radii, with its corners curved the way its `CornerCurve` says when it has one.
 */
internal fun List<ProtocolModifier>.resolvedShape(theme: ResolvedTheme): Shape =
    resolvedBaseShape(theme).withCornerCurve(cornerCurve())

private fun List<ProtocolModifier>.resolvedBaseShape(theme: ResolvedTheme): Shape {
    for (index in indices.reversed()) {
        when (val value = this[index]) {
            // A radius the Host wrote as a number is a circular arc of that many dp in every
            // design system, as CSS `border-radius` is. Only a corner chosen by
            // role follows the system's own curve: a continuous corner of 14 dp measures
            // about 8 px with a ruler, so a number would not mean what it says.
            is ProtocolModifier.Shape -> return RoundedCornerShape(
                topStart = value.topStart.dp,
                topEnd = value.topEnd.dp,
                bottomEnd = value.bottomEnd.dp,
                bottomStart = value.bottomStart.dp,
            )

            is ProtocolModifier.ShapeRole -> return theme.shape(value.role)

            // Radii an HTML box named, cut as plain arcs the way CSS cuts them. Unlike a
            // `Shape`, these are not the design system's to reinterpret: the page's author
            // chose them, and the screen has to match what a browser draws.
            is ProtocolModifier.CornerEach -> return value.toShape()
            else -> Unit
        }
    }
    return RectangleShape
}

/** The corners this node named for itself, or null. The last one in the list stands. */
internal fun List<ProtocolModifier>.cornerEachShape(): CornerEachShape? =
    (lastOrNull { it is ProtocolModifier.CornerEach } as ProtocolModifier.CornerEach?)?.toShape()

private fun ProtocolModifier.CornerEach.toShape() =
    CornerEachShape(topLeft, topRight, bottomRight, bottomLeft)

/**
 * A rectangle with its own radius at each corner, in dp, cut the way CSS cuts
 * `border-radius`.
 *
 * Where two radii on one side add up to more than the side, CSS shrinks every radius by
 * the same factor until they fit, so the shape keeps its proportions. Compose's own
 * rounded shapes clamp each corner on its own, which draws a different curve, so this does
 * the scaling itself.
 */
internal data class CornerEachShape(
    val topLeft: Float,
    val topRight: Float,
    val bottomRight: Float,
    val bottomLeft: Float,
) : Shape {
    override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density): Outline =
        Outline.Rounded(roundRect(size, density))

    /** The outline at the origin, with the radii in pixels and scaled to fit. */
    fun roundRect(size: Size, density: Density): RoundRect {
        val px = with(density) { floatArrayOf(topLeft.dp.toPx(), topRight.dp.toPx(), bottomRight.dp.toPx(), bottomLeft.dp.toPx()) }
        var scale = 1f
        fun fit(side: Float, first: Float, second: Float) {
            val sum = first + second
            if (sum > 0f && side < sum * scale) scale = side / sum
        }
        fit(size.width, px[0], px[1])
        fit(size.width, px[3], px[2])
        fit(size.height, px[0], px[3])
        fit(size.height, px[1], px[2])
        return RoundRect(
            left = 0f,
            top = 0f,
            right = size.width,
            bottom = size.height,
            topLeftCornerRadius = CornerRadius(max(0f, px[0] * scale)),
            topRightCornerRadius = CornerRadius(max(0f, px[1] * scale)),
            bottomRightCornerRadius = CornerRadius(max(0f, px[2] * scale)),
            bottomLeftCornerRadius = CornerRadius(max(0f, px[3] * scale)),
        )
    }
}

/** The node's outline at the origin: its corners where it has them, its rectangle otherwise. */
private fun boxOutline(size: Size, density: Density, corners: CornerEachShape?): RoundRect =
    corners?.roundRect(size, density) ?: RoundRect(0f, 0f, size.width, size.height)

/**
 * The outline a shadow is cast by: [box] for the radii the spread grows, and [exact] when
 * the shape is a path with no radii to read (a continuous corner), which is used as it is.
 */
private class ShadowOutline(val box: RoundRect, val exact: Path?)

/**
 * The node's outline for its shadows: the corners an HTML box named, else the shape its
 * `Shape` or `ShapeRole` gave (the same shape its background and clip use), else the
 * rectangle. A container with a corner radius therefore casts a rounded shadow.
 */
private fun shadowOutline(
    size: Size,
    density: Density,
    direction: LayoutDirection,
    corners: CornerEachShape?,
    shape: Shape,
): ShadowOutline {
    if (corners != null) return ShadowOutline(corners.roundRect(size, density), null)
    // A curved corner is read through the radii it curves, so the spread can grow them.
    val plain = (shape as? CornerCurveShape)?.base ?: shape
    return when (val outline = plain.createOutline(size, direction, density)) {
        is Outline.Rounded -> ShadowOutline(outline.roundRect, null)
        is Outline.Rectangle -> ShadowOutline(RoundRect(outline.rect), null)
        is Outline.Generic -> ShadowOutline(RoundRect(outline.path.getBounds()), outline.path)
    }
}

/**
 * A border with its own width and paint on each side, drawn the way CSS draws one.
 *
 * The border is the ring between the node's outline and the same outline brought in by each
 * side's width, with every inner radius reduced by the widths next to it. Each side paints
 * the part of the ring on its side of the two lines that run from the outer corners through
 * the inner ones, which is where CSS puts the join between two sides of different colours.
 *
 * Drawn behind the content, over the background, as CSS draws it. Nothing about the layout
 * changes: CSS's border box is the size the Host already sent.
 */
private fun Modifier.borderEach(
    value: ProtocolModifier.BorderEach,
    brushes: List<Brush>,
    corners: CornerEachShape?,
    /** How the corners curve; 0 for circular arcs, as CSS draws them. */
    smoothing: Float,
    /** Where an animation of the border's colour writes the colour every side shows. */
    holder: dev.darkpyonix.composerust.ui.node.AnimatedNode? = null,
): Modifier = drawWithCache {
    val width = size.width
    val height = size.height
    val top = value.top.dp.toPx().coerceAtLeast(0f)
    val right = value.right.dp.toPx().coerceAtLeast(0f)
    val bottom = value.bottom.dp.toPx().coerceAtLeast(0f)
    val left = value.left.dp.toPx().coerceAtLeast(0f)
    val outer = boxOutline(size, this, corners)
    val inner = RoundRect(
        left = left,
        top = top,
        right = max(left, width - right),
        bottom = max(top, height - bottom),
        topLeftCornerRadius = CornerRadius(
            max(0f, outer.topLeftCornerRadius.x - left),
            max(0f, outer.topLeftCornerRadius.y - top),
        ),
        topRightCornerRadius = CornerRadius(
            max(0f, outer.topRightCornerRadius.x - right),
            max(0f, outer.topRightCornerRadius.y - top),
        ),
        bottomRightCornerRadius = CornerRadius(
            max(0f, outer.bottomRightCornerRadius.x - right),
            max(0f, outer.bottomRightCornerRadius.y - bottom),
        ),
        bottomLeftCornerRadius = CornerRadius(
            max(0f, outer.bottomLeftCornerRadius.x - left),
            max(0f, outer.bottomLeftCornerRadius.y - bottom),
        ),
    )
    val ring = Path.combine(
        PathOperation.Difference,
        if (smoothing > 0f) cornerCurvePath(outer, smoothing) else Path().apply { addRoundRect(outer) },
        if (smoothing > 0f) cornerCurvePath(inner, smoothing) else Path().apply { addRoundRect(inner) },
    )
    val middleX = width / 2f
    val middleY = height / 2f
    // Each side's share of the ring: from its two outer corners along the joins towards the
    // middle of the box. The joins run through the inner corners, so a thick side takes
    // more of the corner than a thin one, as in a browser.
    fun polygon(vararg xy: Float) = Path().apply {
        moveTo(xy[0], xy[1])
        for (index in 2 until xy.size step 2) lineTo(xy[index], xy[index + 1])
        close()
    }
    val regions = listOf(
        if (top > 0f) polygon(
            0f, 0f,
            width, 0f,
            width - right * middleY / top, middleY,
            left * middleY / top, middleY,
        ) else null,
        if (right > 0f) polygon(
            width, 0f,
            width, height,
            middleX, height - bottom * middleX / right,
            middleX, top * middleX / right,
        ) else null,
        if (bottom > 0f) polygon(
            width, height,
            0f, height,
            left * middleY / bottom, middleY,
            width - right * middleY / bottom, middleY,
        ) else null,
        if (left > 0f) polygon(
            0f, height,
            0f, 0f,
            middleX, top * middleX / left,
            middleX, height - bottom * middleX / left,
        ) else null,
    )
    onDrawBehind {
        val shown = holder?.borderOverride()
        regions.forEachIndexed { index, region ->
            if (region != null) {
                clipPath(region) {
                    if (shown != null) drawPath(ring, color = shown) else drawPath(ring, brushes[index])
                }
            }
        }
    }
}

/**
 * One CSS `box-shadow`: the node's outline, grown by the spread, moved by the offset and
 * blurred, and drawn only outside the node.
 *
 * CSS cuts the shadow out from under the box it belongs to, so a translucent box does not
 * show its own shadow through itself. That is why this is drawn here, behind the content
 * with the box cut away, rather than by Compose's own shadow modifiers, which leave the
 * shadow under the box.
 *
 * Later shadows draw over earlier ones, because a modifier list draws in its order. CSS
 * draws the first shadow in its list on top, so a Host sends a CSS list last to first.
 * number of shadows is any number of these.
 *
 * The outline is the node's own: its `CornerEach` corners, else its `Shape` or `ShapeRole`.
 */
private fun Modifier.boxShadow(
    value: ProtocolModifier.Shadow,
    brush: Brush,
    corners: CornerEachShape?,
    shape: Shape,
    /** How the outline's corners curve; 0 for circular arcs. */
    smoothing: Float = 0f,
): Modifier = drawWithCache {
    val spread = value.spread.dp.toPx()
    val blur = value.blur.dp.toPx().coerceAtLeast(0f)
    val dx = value.x.dp.toPx()
    val dy = value.y.dp.toPx()
    val cast = shadowOutline(size, this, layoutDirection, corners, shape)
    val box = cast.box
    val boxPath = when {
        smoothing > 0f -> cornerCurvePath(box, smoothing)
        else -> cast.exact ?: Path().apply { addRoundRect(box) }
    }
    val shadowWidth = size.width + 2f * spread
    val shadowHeight = size.height + 2f * spread
    if (shadowWidth <= 0f || shadowHeight <= 0f) {
        return@drawWithCache onDrawBehind { }
    }
    // The spread grows each corner's radius with it, by the rule CSS gives so that a small
    // radius does not jump to a large one when the spread is large.
    fun grown(radius: CornerRadius) = CornerRadius(spreadRadius(radius.x, spread), spreadRadius(radius.y, spread))
    val grownBox = RoundRect(
        left = 0f,
        top = 0f,
        right = shadowWidth,
        bottom = shadowHeight,
        topLeftCornerRadius = grown(box.topLeftCornerRadius),
        topRightCornerRadius = grown(box.topRightCornerRadius),
        bottomRightCornerRadius = grown(box.bottomRightCornerRadius),
        bottomLeftCornerRadius = grown(box.bottomLeftCornerRadius),
    )
    val shapePath = when {
        smoothing > 0f -> cornerCurvePath(grownBox, smoothing)
        spread == 0f && cast.exact != null -> cast.exact
        else -> Path().apply { addRoundRect(grownBox) }
    }
    if (blur == 0f) {
        return@drawWithCache onDrawBehind {
            clipPath(boxPath, ClipOp.Difference) {
                translate(dx - spread, dy - spread) { drawPath(shapePath, brush) }
            }
        }
    }
    // CSS's blur radius is twice the standard deviation of the Gaussian it blurs with. How the
    // shape is blurred is the platform's: one path with a blurring paint on the Skia
    // renderers, a blurred layer on Android.
    val drawShadow = blurredShadow(shapePath, brush, blur / 2f, shadowWidth, shadowHeight)
    onDrawBehind {
        clipPath(boxPath, ClipOp.Difference) {
            translate(dx - spread, dy - spread) { drawShadow() }
        }
    }
}

/**
 * A corner radius after a shadow's spread, as CSS Backgrounds 3 gives it: a radius of zero
 * stays sharp, a negative spread shrinks the radius, and a positive spread grows it by less
 * than the spread when the radius is smaller than the spread.
 */
private fun spreadRadius(radius: Float, spread: Float): Float = when {
    radius <= 0f -> 0f
    spread < 0f -> max(0f, radius + spread)
    spread == 0f || radius >= spread -> radius + spread
    else -> {
        val ratio = radius / spread - 1f
        radius + spread * (1f + ratio * ratio * ratio)
    }
}

/** The weight this node asked its parent layout for, and whether it fills its share. */
internal data class ChildWeight(val value: Float, val fill: Boolean)

/** The weight this node asked its parent layout for, or null. */
internal fun List<ProtocolModifier>.weightOf(): ChildWeight? =
    lastOrNull { it is ProtocolModifier.Weight || it is ProtocolModifier.WeightUnfilled }
        ?.let {
            when (it) {
                is ProtocolModifier.Weight -> if (it.value > 0f) ChildWeight(it.value, fill = true) else null
                is ProtocolModifier.WeightUnfilled -> if (it.value > 0f) ChildWeight(it.value, fill = false) else null
                else -> null
            }
        }

/**
 * Makes a node a button: it takes keyboard focus, a click and Enter or Space run
 * the Host handler, assistive technology is told it is a button, and hover, press and focus
 * are drawn over its content in the shape it is drawn in.
 *
 * A pointer-only handler would lose all but the first of those, which is why `Clickable`
 * and the `OnClick` property of a container or a button both come through here.
 */
internal fun Modifier.pressable(
    nodeId: Int,
    handlerId: Long,
    enabled: Boolean,
    dispatcher: EventDispatcher,
    theme: ResolvedTheme,
    shape: Shape,
    press: NodePress,
    feedback: ProtocolModifier.PressFeedback?,
    pressColor: Color,
    hoverStyle: ProtocolModifier.HoverStyle?,
    focusRing: ProtocolModifier.FocusRing?,
    pressStyle: ProtocolModifier.PressStyle?,
    /** What the Host said the node is, or a button where it said nothing. */
    role: Role?,
): Modifier = composed {
    val source = press.source
    val overlayFocusStack = LocalOverlayFocusStack.current
    val focusRequester = remember(nodeId) { FocusRequester() }
    this
        .focusRequester(focusRequester)
        .onFocusChanged { state -> overlayFocusStack.noteFocused(focusRequester, state.isFocused) }
        .pressFeedback(source, enabled, theme, shape, pressColor, feedback, pressStyle, scaled = press)
        .hoverable(source, enabled)
        .clickable(
            interactionSource = source,
            indication = null,
            enabled = enabled,
            role = role ?: Role.Button,
        ) { dispatcher.dispatch(HostEvent.Clicked(nodeId, handlerId)) }
        .hoverAndFocusRing(source, enabled, theme, shape, hoverStyle, focusRing)
}

/**
 * Draws the press, the hover and the keyboard focus ring of a surface that is heard
 * elsewhere, by a [pressTarget] with the same [press].
 */
internal fun Modifier.pressDrawn(
    press: NodePress,
    enabled: Boolean,
    theme: ResolvedTheme,
    shape: Shape,
    ink: Color,
    feedback: ProtocolModifier.PressFeedback? = null,
    hoverStyle: ProtocolModifier.HoverStyle? = null,
    focusRing: ProtocolModifier.FocusRing? = null,
    pressStyle: ProtocolModifier.PressStyle? = null,
    scaled: NodePress? = null,
): Modifier = onPlaced { press.surface = it }
    .pressFeedback(press.source, enabled, theme, shape, ink, feedback, pressStyle, scaled, heard = press)
    .hoverAndFocusRing(press.source, enabled, theme, shape, hoverStyle, focusRing)

/** Hears the presses, the hover and the focus that a [pressDrawn] with the same [press] draws. */
internal fun Modifier.pressTarget(
    press: NodePress,
    enabled: Boolean,
    role: Role? = null,
    selected: Boolean? = null,
    onClick: () -> Unit,
): Modifier = onPlaced { press.target = it }.takesPress(press.source, enabled, role, selected, null, onClick)

/**
 * Marks the entry of a menu the keyboard is on, in the entry's own outline: a fill behind
 * what the entry draws inside it, and a ring over it.
 */
private fun Modifier.keyboardEntryMark(theme: ResolvedTheme, shape: Shape): Modifier {
    val fill = theme.color(ColorRole.SurfaceVariant).copy(alpha = 0.65f)
    val ring = theme.color(ColorRole.Primary).copy(alpha = 0.85f)
    return drawWithContent {
        drawOutline(shape.createOutline(size, layoutDirection, this), fill)
        drawContent()
        val stroke = 1.5.dp.toPx().coerceAtMost(minOf(size.width, size.height) / 2f)
        val inner = Size((size.width - stroke).coerceAtLeast(0f), (size.height - stroke).coerceAtLeast(0f))
        val outline = shape.createOutline(inner, layoutDirection, this)
        translate(stroke / 2f, stroke / 2f) { drawOutline(outline, ring, style = Stroke(stroke)) }
    }
}

/**
 * Draws the hover layer and the keyboard focus ring of a pressable surface over its
 * content, from the interactions [source] reports. The toolkit `Button` and every pressable
 * container draw through this one function, so they follow the same rules.
 *
 * The hover layer is `OnSurface` at 8%, or the [hoverStyle]'s fill at its alpha. The ring is
 * drawn only for focus that did not come with a press, which is keyboard or programmatic
 * focus: 2 dp of `Primary` just inside the outline, or what [focusRing] asks for. A ring
 * with a positive offset is drawn that far outside the outline, its corners grown by the
 * same amount, and it takes no room, so a clip further out in the chain cuts it.
 */
internal fun Modifier.hoverAndFocusRing(
    source: MutableInteractionSource,
    enabled: Boolean,
    theme: ResolvedTheme,
    shape: Shape,
    hoverStyle: ProtocolModifier.HoverStyle? = null,
    focusRing: ProtocolModifier.FocusRing? = null,
): Modifier = composed {
    val hovered by source.collectIsHoveredAsState()
    var keyboardFocused by remember(source) { mutableStateOf(false) }
    LaunchedEffect(source) {
        var pressActive = false
        var focusedByPointer = false
        source.interactions.collect { interaction ->
            when (interaction) {
                is PressInteraction.Press -> {
                    pressActive = true
                    keyboardFocused = false
                }
                is PressInteraction.Release, is PressInteraction.Cancel -> {
                    pressActive = false
                }
                is FocusInteraction.Focus -> {
                    focusedByPointer = pressActive
                    keyboardFocused = !focusedByPointer
                }
                is FocusInteraction.Unfocus -> {
                    focusedByPointer = false
                    keyboardFocused = false
                }
            }
        }
    }
    val hoverColor = hoverStyle?.let { style ->
        style.fill?.let { fill ->
            val color = theme.color(fill)
            color.copy(alpha = color.alpha * (style.fillAlpha.takeIf { it.isFinite() } ?: 0f).coerceIn(0f, 1f))
        }
    } ?: theme.color(ColorRole.OnSurface).copy(alpha = HOVER_LAYER)
    val ring = focusRing?.let { theme.color(it.paint) } ?: theme.color(ColorRole.Primary)
    val ringWidth = focusRing?.widthDp?.takeIf { it.isFinite() && it >= 0f }?.dp ?: FOCUS_RING_WIDTH
    val ringOffset = focusRing?.offsetDp?.takeIf { it.isFinite() && it > 0f }?.dp ?: 0.dp
    drawWithContent {
        drawContent()
        if (!enabled) return@drawWithContent
        if (hovered && hoverColor.alpha > 0f) {
            val outline = shape.createOutline(size, layoutDirection, this)
            drawOutline(outline, hoverColor)
        }
        if (keyboardFocused) {
            val offset = ringOffset.toPx()
            if (offset > 0f) {
                val stroke = ringWidth.toPx()
                if (stroke > 0f) {
                    // The stroke is centred on its path, so the path runs half a stroke
                    // further out than the offset for the ring to start at the offset.
                    val grow = offset + stroke / 2f
                    drawOutline(
                        grownOutline(shape.createOutline(size, layoutDirection, this), grow, size, shape, layoutDirection, this),
                        ring,
                        style = Stroke(stroke),
                    )
                }
            } else {
                val stroke = ringWidth.toPx().coerceIn(0f, minOf(size.width, size.height) / 2f)
                if (stroke > 0f) {
                    val half = stroke / 2f
                    val inner = Size(
                        (size.width - stroke).coerceAtLeast(0f),
                        (size.height - stroke).coerceAtLeast(0f),
                    )
                    val innerOutline = shape.createOutline(inner, layoutDirection, this)
                    translate(half, half) {
                        drawOutline(innerOutline, ring, style = Stroke(stroke))
                    }
                }
            }
        }
    }
}

/**
 * [outline] moved [grow] pixels outwards on every side, its corner radii grown by the same
 * amount, as CSS draws an outline with an `outline-offset`. A shape that is neither a
 * rectangle nor a rounded rectangle is drawn at the grown size instead, centred on the node.
 */
private fun grownOutline(
    outline: Outline,
    grow: Float,
    size: Size,
    shape: Shape,
    layoutDirection: LayoutDirection,
    density: Density,
): Outline {
    fun grown(radius: CornerRadius) = if (radius.x <= 0f && radius.y <= 0f) {
        CornerRadius.Zero
    } else {
        CornerRadius(radius.x + grow, radius.y + grow)
    }
    return when (outline) {
        is Outline.Rectangle -> Outline.Rectangle(outline.rect.inflate(grow))
        is Outline.Rounded -> {
            val box = outline.roundRect
            Outline.Rounded(
                RoundRect(
                    left = box.left - grow,
                    top = box.top - grow,
                    right = box.right + grow,
                    bottom = box.bottom + grow,
                    topLeftCornerRadius = grown(box.topLeftCornerRadius),
                    topRightCornerRadius = grown(box.topRightCornerRadius),
                    bottomRightCornerRadius = grown(box.bottomRightCornerRadius),
                    bottomLeftCornerRadius = grown(box.bottomLeftCornerRadius),
                ),
            )
        }
        is Outline.Generic -> {
            val bigger = shape.createOutline(
                Size(size.width + 2f * grow, size.height + 2f * grow),
                layoutDirection,
                density,
            )
            val path = Path().apply {
                addOutline(bigger)
                translate(androidx.compose.ui.geometry.Offset(-grow, -grow))
            }
            Outline.Generic(path)
        }
    }
}

/**
 * Multiplies the node's opacity by [alpha] while a mouse is over it. It listens for the
 * hover on its own, so it works the same on a node whatever draws its press.
 */
private fun Modifier.hoverFade(enabled: Boolean, alpha: Float): Modifier = composed {
    val source = remember { MutableInteractionSource() }
    val hovered by source.collectIsHoveredAsState()
    hoverable(source, enabled).graphicsLayer { this.alpha = if (hovered && enabled) alpha else 1f }
}


private const val PRESS_SCALE = 0.975f
private const val PRESS_TINT_LIGHT = 0.07f
private const val PRESS_TINT_DARK = 0.10f
private const val PRESS_IN_MILLIS = 180
private const val PRESS_OUT_MILLIS = 200
private const val PRESS_MIN_MILLIS = 120L
private val PRESS_IN_EASING = CubicBezierEasing(0f, 0f, 0.58f, 1f)
private val PRESS_OUT_EASING = CubicBezierEasing(0.2f, 0f, 0f, 1f)

internal data class PressFeedbackTarget(val scale: Float, val tint: Float)

internal fun pressFeedbackTarget(
    visible: Boolean,
    enabled: Boolean,
    reducedMotion: Boolean,
    dark: Boolean,
    feedback: ProtocolModifier.PressFeedback?,
): PressFeedbackTarget = PressFeedbackTarget(
    scale = if (enabled && visible && !reducedMotion) feedback?.scale ?: PRESS_SCALE else 1f,
    tint = if (enabled && visible) (feedback?.tintAlpha ?: if (dark) PRESS_TINT_DARK else PRESS_TINT_LIGHT).coerceIn(0f, 1f) else 0f,
)

/**
 * The curve a press runs along: the press style's `cubic-bezier`, or the default ease-out
 * when it names none or names one that is not four finite numbers.
 */
internal fun pressInEasing(pressStyle: ProtocolModifier.PressStyle?): androidx.compose.animation.core.Easing {
    if (pressStyle == null) return PRESS_IN_EASING
    val points = listOf(pressStyle.easingX1, pressStyle.easingY1, pressStyle.easingX2, pressStyle.easingY2)
    if (points.any { !it.isFinite() }) return PRESS_IN_EASING
    // CSS keeps the x of both control points between 0 and 1, so the curve is a function
    // of time.
    return CubicBezierEasing(
        pressStyle.easingX1.coerceIn(0f, 1f),
        pressStyle.easingY1,
        pressStyle.easingX2.coerceIn(0f, 1f),
        pressStyle.easingY2,
    )
}

internal fun pressReleaseDelay(elapsedMillis: Long): Long = (PRESS_MIN_MILLIS - elapsedMillis).coerceAtLeast(0)

/**
 * Where a ripple is at [progress] of its spread over a surface of [size]: the centre of its
 * circle and the circle's radius, in px. It starts at [origin], three tenths of the longer
 * side across, and ends centred on the surface and reaching its corners.
 */
internal fun rippleAt(size: Size, origin: Offset, progress: Float): Pair<Offset, Float> {
    val t = progress.coerceIn(0f, 1f)
    val centre = Offset(size.width / 2f, size.height / 2f)
    val start = max(size.width, size.height) * RIPPLE_START_FRACTION
    val end = kotlin.math.hypot(size.width, size.height) / 2f
    return Offset(
        origin.x + (centre.x - origin.x) * t,
        origin.y + (centre.y - origin.y) * t,
    ) to start + (end - start) * t
}

private const val RIPPLE_START_FRACTION = 0.3f
private const val RIPPLE_SPREAD_MILLIS = 225
private const val RIPPLE_IN_MILLIS = 75
private const val RIPPLE_OUT_MILLIS = 150
private val RIPPLE_EASING = CubicBezierEasing(0.4f, 0f, 0.2f, 1f)

/**
 * The press of one node, shared by where it is heard, where it is drawn and the widget that
 * answers it with its own colours.
 */
@Stable
internal class NodePress {
    val source = MutableInteractionSource()

    /**
     * The scale the press gives the node, or null while it has no press layer that shrinks
     * it. The press is drawn on the node's surface, and what shrinks is the whole node: its
     * fill, its border and its shadow with its content.
     */
    var running: State<Float>? by mutableStateOf(null)

    /** Where the press is drawn and where it is heard, when those are two boxes. */
    var surface: LayoutCoordinates? = null
    var target: LayoutCoordinates? = null

    /** A [position] in the box that heard the press, in the box that draws it. */
    fun onSurface(position: Offset): Offset {
        val drawn = surface?.takeIf { it.isAttached } ?: return position
        val heard = target?.takeIf { it.isAttached } ?: return position
        return if (position.isSpecified) drawn.localPositionOf(heard, position) else position
    }
}

/**
 * Draws the press of a pressable surface over its content, cut to [shape], from the presses
 * [source] reports. Every surface the renderer lets a user press draws through here.
 *
 * What is drawn is the Host's when the surface carries a press modifier, and otherwise the
 * design system's: a ripple from the pressed point, or the surface shrinking under a tint.
 */
internal fun Modifier.pressFeedback(
    source: MutableInteractionSource,
    enabled: Boolean,
    theme: ResolvedTheme,
    shape: Shape,
    ink: Color,
    feedback: ProtocolModifier.PressFeedback?,
    pressStyle: ProtocolModifier.PressStyle? = null,
    /** The press of a node whose own layer, further out, takes the scale. */
    scaled: NodePress? = null,
    /** The press that says where it was heard, when that is another box than this one. */
    heard: NodePress? = null,
): Modifier = composed {
    var visible by remember(source) { mutableStateOf(false) }
    // Where the press landed, for a ripple to start from. Unspecified is the centre, which
    // is what a key press gives.
    var origin by remember(source) { mutableStateOf(Offset.Unspecified) }
    var presses by remember(source) { mutableStateOf(0) }
    LaunchedEffect(source, enabled) {
        if (!enabled) {
            visible = false
        } else {
            var started = kotlin.time.TimeSource.Monotonic.markNow()
            var release: Job? = null
            source.interactions.collect { interaction ->
                when (interaction) {
                    is PressInteraction.Press -> {
                        release?.cancel()
                        started = kotlin.time.TimeSource.Monotonic.markNow()
                        origin = heard?.onSurface(interaction.pressPosition) ?: interaction.pressPosition
                        presses += 1
                        visible = true
                    }
                    is PressInteraction.Release, is PressInteraction.Cancel -> {
                        release?.cancel()
                        release = launch {
                            val elapsed = started.elapsedNow().inWholeMilliseconds
                            delay(pressReleaseDelay(elapsed))
                            visible = false
                        }
                    }
                }
            }
        }
    }
    val reducedMotion = dev.darkpyonix.composerust.ui.node.platformReducedMotion()
    val look = if (feedback == null && pressStyle == null) theme.rules.press(theme) else PressLook.ScaleAndTint
    if (look is PressLook.Ripple) {
        val spread = remember(source) { Animatable(0f) }
        LaunchedEffect(source, presses, reducedMotion) {
            if (presses == 0) return@LaunchedEffect
            if (reducedMotion) {
                spread.snapTo(1f)
            } else {
                spread.snapTo(0f)
                spread.animateTo(1f, tween(RIPPLE_SPREAD_MILLIS, easing = RIPPLE_EASING))
            }
        }
        val shown = enabled && visible
        val alpha by animateFloatAsState(
            targetValue = if (shown) look.alpha.coerceIn(0f, 1f) else 0f,
            animationSpec = tween(if (shown) RIPPLE_IN_MILLIS else RIPPLE_OUT_MILLIS, easing = LinearEasing),
        )
        val clip = remember { Path() }
        return@composed this.drawWithContent {
            drawContent()
            if (alpha > 0f && size.width > 0f && size.height > 0f) {
                val from = if (origin.isSpecified) origin else Offset(size.width / 2f, size.height / 2f)
                // Read in the draw pass, so a spreading ripple redraws and does not recompose.
                val at = rippleAt(size, from, if (reducedMotion) 1f else spread.value)
                clip.rewind()
                clip.addOutline(shape.createOutline(size, layoutDirection, this))
                clipPath(clip) { drawCircle(ink.copy(alpha = alpha), at.second, at.first) }
            }
        }
    }
    val state = pressFeedbackTarget(visible, enabled, reducedMotion, theme.dark, feedback)
    val target = state.scale.takeIf { it.isFinite() }?.coerceIn(0.5f, 1.5f) ?: 1f
    val pressIn = remember(pressStyle) { pressInEasing(pressStyle) }
    val scale = animateFloatAsState(
        targetValue = target,
        animationSpec = tween(
            durationMillis = if (target == 1f) PRESS_OUT_MILLIS else PRESS_IN_MILLIS,
            easing = if (target == 1f) PRESS_OUT_EASING else pressIn,
        ),
    )
    if (scaled != null) {
        DisposableEffect(scaled, scale) {
            scaled.running = scale
            onDispose { if (scaled.running === scale) scaled.running = null }
        }
    }
    val tint = state.tint
    // A press style's tint takes the place of the content colour; its alpha is still the
    // press feedback's.
    val tintColor = pressStyle?.tint?.let { theme.color(it) } ?: ink
    // A node's own layer is further out, round its fill and its border. A surface with no
    // such layer shrinks here, with what is inside it.
    val shrunk = if (scaled != null) {
        this
    } else {
        this.graphicsLayer {
            scaleX = scale.value
            scaleY = scale.value
        }
    }
    shrunk
        .drawWithContent {
            drawContent()
            if (enabled && visible && tint > 0f) {
                drawOutline(shape.createOutline(size, layoutDirection, this), tintColor.copy(alpha = tint.coerceIn(0f, 1f)))
            }
        }
}

/** The bit of a `SizeMotion` flags word that moves the width. */
internal const val SIZE_MOTION_WIDTH: Int = 1

/** The bit of a `SizeMotion` flags word that moves the height. */
internal const val SIZE_MOTION_HEIGHT: Int = 2

/**
 * Why a `SizeMotion` value cannot be played, or null when it can: the same rules the Host's
 * decoder keeps, so a value either side refuses is refused by both.
 */
internal fun sizeMotionProblem(value: ProtocolModifier.SizeMotion): String? {
    val duration = value.durationMs
    if (!duration.isNaN() && !(duration.isFinite() && duration >= 0f)) {
        return "its length is $duration ms; it must be zero or more, or NaN for the role's"
    }
    if (value.flags and (SIZE_MOTION_WIDTH or SIZE_MOTION_HEIGHT).inv() != 0) {
        return "its flags 0x${value.flags.toString(16)} set bits other than the width (1) and the height (2)"
    }
    if (value.flags and (SIZE_MOTION_WIDTH or SIZE_MOTION_HEIGHT) == 0) {
        return "it moves neither the width nor the height"
    }
    if (value.timing ushr 16 != 0) return "its curve word 0x${value.timing.toString(16)} sets reserved bytes"
    val kind = value.timing and 0xff
    val position = (value.timing ushr 8) and 0xff
    val numbers = listOf(value.curveA, value.curveB, value.curveC, value.curveD)
    fun zero(vararg values: Float) = values.all { it.toRawBits() == 0 }
    if (kind != 3 && position != 0) return "its curve of kind $kind names a step position"
    return when (kind) {
        0, 1 -> if (zero(*numbers.toFloatArray())) null else "its curve of kind $kind carries numbers"
        2 -> if (numbers.all { it.isFinite() } && value.curveA in 0f..1f && value.curveC in 0f..1f) {
            null
        } else {
            "its cubic-bezier $numbers needs four numbers with both x between 0 and 1"
        }
        3 -> {
            val least = if (position == 3) 2f else 1f
            when {
                position !in 1..4 -> "its step position $position is not one of 1 to 4"
                !value.curveA.isFinite() || value.curveA % 1f != 0f || value.curveA < least ->
                    "its step count ${value.curveA} is not a whole number of at least ${least.toInt()}"
                !zero(value.curveB, value.curveC, value.curveD) -> "its steps carry numbers past the count"
                else -> null
            }
        }
        4 -> if (value.curveA.isFinite() && value.curveA > 0f && value.curveB.isFinite() && value.curveB > 0f &&
            zero(value.curveC, value.curveD)
        ) {
            null
        } else {
            "its spring needs a stiffness and a damping ratio that are both above zero"
        }
        else -> "its curve kind $kind is not one of 0 to 4"
    }
}

/**
 * The curve a size motion runs along: its own, or null for the role's. Worked out once for
 * each value, so a frame eases without allocating.
 */
internal fun sizeMotionEasing(value: ProtocolModifier.SizeMotion): androidx.compose.animation.core.Easing? =
    when (value.timing and 0xff) {
        1 -> androidx.compose.animation.core.LinearEasing
        2 -> CubicBezierEasing(value.curveA, value.curveB, value.curveC, value.curveD)
        3 -> {
            val count = value.curveA.toInt()
            val position = dev.darkpyonix.composerust.protocol.StepPosition.entries[((value.timing ushr 8) and 0xff) - 1]
            androidx.compose.animation.core.Easing { input -> WebAnimationTiming.steps(input, count, position, false) }
        }
        4 -> {
            val stiffness = value.curveA
            val damping = value.curveB
            val settle = SpringTiming.settleMs(stiffness, damping)
            androidx.compose.animation.core.Easing { input -> SpringTiming.ease(stiffness, damping, input, settle) }
        }
        else -> null
    }

/**
 * The spec a size motion runs on: the application's length and curve where it gave them
 * and the role's where it did not. A reader who asked for reduced motion gets a run of no
 * length, whatever length was given, so the size changes inside one frame.
 */
internal fun sizeMotionSpec(
    value: ProtocolModifier.SizeMotion,
    theme: ResolvedTheme,
    reducedMotion: Boolean,
): androidx.compose.animation.core.FiniteAnimationSpec<IntSize> {
    if (reducedMotion) return tween(0)
    val motion = theme.rules.motion
    val millis = if (value.durationMs.isNaN()) motion.millis(value.role) else kotlin.math.round(value.durationMs).toInt()
    return tween(millis, easing = sizeMotionEasing(value) ?: motion.easing(value.role))
}

/**
 * The size in dp a node's own modifiers give it on one axis, which is where its size motion
 * heads, or null when its content decides. `Width`, `Height` and `Size` are the sizes a node
 * is given; a `RequiredSize` overrides its parent and is left to measure as it is.
 */
private fun List<ProtocolModifier>.sizeMotionTarget(width: Boolean): Float? {
    for (index in indices.reversed()) {
        when (val value = this[index]) {
            is ProtocolModifier.Width -> if (width) return value.value
            is ProtocolModifier.Height -> if (!width) return value.value
            is ProtocolModifier.Size -> return if (width) value.width else value.height
            else -> Unit
        }
    }
    return null
}

/** What a node's size motion remembers between layouts. */
private class SizeMotionState {
    /** The moving size, created at the first layout, which has nothing to animate. */
    var animatable: androidx.compose.animation.core.Animatable<IntSize, androidx.compose.animation.core.AnimationVector2D>? = null

    /** Where the current run is heading, set the moment it starts. */
    var target: IntSize = IntSize.Zero

    /**
     * The least size the node's content is laid out at while a run is going: the size it
     * was laid out at when the run began, so content that is about to be cut away stays
     * where it was rather than being laid out again at the smaller size. Zero once a run
     * settles. A state, so the content is laid out at its own size again when it does.
     */
    val floorWidth = androidx.compose.runtime.mutableIntStateOf(0)
    val floorHeight = androidx.compose.runtime.mutableIntStateOf(0)

    /** The size the content was last laid out at, on each axis. */
    var laidOutWidth = 0
    var laidOutHeight = 0

    /** The size last reported on an axis that does not move. */
    var still: IntSize = IntSize.Zero
}

/**
 * Moves the node's bounds towards the size its own modifiers ask for while its content keeps
 * the size it measures at.
 *
 * The content is measured once a layout. On a moving axis with a size of its own
 * ([targetWidthDp], [targetHeightDp]) the content is laid out at the larger of that size and
 * the size it was laid out at when the run began, so growing lays it out at the new size at
 * once and reveals it, and shrinking keeps it as it was and cuts it away. On a moving axis
 * without one, the content is measured at its own size, from zero up to what the parent
 * offers. Either way the content is placed at the start, so a child's position does not
 * change while the bounds move, and the bounds cut it in [clipShape].
 *
 * The run is played on the Renderer's frame clock and read in the layout, so it never
 * recomposes the node and never reaches the Host. [finished] hears a run that reached its
 * target, never one a newer target interrupted, and never the first layout.
 */
private fun Modifier.sizeMotion(
    value: ProtocolModifier.SizeMotion,
    theme: ResolvedTheme,
    targetWidthDp: Float?,
    targetHeightDp: Float?,
    clipShape: Shape,
    finished: ((initialValue: IntSize, targetValue: IntSize) -> Unit)?,
): Modifier = composed {
    val reduced = dev.darkpyonix.composerust.ui.node.platformReducedMotion()
    val spec = remember(value, theme, reduced) { sizeMotionSpec(value, theme, reduced) }
    val state = remember { SizeMotionState() }
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    val movesWidth = value.flags and SIZE_MOTION_WIDTH != 0
    val movesHeight = value.flags and SIZE_MOTION_HEIGHT != 0
    clip(clipShape).layout { measurable, constraints ->
        val explicitWidth = targetWidthDp?.takeIf { movesWidth && it.isFinite() && it >= 0f }
            ?.let { constraints.constrainWidth(it.dp.roundToPx()) }
        val explicitHeight = targetHeightDp?.takeIf { movesHeight && it.isFinite() && it >= 0f }
            ?.let { constraints.constrainHeight(it.dp.roundToPx()) }
        val running = state.animatable
        // A new size of its own starts a run, which holds the content at the size it was
        // laid out at until the run settles.
        if (running != null) {
            if (explicitWidth != null && explicitWidth != state.target.width && state.laidOutWidth > state.floorWidth.intValue) {
                state.floorWidth.intValue = state.laidOutWidth
            }
            if (explicitHeight != null && explicitHeight != state.target.height && state.laidOutHeight > state.floorHeight.intValue) {
                state.floorHeight.intValue = state.laidOutHeight
            }
        }
        val layoutWidth = explicitWidth?.let { maxOf(it, state.floorWidth.intValue).coerceAtMost(constraints.maxWidth) }
        val layoutHeight = explicitHeight?.let { maxOf(it, state.floorHeight.intValue).coerceAtMost(constraints.maxHeight) }
        val childConstraints = Constraints.fitPrioritizingWidth(
            minWidth = layoutWidth ?: if (movesWidth) 0 else constraints.minWidth,
            maxWidth = layoutWidth ?: constraints.maxWidth,
            minHeight = layoutHeight ?: if (movesHeight) 0 else constraints.minHeight,
            maxHeight = layoutHeight ?: constraints.maxHeight,
        )
        val placeable = measurable.measure(childConstraints)
        state.laidOutWidth = placeable.width
        state.laidOutHeight = placeable.height
        // Where the bounds are heading. An axis that does not move heads nowhere and is
        // zero here, so a change on it starts no run.
        val target = IntSize(
            if (movesWidth) explicitWidth ?: constraints.constrainWidth(placeable.width) else 0,
            if (movesHeight) explicitHeight ?: constraints.constrainHeight(placeable.height) else 0,
        )
        state.still = IntSize(placeable.width, placeable.height)
        val animatable = running ?: androidx.compose.animation.core.Animatable(
            target,
            IntSize.VectorConverter,
        ).also {
            state.animatable = it
            state.target = target
        }
        if (target != state.target) {
            state.target = target
            val from = animatable.value
            scope.launch {
                val result = animatable.animateTo(target, spec)
                if (result.endReason == androidx.compose.animation.core.AnimationEndReason.Finished) {
                    state.floorWidth.intValue = 0
                    state.floorHeight.intValue = 0
                    finished?.invoke(
                        from,
                        IntSize(
                            if (movesWidth) target.width else state.still.width,
                            if (movesHeight) target.height else state.still.height,
                        ),
                    )
                }
            }
        }
        val shown = animatable.value
        val width = if (movesWidth) constraints.constrainWidth(shown.width) else constraints.constrainWidth(placeable.width)
        val height = if (movesHeight) constraints.constrainHeight(shown.height) else constraints.constrainHeight(placeable.height)
        layout(width, height) {
            // At the start, so a child stays where it was laid out while the bounds move.
            placeable.placeRelative(0, 0)
        }
    }
}

/**
 * Makes a surface the toolkit draws for itself pressable: a tab, a row of a menu or a list
 * of choices, a cell of a picker. It takes a click and Enter or Space, and its hover, press
 * and keyboard focus are drawn over it in [shape], the way a node the Host made clickable
 * draws them. With [selected] set it is one of a group of which one is chosen.
 *
 * Compose would otherwise draw its own stand-in for a press here, a black rectangle that
 * knows nothing of the surface's shape. Every press surface outside this file's two
 * functions is a mistake for that reason, and a test looks for them.
 */
internal fun Modifier.pressSurface(
    theme: ResolvedTheme,
    shape: Shape,
    enabled: Boolean = true,
    role: Role? = null,
    selected: Boolean? = null,
    ink: Color = theme.color(ColorRole.OnSurface),
    onClickLabel: String? = null,
    onClick: () -> Unit,
): Modifier = composed {
    val source = remember { MutableInteractionSource() }
    this.pressFeedback(source, enabled, theme, shape, ink, feedback = null)
        .takesPress(source, enabled, role, selected, onClickLabel, onClick)
        .hoverAndFocusRing(source, enabled, theme, shape)
}

/** A click, Enter or Space runs [onClick], and [source] reports them. Draws nothing. */
private fun Modifier.takesPress(
    source: MutableInteractionSource,
    enabled: Boolean,
    role: Role?,
    selected: Boolean?,
    onClickLabel: String?,
    onClick: () -> Unit,
): Modifier = if (selected != null) {
    selectable(
        selected = selected,
        interactionSource = source,
        indication = null,
        enabled = enabled,
        role = role,
        onClick = onClick,
    )
} else {
    clickable(
        interactionSource = source,
        indication = null,
        enabled = enabled,
        onClickLabel = onClickLabel,
        role = role,
        onClick = onClick,
    )
}

/**
 * The listener a node's size motion reports through: when a run reaches its target, the
 * size it settled at goes to the node's `OnMotionFinished` handler in dp.
 *
 * Called by Compose on the UI thread's frame clock, so the event is written on that same
 * call, with no queue in between. Made once for each handler and density, not on every
 * composition, so a node's chain does not change because its handler was asked again.
 */
internal fun motionFinishedListener(
    nodeId: Int,
    handlerId: Long,
    density: Density,
    dispatcher: EventDispatcher,
): (initialValue: IntSize, targetValue: IntSize) -> Unit = { _, target ->
    dispatcher.dispatch(
        HostEvent.MotionFinished(
            nodeId = nodeId,
            handlerId = handlerId,
            widthDp = target.width / density.density,
            heightDp = target.height / density.density,
        ),
    )
}

/**
 * A size rounded to the nearest whole dp, a half rounding up. The same rule the window's
 * own every-dp report uses, so a node and a window that are the same size say the same.
 */
private fun wholeDp(dp: Float): Int = floor(dp + 0.5f).toInt()

/**
 * What a node that asked for every whole dp change has measured and last sent.
 *
 * A layout pass can run more than once in a frame, and a drag runs one every frame. The
 * measurement is only written down where it happens; it is sent from the draw pass,
 * which runs once a frame, so several measurements in one frame are one event carrying
 * the last of them.
 */
internal class EveryDpReport {
    var widthDp = 0f
    var heightDp = 0f
    var measured = false
    private var sent = false
    private var lastWidth = 0
    private var lastHeight = 0
    private var lastClass: WindowSizeClass? = null
    private var lastHeightClass: WindowHeightClass? = null

    fun flush(nodeId: Int, dispatcher: EventDispatcher) {
        if (!measured) return
        measured = false
        val width = wholeDp(widthDp)
        val height = wholeDp(heightDp)
        val sizeClass = windowSizeClassOf(widthDp)
        val heightClass = windowHeightClassOf(heightDp)
        // A class can change without the rounded size changing (600 dp to 599.9 dp), so
        // the classes are compared as well.
        if (sent && width == lastWidth && height == lastHeight &&
            sizeClass == lastClass && heightClass == lastHeightClass
        ) {
            return
        }
        sent = true
        lastWidth = width
        lastHeight = height
        lastClass = sizeClass
        lastHeightClass = heightClass
        dispatcher.dispatch(
            HostEvent.WindowSizeChanged(
                nodeId = nodeId,
                handlerId = 0,
                widthDp = widthDp,
                heightDp = heightDp,
                sizeClass = sizeClass,
                heightClass = heightClass,
                safeAreaTop = 0f,
                safeAreaLeading = 0f,
                safeAreaTrailing = 0f,
                safeAreaBottom = 0f,
            ),
        )
    }
}

/**
 * Reports this node's size whenever it changes by a whole dp, as well as when a class
 * changes. The first measurement is always sent. The event carries the measured,
 * unrounded size, the one measured last in the frame.
 */
private fun Modifier.reportEveryDpTo(nodeId: Int, dispatcher: EventDispatcher): Modifier =
    composed {
        val density = LocalDensity.current
        val report = remember(nodeId) { EveryDpReport() }
        onSizeChanged { size ->
            report.widthDp = with(density) { size.width.toDp().value }
            report.heightDp = with(density) { size.height.toDp().value }
            report.measured = true
        }.drawWithContent {
            drawContent()
            report.flush(nodeId, dispatcher)
        }
    }

private const val HOVER_LAYER = 0.08f
private val FOCUS_RING_WIDTH = 2.dp

/**
 * Reports this node's width when the class it falls in changes.
 *
 * The same event the window's own size travels on, with this node's id instead of zero:
 * a node being narrow or wide means what it means for a window, and a second way of
 * saying it would be a second thing to keep in step.
 *
 * The class is remembered per node rather than the size, so a drag that widens a panel
 * without crossing a boundary reports nothing at all.
 */
private fun Modifier.reportSizeTo(nodeId: Int, dispatcher: EventDispatcher): Modifier =
    composed {
        val density = LocalDensity.current
        val reportedWidth = remember(nodeId) { arrayOfNulls<WindowSizeClass>(1) }
        val reportedHeight = remember(nodeId) { arrayOfNulls<WindowHeightClass>(1) }
        // After the layout pass and not inside it, as onSizeChanged would be. A Host that
        // answers by laying its page out asks this side to measure nodes before the call
        // returns, and Compose refuses to measure one while a measure pass is running.
        onGloballyPositioned { coordinates ->
            val size = coordinates.size
            val widthDp = with(density) { size.width.toDp().value }
            val heightDp = with(density) { size.height.toDp().value }
            val sizeClass = windowSizeClassOf(widthDp)
            val heightClass = windowHeightClassOf(heightDp)
            // Either axis changing is one event, because one record holds both. Sending
            // two would mean two boundary crossings for one resize.
            if (reportedWidth[0] != sizeClass || reportedHeight[0] != heightClass) {
                reportedWidth[0] = sizeClass
                reportedHeight[0] = heightClass
                dispatcher.dispatch(
                    HostEvent.WindowSizeChanged(
                        nodeId = nodeId,
                        handlerId = 0,
                        widthDp = widthDp,
                        heightDp = heightDp,
                        sizeClass = sizeClass,
                        heightClass = heightClass,
                        safeAreaTop = 0f,
                        safeAreaLeading = 0f,
                        safeAreaTrailing = 0f,
                        safeAreaBottom = 0f,
                    ),
                )
            }
        }
    }

/** The repeats an alpha mask can name, as CSS `mask-repeat`. */
private const val MASK_REPEAT_BOTH = 0
private const val MASK_REPEAT_X = 1
private const val MASK_REPEAT_Y = 2
private const val MASK_REPEAT_SPACE = 4
private const val MASK_REPEAT_ROUND = 5
private const val MASK_REPEAT_LAST = 5

/** The sizes an alpha mask can name, as CSS `mask-size`. */
private const val MASK_SIZE_COVER = 1
private const val MASK_SIZE_CONTAIN = 2
private const val MASK_SIZE_EXPLICIT = 3
private const val MASK_SIZE_LAST = 3

/**
 * Whether a `Mask` modifier's flags word is one this renderer can draw: the repeat in the
 * low byte, the size mode in the next, and the two bytes above them zero.
 */
internal fun maskFlagsAreKnown(flags: Int): Boolean =
    flags ushr 16 == 0 && (flags and 0xff) <= MASK_REPEAT_LAST && ((flags ushr 8) and 0xff) <= MASK_SIZE_LAST

/**
 * Masks the node and everything drawn inside it with [brush], as CSS `mask-image` does:
 * the content is drawn into a layer of its own, the mask is drawn into a second layer, and
 * the second is laid over the first so that only as much of the content stays as the mask
 * is opaque. Drawing only: what the node takes up and where it is pressed stay the same.
 */
private fun Modifier.alphaMask(brush: Brush, mask: ProtocolModifier.Mask): Modifier {
    val group = Paint()
    val keep = Paint().apply { blendMode = androidx.compose.ui.graphics.BlendMode.DstIn }
    return drawWithContent {
        if (size.width <= 0f || size.height <= 0f) {
            drawContent()
            return@drawWithContent
        }
        val bounds = Rect(androidx.compose.ui.geometry.Offset.Zero, size)
        val repeat = mask.flags and 0xff
        val sizeMode = (mask.flags ushr 8) and 0xff
        // The whole box, not the tiles: the layer is laid over the content as one picture,
        // so where no tile reaches the mask is clear and so is the content.
        drawContext.canvas.saveLayer(bounds, group)
        drawContent()
        drawContext.canvas.saveLayer(bounds, keep)
        if (brush is dev.darkpyonix.composerust.ui.node.ImageBrush) {
            drawImageMask(brush.bitmap, brush.tileSize, repeat, sizeMode, mask)
        } else {
            drawBrushMask(brush, repeat, sizeMode, mask)
        }
        drawContext.canvas.restore()
        drawContext.canvas.restore()
    }
}

/**
 * Where the copies of a mask tile start along one side of the box, and how long each is,
 * in px. [origin] is where the mask was placed; a repeated mask is tiled out from there in
 * both directions until the box is covered.
 */
private fun maskTiles(
    boxLength: Float,
    tileLength: Float,
    origin: Float,
    repeated: Boolean,
    space: Boolean,
    round: Boolean,
): Pair<Float, List<Float>> {
    if (tileLength <= 0f || tileLength.isNaN()) return tileLength to emptyList()
    if (round) {
        // As many copies as fit to the nearest whole one, stretched to fill the box.
        val count = max(1, kotlin.math.round(boxLength / tileLength).toInt())
        val stretched = boxLength / count
        return stretched to List(count) { it * stretched }
    }
    if (space) {
        // As many whole copies as fit, the first and last at the edges and the room left
        // spread between them. One that does not fit twice is placed once.
        val count = floor(boxLength / tileLength).toInt()
        if (count <= 1) return tileLength to listOf(origin)
        val gap = (boxLength - count * tileLength) / (count - 1)
        return tileLength to List(count) { it * (tileLength + gap) }
    }
    if (!repeated) return tileLength to listOf(origin)
    val tiles = ArrayList<Float>()
    var at = origin - kotlin.math.ceil(origin / tileLength) * tileLength
    while (at < boxLength) {
        tiles += at
        at += tileLength
    }
    return tileLength to tiles
}

/** Tiles a picture mask over the box, at the size and repeat CSS would give it. */
private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawImageMask(
    bitmap: androidx.compose.ui.graphics.ImageBitmap,
    own: androidx.compose.ui.unit.IntSize,
    repeat: Int,
    sizeMode: Int,
    mask: ProtocolModifier.Mask,
) {
    val imageWidth = own.width.toFloat()
    val imageHeight = own.height.toFloat()
    if (imageWidth <= 0f || imageHeight <= 0f) return
    val (width, height) = when (sizeMode) {
        MASK_SIZE_COVER -> {
            val scale = max(size.width / imageWidth, size.height / imageHeight)
            imageWidth * scale to imageHeight * scale
        }
        MASK_SIZE_CONTAIN -> {
            val scale = kotlin.math.min(size.width / imageWidth, size.height / imageHeight)
            imageWidth * scale to imageHeight * scale
        }
        MASK_SIZE_EXPLICIT -> {
            // A side given below zero follows the other in the picture's proportions, and
            // with neither given the picture keeps its own size.
            val hasWidth = mask.sizeWidth >= 0f
            val hasHeight = mask.sizeHeight >= 0f
            when {
                hasWidth && hasHeight -> mask.sizeWidth.dp.toPx() to mask.sizeHeight.dp.toPx()
                hasWidth -> mask.sizeWidth.dp.toPx().let { it to it * imageHeight / imageWidth }
                hasHeight -> mask.sizeHeight.dp.toPx().let { it * imageWidth / imageHeight to it }
                else -> imageWidth to imageHeight
            }
        }
        else -> imageWidth to imageHeight
    }
    val (tileWidth, xs) = maskTiles(
        size.width, width, mask.posX.dp.toPx(),
        repeated = repeat == MASK_REPEAT_BOTH || repeat == MASK_REPEAT_X,
        space = repeat == MASK_REPEAT_SPACE,
        round = repeat == MASK_REPEAT_ROUND,
    )
    val (tileHeight, ys) = maskTiles(
        size.height, height, mask.posY.dp.toPx(),
        repeated = repeat == MASK_REPEAT_BOTH || repeat == MASK_REPEAT_Y,
        space = repeat == MASK_REPEAT_SPACE,
        round = repeat == MASK_REPEAT_ROUND,
    )
    if (tileWidth <= 0f || tileHeight <= 0f) return
    val tile = IntSize(max(1, kotlin.math.round(tileWidth).toInt()), max(1, kotlin.math.round(tileHeight).toInt()))
    for (y in ys) {
        for (x in xs) {
            drawImage(
                image = bitmap,
                dstOffset = androidx.compose.ui.unit.IntOffset(kotlin.math.round(x).toInt(), kotlin.math.round(y).toInt()),
                dstSize = tile,
            )
        }
    }
}

/**
 * Tiles a gradient mask over the box. A gradient has no size of its own, so it spans the
 * box unless the mask names a size, and is measured against each tile it fills.
 */
private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawBrushMask(
    brush: Brush,
    repeat: Int,
    sizeMode: Int,
    mask: ProtocolModifier.Mask,
) {
    val explicit = sizeMode == MASK_SIZE_EXPLICIT
    val width = if (explicit && mask.sizeWidth >= 0f) mask.sizeWidth.dp.toPx() else size.width
    val height = if (explicit && mask.sizeHeight >= 0f) mask.sizeHeight.dp.toPx() else size.height
    val (tileWidth, xs) = maskTiles(
        size.width, width, mask.posX.dp.toPx(),
        repeated = repeat == MASK_REPEAT_BOTH || repeat == MASK_REPEAT_X,
        space = repeat == MASK_REPEAT_SPACE,
        round = repeat == MASK_REPEAT_ROUND,
    )
    val (tileHeight, ys) = maskTiles(
        size.height, height, mask.posY.dp.toPx(),
        repeated = repeat == MASK_REPEAT_BOTH || repeat == MASK_REPEAT_Y,
        space = repeat == MASK_REPEAT_SPACE,
        round = repeat == MASK_REPEAT_ROUND,
    )
    if (tileWidth <= 0f || tileHeight <= 0f) return
    val tile = Size(tileWidth, tileHeight)
    for (y in ys) {
        for (x in xs) {
            translate(x, y) { drawRect(brush = brush, size = tile) }
        }
    }
}

/**
 * Device pixels for a width of [dp]: rounded up, never down. Float arithmetic leaves a whole
 * width a hair over (100 dp at a density of 1.1 is 110.00001), which is not rounded up.
 */
internal fun androidx.compose.ui.unit.Density.widthPxRoundedUp(dp: Float): Int = ceil(dp * density - WIDTH_ROUNDING_SLACK).toInt()

/** How far over a whole pixel a width may come out of float arithmetic and still be that pixel. */
private const val WIDTH_ROUNDING_SLACK = 1e-3f

/** A fixed width, like `Modifier.width`, whose device pixels are rounded up instead of to the nearest. */
internal fun Modifier.widthRoundedUp(width: Dp): Modifier = this.layout { measurable, constraints ->
    val px = constraints.constrainWidth(widthPxRoundedUp(width.value))
    val placeable = measurable.measure(
        Constraints.fitPrioritizingWidth(px, px, constraints.minHeight, constraints.maxHeight),
    )
    layout(placeable.width, placeable.height) { placeable.placeRelative(0, 0) }
}

/**
 * A side up to this long always fits a layout constraint beside another one as long, at any
 * density a window is drawn at: 32,000 pixels at a density of 16.
 */
private val ORDINARY_SIDE = 2_000.dp

/** The most pixels Compose lays a node out at, in either direction. */
private const val LONGEST_SIDE = (1 shl 24) - 1

/**
 * A size the Host gave: [width] and [height] as `Modifier.size` takes them, or as
 * `Modifier.requiredSize` does where [required]. A side left out is not set.
 */
private fun Modifier.sizedByHost(
    width: Dp = Dp.Unspecified,
    height: Dp = Dp.Unspecified,
    required: Boolean = false,
): Modifier = when {
    isLong(width) || isLong(height) -> longSize(width, width, height, height, required)
    required -> requiredSize(width, height)
    else -> size(width, height)
}

/** The bounds the Host gave a size, as `Modifier.sizeIn` takes them. */
private fun Modifier.sizedByHostIn(minWidth: Dp, minHeight: Dp, maxWidth: Dp, maxHeight: Dp): Modifier =
    if (isLong(minWidth) || isLong(maxWidth) || isLong(minHeight) || isLong(maxHeight)) {
        longSize(minWidth, maxWidth, minHeight, maxHeight, required = false)
    } else {
        sizeIn(minWidth, minHeight, maxWidth, maxHeight)
    }

private fun isLong(side: Dp): Boolean = side.isSpecified && side > ORDINARY_SIDE

/**
 * A size that may be more than a layout constraint can say, which Compose's own size
 * modifiers throw at: a long document is 400,000 pixels tall, and a constraint holds 262,142.
 * The content is measured at as much of the size as can be said, and the node takes all of
 * it, so what follows stands below its end.
 */
private fun Modifier.longSize(minWidth: Dp, maxWidth: Dp, minHeight: Dp, maxHeight: Dp, required: Boolean): Modifier =
    layout { measurable, constraints ->
        fun least(side: Dp) = if (side.isSpecified && side != Dp.Infinity) side.roundToPx().coerceIn(0, LONGEST_SIDE) else 0
        fun most(side: Dp, least: Int) = if (side.isSpecified && side != Dp.Infinity) {
            side.roundToPx().coerceIn(least, LONGEST_SIDE)
        } else {
            Constraints.Infinity
        }
        var leastWidth = least(minWidth)
        var mostWidth = most(maxWidth, leastWidth)
        var leastHeight = least(minHeight)
        var mostHeight = most(maxHeight, leastHeight)
        if (!required) {
            leastWidth = leastWidth.coerceIn(constraints.minWidth, constraints.maxWidth)
            mostWidth = mostWidth.coerceIn(constraints.minWidth, constraints.maxWidth)
            leastHeight = leastHeight.coerceIn(constraints.minHeight, constraints.maxHeight)
            mostHeight = mostHeight.coerceIn(constraints.minHeight, constraints.maxHeight)
        }
        val placeable = measurable.measure(
            Constraints.fitPrioritizingWidth(leastWidth, mostWidth, leastHeight, mostHeight),
        )
        layout(maxOf(leastWidth, placeable.width), maxOf(leastHeight, placeable.height)) {
            placeable.placeRelative(0, 0)
        }
    }
