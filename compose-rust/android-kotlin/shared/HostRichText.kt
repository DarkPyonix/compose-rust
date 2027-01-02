package dev.darkpyonix.composerust.foundation

import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.selection.LocalTextSelectionColors
import androidx.compose.ui.text.SpanStyle
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.layout.LayoutModifier
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.node.LayoutModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.invalidateDraw
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.layout.MeasureResult
import androidx.compose.ui.layout.MeasureScope
import androidx.compose.ui.layout.IntrinsicMeasurable
import androidx.compose.ui.layout.IntrinsicMeasureScope
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.constrainWidth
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
    HostRichTextWork.composed++
    val input = node.textInput(dev.darkpyonix.composerust.ui.node.LocalInheritedTextStyle.current)
    val density = textDensity(input, LocalDensity.current)
    val fontResolver = LocalFontFamilyResolver.current
    // Resolving a text and measuring its longest word are the dearest things done here, and a
    // text is composed again for much that leaves them as they were: a parent recomposing, a
    // modifier, an animated colour. So they are worked out once and kept. The keys are every
    // plain value the work reads:
    // - input: the node's text and everything it is set with. The node hands back the same
    //   instance until one of its properties or the inherited style changes.
    // - theme: the roles' type, families, stacks and colours.
    // - assets: the cache the text's own fonts and brushes are looked up in.
    // - density: the sizes, tab stops and widths, with the font scale already taken out
    //   for text in CSS pixels.
    // - fontResolver: the faces the widths are measured in.
    // - node and dispatcher: what a link run reports its press to.
    // What the work reads from snapshot state rather than from these values (a font or brush
    // that the Host registers or lets go of, a face still loading, the window's size class a
    // colour can depend on) changes without any key changing. Reading it inside
    // derivedStateOf is what keeps that right: the kept answer is worked out again when any
    // of it changes, and the text is composed again with it, exactly as when it was read here
    // directly on every composition.
    val shape by remember(input, theme, assets, density, fontResolver, node, dispatcher) {
        derivedStateOf {
            HostRichTextWork.resolved++
            val resolved = resolveText(
                input,
                theme,
                assets,
                density,
                fontResolver,
                link = { run ->
                    // A link is a press on a range, and a press is the event the boundary
                    // already has. No new event tag for a thing that is already a click.
                    LinkAnnotation.Clickable(
                        tag = "compose-link-${run.start}",
                        linkInteractionListener = {
                            dispatcher.dispatch(HostEvent.Clicked(node.id, run.handlerId))
                        },
                    )
                },
            )
            // The narrowest width is worked out when a parent asks for it and not before: most
            // texts are never asked, and answering takes another paragraph, and for a text
            // that keeps its words whole another resolved copy of its string as well. Kept
            // once worked out, and worked out again when what it read changes.
            val minContentText = resolved.minContentText?.takeIf { input.softWrap }
            TextShape(
                resolved,
                mayBreakAnywhere = minContentText != null,
                narrowest = derivedStateOf {
                    HostRichTextWork.narrowest++
                    // A text that may break a token too long for its line anywhere is as narrow
                    // as its widest letter, whatever its tokens are, so a parent that sizes it
                    // by the narrowest width it can take gives it a width it then wraps in.
                    // Asked at its own breaks, a `KeepAll` text would say the width of its
                    // longest token, and a 40 letter path in a narrow column would be laid out
                    // wider than the column and cut off.
                    if (minContentText != null) {
                        kotlin.math.ceil(
                            MultiParagraphIntrinsics(
                                minContentText, resolved.style, resolved.minContentPlaceholders, density, fontResolver,
                            ).minIntrinsicWidth,
                        ).toInt()
                    } else {
                        longestWordWidth(input, theme, assets, density, fontResolver)
                    }
                },
            )
        }
    }
    val resolved = shape.resolved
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
    // And the sizes and letter spacing the runs set, which are left out the same way.
    val runMetrics = resolved.runMetricsProblem
    if (runs == null && runMetrics != null) {
        ReportRuns(
            node.id,
            "span metrics on node ${node.id}: $runMetrics; the text is drawn without span metrics",
            dispatcher,
            TableError.INVALID_SPAN_METRICS,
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
                .then(
                    if (shape.mayBreakAnywhere) {
                        MinContentWidth(shape.narrowest)
                    } else {
                        wordFloorModifier(shape.narrowest, keepWords = !oneLine && LocalInWeightedRow.current && keepsWords(input, resolved))
                    },
                )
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

/** What [HostRichText] works out from a text's input, kept while nothing it read changes. */
private class TextShape(
    val resolved: ResolvedText,
    /** Whether a token too long for its line breaks anywhere, so no word has a width to keep. */
    val mayBreakAnywhere: Boolean,
    /**
     * The narrowest width the text can take, in pixels: its widest letter where it
     * [mayBreakAnywhere], and its longest word otherwise, or 0 where it has no such floor.
     */
    val narrowest: State<Int>,
)

/**
 * Counts what [HostRichText] does, so a test can tell a text that was only composed again
 * from one that was resolved and measured again.
 */
internal object HostRichTextWork {
    /** Compositions of a text, whether or not anything was worked out again. */
    var composed = 0

    /** Times a text's input was resolved. */
    var resolved = 0

    /** Times the narrowest width of a text was worked out. */
    var narrowest = 0
}

/**
 * Whether a text is drawn inside a `Row` that splits its width by weight. Only there can a
 * parent leave a text less room than its longest word, and only there is the word laid out
 * whole and clipped at the edge of that room. Elsewhere the word stays whole and overflows,
 * as CSS draws it, and the measure call answers its full width.
 */
internal val LocalInWeightedRow = androidx.compose.runtime.staticCompositionLocalOf { false }

/**
 * The width of the longest keep-all word in a text that wraps at CSS `normal` breaks, in
 * pixels, or 0 where the text has no such floor of its own.
 */
internal fun longestWordWidth(
    input: TextInput,
    theme: ResolvedTheme,
    assets: AssetCache,
    density: androidx.compose.ui.unit.Density,
    fontResolver: androidx.compose.ui.text.font.FontFamily.Resolver,
): Int = if (input.softWrap && (input.wordBreak == null || input.wordBreak == WordBreak.Normal) && input.overflowWrap != OverflowWrap.Anywhere) {
    val words = resolveText(input, theme, assets, density, fontResolver, intrinsicWordBreak = WordBreak.KeepAll)
    wholeWordWidth(kotlin.math.ceil(MultiParagraphIntrinsics(words.text, words.style, words.placeholders, density, fontResolver).minIntrinsicWidth).toInt())
} else 0

/**
 * The width a word [pixels] wide is kept whole at, or 0 for one no layout can hold: 20,000
 * letters of base64 or of JSON on one line are more than a layout constraint can say, and
 * asking for that width ends the composition. Such a word is broken where its line ends, so
 * it has no width of its own to keep.
 */
private fun wholeWordWidth(pixels: Int): Int = if (pixels > WIDEST_LINE) 0 else pixels

/**
 * Measures a text, whose line ends at [WIDEST_LINE] where its parent sets no end to it. Its
 * parents add that width up and hand it back as a constraint, which has to be able to say it.
 */
private fun Measurable.measureText(constraints: Constraints): androidx.compose.ui.layout.Placeable = measure(
    if (!constraints.hasBoundedWidth && maxIntrinsicWidth(constraints.maxHeight) > WIDEST_LINE) {
        Constraints.fitPrioritizingWidth(constraints.minWidth, WIDEST_LINE, constraints.minHeight, constraints.maxHeight)
    } else {
        constraints
    },
)

/**
 * Whether a text is laid out no narrower than its longest word, even where its parent leaves
 * less room. Only a text drawn inside a weighted `Row` is asked: the measure call answers a
 * word's full width instead, and the word overflows.
 */
internal fun keepsWords(input: TextInput, resolved: ResolvedText): Boolean =
    resolved.minContentText == null && resolved.softWrap && resolved.maxLines == Int.MAX_VALUE && input.wordBreak != WordBreak.Normal

/**
 * Keeps a wrapping text from breaking inside its longest word. Its narrowest width is [width]
 * (the longest word, where the text's own answer would be narrower). When the parent leaves
 * less room than that, the text is still laid out at the width of its longest word, so no
 * word is broken, and it takes only the room it was given: what does not fit is clipped at
 * that edge rather than drawn over its neighbours. Only a text drawn inside a weighted `Row`
 * is clipped: that is the one parent that hands a text less room than its longest word.
 *
 * A text that asked for `WordBreak.Normal` may break between any two syllables, the way CSS
 * breaks CJK text, so it is never widened: it wraps at the width it is given, which is also
 * the width the measure call answers with. Such a text can never be wider than its
 * constraints, so it gets a node that only measures and no draw node at all.
 *
 * The elements compare by value, so a recomposition that hands the same width and the same
 * choice leaves the node as it is, and another width changes it in place. A node rebuilt on
 * every recomposition, and drawn through on every frame, left the graphics memory of a
 * window being resized settling higher than without it.
 */
internal fun wordFloorModifier(width: State<Int>, keepWords: Boolean): Modifier =
    if (keepWords) KeptWordsElement(width) else WordFloorElement(width)

/** Counts the nodes [wordFloorModifier] builds, so a test can tell a kept node from a rebuilt one. */
internal object WordFloorNodes {
    /** Nodes attached, clipping or not. */
    var attached = 0

    /** Of those, the ones that can clip and so draw. */
    var clipping = 0

    /** Nodes handed a different width by a recomposition, and changed in place. */
    var updated = 0
}

/** A text that is never widened: it measures, and has nothing to clip. */
private data class WordFloorElement(val width: State<Int>) : ModifierNodeElement<WordFloorNode>() {
    override fun create() = WordFloorNode(width)

    override fun update(node: WordFloorNode) {
        WordFloorNodes.updated++
        node.width = width
    }

    override fun InspectorInfo.inspectableProperties() {
        name = "wordFloor"
        properties["width"] = width
        properties["keepWords"] = false
    }
}

/** A text laid out no narrower than its longest word, clipped where that is wider than its room. */
private data class KeptWordsElement(val width: State<Int>) : ModifierNodeElement<KeptWordsNode>() {
    override fun create() = KeptWordsNode(width)

    override fun update(node: KeptWordsNode) {
        WordFloorNodes.updated++
        node.width = width
    }

    override fun InspectorInfo.inspectableProperties() {
        name = "wordFloor"
        properties["width"] = width
        properties["keepWords"] = true
    }
}

/** The floor's measure, without a floor: the text is measured as it is given. */
private open class WordFloorNode(var width: State<Int>) : Modifier.Node(), LayoutModifierNode {
    override fun onAttach() {
        WordFloorNodes.attached++
    }

    override fun MeasureScope.measure(measurable: Measurable, constraints: Constraints): MeasureResult {
        val placeable = measurable.measureText(constraints)
        return layout(placeable.width, placeable.height) { placeable.placeRelative(0, 0) }
    }

    override fun IntrinsicMeasureScope.minIntrinsicWidth(measurable: IntrinsicMeasurable, height: Int): Int =
        maxOf(width.value, wholeWordWidth(measurable.minIntrinsicWidth(height)))

    override fun IntrinsicMeasureScope.maxIntrinsicWidth(measurable: IntrinsicMeasurable, height: Int): Int =
        measurable.maxIntrinsicWidth(height).coerceAtMost(WIDEST_LINE)
}

/**
 * The floor's measure and its clip.
 *
 * The clip is taken at the width this layout reports, not at the draw scope's size: the draw
 * may run with the size of the wider text inside it, and clipping to that would clip nothing.
 * A text that fits draws straight through, with no clip.
 */
private class KeptWordsNode(width: State<Int>) : WordFloorNode(width), DrawModifierNode {
    private var clipped = false
    private var shownWidth = 0

    override fun onAttach() {
        super.onAttach()
        WordFloorNodes.clipping++
    }

    override fun MeasureScope.measure(measurable: Measurable, constraints: Constraints): MeasureResult {
        // A text that fits on one line has no word wider than its room.
        val floor = if (constraints.hasBoundedWidth && measurable.maxIntrinsicWidth(constraints.maxHeight) > constraints.maxWidth) {
            maxOf(width.value, wholeWordWidth(measurable.minIntrinsicWidth(constraints.maxHeight)))
        } else {
            0
        }
        val wide = floor > constraints.maxWidth
        val placeable = if (wide) {
            measurable.measure(
                Constraints.fitPrioritizingWidth(constraints.minWidth, floor, constraints.minHeight, constraints.maxHeight),
            )
        } else {
            measurable.measureText(constraints)
        }
        val shown = constraints.constrainWidth(placeable.width)
        val nowClipped = placeable.width > shown
        // The reported size changing redraws the node, but whether it clips can change at
        // the same size: a wider word under the same room.
        if (nowClipped != clipped || (nowClipped && shown != shownWidth)) invalidateDraw()
        clipped = nowClipped
        shownWidth = shown
        return layout(shown, placeable.height) { placeable.placeRelative(0, 0) }
    }

    override fun ContentDrawScope.draw() {
        if (clipped) clipRect(right = shownWidth.toFloat()) { this@draw.drawContent() } else drawContent()
    }
}

/**
 * Lays the text out [width] pixels wide inside the width it is given, from its start, so the
 * word [keepWordsWhole] kept whole is drawn past the end of that width, as CSS draws it.
 */
private class LaidOutAt(private val width: Int) : LayoutModifier {
    override fun MeasureScope.measure(measurable: Measurable, constraints: Constraints): androidx.compose.ui.layout.MeasureResult {
        val placeable = measurable.measure(
            Constraints.fitPrioritizingWidth(
                minOf(constraints.minWidth, width),
                maxOf(width, constraints.minWidth),
                constraints.minHeight,
                constraints.maxHeight,
            ),
        )
        return layout(constraints.constrainWidth(placeable.width), constraints.constrainHeight(placeable.height)) {
            placeable.placeRelative(0, 0)
        }
    }
}

/** The narrowest width of a text that may break anywhere: [width], not its longest token. */
private class MinContentWidth(private val width: State<Int>) : LayoutModifier {
    override fun MeasureScope.measure(measurable: Measurable, constraints: Constraints) =
        measurable.measureText(constraints).let { placeable ->
            layout(placeable.width, placeable.height) { placeable.placeRelative(0, 0) }
        }

    override fun IntrinsicMeasureScope.minIntrinsicWidth(measurable: IntrinsicMeasurable, height: Int): Int = width.value

    override fun IntrinsicMeasureScope.maxIntrinsicWidth(measurable: IntrinsicMeasurable, height: Int): Int =
        measurable.maxIntrinsicWidth(height).coerceAtMost(WIDEST_LINE)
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
