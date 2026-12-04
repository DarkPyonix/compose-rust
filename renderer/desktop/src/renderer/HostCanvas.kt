package dev.darkpyonix.composerust.foundation

import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.DrawStyle
import androidx.compose.ui.graphics.drawscope.Fill
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Density
import dev.darkpyonix.composerust.design.ResolvedTheme
import dev.darkpyonix.composerust.design.composeLetterSpacing
import dev.darkpyonix.composerust.design.composeLineHeight
import dev.darkpyonix.composerust.design.composeWeight
import dev.darkpyonix.composerust.design.fontSize
import dev.darkpyonix.composerust.protocol.Alignment
import dev.darkpyonix.composerust.protocol.DrawCommand
import dev.darkpyonix.composerust.protocol.DrawCommands
import dev.darkpyonix.composerust.protocol.HostEvent
import dev.darkpyonix.composerust.protocol.Paint
import dev.darkpyonix.composerust.protocol.PathFillType
import dev.darkpyonix.composerust.protocol.PathVerb
import dev.darkpyonix.composerust.protocol.PropertyKind
import dev.darkpyonix.composerust.protocol.StrokeCap
import dev.darkpyonix.composerust.protocol.StrokeJoin
import dev.darkpyonix.composerust.runtime.EventDispatcher
import dev.darkpyonix.composerust.ui.node.Node
import dev.darkpyonix.composerust.ui.node.TableError
import java.nio.ByteBuffer
import java.nio.ByteOrder
import androidx.compose.ui.graphics.PathFillType as ComposeFillType
import androidx.compose.ui.graphics.StrokeCap as ComposeCap
import androidx.compose.ui.graphics.StrokeJoin as ComposeJoin

/**
 * Draws a Host-described command list.
 *
 * The list arrives as one property value, so a frame that did not change it produces no
 * mutation and nothing here recomposes. Everything a command needs is made once, when the
 * list is first seen ([prepareCanvas]): the brush, the stroke, the laid-out text, the path.
 * Drawing a prepared list again only issues draw calls, so a canvas redrawn every frame
 * (a chart under an animation, say) costs the heap nothing.
 *
 * Coordinates are dp from the top-left corner, or a share of the canvas's size when the Host
 * set a view box. Every colour goes through [Paint], which is why a canvas drawn in
 * `ColorRole.Primary` still follows the active design system.
 *
 * A command that cannot be drawn is skipped and the rest of the list is drawn. What was wrong
 * with it is reported once per list, as a `ProtocolError`, not once per frame.
 */
@Composable
internal fun HostCanvas(node: Node, modifier: Modifier, theme: ResolvedTheme, dispatcher: EventDispatcher) {
    val bytes = node.bytes(PropertyKind.Commands)
    val viewWidth = node.number(PropertyKind.Min) ?: 0f
    val viewHeight = node.number(PropertyKind.Max) ?: 0f
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val program = remember(bytes, theme, density, measurer) {
        bytes?.let { prepareCanvas(it, theme, measurer, density) }
    }
    if (program != null && program.problems.isNotEmpty()) {
        ReportCanvasProblems(node.id, bytes, program.problems, dispatcher)
    }
    if (program == null || program.isEmpty) {
        Canvas(modifier) {}
        return
    }
    Canvas(modifier) { program.draw(this, viewWidth, viewHeight) }
}

/** Sends each of a list's problems once, the first time that list is prepared. */
@Composable
private fun ReportCanvasProblems(
    nodeId: Int,
    bytes: ByteArray?,
    problems: List<String>,
    dispatcher: EventDispatcher,
) {
    val said = remember(bytes) { BooleanArray(1) }
    SideEffect {
        if (said[0]) return@SideEffect
        said[0] = true
        for (problem in problems) {
            dispatcher.dispatch(
                HostEvent.ProtocolError(
                    nodeId = nodeId,
                    handlerId = 0,
                    code = TableError.INVALID_DRAW_COMMAND,
                    message = "canvas on node $nodeId: $problem",
                ),
            )
        }
    }
}

/**
 * A command list made ready to draw. [draw] allocates nothing once the canvas's size has
 * stayed the same for a frame: every object a draw call takes was made in [prepareCanvas].
 */
