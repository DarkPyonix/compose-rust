package dev.darkpyonix.composerust.design

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.selection.triStateToggleable
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.darkpyonix.composerust.ui.HitArea
import dev.darkpyonix.composerust.ui.minimumHitArea

/**
 * Who draws the six selection controls.
 *
 * [ComponentRules.controls] answers the measurements and the colours. This answers who
 * puts them on screen, which is a separate question because one of the systems has a
 * library that already draws its own controls and the others do not.
 *
 * The default is [DrawnControlWidgets], which draws from `controls()`. A new design system
 * implements `controls()` and inherits that drawing, so it stays one implementation and
 * never mentions this interface. Material 3 is the one system that overrides it, in
 * [Material3ControlWidgets], because `androidx.compose.material3` draws Material's
 * controls better than a copy of them would.
 *
 * Every widget here is controlled: it draws the state it was handed and reports the state
 * the user asked for. Nothing decides on its own what it shows. That is what lets the Host
 * stay the one holding the value while the transitions, the drag and the press feedback
 * never cross the boundary.
 */
interface ControlWidgets {

    /**
     * A Checkbox, a RadioButton or a Switch.
     *
     * [onChange] carries the state the user asked for, and is null when the Host attached
     * no handler, which is how a read-only control is expressed.
     *
     * [indeterminate] is a Checkbox's third state, mixed, and wins over [checked]: the box
     * is filled as a checked one is, with a dash instead of the check, assistive technology
     * hears it as mixed, and a press asks for checked. The other two roles ignore it.
     */
    @Composable
    fun Toggle(
        role: ToggleRole,
        checked: Boolean,
        enabled: Boolean,
        onChange: ((Boolean) -> Unit)?,
        modifier: Modifier,
        theme: ResolvedTheme,
        look: ControlLook = ControlLook.None,
        indeterminate: Boolean = false,
    )

    /**
     * A Slider between the two ends of [range].
     *
     * [steps] counts the stops between those ends, so three stops make five positions in
     * all, and zero is a continuous slider.
     *
     * [onChange] is not optional the way a toggle's is. A slider that has been dragged has
     * moved whether or not the Host asked to hear about it, and the caller is what decides
     * whether that movement leaves the Renderer.
     *
     * [named] colours the part that has been filled in and the thumb with it, where the
     * application said what those should look like. It is null in the ordinary case and
     * the design system answers instead, which is what an adaptive application wants.
     *
     * [look] holds the colours the application named for the two parts of the track and
     * the thumb, each of which wins over [named] and over the design system where it is set.
     */
    @Composable
    fun Slider(
        value: Float,
        range: ClosedFloatingPointRange<Float>,
        steps: Int,
        enabled: Boolean,
        named: Color?,
        onChange: (Float) -> Unit,
        modifier: Modifier,
        theme: ResolvedTheme,
        look: ControlLook = ControlLook.None,
    )

    /**
     * Progress, as a bar or as a ring.
     *
     * [value] is between 0 and 1 and means nothing when [determinate] is false.
     */
    @Composable
    fun ProgressIndicator(
        determinate: Boolean,
        value: Float,
        circular: Boolean,
        modifier: Modifier,
        theme: ResolvedTheme,
        /**
         * How wide the ring was asked to be, when the node named a size. A small ring is
         * drawn with a stroke in proportion to it, so a 14 dp spinner is not a 14 dp disc
         * with a 4 dp line.
         */
        diameter: Dp? = null,
        color: Color? = null,
        trackColor: Color? = null,
    )

    /** A rule, along whichever axis [vertical] names. */
    @Composable
    fun Divider(vertical: Boolean, modifier: Modifier, theme: ResolvedTheme)
}

/**
 * The controls drawn from [ComponentRules.controls], which is every design system that does
 * not bring its own.
 *
 * Nothing here decides a size, a colour or a shape. All of that comes from the style, which
 * is why the same code is a round Cupertino checkbox and a stroked Fluent one.
 */
internal object DrawnControlWidgets : ControlWidgets {

