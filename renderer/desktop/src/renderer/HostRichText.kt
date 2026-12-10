package dev.darkpyonix.composerust.foundation

import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.selection.LocalTextSelectionColors
import androidx.compose.ui.text.SpanStyle
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.layout.LayoutModifier
import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.layout.MeasureScope
import androidx.compose.ui.layout.IntrinsicMeasurable
import androidx.compose.ui.layout.IntrinsicMeasureScope
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFontFamilyResolver
import androidx.compose.ui.text.LinkAnnotation
import dev.darkpyonix.composerust.design.LocalDesignTheme
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.MultiParagraphIntrinsics
import dev.darkpyonix.composerust.design.ResolvedTheme
import dev.darkpyonix.composerust.protocol.HostEvent
import dev.darkpyonix.composerust.protocol.Paint
import dev.darkpyonix.composerust.protocol.PropertyKind
import dev.darkpyonix.composerust.protocol.SpanRecords
import dev.darkpyonix.composerust.protocol.TypeRole
import dev.darkpyonix.composerust.protocol.WordBreak
import dev.darkpyonix.composerust.protocol.OverflowWrap
import dev.darkpyonix.composerust.runtime.EventDispatcher
import dev.darkpyonix.composerust.ui.node.AssetCache
import dev.darkpyonix.composerust.ui.node.Node
import dev.darkpyonix.composerust.ui.node.TableError
import dev.darkpyonix.composerust.ui.widthPxRoundedUp

/**
 * One run of different treatment inside a string.
 *
 * Offsets are in bytes of the UTF-8 the Host measured, because that is what the string is
 * measured in on that side. They are turned into character offsets here, where the string
 * is a sequence of characters, and a run that does not land on a character boundary is a
 * malformed run rather than a run that draws oddly.
 */
internal data class TextRun(
    val start: Int,
    val length: Int,
    val role: TypeRole?,
    val color: Paint?,
    val bold: Boolean,
    val italic: Boolean,
    val underline: Boolean,
    val strikethrough: Boolean,
    val handlerId: Long,
    /**
     * What is painted behind this run's letters, or null for nothing. A wrapped run is
     * painted on each line it reaches, and nowhere between its letters and the next run's.
     */
    val background: Paint? = null,
)

/**
 * Reads the blob the Host sent. A blob that is not a whole number of records is refused.
 *
 * The record layout is the generated one, so the byte offsets are the Host's and nobody
 * counts them by hand on this side.
 */
internal fun decodeRuns(bytes: ByteArray): List<TextRun>? =
    SpanRecords.decode(bytes)?.map { record ->
        TextRun(
            start = record.start,
            length = record.length,
            role = record.typeRole,
            color = record.color,
            bold = record.bold,
            italic = record.italic,
            underline = record.underline,
            strikethrough = record.strikethrough,
            handlerId = record.handlerId,
            background = record.background,
        )
    }

/**
 * The colour painted behind a run, or Unspecified for none.
 *
 * A brush has no flat colour to give a run of letters, so it stands for the colour it
 * starts from, the way it does wherever only a colour can be taken.
 */
internal fun runBackground(run: TextRun, theme: ResolvedTheme): androidx.compose.ui.graphics.Color =
    run.background?.let(theme::color) ?: androidx.compose.ui.graphics.Color.Unspecified

/**
 * What is wrong with a set of runs, or null when nothing is.
 *
 * Checked rather than trusted, and reported rather than thrown: a run reaching past the
 * end of the string is a Host that miscounted, and that must not take the window down
 * with it.
 */
internal fun runsProblem(runs: List<TextRun>, byteLength: Int): String? {
    var previousEnd = 0
    for (run in runs) {
        if (run.length <= 0) {
            return "a run of ${run.length} bytes at ${run.start} covers nothing"
        }
        if (run.start < previousEnd) {
            return "a run at ${run.start} starts inside the one before it, which ended at $previousEnd"
        }
        if (run.start + run.length > byteLength) {
            return "a run covering bytes ${run.start} to ${run.start + run.length} reaches past a string of $byteLength"
        }
        previousEnd = run.start + run.length
    }
    return null
}

/**
 * A string whose runs are drawn differently, and whose link runs report a press.
 *
 * One widget rather than three, because a paragraph with a bold phrase in it is one piece
 * of text: split into pieces it would wrap at the seams, and the phrase would never share
 * a line with the words around it.
 *
 * How it is set is decided by [resolveText], the same function a measure request is
 * answered with, so the size the Host was told is the size that is drawn.
 */
