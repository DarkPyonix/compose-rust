package dev.darkpyonix.composerust.foundation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.ParagraphStyle
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.OffsetMapping
import androidx.compose.ui.text.input.TransformedText
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextIndent
import androidx.compose.ui.unit.sp
import dev.darkpyonix.composerust.design.ResolvedTheme
import dev.darkpyonix.composerust.design.composeLetterSpacing
import dev.darkpyonix.composerust.design.composeLineHeight
import dev.darkpyonix.composerust.design.composeWeight
import dev.darkpyonix.composerust.design.fontSize
import dev.darkpyonix.composerust.protocol.ColorRole
import dev.darkpyonix.composerust.protocol.HostEvent
import dev.darkpyonix.composerust.protocol.TypeRole
import dev.darkpyonix.composerust.runtime.EventDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

/** How far one level of indent, a list marker's room or a quote's room moves a paragraph in. */
internal const val RICH_INDENT_STEP_SP = 24f

/** The width of a quote's bar, and the room between the bar and the words. */
private const val QUOTE_BAR_SP = 3f

/**
 * The type role a paragraph role is set in. A role, not a size, so every design system
 * sets a heading in its own face: the same ladder the notepad's whole-document styles use.
 */
internal fun paragraphTypeRole(role: Int): TypeRole? = when (role) {
    ROLE_TITLE -> TypeRole.Headline
    ROLE_HEADING -> TypeRole.Title
    ROLE_SUBHEADING -> TypeRole.Subtitle
    ROLE_MONOSTYLED -> TypeRole.Mono
    else -> null
}

/** How many indent steps paragraph [format] starts its words in from the edge. */
internal fun indentSteps(format: RichParagraph): Int =
    format.indent + (if (format.quote) 1 else 0) + (if (format.list != LIST_NONE) 1 else 0)

/**
 * A rich field's styles over its text, built once for each revision of its model: the
 * character styles as span styles and each paragraph that is not an ordinary one as a
 * paragraph style, with a heading's type and the room its indent, list marker and quote
 * take. Offsets are the field's own; the transformation maps them.
 */
internal fun richStyles(model: RichTextModel, theme: ResolvedTheme): AnnotatedString {
    val text = model.text
    return buildAnnotatedString {
        append(text)
        var index = 0
        while (index < text.length) {
            val style = model.styleAt(index)
            var end = index + 1
            while (end < text.length && model.styleAt(end) == style && text[end] != '\n') end++
            if (!style.isPlain && text[index] != '\n') addStyle(spanStyle(style, theme), index, end)
            index = end
        }
        val starts = paragraphStarts(text)
        for (paragraph in starts.indices) {
            val format = model.paragraph(paragraph)
            if (format.isDefault) continue
            val start = starts[paragraph]
            val end = if (paragraph + 1 < starts.size) starts[paragraph + 1] else text.length
            val role = paragraphTypeRole(format.role)
            val token = role?.let { theme.type(it) }
            if (role != null && token != null) {
                addStyle(
                    SpanStyle(
                        fontSize = token.fontSize,
                        fontWeight = token.composeWeight,
                        letterSpacing = token.composeLetterSpacing,
                        fontFamily = theme.family(role),
                    ),
                    start,
                    end,
                )
            }
            val steps = indentSteps(format)
            if (end > start) {
                addStyle(
                    ParagraphStyle(
                        textIndent = if (steps > 0) {
                            TextIndent((steps * RICH_INDENT_STEP_SP).sp, (steps * RICH_INDENT_STEP_SP).sp)
                        } else {
                            null
                        },
                        lineHeight = token?.composeLineHeight ?: androidx.compose.ui.unit.TextUnit.Unspecified,
                    ),
                    start,
                    end,
                )
            }
        }
    }
}

private fun spanStyle(style: RichStyle, theme: ResolvedTheme): SpanStyle {
    val decorations = buildList {
        if ((style.flags and RICH_UNDERLINE) != 0) add(TextDecoration.Underline)
        if ((style.flags and RICH_STRIKETHROUGH) != 0) add(TextDecoration.LineThrough)
    }
    return SpanStyle(
        color = RichTextModel.paintFromBits(style.paint)?.let { theme.color(it) } ?: Color.Unspecified,
        fontWeight = if ((style.flags and RICH_BOLD) != 0) FontWeight.Bold else null,
        fontStyle = if ((style.flags and RICH_ITALIC) != 0) FontStyle.Italic else null,
        textDecoration = if (decorations.isEmpty()) null else TextDecoration.combine(decorations),
    )
}

/** Where the field's own offsets land in the text it lays out, kept for drawing the markers. */
internal class RichMapping {
    var mapping: OffsetMapping = OffsetMapping.Identity
}

/**
 * Draws a rich field's formatting: the styles [styles] holds, put over the text the field
 * passes in, and then whatever [inner] does to it (the invisible break characters and the
 * fallback fonts every field has). The offsets the field and an input method's
 * composition use are untouched, because the styles add no characters.
 *
 * [styles] is for one revision of the model; a text it was not made for (the frame in
 * which an edit has reached the field but not yet the styles) is drawn plain for that frame.
 */
internal class RichFieldTransformation(
    private val styles: AnnotatedString,
    private val inner: VisualTransformation,
    private val drawn: RichMapping,
) : VisualTransformation {
    override fun filter(text: AnnotatedString): TransformedText {
        val styled = if (text.text == styles.text) styles else text
        val transformed = inner.filter(styled)
        drawn.mapping = transformed.offsetMapping
        return transformed
    }

    override fun equals(other: Any?): Boolean =
        other is RichFieldTransformation && other.styles == styles && other.inner == inner

    override fun hashCode(): Int = 31 * styles.hashCode() + inner.hashCode()
}