    @Composable
    override fun Toggle(
        role: ToggleRole,
        checked: Boolean,
        enabled: Boolean,
        onChange: ((Boolean) -> Unit)?,
        modifier: Modifier,
        theme: ResolvedTheme,
        look: ControlLook,
        indeterminate: Boolean,
    ) {
        val style = theme.rules.controls(theme).toggle(role)
        val motion = theme.rules.motion
        // Only a Checkbox has a third state. A mixed box shows its mark the way a checked one
        // does, so from here on it counts as on for the mark and the transition. It is
        // filled as well, unless the application asked for an unfilled mixed box: then only
        // its border and its bar take the colour a checked box is filled with.
        val mixed = indeterminate && role == ToggleRole.Checkbox
        val marked = checked || mixed
        val hollowMix = mixed && look.mixedFill == false
        val filled = marked && !hollowMix
        val spec = tween<Float>(
            durationMillis = if (marked) motion.pressMillis else motion.releaseMillis,
            easing = motion.easing,
        )
        // The transition between the two states belongs to the Renderer, so a toggle
        // animates without a frame of it crossing the boundary.
        val progress by animateFloatAsState(if (marked) 1f else 0f, spec)
        // A radio button's ring colour fills it only where the design system fills a
        // selected one: there the fill is what reads as the ring. Elsewhere the ring is the
        // outline and the inside stays the design system's.
        val radioFills = style.containerChecked != style.container
        val container by animateColorAsState(
            targetValue = when {
                role == ToggleRole.Switch && look.track != null -> look.track
                role == ToggleRole.RadioButton && checked ->
                    if (radioFills) look.container ?: style.containerChecked else style.containerChecked
                filled -> look.container ?: style.containerChecked
                else -> style.container
            },
            animationSpec = tween(spec.durationMillis, easing = motion.easing),
        )
        val alpha = if (enabled) 1f else style.disabledAlpha

        // Each of the three announces itself as what it is, and announces whether it is
        // on. A screen reader has to be able to say "checkbox, checked" rather than read a
        // box with no state, and a radio button is a selection among several rather than a
        // setting being turned on, which is why it uses the other modifier.
        val interactionSource = remember { MutableInteractionSource() }
        val clickable = when {
            onChange == null -> modifier.semantics {
                this.role = role.semanticsRole
                // A control with no handler still says what it is and what it shows. It
                // simply cannot be operated.
                if (role == ToggleRole.RadioButton) {
                    selected = checked
                } else {
                    toggleableState = if (mixed) ToggleableState.Indeterminate else ToggleableState(checked)
                }
            }

            role == ToggleRole.RadioButton -> modifier.selectable(
                selected = checked,
                interactionSource = interactionSource,
                // The design system owns the feedback, and a ripple is only one system's
                // answer to what a press looks like.
                indication = null,
                enabled = enabled,
                role = Role.RadioButton,
            ) {
                onChange(!checked)
            }

            // A mixed box is announced as mixed, and a press on it asks for all of it to be
            // checked, as a mixed box does on macOS and in HTML.
            mixed -> modifier.triStateToggleable(
                state = ToggleableState.Indeterminate,
                interactionSource = interactionSource,
                indication = null,
                enabled = enabled,
                role = role.semanticsRole,
            ) {
                onChange(true)
            }

            else -> modifier.toggleable(
                value = checked,
                interactionSource = interactionSource,
                indication = null,
                enabled = enabled,
                role = role.semanticsRole,
                onValueChange = onChange,
            )
        }

        // The node's modifier is the hit area, which the application may make larger than
        // the control. The control is drawn at its own size in the middle of it, so a larger
        // target never stretches the box, the ring or the track.
        Box(clickable, contentAlignment = Alignment.Center) {
            when (role) {
                ToggleRole.Checkbox -> {
                    val shape = look.shape ?: style.shape
                    // A box the application filled has no outline of its own to show, unless the
                    // application named one: that one is drawn in every state, and is drawn even
                    // where the design system draws no line at all.
                    // A width the application named is drawn in every state. Otherwise a box the
                    // application filled has no outline of its own to show, unless the
                    // application named a colour: that one is drawn in every state, and is drawn
                    // even where the design system draws no line at all. An unfilled mixed box
                    // always shows its border, since the border is what marks it.
                    val outline = when {
                        look.outlineWidth != null -> look.outlineWidth
                        look.outline != null || hollowMix ->
                            if (style.borderWidth.value > 0f) style.borderWidth else NAMED_OUTLINE_WIDTH
                        filled && look.container != null -> 0.dp
                        else -> style.borderWidth
                    }
                    val ink = look.container ?: style.containerChecked
                    val outlineColour = if (hollowMix) ink else look.outline ?: style.border
                    val mark = (if (hollowMix) ink else look.check ?: style.mark).copy(alpha = alpha)
                    val bar = look.mixedBar
                    Box(
                        Modifier
                            .size(look.width ?: style.size)
                            .clip(shape)
                            .background(container.copy(alpha = container.alpha * alpha), shape)
                            .controlBorder(outline, outlineColour.copy(alpha = outlineColour.alpha * alpha), shape)
                            .drawBehind {
                                when {
                                    !mixed -> drawTick(mark, progress)
                                    bar != null -> drawMixedBar(mark, progress, bar, outline.toPx())
                                    else -> drawDash(mark, progress)
                                }
                            },
                    )
                }

                ToggleRole.RadioButton -> {
                    // A diameter the application named scales the dot with it, in the design
                    // system's own proportion.
                    val side = look.width ?: style.size
                    val dot = style.thumbSize * (side / style.size)
                    Box(
                        Modifier
                            .size(side)
                            .clip(style.shape)
                            .background(container.copy(alpha = container.alpha * alpha), style.shape)
                            .controlBorder(style.borderWidth, (look.container ?: style.border).copy(alpha = alpha), style.shape)
                            .drawBehind {
                                val radius = dot.toPx() / 2f * progress
                                if (radius > 0f) {
                                    drawCircle((look.check ?: style.mark).copy(alpha = alpha), radius = radius)
                                }
                            },
                    )
                }

                ToggleRole.Switch -> {
                    val shape = look.shape ?: style.shape
                    // A border the application named wins in both states. Without one, a track
                    // the application coloured has no outline of its own to show, and otherwise
                    // the design system's outline is drawn.
                    val outline = look.trackBorderWidth ?: if (look.track != null) 0.dp else style.borderWidth
                    val outlineColour = look.trackBorder ?: style.border
                    // No system draws a shadow under the thumb today, so a switch that did not
                    // ask for one has none.
                    val elevation = look.thumbElevation ?: 0.dp
                    Box(
                        Modifier
                            .size(
                                width = look.width ?: style.trackWidth,
                                height = look.height ?: style.trackHeight,
                            )
                            .clip(shape)
                            .background(container.copy(alpha = container.alpha * alpha), shape)
                            .controlBorder(outline, outlineColour.copy(alpha = outlineColour.alpha * alpha), shape)
                            .drawBehind {
                                // A track of the application's own height has a thumb that
                                // scales with it, the same 4 to 5 proportion as a 16 dp thumb on
                                // a 20 dp track.
                                val diameter = if (look.height != null) {
                                    size.height * SWITCH_THUMB_RATIO
                                } else {
                                    style.thumbSize.toPx()
                                }
                                val margin = (size.height - diameter) / 2f
                                val travel = size.width - diameter - margin * 2f
                                val thumb = look.thumb ?: if (checked) style.mark else style.markUnchecked
                                val center = Offset(
                                    x = margin + diameter / 2f + travel * progress,
                                    y = size.height / 2f,
                                )
                                drawThumbShadow(center, diameter / 2f, elevation.toPx(), alpha)
                                drawCircle(
                                    color = thumb.copy(alpha = alpha),
                                    radius = diameter / 2f,
                                    center = center,
                                )
                            },
                    )
                }
            }
        }
    }