internal class CanvasProgram internal constructor(
    private val ops: Array<CanvasOp>,
    /** What was wrong with the commands that were left out, one line each. */
    val problems: List<String>,
    private val density: Float,
) {
    val isEmpty: Boolean get() = ops.isEmpty()

    /**
     * Draws every command. A positive [viewWidth] and [viewHeight] is the Host's view box:
     * coordinates are then shares of it, stretched to the canvas's size, while stroke widths
     * and text stay in dp.
     */
    fun draw(scope: DrawScope, viewWidth: Float, viewHeight: Float) {
        val scaled = viewWidth > 0f && viewHeight > 0f
        val scaleX = if (scaled) scope.size.width / viewWidth else density
        val scaleY = if (scaled) scope.size.height / viewHeight else density
        for (op in ops) op.draw(scope, scaleX, scaleY)
    }
}

/** One prepared command. [scaleX] and [scaleY] turn a coordinate on the wire into pixels. */
internal sealed class CanvasOp(private val paint: Paint, private val theme: ResolvedTheme) {
    /**
     * The brush, made at preparation. A brush asset that was not registered yet is looked up
     * again on every frame until it is, and drawn in the colour its paint falls back to
     * meanwhile; that case alone allocates.
     */
    private val prepared: Brush? = theme.brush(paint)
    private val fallback: Brush = prepared ?: SolidColor(theme.color(paint))

    protected val brush: Brush get() = prepared ?: theme.brush(paint) ?: fallback

    abstract fun draw(scope: DrawScope, scaleX: Float, scaleY: Float)
}

/** A stroke width of zero fills; anything else strokes at that many dp. */
private fun fillOrStroke(strokeWidth: Float, density: Float): DrawStyle =
    if (strokeWidth <= 0f) Fill else Stroke(width = strokeWidth * density)

private class LineOp(
    paint: Paint,
    theme: ResolvedTheme,
    private val command: DrawCommand.Line,
    private val strokePx: Float,
) : CanvasOp(paint, theme) {
    override fun draw(scope: DrawScope, scaleX: Float, scaleY: Float) {
        scope.drawLine(
            brush = brush,
            start = Offset(command.x1 * scaleX, command.y1 * scaleY),
            end = Offset(command.x2 * scaleX, command.y2 * scaleY),
            strokeWidth = strokePx,
        )
    }
}

private class RectOp(
    paint: Paint,
    theme: ResolvedTheme,
    private val x: Float,
    private val y: Float,
    private val width: Float,
    private val height: Float,
    private val radius: Float,
    private val style: DrawStyle,
    private val rounded: Boolean,
    private val density: Float,
) : CanvasOp(paint, theme) {
    override fun draw(scope: DrawScope, scaleX: Float, scaleY: Float) {
        val topLeft = Offset(x * scaleX, y * scaleY)
        val size = Size(width * scaleX, height * scaleY)
        if (rounded) {
            val r = radius * roundScale(scaleX, scaleY, density)
            scope.drawRoundRect(brush = brush, topLeft = topLeft, size = size, cornerRadius = CornerRadius(r), style = style)
        } else {
            scope.drawRect(brush = brush, topLeft = topLeft, size = size, style = style)
        }
    }
}

/**
 * The scale a radius takes: the smaller of the two in a view box, so a circle stays round
 * inside a canvas that is not square, and the density otherwise.
 */
private fun roundScale(scaleX: Float, scaleY: Float, density: Float): Float =
    if (scaleX == density && scaleY == density) density else minOf(scaleX, scaleY)

private class CircleOp(
    paint: Paint,
    theme: ResolvedTheme,
    private val command: DrawCommand.Circle,
    private val style: DrawStyle,
    private val density: Float,
) : CanvasOp(paint, theme) {
    override fun draw(scope: DrawScope, scaleX: Float, scaleY: Float) {
        scope.drawCircle(
            brush = brush,
            radius = command.radius * roundScale(scaleX, scaleY, density),
            center = Offset(command.centerX * scaleX, command.centerY * scaleY),
            style = style,
        )
    }
}