/**
 * Draws the list markers and quote bars of a rich field behind its text, from the layout
 * the field reported. They are drawn rather than typed, so they are not in the field's
 * value and the caret never steps over them. A numbered list counts its paragraphs as it
 * draws, so putting a paragraph in renumbers the ones after it.
 */
internal fun Modifier.richMarkers(
    model: RichTextModel?,
    layout: () -> TextLayoutResult?,
    drawn: RichMapping,
    measurer: TextMeasurer,
    style: TextStyle,
    theme: ResolvedTheme,
): Modifier {
    if (model == null) return this
    return drawBehind {
        val result = layout() ?: return@drawBehind
        // Reading the revision makes the drawing follow every change of the model.
        if (model.revision < 0) return@drawBehind
        drawMarkers(model, result, drawn.mapping, measurer, style, theme)
    }
}

private fun DrawScope.drawMarkers(
    model: RichTextModel,
    layout: TextLayoutResult,
    mapping: OffsetMapping,
    measurer: TextMeasurer,
    style: TextStyle,
    theme: ResolvedTheme,
) {
    val text = model.text
    val starts = paragraphStarts(text)
    if (starts.size != model.paragraphCount) return
    val step = RICH_INDENT_STEP_SP.sp.toPx()
    val laidOut = layout.layoutInput.text.length
    val ink = theme.color(ColorRole.OnSurfaceVariant)
    // The number each indent level has reached in the numbered list it is in.
    val numbers = IntArray(RICH_MAX_INDENT + 1)
    for (paragraph in starts.indices) {
        val format = model.paragraph(paragraph)
        if (format.list != LIST_NUMBERED) {
            // A paragraph that is not a numbered item ends the lists at its level and deeper.
            for (level in format.indent..RICH_MAX_INDENT) numbers[level] = 0
        } else {
            for (level in format.indent + 1..RICH_MAX_INDENT) numbers[level] = 0
            numbers[format.indent]++
        }
        if (format.list == LIST_NONE && !format.quote) continue
        val start = starts[paragraph]
        val end = if (paragraph + 1 < starts.size) starts[paragraph + 1] - 1 else text.length
        val first = layout.getLineForOffset(mapping.originalToTransformed(start).coerceIn(0, laidOut))
        val last = layout.getLineForOffset(mapping.originalToTransformed(end).coerceIn(0, laidOut))
        if (format.quote) {
            val x = format.indent * step
            drawRect(
                color = theme.color(ColorRole.Outline),
                topLeft = Offset(x, layout.getLineTop(first)),
                size = Size(QUOTE_BAR_SP.sp.toPx(), layout.getLineBottom(last) - layout.getLineTop(first)),
            )
        }
        if (format.list != LIST_NONE) {
            val marker = when (format.list) {
                LIST_BULLETED -> "•"
                LIST_DASHED -> "–"
                else -> "${numbers[format.indent]}."
            }
            val markerStyle = style.copy(color = ink)
            val measured = measurer.measure(marker, markerStyle)
            val wordsStart = indentSteps(format) * step
            val x = wordsStart - measured.size.width - step / 4f
            val y = layout.getLineBaseline(first) - measured.firstBaseline
            drawText(measured, topLeft = Offset(maxOf(0f, x), y))
        }
    }
}

/**
 * Tells the Host about a rich field: the formatting at the selection when the selection or
 * its formatting changes, and the whole document when it changes. Each is sent at most once
 * a frame, from inside the frame callback, as `TextChanged` is, so a burst of keys is one
 * event with the latest state and a key is never held back by a timer.
 */
@Composable
internal fun RichTextEvents(
    nodeId: Int,
    model: RichTextModel,
    selection: () -> TextRange,
    formatHandler: Long?,
    documentHandler: Long?,
    dispatcher: EventDispatcher,
) {
    if (formatHandler != null) {
        LaunchedEffect(nodeId, model, formatHandler) {
            sendEachFrame(
                read = {
                    // Read so a change to any of them is a new value.
                    model.revision
                    model.typingRevision
                    model.formatAt(selection())
                },
                send = { words ->
                    dispatcher.dispatch(
                        HostEvent.TextFormatAtSelection(
                            nodeId,
                            formatHandler,
                            words.flags,
                            words.role,
                            words.list,
                            words.indent,
                            words.quote,
                            words.paint,
                        ),
                    )
                },
                initial = null,
            )
        }
    }
    if (documentHandler != null) {
        LaunchedEffect(nodeId, model, documentHandler) {
            sendEachFrame(
                read = { model.revision },
                send = {
                    dispatcher.dispatch(
                        HostEvent.RichTextChanged(
                            nodeId,
                            documentHandler,
                            model.text,
                            model.encodeCharacters(),
                            model.encodeParagraphs(),
                        ),
                    )
                },
                initial = model.revision,
            )
        }
    }
}

/**
 * Sends what [read] gives each time it changes, at most once a frame and always the latest:
 * the frame after a change sends whatever is there then, and a change after that starts
 * another. [initial] is what counts as already sent; null sends the first value too.
 */
@Suppress("UNCHECKED_CAST")
private suspend fun <T> sendEachFrame(read: () -> T, send: (T) -> Unit, initial: T?) {
    var lastSent: Any? = initial
    var latest: Any? = initial
    var sending: Job? = null
    coroutineScope {
        snapshotFlow(read).collect { value ->
            latest = value
            if (value == lastSent || sending?.isActive == true) return@collect
            sending = launch {
                do {
                    withFrameNanos {
                        val now = latest
                        if (now != lastSent) {
                            lastSent = now
                            send(now as T)
                        }
                    }
                } while (latest != lastSent)
            }
        }
    }
}
