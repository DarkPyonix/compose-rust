package dev.darkpyonix.composerust.design

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.darkpyonix.composerust.protocol.Paint
import dev.darkpyonix.composerust.protocol.PropertyKind
import dev.darkpyonix.composerust.protocol.PropertyValue
import dev.darkpyonix.composerust.ui.node.Node
import dev.darkpyonix.composerust.ui.paintProp
import dev.darkpyonix.composerust.ui.resolvedShape
import dev.darkpyonix.composerust.ui.cornerCurve

/**
 * The colours and size the application asked a Switch, Slider, Checkbox or RadioButton to
 * draw with.
 *
 * Every slot is null until the node sent it, and a slot that is null keeps what the design
 * system draws. A look with nothing in it changes nothing, which is how a control that
 * sends none of these properties stays exactly as it was.
 */
class ControlLook(
    /** The track of a Switch, or the part of a Slider's track that is not filled. */
    val track: Color? = null,
    /** The travelling thumb of a Switch or a Slider. */
    val thumb: Color? = null,
    /** The filled part of a Slider's track. */
    val activeTrack: Color? = null,
    /** The box of a checked Checkbox, or a RadioButton's ring. */
    val container: Color? = null,
    /** The check mark, or a RadioButton's dot. */
    val check: Color? = null,
    /** A Switch's width, or a Checkbox's side or a RadioButton's diameter. */
    val width: Dp? = null,
    /** A Switch's height. */
    val height: Dp? = null,
    /** The corner shape the node asked for, or null where the design system's applies. */
    val shape: Shape? = null,
    /** A Slider thumb's diameter. The track and the area that takes presses keep theirs. */
    val thumbSize: Dp? = null,
    /** A Checkbox's border, in every state alike. */
    val outline: Color? = null,
    /**
     * How high a Switch lifts its thumb: the shadow under it. Zero is no shadow, and null is
     * the design system's, which is no shadow in every system today.
     */
    val thumbElevation: Dp? = null,
    /** The width of the line around a Switch's track, zero for none, or null for the design system's. */
    val trackBorderWidth: Dp? = null,
    /** The colour of that line. Set whenever [trackBorderWidth] is. */
    val trackBorder: Color? = null,
    /** The width of a Checkbox's border in every state, zero for none, or null for the design system's. */
    val outlineWidth: Dp? = null,
    /** Whether a mixed Checkbox is filled, or null for filled, which is the default. */
    val mixedFill: Boolean? = null,
    /** The bar a mixed Checkbox draws, or null for the design system's. */
    val mixedBar: MixedBar? = null,
) {
    /**
     * Whether a toggle has to be drawn from this look rather than by default.
     *
     * A Checkbox's corner shape counts as well as its colours and size: a library that draws
     * its own box has no shape to take, so a box the application rounded is drawn here too.
     */
    fun appliesTo(role: ToggleRole): Boolean = when (role) {
        ToggleRole.Switch -> track != null || thumb != null || width != null || height != null ||
            thumbElevation != null || trackBorderWidth != null
        ToggleRole.Checkbox -> container != null || check != null || width != null || outline != null || shape != null ||
            outlineWidth != null || mixedFill != null || mixedBar != null
        ToggleRole.RadioButton -> container != null || check != null || width != null
    }

    companion object {
        val None = ControlLook()
    }
}

/**
 * The look of [node], rebuilt only when something it reads has changed.
 *
 * A recomposition that changes none of the ten properties, the corner modifier or the theme
 * hands back the look it made last time, and a node that sends none of them gets the shared
 * [ControlLook.None], so the steady state allocates nothing. A property that is removed
 * makes its slot null, which differs from the value it held, so the look returns to the
 * defaults.
 */
@Composable
internal fun rememberControlLook(node: Node, theme: ResolvedTheme): ControlLook {
    val cache = remember { ControlLookCache() }
    return cache.read(node, theme)
}