private class ArcOp(
    paint: Paint,
    theme: ResolvedTheme,
    private val command: DrawCommand.Arc,
    private val style: DrawStyle,
    private val density: Float,
) : CanvasOp(paint, theme) {
    override fun draw(scope: DrawScope, scaleX: Float, scaleY: Float) {
        val radius = command.radius * roundScale(scaleX, scaleY, density)
        scope.drawArc(
            brush = brush,
            startAngle = command.startDegrees,
            sweepAngle = command.sweepDegrees,
            useCenter = command.strokeWidth <= 0f,
            topLeft = Offset(command.centerX * scaleX - radius, command.centerY * scaleY - radius),
            size = Size(radius * 2f, radius * 2f),
            style = style,
        )
    }
}

/**
 * A path, kept as its verbs and points so it can be laid out again at another scale. The
 * Compose [Path] is built the first time it is drawn and again only when the canvas's size,
 * and with it the scale, changes; a canvas that keeps its size reuses the one it has.
 */
private class PathOp(
    paint: Paint,
    theme: ResolvedTheme,
    private val verbs: ByteArray,
    private val points: FloatArray,
    private val fillType: ComposeFillType,
    private val style: DrawStyle,
) : CanvasOp(paint, theme) {
    private val path = Path()
    private var builtX = Float.NaN
    private var builtY = Float.NaN

    override fun draw(scope: DrawScope, scaleX: Float, scaleY: Float) {
        if (scaleX != builtX || scaleY != builtY) build(scaleX, scaleY)
        scope.drawPath(path = path, brush = brush, style = style)
    }

    private fun build(scaleX: Float, scaleY: Float) {
        path.reset()
        path.fillType = fillType
        var at = 0
        for (verb in verbs) {
            when (verb.toInt()) {
                VERB_MOVE_TO -> {
                    path.moveTo(points[at] * scaleX, points[at + 1] * scaleY)
                    at += 2
                }
                VERB_LINE_TO -> {
                    path.lineTo(points[at] * scaleX, points[at + 1] * scaleY)
                    at += 2
                }
                VERB_QUADRATIC_TO -> {
                    path.quadraticTo(
                        points[at] * scaleX, points[at + 1] * scaleY,
                        points[at + 2] * scaleX, points[at + 3] * scaleY,
                    )
                    at += 4
                }
                VERB_CUBIC_TO -> {
                    path.cubicTo(
                        points[at] * scaleX, points[at + 1] * scaleY,
                        points[at + 2] * scaleX, points[at + 3] * scaleY,
                        points[at + 4] * scaleX, points[at + 5] * scaleY,
                    )
                    at += 6
                }
                else -> path.close()
            }
        }
        builtX = scaleX
        builtY = scaleY
    }
}

/**
 * One line of text, laid out once. [alignX] and [alignY] say which point of its box sits on
 * the anchor, as a share of its width and height: 0 is the left or top edge, 1 the right
 * or bottom.
 */
private class TextOp(
    paint: Paint,
    theme: ResolvedTheme,
    private val layout: TextLayoutResult,
    private val x: Float,
    private val y: Float,
    private val alignX: Float,
    private val alignY: Float,
    private val color: Color,
    private val usesBrush: Boolean,
) : CanvasOp(paint, theme) {
    private val width = layout.size.width.toFloat()
    private val height = layout.size.height.toFloat()

    override fun draw(scope: DrawScope, scaleX: Float, scaleY: Float) {
        val topLeft = Offset(x * scaleX - width * alignX, y * scaleY - height * alignY)
        if (usesBrush) {
            scope.drawText(textLayoutResult = layout, brush = brush, topLeft = topLeft)
        } else {
            scope.drawText(textLayoutResult = layout, color = color, topLeft = topLeft)
        }
    }
}

private val VERB_MOVE_TO = PathVerb.MoveTo.ordinal + 1
private val VERB_LINE_TO = PathVerb.LineTo.ordinal + 1
private val VERB_QUADRATIC_TO = PathVerb.QuadraticTo.ordinal + 1
private val VERB_CUBIC_TO = PathVerb.CubicTo.ordinal + 1
private val VERB_CLOSE = PathVerb.Close.ordinal + 1

