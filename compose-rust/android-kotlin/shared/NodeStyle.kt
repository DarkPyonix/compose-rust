package dev.darkpyonix.composerust.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.ui.Alignment as ComposeAlignment
import androidx.compose.ui.text.style.TextAlign as ComposeTextAlign
import androidx.compose.ui.text.style.TextOverflow as ComposeOverflow
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import dev.darkpyonix.composerust.protocol.Alignment
import dev.darkpyonix.composerust.protocol.Arrangement as ProtocolArrangement
import dev.darkpyonix.composerust.protocol.ButtonVariant
import dev.darkpyonix.composerust.protocol.ButtonKind
import dev.darkpyonix.composerust.protocol.ColorRole
import dev.darkpyonix.composerust.protocol.HorizontalAlignment as ProtocolHorizontalAlignment
import dev.darkpyonix.composerust.protocol.Paint
import dev.darkpyonix.composerust.protocol.PropertyKind
import dev.darkpyonix.composerust.protocol.PropertyValue
import dev.darkpyonix.composerust.protocol.SheetPresentation
import dev.darkpyonix.composerust.protocol.SpaceRole
import dev.darkpyonix.composerust.protocol.TextAlign
import dev.darkpyonix.composerust.protocol.TextOverflow
import dev.darkpyonix.composerust.protocol.TypeRole
import dev.darkpyonix.composerust.protocol.VerticalAlignment as ProtocolVerticalAlignment
import dev.darkpyonix.composerust.design.ResolvedTheme
import dev.darkpyonix.composerust.ui.node.Node
import dev.darkpyonix.composerust.design.composeLetterSpacing
import dev.darkpyonix.composerust.design.composeLineHeight
import dev.darkpyonix.composerust.design.composeWeight
import dev.darkpyonix.composerust.design.fontSize

/**
 * Reads design properties off a node and turns them into Compose values.
 *
 * Every role arrives as its wire tag in an integer property, and tag 0 is reserved for
 * "not sent", so an absent role is simply a missing property rather than a guessed default.
 *
 * [values] is the type's own `entries`, one list for the life of the process. A role is read
 * each time something composes, so an array made for the read would be made each time too.
 */
internal fun <T : Enum<T>> Node.role(kind: PropertyKind, values: List<T>): T? {
    val tag = (props[kind] as? PropertyValue.Integer)?.value ?: return null
    val index = tag.toInt() - 1
    return values.getOrNull(index)
}

internal fun Node.floatProp(kind: PropertyKind): Float? =
    when (val value = props[kind]) {
        is PropertyValue.Float -> value.value.takeIf { it != 0f }
        is PropertyValue.Integer -> value.value.toFloat().takeIf { it != 0f }
        else -> null
    }

/**
 * The letter spacing the Host set, in sp, or null where it set none. Unlike the other
 * design floats, 0 is a value here: CSS `letter-spacing: 0` draws no extra spacing, where
 * an unset spacing takes the type role's. Unset travels as NaN, or as nothing.
 */
internal fun Node.letterSpacingProp(): Float? =
    when (val value = props[PropertyKind.LetterSpacing]) {
        is PropertyValue.Float -> value.value.takeUnless { it.isNaN() }
        is PropertyValue.Integer -> value.value.toFloat()
        else -> null
    }

/**
 * The line height the Host set, in sp, or null where it set none or NaN (normal).
 * CSS `line-height: normal` travels as NaN so the drawing side uses the font's own
 * metrics (TextUnit.Unspecified), matching the measure side.
 */
internal fun Node.lineHeightProp(): Float? =
    when (val value = props[PropertyKind.LineHeight]) {
        is PropertyValue.Float -> value.value.takeUnless { it.isNaN() || it == 0f }
        is PropertyValue.Integer -> value.value.toFloat().takeIf { it != 0f }
        else -> null
    }