@Composable
internal fun HostRichText(
    node: Node,
    modifier: Modifier,
    dispatcher: EventDispatcher,
    theme: ResolvedTheme,
    assets: AssetCache,
    /** The colour an animation shows in the draw phase, or the style's own where none does. */
    color: androidx.compose.ui.graphics.ColorProducer? = null,
) {
    val input = node.textInput(dev.darkpyonix.composerust.ui.node.LocalInheritedTextStyle.current)
    val density = textDensity(input, LocalDensity.current)
    val fontResolver = LocalFontFamilyResolver.current
    val resolved = resolveText(
        input,
        theme,
        assets,
        density,
        fontResolver,
        link = { run ->
            // A link is a press on a range, and a press is the event the boundary already
            // has. No new event tag for a thing that is already a click.
            LinkAnnotation.Clickable(
                tag = "compose-link-${run.start}",
                linkInteractionListener = {
                    dispatcher.dispatch(HostEvent.Clicked(node.id, run.handlerId))
                },
            )
        },
    )
    // A word wider than its line stays whole where CSS keeps it whole. The lines are fitted
    // at the width the node is given, which is the width the Host measured them at, and the
    // text is laid out wide enough for the word, which overflows the node's end.
    val givenWidth = node.modifiers.lastOrNull {
        it is dev.darkpyonix.composerust.protocol.Modifier.Width || it is dev.darkpyonix.composerust.protocol.Modifier.Size
    }?.let {
        when (it) {
            is dev.darkpyonix.composerust.protocol.Modifier.Width -> it.value
            is dev.darkpyonix.composerust.protocol.Modifier.Size -> it.width
            else -> null
        }
    }
    val kept = if (resolved.keepWords && givenWidth != null && !LocalOneLineLabel.current) {
        val pixels = density.widthPxRoundedUp(givenWidth)
        remember(resolved.text, resolved.style, pixels, density) { keepWordsWhole(resolved, pixels, density, fontResolver) }
    } else {
        null
    }
    val laidOut = kept?.resolved ?: resolved
    val wordFloor = if (input.softWrap && (input.wordBreak == null || input.wordBreak == WordBreak.Normal) && input.overflowWrap != OverflowWrap.Anywhere) {
        val words = resolveText(input, theme, assets, density, fontResolver, intrinsicWordBreak = WordBreak.KeepAll)
        kotlin.math.ceil(MultiParagraphIntrinsics(words.text, words.style, words.placeholders, density, fontResolver).minIntrinsicWidth).toInt()
    } else 0
    // A text that may break a token too long for its line anywhere is as narrow as its
    // widest letter, whatever its tokens are, so a parent that sizes it by the narrowest
    // width it can take gives it a width it then wraps in. Asked at its own breaks, a
    // `KeepAll` text would say the width of its longest token, and a 40 letter path in a
    // narrow column would be laid out wider than the column and cut off.
    val minContent = resolved.minContentText?.takeIf { input.softWrap }?.let { text ->
        kotlin.math.ceil(MultiParagraphIntrinsics(text, resolved.style, resolved.minContentPlaceholders, density, fontResolver).minIntrinsicWidth).toInt()
    }
    val runs = node.runsDecodeProblem() ?: resolved.runsProblem
    val fonts = node.fontListProblem() ?: resolved.problems.firstOrNull()
    val problem = when {
        runs != null -> "text runs on node ${node.id}: $runs; the string is drawn without them"
        fonts != null -> "text fonts on node ${node.id}: $fonts"
        resolved.ignoredFonts != null -> "text fonts on node ${node.id}: ${resolved.ignoredFonts}"
        else -> null
    }
    if (problem != null) ReportRuns(node.id, problem, dispatcher)
    // Said apart from the runs, which are still drawn, and under the code every other
    // unreadable feature list is reported with.
    val runFeatures = resolved.runFeaturesProblem
    if (runs == null && runFeatures != null) {
        ReportRuns(
            node.id,
            "span font features on node ${node.id}: $runFeatures; the text is drawn without span font features",
            dispatcher,
            TableError.INVALID_FONT_FEATURES,
        )
    }
    // A node selected whole shows it the way a selection does: every letter on the
    // selection colour.
    val text = if (LocalSelectedWhole.current) {
        val background = LocalTextSelectionColors.current.backgroundColor
        remember(laidOut.text, background) {
            AnnotatedString.Builder(laidOut.text).apply {
                addStyle(SpanStyle(background = background), 0, laidOut.text.length)
            }.toAnnotatedString()
        }
    } else {
        laidOut.text
    }
    // Text in CSS pixels is laid out in a density whose font scale is one, so the system's
    // text size does not reach it. Everything else is laid out where it stands.
    // A closed field's label is one line cut short at the end, unless the text said itself
    // how many lines it takes or how it ends.
    val oneLine = LocalOneLineLabel.current && node.property(PropertyKind.MaxLines) == null
    val cutShort = LocalOneLineLabel.current && node.property(PropertyKind.Overflow) == null
    CompositionLocalProvider(LocalDensity provides density) {
        // The joiners and spaces that keep or break words steer the layout only: a reader and
        // a lookup by name get the string the Host sent (#1094).
        val spoken = remember(laidOut.text, input.text) { spokenText(laidOut.text, input.text) }
        val named = if (spoken === laidOut.text) modifier else modifier.semantics { this.text = spoken }
        BasicText(
            text = text,
            modifier = named
                .then(if (minContent != null) MinContentWidth(minContent) else WordFloor(wordFloor))
                .then(if (kept != null) LaidOutAt(kept.layoutWidth) else Modifier),
            style = resolved.style,
            overflow = if (cutShort) TextOverflow.Ellipsis else resolved.overflow,
            softWrap = if (oneLine) false else resolved.softWrap,
            maxLines = if (oneLine) 1 else resolved.maxLines,
            inlineContent = laidOut.inlineContent,
            color = color,
        )
    }
}