    @Composable
    override fun Slider(
        value: Float,
        range: ClosedFloatingPointRange<Float>,
        steps: Int,
        enabled: Boolean,
        named: Color?,
        onChange: (Float) -> Unit,
        modifier: Modifier,
        theme: ResolvedTheme,
        look: ControlLook,
    ) {
        val style = theme.rules.controls(theme).slider
        val active = look.activeTrack ?: named ?: style.activeTrack
        val knob = look.thumb ?: named ?: style.thumb
        val rest = look.track ?: style.track
        val min = range.start
        val max = range.endInclusive
        val span = (max - min).takeIf { it > 0f }
        val fraction = if (span == null) 0f else ((value - min) / span).coerceIn(0f, 1f)
        // The design system's thumb sets where the track ends and how tall the slider is. A
        // thumb the application sized is drawn at that size over the same track, so the
        // slider is laid out exactly as before and only the circle changes.
        val thumbPx = style.thumbSize
        val drawnThumb = look.thumbSize ?: thumbPx

        // Presses are taken over at least SLIDER_MIN_HIT_SIZE of height, whatever the thumb
        // and the track measure, without the slider taking more room in its column.
        val area = remember { HitArea() }
        val inputs = if (!enabled) {
            Modifier
        } else {
            Modifier
                .pointerInput(min, max, area) {
                    detectTapGestures { offset ->
                        val at = area.inDrawnBox(offset)
                        onChange(valueAt(at.x, area.width.toFloat(), thumbPx.toPx(), min, max))
                    }
                }
                .pointerInput(min, max, area) {
                    detectHorizontalDragGestures { change, _ ->
                        val at = area.inDrawnBox(change.position)
                        onChange(valueAt(at.x, area.width.toFloat(), thumbPx.toPx(), min, max))
                    }
                }
        }
        val interactive = modifier.minimumHitArea(SLIDER_MIN_HIT_SIZE, area, inputs)

        // What a screen reader is told. The control is drawn rather than assembled from
        // parts, so nothing underneath says it is a slider: without this it is an unnamed
        // rectangle, and a name given from outside has no slider to belong to.
        val described = interactive.semantics {
            // An empty or inverted range is told as a single point rather than refused.
            val top = maxOf(min, max)
            progressBarRangeInfo = ProgressBarRangeInfo(value.coerceIn(min, top), min..top, steps.coerceAtLeast(0))
            if (enabled) {
                setProgress { target ->
                    onChange(target)
                    true
                }
            } else {
                disabled()
            }
        }

        Box(
            described
                .defaultMinSize(minWidth = SLIDER_MIN_WIDTH)
                .fillMaxWidth()
                .height(maxOf(thumbPx, style.trackHeight))
                .drawBehind {
                    val thumb = thumbPx.toPx()
                    val trackTop = (size.height - style.trackHeight.toPx()) / 2f
                    val trackHeight = style.trackHeight.toPx()
                    val left = thumb / 2f
                    val usable = size.width - thumb
                    val radius = CornerRadius(trackHeight / 2f, trackHeight / 2f)
                    drawRoundRect(
                        color = rest,
                        topLeft = Offset(left, trackTop),
                        size = Size(usable, trackHeight),
                        cornerRadius = radius,
                    )
                    drawRoundRect(
                        color = active,
                        topLeft = Offset(left, trackTop),
                        size = Size(usable * fraction, trackHeight),
                        cornerRadius = radius,
                    )
                    // The stops, in the systems that mark them. A slider with no steps is
                    // continuous and has nothing to mark.
                    val tick = style.tick
                    if (tick != null && steps > 0) {
                        for (index in 1..steps) {
                            val at = left + usable * (index.toFloat() / (steps + 1))
                            drawCircle(
                                tick,
                                radius = trackHeight / 4f,
                                center = Offset(at, trackTop + trackHeight / 2f),
                            )
                        }
                    }
                    val centre = Offset(left + usable * fraction, size.height / 2f)
                    val knobDiameter = drawnThumb.toPx()
                    drawCircle(knob, radius = knobDiameter / 2f, center = centre)
                    if (style.thumbBorderWidth.value > 0f) {
                        val border = style.thumbBorderWidth.toPx()
                        drawCircle(
                            color = style.thumbBorder,
                            radius = (knobDiameter - border) / 2f,
                            center = centre,
                            style = Stroke(width = border),
                        )
                    }
                },
        )
    }