/** How many points a verb uses, or -1 for a byte that is not a verb. */
private fun pointsOf(verb: Int): Int = when (verb) {
    VERB_MOVE_TO, VERB_LINE_TO -> 1
    VERB_QUADRATIC_TO -> 2
    VERB_CUBIC_TO -> 3
    VERB_CLOSE -> 0
    else -> -1
}

/**
 * Reads [bytes] into a [CanvasProgram]: decodes the records, checks each one, and makes
 * everything drawing it will need. Whatever cannot be drawn is left out and described in
 * the program's problems.
 */
internal fun prepareCanvas(
    bytes: ByteArray,
    theme: ResolvedTheme,
    measurer: TextMeasurer,
    density: Density,
): CanvasProgram {
    val problems = ArrayList<String>()
    val indices = ArrayList<Int>()
    val commands = DrawCommands.decode(bytes, problems, indices)
    val recordsEnd = DrawCommands.recordsEnd(bytes)
    val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
    val px = density.density
    val ops = ArrayList<CanvasOp>(commands.size)
    commands.forEachIndexed { position, command ->
        val index = indices[position]
        val op: CanvasOp? = when (command) {
            is DrawCommand.Line -> LineOp(command.paint, theme, command, command.strokeWidth * px)
            is DrawCommand.Rect -> RectOp(
                command.paint, theme, command.x, command.y, command.width, command.height, 0f,
                fillOrStroke(command.strokeWidth, px), rounded = false, density = px,
            )
            is DrawCommand.RoundRect -> RectOp(
                command.paint, theme, command.x, command.y, command.width, command.height,
                command.radius, fillOrStroke(command.strokeWidth, px), rounded = true, density = px,
            )
            is DrawCommand.Circle -> CircleOp(command.paint, theme, command, fillOrStroke(command.strokeWidth, px), px)
            is DrawCommand.Arc -> ArcOp(command.paint, theme, command, fillOrStroke(command.strokeWidth, px), px)
            is DrawCommand.Path -> preparePath(command, index, bytes, buffer, recordsEnd, theme, px, problems)
            is DrawCommand.TextAt -> prepareText(command, index, bytes, theme, measurer, density, problems)
        }
        if (op != null) ops.add(op)
    }
    return CanvasProgram(ops.toTypedArray(), problems, px)
}

private fun preparePath(
    command: DrawCommand.Path,
    index: Int,
    bytes: ByteArray,
    buffer: ByteBuffer,
    recordsEnd: Int,
    theme: ResolvedTheme,
    px: Float,
    problems: MutableList<String>,
): CanvasOp? {
    fun refuse(why: String): CanvasOp? {
        problems.add("draw command $index (Path) is not drawn: $why")
        return null
    }
    val strokeWidth = command.strokeWidth
    if (!strokeWidth.isFinite() || strokeWidth < 0f) return refuse("stroke width $strokeWidth is not a finite number of dp, zero or more")
    if (command.reserved != 0) return refuse("its reserved word is ${command.reserved}, not 0")
    val style = command.style
    if (style ushr 24 != 0) return refuse("style ${style.toUInt().toString(16)} sets its fourth byte, which must be 0")
    val fillType = when (style and 0xff) {
        0, PathFillType.NonZero.ordinal + 1 -> ComposeFillType.NonZero
        PathFillType.EvenOdd.ordinal + 1 -> ComposeFillType.EvenOdd
        else -> return refuse("fill type ${style and 0xff} is not one")
    }
    val cap = when ((style ushr 8) and 0xff) {
        0, StrokeCap.Butt.ordinal + 1 -> ComposeCap.Butt
        StrokeCap.Round.ordinal + 1 -> ComposeCap.Round
        StrokeCap.Square.ordinal + 1 -> ComposeCap.Square
        else -> return refuse("stroke cap ${(style ushr 8) and 0xff} is not one")
    }
    val join = when ((style ushr 16) and 0xff) {
        0, StrokeJoin.Miter.ordinal + 1 -> ComposeJoin.Miter
        StrokeJoin.Round.ordinal + 1 -> ComposeJoin.Round
        StrokeJoin.Bevel.ordinal + 1 -> ComposeJoin.Bevel
        else -> return refuse("stroke join ${(style ushr 16) and 0xff} is not one")
    }
    val verbCount = command.verbCount.toLong() and 0xffffffffL
    val pointCount = command.pointCount.toLong() and 0xffffffffL
    if (verbCount == 0L && pointCount == 0L) return null
    val start = command.dataOffset.toLong() and 0xffffffffL
    val verbsAt = start + pointCount * DrawCommands.POINT_LENGTH
    val end = verbsAt + verbCount
    if (start < recordsEnd || end > bytes.size) {
        return refuse("its $pointCount points and $verbCount verbs at byte $start do not lie in the list's data area (bytes $recordsEnd to ${bytes.size})")
    }
    val verbs = bytes.copyOfRange(verbsAt.toInt(), end.toInt())
    var used = 0L
    for ((position, verb) in verbs.withIndex()) {
        val needs = pointsOf(verb.toInt())
        if (needs < 0) return refuse("verb $position is ${verb.toInt() and 0xff}, which is not a verb")
        if (position == 0 && verb.toInt() != VERB_MOVE_TO) return refuse("verb 0 is not MoveTo; every path starts with one")
        used += needs
        if (used > pointCount) return refuse("verb $position needs more points than the $pointCount the command gives")
    }
    if (used != pointCount) return refuse("the verbs use $used points and the command gives $pointCount")
    val points = FloatArray((pointCount * 2).toInt())
    for (i in points.indices) {
        val value = Float.fromBits(buffer.getInt(start.toInt() + i * 4))
        if (!value.isFinite()) return refuse("point ${i / 2} has a coordinate that is not a finite number")
        points[i] = value
    }
    val drawStyle: DrawStyle = if (strokeWidth == 0f) Fill else Stroke(width = strokeWidth * px, cap = cap, join = join)
    return PathOp(command.paint, theme, verbs, points, fillType, drawStyle)
}