private class WordFloor(private val width: Int) : LayoutModifier {
    override fun MeasureScope.measure(measurable: Measurable, constraints: Constraints) =
        measurable.measure(constraints).let { placeable ->
            layout(placeable.width, placeable.height) { placeable.placeRelative(0, 0) }
        }

    override fun IntrinsicMeasureScope.minIntrinsicWidth(measurable: IntrinsicMeasurable, height: Int): Int =
        maxOf(width, measurable.minIntrinsicWidth(height))
}

/**
 * Lays the text out [width] pixels wide inside the width it is given, from its start, so the
 * word [keepWordsWhole] kept whole is drawn past the end of that width, as CSS draws it.
 */
private class LaidOutAt(private val width: Int) : LayoutModifier {
    override fun MeasureScope.measure(measurable: Measurable, constraints: Constraints): androidx.compose.ui.layout.MeasureResult {
        val placeable = measurable.measure(
            constraints.copy(minWidth = minOf(constraints.minWidth, width), maxWidth = maxOf(width, constraints.minWidth)),
        )
        return layout(constraints.constrainWidth(placeable.width), constraints.constrainHeight(placeable.height)) {
            placeable.placeRelative(0, 0)
        }
    }
}

/** The narrowest width of a text that may break anywhere: [width], not its longest token. */
private class MinContentWidth(private val width: Int) : LayoutModifier {
    override fun MeasureScope.measure(measurable: Measurable, constraints: Constraints) =
        measurable.measure(constraints).let { placeable ->
            layout(placeable.width, placeable.height) { placeable.placeRelative(0, 0) }
        }

    override fun IntrinsicMeasureScope.minIntrinsicWidth(measurable: IntrinsicMeasurable, height: Int): Int = width
}

/**
 * Says a set of runs is wrong, and goes on drawing the string without them.
 *
 * The report goes to the Host as a `ProtocolError`, like every other protocol error, so the
 * application that miscounted can find out; it never ends the process, because the reader
 * still wants to read the paragraph. Once per problem, after composition and on the thread
 * composition runs on, which is the thread the Host was started on.
 */
@Composable
internal fun ReportRuns(
    nodeId: Int,
    problem: String,
    dispatcher: EventDispatcher,
    code: Int = TableError.UNSUPPORTED_PROPERTY,
) {
    val said = remember(nodeId) { arrayOfNulls<String>(1) }
    SideEffect {
        if (said[0] == problem) return@SideEffect
        said[0] = problem
        dispatcher.dispatch(
            HostEvent.ProtocolError(
                nodeId = nodeId,
                handlerId = 0,
                code = code,
                message = problem,
            ),
        )
    }
}

/**
 * `BasicText` for a plain string set in the theme's type: a label, a title, a message.
 *
 * Where the family the style names is the first family of a font stack, the letters it
 * has no glyph for are set in the stack's next family that has them, as a `Text` node's
 * are. Without this a Korean label in a theme set in Inter and Pretendard would take its
 * Hangul from the machine's own fonts, which is a different face on every platform.
 * Every other string is drawn exactly as `BasicText` draws it.
 */
@Composable
internal fun ThemedText(
    text: String,
    modifier: Modifier = Modifier,
    style: TextStyle = TextStyle.Default,
    onTextLayout: ((TextLayoutResult) -> Unit)? = null,
    overflow: TextOverflow = TextOverflow.Clip,
    softWrap: Boolean = true,
    maxLines: Int = Int.MAX_VALUE,
    minLines: Int = 1,
) {
    val chain = LocalDesignTheme.current.chainFor(style.fontFamily)
    val spans = remember(text, chain) { chain?.spans(text).orEmpty() }
    // The label set at its face's optical size, after the chain is found by the family the
    // style asked for.
    val labelStyle = remember(style) { opticalStyle(style) }
    if (spans.isEmpty()) {
        BasicText(
            text = text,
            modifier = modifier,
            style = labelStyle,
            onTextLayout = onTextLayout,
            overflow = overflow,
            softWrap = softWrap,
            maxLines = maxLines,
            minLines = minLines,
        )
    } else {
        BasicText(
            text = AnnotatedString(text, spans),
            modifier = modifier,
            style = labelStyle,
            onTextLayout = onTextLayout,
            overflow = overflow,
            softWrap = softWrap,
            maxLines = maxLines,
            minLines = minLines,
        )
    }
}