private class ControlLookCache {
    private var primed = false
    private var theme: ResolvedTheme? = null
    private var track: PropertyValue? = null
    private var thumb: PropertyValue? = null
    private var activeTrack: PropertyValue? = null
    private var container: PropertyValue? = null
    private var check: PropertyValue? = null
    private var outline: PropertyValue? = null
    private var size: PropertyValue? = null
    private var thumbSize: PropertyValue? = null
    private var thumbElevation: PropertyValue? = null
    private var trackBorder: PropertyValue? = null
    private var outlineWidth: PropertyValue? = null
    private var mixedFill: PropertyValue? = null
    private var mixedBar: PropertyValue? = null
    private var corner: dev.darkpyonix.composerust.protocol.Modifier? = null
    private var named = false
    private var curve: Float? = null
    private var look: ControlLook = ControlLook.None

    fun read(node: Node, current: ResolvedTheme): ControlLook {
        val props = node.props
        val newTrack = props[PropertyKind.TrackColor]
        val newThumb = props[PropertyKind.ThumbColor]
        val newActive = props[PropertyKind.ActiveTrackColor]
        val newContainer = props[PropertyKind.ContainerColor]
        val newCheck = props[PropertyKind.CheckColor]
        val newOutline = props[PropertyKind.OutlineColor]
        val newSize = props[PropertyKind.ControlSize]
        val newThumbSize = props[PropertyKind.ThumbSize]
        val newElevation = props[PropertyKind.ThumbElevation]
        val newBorder = props[PropertyKind.TrackBorder]
        val newOutlineWidth = props[PropertyKind.OutlineWidth]
        val newMixedFill = props[PropertyKind.MixedFill]
        val newMixedBar = props[PropertyKind.MixedBar]
        var newNamed = false
        var newCorner: dev.darkpyonix.composerust.protocol.Modifier? = null
        val modifiers = node.modifiers
        val newCurve = modifiers.cornerCurve()
        for (index in modifiers.indices) {
            val value = modifiers[index]
            val isNamed = value is dev.darkpyonix.composerust.protocol.Modifier.Shape ||
                value is dev.darkpyonix.composerust.protocol.Modifier.ShapeRole
            if (isNamed) newNamed = true
            if (isNamed || value is dev.darkpyonix.composerust.protocol.Modifier.CornerEach) newCorner = value
        }
        if (primed && theme === current && track == newTrack && thumb == newThumb &&
            activeTrack == newActive && container == newContainer && check == newCheck &&
            outline == newOutline && size == newSize && thumbSize == newThumbSize &&
            thumbElevation == newElevation && trackBorder == newBorder &&
            outlineWidth == newOutlineWidth && mixedFill == newMixedFill && mixedBar == newMixedBar &&
            named == newNamed && corner == newCorner && curve == newCurve
        ) {
            return look
        }
        primed = true
        theme = current
        track = newTrack; thumb = newThumb; activeTrack = newActive
        container = newContainer; check = newCheck; outline = newOutline; size = newSize
        thumbSize = newThumbSize
        thumbElevation = newElevation; trackBorder = newBorder
        outlineWidth = newOutlineWidth; mixedFill = newMixedFill; mixedBar = newMixedBar
        named = newNamed; corner = newCorner; curve = newCurve
        val empty = newTrack == null && newThumb == null && newActive == null &&
            newContainer == null && newCheck == null && newOutline == null && newSize == null &&
            newThumbSize == null && newElevation == null && newBorder == null &&
            newOutlineWidth == null && newMixedFill == null && newMixedBar == null && !newNamed
        look = if (empty) ControlLook.None else node.controlLook(current)
        return look
    }
}