private fun prepareText(
    command: DrawCommand.TextAt,
    index: Int,
    bytes: ByteArray,
    theme: ResolvedTheme,
    measurer: TextMeasurer,
    density: Density,
    problems: MutableList<String>,
): CanvasOp {
    val alignment = when (val raw = command.alignment) {
        0 -> Alignment.TopStart
        in 1..Alignment.entries.size -> Alignment.entries[raw - 1]
        else -> {
            problems.add("draw command $index (TextAt): alignment $raw is not one, so the text is drawn at TopStart")
            Alignment.TopStart
        }
    }
    // Start and End are left and right here whatever the layout direction: a canvas's
    // coordinates do not flip, so an anchor that did would put a label on the wrong side
    // of its axis.
    val alignX = when (alignment) {
        Alignment.TopStart, Alignment.CenterStart, Alignment.BottomStart -> 0f
        Alignment.TopCenter, Alignment.Center, Alignment.BottomCenter -> 0.5f
        Alignment.TopEnd, Alignment.CenterEnd, Alignment.BottomEnd -> 1f
    }
    val alignY = when (alignment) {
        Alignment.TopStart, Alignment.TopCenter, Alignment.TopEnd -> 0f
        Alignment.CenterStart, Alignment.Center, Alignment.CenterEnd -> 0.5f
        Alignment.BottomStart, Alignment.BottomCenter, Alignment.BottomEnd -> 1f
    }
    val text = DrawCommands.textOf(bytes, command)
    val role = command.typeRole
    val token = theme.type(role)
    val brush = theme.brush(command.paint)
    val usesBrush = brush != null && brush !is SolidColor
    val color = (brush as? SolidColor)?.value ?: theme.color(command.paint)
    val family = theme.family(role)
    val style = TextStyle(
        color = color,
        fontSize = token.fontSize,
        fontWeight = token.composeWeight,
        lineHeight = token.composeLineHeight,
        letterSpacing = token.composeLetterSpacing,
        fontFamily = family,
    )
    // The role's font stack, as a Text node in that role gets it: letters the first family
    // has no glyph for are set in the stack's next family that has them.
    val spans = theme.chainFor(family)?.spans(text).orEmpty()
    val layout = measurer.measure(
        text = AnnotatedString(text, spans),
        style = style,
        softWrap = false,
        maxLines = 1,
        density = density,
    )
    return TextOp(command.paint, theme, layout, command.x, command.y, alignX, alignY, color, usesBrush)
}