/**
 * The line height the Host set as a multiple of the font size, like CSS's unitless
 * `line-height`, or null where it set none. NaN, zero, a negative value and an infinity
 * are no multiple. Where there is one it wins over [lineHeightProp], because the wire does
 * not say which of the two was set later.
 */
internal fun Node.lineHeightEmProp(): Float? =
    when (val value = props[PropertyKind.LineHeightEm]) {
        is PropertyValue.Float -> lineHeightEm(value.value)
        is PropertyValue.Integer -> lineHeightEm(value.value.toFloat())
        else -> null
    }

/** A line height multiple that is one: finite and above zero, measured or drawn. */
internal fun lineHeightEm(value: Float): Float? = value.takeIf { it.isFinite() && it > 0f }

internal fun Node.intProp(kind: PropertyKind): Long? =
    (props[kind] as? PropertyValue.Integer)?.value?.takeIf { it != 0L }

/** The `Color` property carries `Paint` bits, like every other colour slot. */
internal fun Node.paintProp(kind: PropertyKind): Paint? {
    val bits = intProp(kind) ?: return null
    val value = bits.toInt()
    return when ((bits ushr 32).toInt()) {
        1 -> ColorRole.entries.getOrNull(value - 1)?.let { Paint.Role(it) }
        2 -> Paint.Literal(value)
        else -> null
    }
}

/**
 * [paintProp] for a reader that is built with what kind of paint the node has and reads the
 * paint itself while drawing: it observes only whether the node has one and of which kind,
 * so a new colour of the same kind does not invalidate it.
 */
internal fun Node.paintPropByKind(kind: PropertyKind): Paint? {
    props.shape(kind)
    val bits = (props.peek(kind) as? PropertyValue.Integer)?.value?.takeIf { it != 0L } ?: return null
    val value = bits.toInt()
    return when ((bits ushr 32).toInt()) {
        1 -> ColorRole.entries.getOrNull(value - 1)?.let { Paint.Role(it) }
        2 -> Paint.Literal(value)
        else -> null
    }
}

/**
 * The colour the paint in [kind] names, or [androidx.compose.ui.graphics.Color.Unspecified]
 * where there is none. Made without a `Paint`, so drawing with it every frame allocates
 * nothing.
 */
internal fun Node.paintColor(kind: PropertyKind, theme: dev.darkpyonix.composerust.design.ResolvedTheme): androidx.compose.ui.graphics.Color {
    val bits = intProp(kind) ?: return androidx.compose.ui.graphics.Color.Unspecified
    val value = bits.toInt()
    return when ((bits ushr 32).toInt()) {
        1 -> ColorRole.entries.getOrNull(value - 1)?.let { theme.color(it) } ?: androidx.compose.ui.graphics.Color.Unspecified
        2 -> androidx.compose.ui.graphics.Color(value)
        else -> androidx.compose.ui.graphics.Color.Unspecified
    }
}

internal fun Node.typeRole(): TypeRole? = role(PropertyKind.TypeRole, TypeRole.entries)

internal fun Node.variant(): ButtonVariant =
    role(PropertyKind.Variant, ButtonVariant.entries) ?: ButtonVariant.Filled

internal fun Node.buttonKind(): ButtonKind =
    role(PropertyKind.ButtonKind, ButtonKind.entries) ?: ButtonKind.Standard

internal fun Node.sheetPresentation(): SheetPresentation = when (intProp(PropertyKind.Presentation)) {
    1L -> SheetPresentation.Centered
    else -> SheetPresentation.Edge
}

/**
 * The text style for a node: the design system's rung of the ladder, with each override
 * replacing exactly one axis.
 */