/** Reads the look a node asked for. Colours go through the theme like every other paint. */
internal fun Node.controlLook(theme: ResolvedTheme): ControlLook {
    fun colour(kind: PropertyKind): Color? = paintProp(kind)?.let { theme.color(it) }
    val size = bytes(PropertyKind.ControlSize)?.takeIf { it.size >= 8 }
    val width = size?.let { littleEndianFloat(it, 0) }?.takeIf { it > 0f }?.dp
    val height = size?.let { littleEndianFloat(it, 4) }?.takeIf { it > 0f }?.dp
    val border = trackBorderOf(bytes(PropertyKind.TrackBorder))
    val named = modifiers.any {
        it is dev.darkpyonix.composerust.protocol.Modifier.Shape ||
            it is dev.darkpyonix.composerust.protocol.Modifier.ShapeRole
    }
    return ControlLook(
        track = colour(PropertyKind.TrackColor),
        thumb = colour(PropertyKind.ThumbColor),
        activeTrack = colour(PropertyKind.ActiveTrackColor),
        container = colour(PropertyKind.ContainerColor),
        check = colour(PropertyKind.CheckColor),
        width = width,
        height = height,
        shape = if (named) modifiers.resolvedShape(theme) else null,
        thumbSize = number(PropertyKind.ThumbSize)?.takeIf { it > 0f }?.dp,
        outline = colour(PropertyKind.OutlineColor),
        // A height that is not a number, or is below zero, is read as not given.
        thumbElevation = number(PropertyKind.ThumbElevation)?.takeIf { it.isFinite() && it >= 0f }?.dp,
        trackBorderWidth = border?.first?.dp,
        trackBorder = border?.second?.let { theme.color(it) },
        // A width that is not a number, or is below zero, is read as not given.
        outlineWidth = number(PropertyKind.OutlineWidth)?.takeIf { it.isFinite() && it >= 0f }?.dp,
        mixedFill = (props[PropertyKind.MixedFill] as? PropertyValue.Bool)?.value,
        mixedBar = mixedBarOf(bytes(PropertyKind.MixedBar)),
    )
}

/**
 * The bar a mixed Checkbox draws: [thickness] tall, [inset] in from the inner edge of the
 * border on the left and the right, centred vertically, with corners of [radius].
 */
class MixedBar(val thickness: Dp, val inset: Dp, val radius: Dp) {
    override fun equals(other: Any?): Boolean =
        other is MixedBar && other.thickness == thickness && other.inset == inset && other.radius == radius

    override fun hashCode(): Int = (thickness.hashCode() * 31 + inset.hashCode()) * 31 + radius.hashCode()
}

/**
 * A mixed bar from the 12 bytes it travels as: the thickness, the inset and the radius, each
 * the bits of an f32 in dp, little-endian.
 *
 * Null for a value that is too short, or one with a number that is not finite or is below
 * zero, each of which is read as not given.
 */
internal fun mixedBarOf(bytes: ByteArray?): MixedBar? {
    if (bytes == null || bytes.size < 12) return null
    val values = FloatArray(3) { littleEndianFloat(bytes, it * 4) }
    if (values.any { !it.isFinite() || it < 0f }) return null
    return MixedBar(values[0].dp, values[1].dp, values[2].dp)
}

/**
 * The width in dp and the paint of a Switch's track border, from the 12 bytes it travels
 * as: the width's f32 bits, then the paint's u64 bits, both little-endian, which are the
 * `Border` modifier's two fields in its order.
 *
 * Null for a value that is too short, a width that is not a number or is below zero, or a
 * paint of no kind this side knows, each of which is read as not given.
 */
internal fun trackBorderOf(bytes: ByteArray?): Pair<Float, Paint>? {
    if (bytes == null || bytes.size < 12) return null
    val width = littleEndianFloat(bytes, 0).takeIf { it.isFinite() && it >= 0f } ?: return null
    var bits = 0L
    for (index in 11 downTo 4) bits = (bits shl 8) or (bytes[index].toLong() and 0xff)
    val value = bits.toInt()
    val paint = when ((bits ushr 32).toInt()) {
        1 -> dev.darkpyonix.composerust.protocol.ColorRole.entries.getOrNull(value - 1)?.let { Paint.Role(it) }
        2 -> Paint.Literal(value)
        else -> null
    } ?: return null
    return width to paint
}

private fun littleEndianFloat(bytes: ByteArray, at: Int): Float {
    var bits = 0
    for (index in 3 downTo 0) bits = (bits shl 8) or (bytes[at + index].toInt() and 0xff)
    return Float.fromBits(bits)
}