    @Composable
    override fun ProgressIndicator(
        determinate: Boolean,
        value: Float,
        circular: Boolean,
        modifier: Modifier,
        theme: ResolvedTheme,
        diameter: Dp?,
        color: Color?,
        trackColor: Color?,
    ) {
        val style = theme.rules.controls(theme).progress
        val indicator = color ?: style.indicator
        val track = trackColor ?: style.track
        val thickness = ringThickness(style.thickness, diameter)
        // An indeterminate indicator is the only one that animates, so it is the only one that
        // has a transition: one asks for every frame for as long as it is composed. The phase is
        // read where it is drawn, so a frame of it draws and composes nothing.
        val phase = if (determinate) {
            null
        } else {
            rememberInfiniteTransition(label = "progress").animateFloat(
                initialValue = 0f,
                targetValue = 1f,
                animationSpec = infiniteRepeatable(
                    animation = tween(style.periodMillis, easing = LinearEasing),
                    repeatMode = RepeatMode.Restart,
                ),
                label = "sweep",
            )
        }
        val cap = if (style.rounded) StrokeCap.Round else StrokeCap.Butt

        if (circular) {
            Box(
                modifier.size(style.diameter).drawBehind {
                    val stroke = Stroke(width = thickness.toPx(), cap = cap)
                    val inset = thickness.toPx() / 2f
                    val box = Size(size.width - inset * 2f, size.height - inset * 2f)
                    drawArc(
                        color = track,
                        startAngle = 0f,
                        sweepAngle = FULL_TURN,
                        useCenter = false,
                        topLeft = Offset(inset, inset),
                        size = box,
                        style = stroke,
                    )
                    drawArc(
                        color = indicator,
                        // A determinate ring starts at twelve o'clock; an indeterminate one
                        // chases its own tail from wherever the sweep has reached.
                        startAngle = if (phase == null) QUARTER_TURN_BACK else phase.value * FULL_TURN,
                        sweepAngle = if (phase == null) value * FULL_TURN else INDETERMINATE_ARC,
                        useCenter = false,
                        topLeft = Offset(inset, inset),
                        size = box,
                        style = stroke,
                    )
                },
            )
            return
        }

        Box(
            modifier
                .fillMaxWidth()
                .height(style.thickness)
                .drawBehind {
                    val radius = if (style.rounded) {
                        CornerRadius(size.height / 2f, size.height / 2f)
                    } else {
                        CornerRadius.Zero
                    }
                    drawRoundRect(color = track, cornerRadius = radius)
                    val width = if (phase == null) {
                        size.width * value
                    } else {
                        size.width * INDETERMINATE_BAR
                    }
                    val left = if (phase == null) {
                        0f
                    } else {
                        // The bar travels off one end and back on at the other.
                        (size.width + width) * phase.value - width
                    }
                    drawRoundRect(
                        color = indicator,
                        topLeft = Offset(left, 0f),
                        size = Size(width.coerceAtMost(size.width), size.height),
                        cornerRadius = radius,
                    )
                },
        )
    }