internal fun Node.textStyle(theme: ResolvedTheme, defaultRole: TypeRole = TypeRole.Body): TextStyle {
    val role = typeRole() ?: defaultRole
    val token = theme.type(role)
    val paint = paintProp(PropertyKind.Color)
    return TextStyle(
        color = if (paint != null) theme.color(paint) else theme.color(ColorRole.OnSurface),
        fontSize = floatProp(PropertyKind.FontSize)?.sp ?: token.fontSize,
        fontWeight = intProp(PropertyKind.FontWeight)
            ?.let { androidx.compose.ui.text.font.FontWeight(it.toInt()) }
            ?: token.composeWeight,
        lineHeight = lineHeightEmProp()?.em ?: lineHeightProp()?.sp ?: token.composeLineHeight,
        letterSpacing = letterSpacingProp()?.sp ?: token.composeLetterSpacing,
        fontFamily = theme.family(role),
        textAlign = when (role(PropertyKind.TextAlign, TextAlign.entries)) {
            TextAlign.Start -> ComposeTextAlign.Start
            TextAlign.Center -> ComposeTextAlign.Center
            TextAlign.End -> ComposeTextAlign.End
            TextAlign.Justify -> ComposeTextAlign.Justify
            TextAlign.Left -> ComposeTextAlign.Left
            TextAlign.Right -> ComposeTextAlign.Right
            null -> ComposeTextAlign.Unspecified
        },
    )
}

internal fun Node.maxLines(): Int = intProp(PropertyKind.MaxLines)?.toInt() ?: Int.MAX_VALUE

internal fun Node.overflow(default: ComposeOverflow = ComposeOverflow.Clip): ComposeOverflow =
    when (role(PropertyKind.Overflow, TextOverflow.entries)) {
        TextOverflow.Clip -> ComposeOverflow.Clip
        TextOverflow.Ellipsis -> ComposeOverflow.Ellipsis
        TextOverflow.Visible -> ComposeOverflow.Visible
        null -> default
    }

/** `spacing` is a literal dp, `space_role` goes through the table; the literal wins. */
internal fun Node.spacing(theme: ResolvedTheme): Dp {
    floatProp(PropertyKind.Spacing)?.let { return it.dp }
    val spaceRole = role(PropertyKind.SpaceRole, SpaceRole.entries) ?: return 0.dp
    return theme.space(spaceRole)
}

private fun Node.arrangementRole(): ProtocolArrangement? =
    role(PropertyKind.Arrangement, ProtocolArrangement.entries)

internal fun Node.verticalArrangement(theme: ResolvedTheme): Arrangement.Vertical {
    val space = spacing(theme)
    val arrangement = arrangementRole()
    if (space.value > 0f) {
        return Arrangement.spacedBy(
            space,
            when (arrangement) {
                ProtocolArrangement.Center -> ComposeAlignment.CenterVertically
                ProtocolArrangement.End -> ComposeAlignment.Bottom
                else -> ComposeAlignment.Top
            },
        )
    }
    return when (arrangement) {
        ProtocolArrangement.Center -> Arrangement.Center
        ProtocolArrangement.End -> Arrangement.Bottom
        ProtocolArrangement.SpaceBetween -> Arrangement.SpaceBetween
        ProtocolArrangement.SpaceAround -> Arrangement.SpaceAround
        ProtocolArrangement.SpaceEvenly -> Arrangement.SpaceEvenly
        ProtocolArrangement.Start, null -> Arrangement.Top
    }
}

internal fun Node.horizontalArrangement(theme: ResolvedTheme): Arrangement.Horizontal {
    val space = spacing(theme)
    val arrangement = arrangementRole()
    if (space.value > 0f) {
        return Arrangement.spacedBy(
            space,
            when (arrangement) {
                ProtocolArrangement.Center -> ComposeAlignment.CenterHorizontally
                ProtocolArrangement.End -> ComposeAlignment.End
                else -> ComposeAlignment.Start
            },
        )
    }
    return when (arrangement) {
        ProtocolArrangement.Center -> Arrangement.Center
        ProtocolArrangement.End -> Arrangement.End
        ProtocolArrangement.SpaceBetween -> Arrangement.SpaceBetween
        ProtocolArrangement.SpaceAround -> Arrangement.SpaceAround
        ProtocolArrangement.SpaceEvenly -> Arrangement.SpaceEvenly
        ProtocolArrangement.Start, null -> Arrangement.Start
    }
}