    @Composable
    override fun Divider(vertical: Boolean, modifier: Modifier, theme: ResolvedTheme) {
        val style = theme.rules.controls(theme).divider
        if (vertical) {
            Box(
                modifier
                    .padding(top = style.inset)
                    .width(style.thickness)
                    .fillMaxHeight()
                    .background(style.color),
            )
        } else {
            Box(
                modifier
                    .padding(start = style.inset)
                    .height(style.thickness)
                    .fillMaxWidth()
                    .background(style.color),
            )
        }
    }
}

/**
 * The line around a control, or nothing where the design system asked for nothing.
 *
 * `Modifier.border` reads a zero width as a hairline and draws a one pixel line anyway, in
 * whatever the colour's channels happen to be, so a system that said its switch has no
 * outline still got a dark ring around the track. Asking for no line has to mean no line.
 */
private fun Modifier.controlBorder(width: Dp, color: Color, shape: Shape): Modifier =
    if (width.value <= 0f) this else border(width, color, shape)

/**
 * The soft shadow under a switch's thumb, lifted [elevation] pixels: a disc that fades out
 * over [elevation] beyond the thumb's edge and sits half of it lower, the way a light from
 * above throws it. It is drawn before the thumb, so only the part outside the thumb shows,
 * and inside the track, which clips it.
 *
 * A radial gradient rather than a platform shadow, so the same pixels come out on every
 * target: the shadow layers each platform offers differ in how they blur.
 */
private fun DrawScope.drawThumbShadow(center: Offset, radius: Float, elevation: Float, alpha: Float) {
    if (elevation <= 0f || radius <= 0f) return
    val outer = radius + elevation
    val shadowCenter = Offset(center.x, center.y + elevation / 2f)
    val opaque = SWITCH_SHADOW_ALPHA * alpha
    drawCircle(
        brush = Brush.radialGradient(
            0f to Color.Black.copy(alpha = opaque),
            (radius / outer) to Color.Black.copy(alpha = opaque),
            1f to Color.Transparent,
            center = shadowCenter,
            radius = outer,
        ),
        radius = outer,
        center = shadowCenter,
    )
}

/** How dark the shadow under a switch's thumb is where it is deepest, before the control's own alpha. */
private const val SWITCH_SHADOW_ALPHA = 0.28f

/**
 * The checkmark, drawn as two strokes that sweep in together.
 *
 * `progress` is how much of the mark has appeared, so a half-finished transition draws a
 * partial tick rather than blinking a whole one into place.
 */
private fun DrawScope.drawTick(color: Color, progress: Float) {
    if (progress <= 0f) return
    val width = size.width
    val height = size.height
    val path = Path().apply {
        moveTo(width * 0.22f, height * 0.52f)
        lineTo(width * 0.42f, height * 0.72f)
        lineTo(width * 0.78f, height * 0.30f)
    }
    // Fading the stroke rather than measuring the path keeps this free of the path
    // measurement API, which differs between the platforms this renderer targets.
    drawPath(
        path = path,
        color = color.copy(alpha = color.alpha * progress.coerceIn(0f, 1f)),
        style = Stroke(width = width * 0.14f, cap = StrokeCap.Round),
    )
}

/**
 * The dash a mixed checkbox draws in place of the check: one stroke across the middle of
 * the box, as wide and as thick as the check's own strokes are, fading in as the check does.
 */
private fun DrawScope.drawDash(color: Color, progress: Float) {
    if (progress <= 0f) return
    val width = size.width
    val middle = size.height / 2f
    drawLine(
        color = color.copy(alpha = color.alpha * progress.coerceIn(0f, 1f)),
        start = Offset(width * DASH_START, middle),
        end = Offset(width * (1f - DASH_START), middle),
        strokeWidth = width * 0.14f,
        cap = StrokeCap.Round,
    )
}

/**
 * The bar of a mixed checkbox the application shaped: [bar]'s thickness tall, inset by its
 * inset from the inner edge of a border [border] pixels wide on the left and the right,
 * centred vertically, with its corner radius, which half the thickness bounds.
 */
private fun DrawScope.drawMixedBar(color: Color, progress: Float, bar: MixedBar, border: Float) {
    if (progress <= 0f) return
    val thickness = bar.thickness.toPx()
    val left = border + bar.inset.toPx()
    val length = size.width - left * 2f
    if (thickness <= 0f || length <= 0f) return
    val radius = bar.radius.toPx().coerceAtMost(thickness / 2f)
    drawRoundRect(
        color = color.copy(alpha = color.alpha * progress.coerceIn(0f, 1f)),
        topLeft = Offset(left, (size.height - thickness) / 2f),
        size = Size(length, thickness),
        cornerRadius = CornerRadius(radius, radius),
    )
}

/** Where a mixed checkbox's dash starts, as a share of the box's width; it ends as far from the other side. */
private const val DASH_START = 0.26f

/**
 * The width of a border the application named for a checkbox whose design system draws none,
 * the hairline a box of this size needs to read as a box at all.
 */
private val NAMED_OUTLINE_WIDTH = 1.5.dp

/** The value a press at [x] lands on, with the thumb's own width taken off both ends. */
private fun valueAt(x: Float, width: Float, thumb: Float, min: Float, max: Float): Float {
    val usable = (width - thumb).takeIf { it > 0f } ?: return min
    return min + (max - min) * ((x - thumb / 2f) / usable).coerceIn(0f, 1f)
}

/** A switch thumb's diameter as a share of the track's height, when the height is the application's. */
private const val SWITCH_THUMB_RATIO = 0.8f

/** Narrow enough to sit in a row, wide enough that the track is worth dragging. */
private val SLIDER_MIN_WIDTH = 120.dp

/** The least height a slider takes presses over, a comfortable target for a finger. */
private val SLIDER_MIN_HIT_SIZE = 44.dp

private const val FULL_TURN = 360f
private const val QUARTER_TURN_BACK = -90f

/** How much of the ring an indeterminate indicator fills while it turns. */
private const val INDETERMINATE_ARC = 90f

/** How much of the bar an indeterminate indicator fills while it travels. */
private const val INDETERMINATE_BAR = 0.3f

/** What a screen reader calls each of the three. */
private val ToggleRole.semanticsRole: Role
    get() = when (this) {
        ToggleRole.Checkbox -> Role.Checkbox
        ToggleRole.RadioButton -> Role.RadioButton
        ToggleRole.Switch -> Role.Switch
    }

/** The share of a ring's diameter its stroke takes when the ring is small. */
private const val RING_STROKE_SHARE = 0.15f

/**
 * The stroke of a ring: the design system's [thickness], or less when the ring is small
 * enough that the system's would swallow it.
 */
internal fun ringThickness(thickness: Dp, diameter: Dp?): Dp =
    if (diameter == null) thickness else minOf(thickness, diameter * RING_STROKE_SHARE)