private fun Node.alignmentRole(): Alignment? =
    role(PropertyKind.Alignment, Alignment.entries)

/** A Column aligns its children on the horizontal axis. */
internal fun Node.horizontalAlignment(): ComposeAlignment.Horizontal =
    when (alignmentRole()) {
        Alignment.TopCenter, Alignment.Center, Alignment.BottomCenter ->
            ComposeAlignment.CenterHorizontally

        Alignment.TopEnd, Alignment.CenterEnd, Alignment.BottomEnd -> ComposeAlignment.End
        else -> ComposeAlignment.Start
    }

/** A Row aligns its children on the vertical axis. */
internal fun Node.verticalAlignment(): ComposeAlignment.Vertical =
    when (alignmentRole()) {
        Alignment.CenterStart, Alignment.Center, Alignment.CenterEnd ->
            ComposeAlignment.CenterVertically

        Alignment.BottomStart, Alignment.BottomCenter, Alignment.BottomEnd -> ComposeAlignment.Bottom
        else -> ComposeAlignment.Top
    }

/**
 * A FlowRow's gap between the children of one line, and where those children sit along the
 * line when they do not fill it. The gap is a literal dp and nothing else: a wrapping row
 * says exactly how far apart its items are, the way a CSS `gap` does.
 */
internal fun Node.flowHorizontalArrangement(): Arrangement.Horizontal {
    val space = (floatProp(PropertyKind.HorizontalSpacing) ?: 0f).dp
    val alignment = when (role(PropertyKind.HorizontalAlignment, ProtocolHorizontalAlignment.entries)) {
        ProtocolHorizontalAlignment.Center -> ComposeAlignment.CenterHorizontally
        ProtocolHorizontalAlignment.End -> ComposeAlignment.End
        ProtocolHorizontalAlignment.Start, null -> ComposeAlignment.Start
    }
    return Arrangement.spacedBy(space, alignment)
}

/** A FlowRow's gap between one line and the next, with the lines packed to the top. */
internal fun Node.flowVerticalArrangement(): Arrangement.Vertical =
    Arrangement.spacedBy((floatProp(PropertyKind.VerticalSpacing) ?: 0f).dp, ComposeAlignment.Top)

/** Where a child of a FlowRow sits inside the height of its line. */
internal fun Node.flowItemVerticalAlignment(): ComposeAlignment.Vertical =
    when (role(PropertyKind.VerticalAlignment, ProtocolVerticalAlignment.entries)) {
        ProtocolVerticalAlignment.Center -> ComposeAlignment.CenterVertically
        ProtocolVerticalAlignment.Bottom -> ComposeAlignment.Bottom
        ProtocolVerticalAlignment.Top, null -> ComposeAlignment.Top
    }

/** The most children one line of a FlowRow holds. Absent, zero or negative is no limit. */
internal fun Node.flowMaxItemsInEachRow(): Int {
    val limit = intProp(PropertyKind.MaxItemsInEachRow) ?: return Int.MAX_VALUE
    return if (limit <= 0L || limit > Int.MAX_VALUE) Int.MAX_VALUE else limit.toInt()
}

/** A Box takes the full nine point alignment. */
internal fun Node.boxAlignment(): ComposeAlignment = when (alignmentRole()) {
    Alignment.TopStart, null -> ComposeAlignment.TopStart
    Alignment.TopCenter -> ComposeAlignment.TopCenter
    Alignment.TopEnd -> ComposeAlignment.TopEnd
    Alignment.CenterStart -> ComposeAlignment.CenterStart
    Alignment.Center -> ComposeAlignment.Center
    Alignment.CenterEnd -> ComposeAlignment.CenterEnd
    Alignment.BottomStart -> ComposeAlignment.BottomStart
    Alignment.BottomCenter -> ComposeAlignment.BottomCenter
    Alignment.BottomEnd -> ComposeAlignment.BottomEnd
}
