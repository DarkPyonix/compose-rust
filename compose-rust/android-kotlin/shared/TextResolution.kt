package dev.darkpyonix.composerust.foundation

import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.foundation.text.appendInlineContent
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.MultiParagraph
import androidx.compose.ui.text.MultiParagraphIntrinsics
import androidx.compose.ui.text.Placeholder
import androidx.compose.ui.text.PlaceholderVerticalAlign
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.text.style.TextAlign as ComposeTextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow as ComposeOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.isUnspecified
import androidx.compose.ui.unit.sp
import dev.darkpyonix.composerust.design.ResolvedTheme
import kotlin.math.ceil
import dev.darkpyonix.composerust.design.platformDefaultChain
import dev.darkpyonix.composerust.design.platformSansSerifFamily
import dev.darkpyonix.composerust.design.platformUiFamily
import dev.darkpyonix.composerust.protocol.ColorRole
import dev.darkpyonix.composerust.protocol.FontRef
import dev.darkpyonix.composerust.protocol.FontRefRecords
import dev.darkpyonix.composerust.protocol.GenericFamily
import dev.darkpyonix.composerust.protocol.OverflowWrap
import dev.darkpyonix.composerust.protocol.Paint
import dev.darkpyonix.composerust.protocol.PropertyKind
import dev.darkpyonix.composerust.protocol.PropertyValue
import dev.darkpyonix.composerust.protocol.SpanFontFeatureRecords
import dev.darkpyonix.composerust.protocol.SpanFontRecords
import dev.darkpyonix.composerust.protocol.SpanMetric
import dev.darkpyonix.composerust.protocol.TYPE_ROLE_NONE
import dev.darkpyonix.composerust.protocol.TextAlign
import dev.darkpyonix.composerust.protocol.TypeRole
import dev.darkpyonix.composerust.protocol.WordBreak
import dev.darkpyonix.composerust.ui.floatProp
import dev.darkpyonix.composerust.ui.letterSpacingProp
import dev.darkpyonix.composerust.ui.lineHeightEmProp
import dev.darkpyonix.composerust.ui.lineHeightProp
import dev.darkpyonix.composerust.ui.intProp
import dev.darkpyonix.composerust.ui.maxLines
import dev.darkpyonix.composerust.ui.node.Asset
import dev.darkpyonix.composerust.ui.node.AssetCache
import dev.darkpyonix.composerust.ui.node.FontChain
import dev.darkpyonix.composerust.ui.node.FontTracking
import dev.darkpyonix.composerust.ui.node.MissingGlyphFaces
import dev.darkpyonix.composerust.ui.node.PendingFace
import dev.darkpyonix.composerust.ui.node.fontTracking
import dev.darkpyonix.composerust.ui.node.opticalSizeFamily
import dev.darkpyonix.composerust.ui.node.Node
import dev.darkpyonix.composerust.ui.node.systemFontFamily
import dev.darkpyonix.composerust.ui.node.lineBreakOpportunities
import dev.darkpyonix.composerust.ui.overflow
import dev.darkpyonix.composerust.ui.paintProp
import dev.darkpyonix.composerust.ui.role
import dev.darkpyonix.composerust.ui.typeRole

/**
 * Everything that decides how a piece of text is set, wherever it came from.
 *
 * A `Text` node being drawn and a measure request being answered both become one of
 * these, and [resolveText] turns it into what Compose lays out. Measuring and drawing go
 * through that one function on purpose: a measured size is only worth having if it is the
 * size the same text turns out to be on screen, and two functions that each meant to do
 * the same thing would sooner or later disagree about a font, a scale or a break.
 */
internal class TextInput(
    val text: String,
    /** The runs, or empty for none. */
    val runs: List<TextRun>,
    /** The fonts runs name for themselves, by run index. */
    val runFonts: Map<Int, List<FontRef>>,
    /**
     * The OpenType features runs name for themselves, as Compose's `fontFeatureSettings`
     * strings by run index. Taken by a run with or without a role, after the text's own.
     */
    val runFontFeatures: Map<Int, String> = emptyMap(),
    /**
     * The sizes and letter spacing runs set for themselves, by run index. Taken only where
     * the text has no role, and only by a run with no role of its own.
     */
    val runMetrics: Map<Int, SpanMetric> = emptyMap(),
    /**
     * True for text with no rung of the ladder at all, which takes its size, weight,
     * line height, letter spacing and font from its own values and nothing from the
     * design system.
     */
    val noRole: Boolean,
    /** The rung, where the text named one. */
    val role: TypeRole?,
    /** The rung where the text named none and is not [noRole]. */
    val defaultRole: TypeRole = TypeRole.Body,
    val fontSize: Float? = null,
    val fontWeight: Int? = null,
    val italic: Boolean = false,
    val letterSpacing: Float? = null,
    val lineHeight: Float? = null,
    /**
     * The line height as a multiple of the font size, which wins over [lineHeight] where
     * both are there. Null is none.
     */
    val lineHeightEm: Float? = null,
    val maxLines: Int = Int.MAX_VALUE,
    val softWrap: Boolean = true,
    val tabSize: Int = DEFAULT_TAB_SIZE,
    val wordBreak: WordBreak? = null,
    val overflowWrap: OverflowWrap? = null,
    /** Sizes are CSS pixels, which the system's font scale does not enlarge. */
    val absoluteSize: Boolean = false,
    /** The fonts to try, for [noRole] text. Ignored, and reported, where there is a role. */
    val fonts: List<FontRef> = emptyList(),
    /** Drawing only: neither changes a size. */
    val color: Paint? = null,
    val textAlign: TextAlign? = null,
    val overflow: ComposeOverflow = ComposeOverflow.Clip,
    /**
     * The node's OpenType features as Compose's `fontFeatureSettings` string, or null for
     * none. Taken with or without a role: a feature picks a form of the font, not a font.
     */
    val fontFeatures: String? = null,
) {
    companion object {
        const val DEFAULT_TAB_SIZE = 8
        /** What text with no role is set at when it says nothing, as CSS's `medium`. */
        const val NO_ROLE_FONT_SIZE = 14f
        const val NO_ROLE_FONT_WEIGHT = 400
    }
}

/** What Compose is handed to lay the text out, drawn or measured. */
internal class ResolvedText(
    val text: AnnotatedString,
    val style: TextStyle,
    val softWrap: Boolean,
    val maxLines: Int,
    val overflow: ComposeOverflow,
    /** Where each tab sits and how far it advances. Empty where there are no tabs. */
    val placeholders: List<AnnotatedString.Range<Placeholder>>,
    /** The same placeholders, in the form `BasicText` takes them. */
    val inlineContent: Map<String, InlineTextContent>,
    /**
     * The text broken anywhere, for working out the narrowest it can be when a word too
     * long for its line may be broken inside. Null where that is the text itself.
     */
    val minContentText: AnnotatedString?,
    val minContentPlaceholders: List<AnnotatedString.Range<Placeholder>>,
    /** What was wrong with the runs, which were left out, or null where nothing was. */
    val runsProblem: String?,
    /** What was wrong with the fonts, one sentence each, for the caller to report. */
    val problems: List<String>,
    /**
     * What was wrong with the features the runs name, none of which were used, or null
     * where nothing was. The runs themselves are still drawn.
     */
    val runFeaturesProblem: String? = null,
    /**
     * What was wrong with the sizes and letter spacing the runs set, none of which were
     * used, or null where nothing was. The runs themselves are still drawn.
     */
    val runMetricsProblem: String? = null,
    /** Which fonts the text named and is not set in, or null where it is set in all it named. */
    val ignoredFonts: String? = null,
    /**
     * Whether a word wider than its line stays whole and overflows the line, as CSS keeps it
     * with `overflow-wrap: normal` and a `word-break` other than `break-all`. Where false, the
     * word is broken where the line ends, which is what Compose does by itself.
     */
    val keepWords: Boolean = false,
)

/**
 * Turns a [TextInput] into what Compose lays out.
 *
 * [link] makes the annotation a run that is a link carries, for text that is drawn and
 * can be pressed. Measuring passes null: a link changes nothing about a size.
 */
internal fun resolveText(
    input: TextInput,
    theme: ResolvedTheme,
    assets: AssetCache,
    density: Density,
    fontFamilyResolver: FontFamily.Resolver,
    link: ((TextRun) -> LinkAnnotation.Clickable)? = null,
    /**
     * Leaves out what only paints: the colour. Nothing about a size depends on it, and
     * resolving a colour through the design system is the dearest thing done here.
     */
    forMeasure: Boolean = false,
    intrinsicWordBreak: WordBreak? = null,
): ResolvedText {
    val problems = mutableListOf<String>()
    // Sizes are sp. Text in CSS pixels is not given smaller sp to undo the font scale:
    // it is set in a density whose font scale is one (see [textDensity]), which is the only
    // way that stays right where the font scale is not linear.
    fun sized(value: Float): TextUnit = value.sp

    // The families this text's letters are drawn from. For text with no role, its own font
    // list; for text with a role, the theme's, where the theme set the role in a stack.
    // Text with no role that names no font is set in the application's own font where the
    // theme gave one, the way a page with no font-family is set in the browser's default.
    val chain = if (input.noRole) {
        val appFont = theme.fonts[TypeRole.Body]?.takeIf { input.fonts.isEmpty() }
        if (appFont != null) {
            theme.chainFor(appFont) ?: FontChain(listOf(FontChain.Member(appFont, null)))
        } else {
            resolveFontChain(input.fonts, assets, problems)
        }
    } else {
        theme.chainFor(theme.family(input.role ?: input.defaultRole))
    }
    val tracking = if (input.noRole) noRoleTracking(input, chain) else null
    val base = if (input.noRole) {
        TextStyle(
            fontSize = sized(input.fontSize ?: TextInput.NO_ROLE_FONT_SIZE),
            fontWeight = FontWeight(input.fontWeight ?: TextInput.NO_ROLE_FONT_WEIGHT),
            lineHeight = input.lineHeightEm?.em
                ?: input.lineHeight?.let(::sized)
                ?: TextUnit.Unspecified,
            letterSpacing = tracking?.let { sized(it.spacing(input.fontSize ?: TextInput.NO_ROLE_FONT_SIZE)) }
                ?: input.letterSpacing?.let(::sized)
                ?: TextUnit.Unspecified,
            fontFamily = chain?.primary,
            // As CSS sets a line box: every line is exactly its line height, the first and
            // the last included, with the room the glyphs leave split evenly above and
            // below them. Compose's default trims the first line's top and the last line's
            // bottom back to the font's own, so a single line came out at the font's
            // height whatever line height the page asked for.
            lineHeightStyle = LineHeightStyle(LineHeightStyle.Alignment.Center, LineHeightStyle.Trim.None),
        )
    } else {
        val role = input.role ?: input.defaultRole
        val token = theme.type(role)
        TextStyle(
            fontSize = sized(input.fontSize ?: token.size),
            fontWeight = input.fontWeight?.let { FontWeight(it) } ?: FontWeight(token.weight),
            lineHeight = input.lineHeightEm?.em ?: sized(input.lineHeight ?: token.lineHeight),
            letterSpacing = sized(input.letterSpacing ?: token.letterSpacing),
            // A font named for text that has a role is ignored: the theme decides what a
            // rung is written in, and one node cannot say otherwise.
            fontFamily = theme.family(role),
        )
    }
    val requested = base.merge(
        TextStyle(
            color = when {
                forMeasure -> androidx.compose.ui.graphics.Color.Unspecified
                else -> input.color?.let(theme::color) ?: theme.color(ColorRole.OnSurface)
            },
            fontStyle = if (input.italic) FontStyle.Italic else null,
            textAlign = when (input.textAlign) {
                TextAlign.Start -> ComposeTextAlign.Start
                TextAlign.Center -> ComposeTextAlign.Center
                TextAlign.End -> ComposeTextAlign.End
                TextAlign.Justify -> ComposeTextAlign.Justify
                TextAlign.Left -> ComposeTextAlign.Left
                TextAlign.Right -> ComposeTextAlign.Right
                null -> ComposeTextAlign.Unspecified
            },
            // After what the style already asks for, so a tag both name takes the node's
            // value. Null where the node has none, which leaves the style's own.
            fontFeatureSettings = appendFontFeatures(base.fontFeatureSettings, input.fontFeatures),
        ),
    )

    val badRuns = if (input.runs.isEmpty()) null else runsProblem(input.runs, input.text.encodeToByteArray().size)
    val runs = if (badRuns == null) input.runs else emptyList()
    // A table that names a run the text does not have was counted against some other list
    // of runs, so none of it is trusted. Runs that were left out have said so already.
    val badRunFeatures = if (badRuns == null) runFeaturesProblem(input.runFontFeatures, runs.size) else null
    val runFeatures = if (badRuns == null && badRunFeatures == null) input.runFontFeatures else emptyMap()
    // The same for the runs' own sizes and letter spacing.
    val badRunMetrics = if (badRuns == null) runMetricsProblem(input.runMetrics, runs.size) else null
    val runMetrics = if (badRuns == null && badRunMetrics == null) input.runMetrics else emptyMap()
    val mode = when (intrinsicWordBreak ?: input.wordBreak) {
        WordBreak.KeepAll -> BreakMode.KeepAll
        WordBreak.BreakAll -> BreakMode.BreakAll
        WordBreak.Normal, null -> BreakMode.Normal
    }
    fun annotated(splitLongWords: Boolean, into: MutableList<String>) =
        annotate(input, runs, runFeatures, runMetrics, mode, splitLongWords, chain, tracking, theme, assets, density, ::sized, link, into)
    // Last, once every span is in: a face with an optical size axis is set at the size each
    // stretch of letters is drawn at, whatever decided that size, its weight or its family.
    val style = opticalStyle(requested)
    val whole = opticalSpans(annotated(splitLongWords = false, problems), requested, style)
    val wholeTabs = tabStops(whole, style, input.tabSize, density, fontFamilyResolver)
    val softWrap = input.softWrap || lineTooWide(input, whole, style, wholeTabs.first, density, fontFamilyResolver)
    // A word no layout can hold is broken wherever its line ends, whatever the text asked for.
    // Left to itself Skia reads such a word to its end again for each of its lines, so the time
    // grows with the square of its letters, on the thread that draws: 3 seconds for 240,000 of
    // them. With a break allowed after every letter the same lines take milliseconds.
    val split = softWrap && longestWord(input.text) > SHORT_LINE &&
        MultiParagraphIntrinsics(whole, style, wholeTabs.first, density, fontFamilyResolver).minIntrinsicWidth > WIDEST_LINE
    val text = if (split) opticalSpans(annotated(splitLongWords = true, mutableListOf()), requested, style) else whole
    val (placeholders, inline) = if (split) tabStops(text, style, input.tabSize, density, fontFamilyResolver) else wholeTabs

    // Breaking anywhere only matters to the narrowest width: laid out at any width, a word
    // too long for its line is broken inside it already. So the text broken anywhere is
    // made only for that question, and only where the answer differs.
    val anywhere = input.overflowWrap == OverflowWrap.Anywhere && mode != BreakMode.BreakAll
    val minContent = if (anywhere) {
        val broken = annotate(input, runs, runFeatures, runMetrics, BreakMode.BreakAll, split, chain, tracking, theme, assets, density, ::sized, null, mutableListOf())
        opticalSpans(broken, requested, style)
    } else {
        null
    }
    val minContentPlaceholders = minContent
        ?.let { tabStops(it, style, input.tabSize, density, fontFamilyResolver).first }
        ?: emptyList()

    return ResolvedText(
        text = text,
        style = style,
        softWrap = softWrap,
        maxLines = input.maxLines,
        overflow = input.overflow,
        placeholders = placeholders,
        inlineContent = inline,
        minContentText = minContent,
        minContentPlaceholders = minContentPlaceholders,
        runsProblem = badRuns,
        problems = problems,
        ignoredFonts = ignoredFontsProblem(input),
        runFeaturesProblem = badRunFeatures,
        runMetricsProblem = badRunMetrics,
        keepWords = input.softWrap && input.overflowWrap == OverflowWrap.Normal && mode != BreakMode.BreakAll,
    )
}

/**
 * The widest a line of text is laid out, in pixels: the most a layout constraint can say,
 * 18 bits less the two values it keeps for itself.
 */
internal const val WIDEST_LINE = 262_142

/** A line this short is not wider than [WIDEST_LINE] at any size text is read at, so it is not measured. */
private const val SHORT_LINE = 1_024

/**
 * Whether a text that does not wrap has a line wider than a layout can hold. That line is
 * broken after all: cut at the limit, the rest of it could not be read or reached. A text cut
 * to a number of lines is left as it is, because what does not fit it is meant to be cut.
 */
private fun lineTooWide(
    input: TextInput,
    text: AnnotatedString,
    style: TextStyle,
    placeholders: List<AnnotatedString.Range<Placeholder>>,
    density: Density,
    fontFamilyResolver: FontFamily.Resolver,
): Boolean = !input.softWrap && input.maxLines == Int.MAX_VALUE && text.length > SHORT_LINE &&
    MultiParagraphIntrinsics(text, style, placeholders, density, fontFamilyResolver).maxIntrinsicWidth > WIDEST_LINE

/**
 * The density a text is set in: the one it is drawn or measured under, with the font scale
 * taken out for text in CSS pixels, which the system's text size does not enlarge.
 */
internal fun textDensity(input: TextInput, density: Density): Density =
    if (input.absoluteSize && density.fontScale != 1f) Density(density.density, 1f) else density

/** What Compose sets text in where a style names no size. */
private const val COMPOSE_DEFAULT_FONT_SIZE = 14f

/** [size] in sp, [inherited] scaled where it is in em, or [inherited] where it is unset. */
private fun spSize(size: TextUnit, inherited: Float): Float = when {
    size.isSp -> size.value
    size.isEm -> inherited * size.value
    else -> inherited
}

/**
 * [style] with its family set at the optical size of its own size, weight and slant (see
 * [opticalSizeFamily]), or [style] itself where that changes nothing, which is every
 * family but an installed one with an optical size axis.
 *
 * For a style that sets all its letters alike: a field's, or a label's. Text with spans of
 * its own goes through [opticalSpans] as well, because a span can change any of the four.
 */
internal fun opticalStyle(style: TextStyle): TextStyle {
    val family = style.fontFamily
    val optical = opticalSizeFamily(
        family,
        spSize(style.fontSize, COMPOSE_DEFAULT_FONT_SIZE),
        style.fontWeight?.weight ?: FontWeight.Normal.weight,
        style.fontStyle == FontStyle.Italic,
    )
    return if (optical === family) style else style.copy(fontFamily = optical)
}

/**
 * [text] with a span that sets the family at its optical size over every stretch of letters
 * whose family, size, weight or slant its spans change, where that family differs from what
 * the stretch would take from [paragraph], which is [style] at its optical size.
 *
 * A family set at an optical size is one face, right for one weight and slant at one size,
 * so a bold run, an italic run, a run at its role's size and a run in its own installed
 * family each need their own. The stretches are where the spans begin and end, and each is
 * set the way Compose sets it: the paragraph's style, then every span over it in the order
 * they were added, the later winning. Nothing is added where nothing differs, which is all
 * text below the size an axis starts at, so text that has no optical size to set is laid
 * out exactly as it was.
 */
private fun opticalSpans(text: AnnotatedString, style: TextStyle, paragraph: TextStyle): AnnotatedString {
    val spans = text.spanStyles
    if (spans.isEmpty()) return text
    if (spans.none { it.item.fontFamily != null || !it.item.fontSize.isUnspecified || it.item.fontWeight != null || it.item.fontStyle != null }) {
        return text
    }
    val baseSize = spSize(style.fontSize, COMPOSE_DEFAULT_FONT_SIZE)
    val baseWeight = style.fontWeight?.weight ?: FontWeight.Normal.weight
    val baseItalic = style.fontStyle == FontStyle.Italic
    val edges = IntArray(spans.size * 2 + 2)
    edges[0] = 0
    edges[1] = text.length
    for (index in spans.indices) {
        edges[2 + index * 2] = spans[index].start.coerceIn(0, text.length)
        edges[3 + index * 2] = spans[index].end.coerceIn(0, text.length)
    }
    edges.sort()
    var added: MutableList<AnnotatedString.Range<SpanStyle>>? = null
    var from = edges[0]
    for (edge in edges) {
        if (edge == from) continue
        val to = edge
        var family = style.fontFamily
        var ownFamily = false
        var size = baseSize
        var weight = baseWeight
        var italic = baseItalic
        for (span in spans) {
            if (span.start > from || span.end < to) continue
            val item = span.item
            item.fontFamily?.let {
                family = it
                ownFamily = true
            }
            size = spSize(item.fontSize, size)
            item.fontWeight?.let { weight = it.weight }
            item.fontStyle?.let { italic = it == FontStyle.Italic }
        }
        val optical = opticalSizeFamily(family, size, weight, italic)
        val inherited = if (ownFamily) family else paragraph.fontFamily
        if (optical !== inherited) {
            val list = added ?: mutableListOf<AnnotatedString.Range<SpanStyle>>().also { added = it }
            val last = list.lastOrNull()
            // One span over stretches next to each other in the same face, so the shaper
            // sees one run and kerns across where the other spans happen to begin and end.
            if (last != null && last.end == from && last.item.fontFamily === optical) {
                list[list.size - 1] = AnnotatedString.Range(last.item, last.start, to)
            } else {
                list += AnnotatedString.Range(SpanStyle(fontFamily = optical), from, to)
            }
        }
        from = to
    }
    val extra = added ?: return text
    return AnnotatedString.Builder(text).run {
        for (range in extra) addStyle(range.item, range.start, range.end)
        toAnnotatedString()
    }
}

/**
 * How text with no role is tracked: its own letter spacing, with the tracking of the face
 * it is set in added on top. Null where that face has no tracking, which leaves the letter
 * spacing exactly what the text asked for.
 *
 * Apple's text system tracks its faces by their `trak` table at every size, and a browser
 * on a Mac sets text the same way, with CSS `letter-spacing` added to the tracked advances
 * rather than in place of them. So the tracking is added whatever the text's own letter
 * spacing is, including an explicit zero, which is what `letter-spacing: normal` arrives as.
 *
 * Text with a role is not tracked here: its letter spacing is the design system's token
 * for the role, and the Cupertino design system already writes SF's tracking into those
 * tokens by hand (-0.4sp at its 34sp title, for example), so adding the table as well
 * would track that text twice.
 *
 * The size the table is read at is the text's own size, before the font scale or any zoom,
 * which is the CSS pixel size a browser reads it at with no zoom. Measuring and drawing a
 * text see different densities, so reading the table at a scaled size would set the same
 * text at two widths.
 */
internal class TextTracking(
    /** The face the text is set in. */
    val face: FontTracking,
    /** The text's own letter spacing, in sp. */
    val letterSpacing: Float,
) {
    /** The letter spacing, in sp, of letters in [face] at [size] sp. */
    fun spacing(size: Float): Float = letterSpacing + face.table.em(size) * size
}

/**
 * [style]'s letter spacing with the tracking of [family]'s face added, for a field with no
 * role, or null where the face has no tracking or the style is not sized in sp.
 */
internal fun trackedLetterSpacing(style: TextStyle, family: FontFamily?): TextUnit? {
    val size = style.fontSize.takeIf { it.isSp }?.value ?: return null
    val spacing = style.letterSpacing
    if (!spacing.isSp && !spacing.isUnspecified) return null
    val italic = style.fontStyle == FontStyle.Italic
    val face = fontTracking(family, style.fontWeight?.weight ?: TextInput.NO_ROLE_FONT_WEIGHT, italic) ?: return null
    val base = if (spacing.isSp) spacing.value else 0f
    return (base + face.table.em(size) * size).sp
}

private fun noRoleTracking(input: TextInput, chain: FontChain?): TextTracking? {
    val face = fontTracking(chain?.primary, input.fontWeight ?: TextInput.NO_ROLE_FONT_WEIGHT, input.italic) ?: return null
    return TextTracking(face, input.letterSpacing ?: 0f)
}

/**
 * The text's family, as a CSS font list is read: the first candidate that resolves.
 */
internal fun resolveFontFamily(
    refs: List<FontRef>,
    assets: AssetCache,
    problems: MutableList<String>,
): FontFamily = resolveFontChain(refs, assets, problems).primary

/**
 * The candidates that resolve, in order, as a CSS font list is read: the text is set in
 * the first, and a letter it has no glyph for comes from the next one that has it.
 *
 * A registered font asset that is not there is reported and passed over, and a registered
 * stack contributes all of its families. An installed family is asked for by name, and a
 * name the machine does not have is passed over without a report, because a list that
 * names fonts it may not find is what a font list is for. An installed or a generic family
 * takes every letter left, so the list stops there. Nothing resolving is a sans serif.
 * A letter none of them has is looked for in the fallback faces the renderer carries, where
 * it carries any. A font the Host has not sent yet (`LazyAsset`) takes every letter left as
 * well, as a missing glyph, until its bytes arrive.
 */
internal fun resolveFontChain(
    refs: List<FontRef>,
    assets: AssetCache,
    problems: MutableList<String>,
): FontChain {
    val members = ArrayList<FontChain.Member>()
    /** Adds a registered font's families, and says whether the list stops at it. */
    fun add(font: Asset.Font): Boolean {
        val chain = font.chain
        if (chain != null) {
            members += chain.members
            return false
        }
        members += FontChain.Member(font.family, font.face?.hasGlyph)
        return font.face == null
    }
    for (ref in refs) {
        when (ref) {
            is FontRef.Asset -> {
                val font = assets.asset(ref.assetId) as? Asset.Font
                if (font == null) {
                    problems += "font asset ${ref.assetId} is not a registered font; the next font in the list is used"
                    continue
                }
                if (add(font)) break
            }
            // A font the Host has not sent is a candidate all the same. Until its bytes are
            // here it takes every letter that reaches it, drawn as a missing glyph, and asks
            // for them; nothing after it is reached, so no letter falls to the machine's own
            // fonts in the meantime. Once they are here it is what an `Asset` would be.
            is FontRef.LazyAsset -> {
                when (val loaded = assets.asset(ref.assetId)) {
                    null -> {
                        members += FontChain.Member(
                            MissingGlyphFaces.empty,
                            hasGlyph = null,
                            pending = PendingFace(intArrayOf(ref.assetId), assets::want),
                        )
                        break
                    }
                    is Asset.Font -> if (add(loaded)) break
                    else -> {
                        problems += "font asset ${ref.assetId} is not a registered font; the next font in the list is used"
                        continue
                    }
                }
            }
            is FontRef.System -> {
                val family = cssUiFontFamily(ref.name) ?: systemFontFamily(ref.name) ?: continue
                members += platformMember(family)
                break
            }
            is FontRef.Generic -> {
                members += platformMember(genericFontFamily(ref.family))
                break
            }
        }
    }
    if (members.isEmpty()) members += platformMember(platformSansSerifFamily)
    return FontChain(members)
}

/**
 * What each registered font [refs] names is now: the asset under each `Asset` and
 * `LazyAsset` id, or null where there is none.
 *
 * For a widget that keeps the chain it resolved from its font list ([resolveFontList]).
 * Read in composition, so the widget is composed again when one of those ids is registered,
 * released, or registered again with other bytes, and it keys what it keeps on this. Not on
 * how many assets there are: releasing one and registering another in one batch leaves the
 * count as it was and the list naming a font that is gone.
 */
internal fun fontListAssets(refs: List<FontRef>, assets: AssetCache): List<Asset?> = refs.mapNotNull { ref ->
    when (ref) {
        is FontRef.Asset -> ref.assetId
        is FontRef.LazyAsset -> ref.assetId
        is FontRef.System, is FontRef.Generic -> null
    }
}.map(assets::asset)

/** A font list resolved for a widget, and the first thing wrong with it, for the widget to report. */
internal class ResolvedFontList(val chain: FontChain, val problem: String?)

/**
 * [resolveFontChain] for a widget that keeps the result: the chain, and what was wrong with
 * the list, which the widget reports as a `Text` reports its own. A text field and a code
 * editor resolve their lists here, so a font that is not there is said the same way
 * whichever widget named it.
 */
internal fun resolveFontList(refs: List<FontRef>, assets: AssetCache): ResolvedFontList {
    val problems = mutableListOf<String>()
    val chain = resolveFontChain(refs, assets, problems)
    return ResolvedFontList(chain, problems.firstOrNull())
}

/**
 * The chain member for an installed or a generic [family].
 *
 * On platforms with system fonts ([platformDefaultChain] is null), the family's letters are
 * not known here, so it takes every letter that reaches it and lets the machine fall back.
 * Where the renderer carries its own default family and fallback faces, the default family
 * reuses [platformDefaultChain]'s member, and other generic or named families share its
 * glyph check so symbols it lacks still reach the bundled fallback faces.
 */
private fun platformMember(family: FontFamily): FontChain.Member {
    val default = platformDefaultChain?.members?.first() ?: return FontChain.Member(family, null)
    return if (default.family === family) default else FontChain.Member(family, default::has)
}

/**
 * CSS's `ui-serif`, `ui-sans-serif`, `ui-monospace` and `ui-rounded`: the faces this
 * platform writes its own interface in, in each of those styles, and the two older names
 * for `system-ui` below. Null for any other name, and for a `ui-` name this platform has no face for, which a font list passes over as a
 * browser does.
 *
 * They arrive as installed family names, because that is what a CSS list leaves them as,
 * but no machine has a family called `ui-monospace`. Apple's platforms have one under a
 * private name (SF Mono, New York, SF Rounded), and asking for that name by the same route
 * as any installed family answers only where it really exists, so elsewhere the name falls
 * to the platform's own generic face of the same kind. There is no rounded interface face
 * outside Apple's platforms, so `ui-rounded` is not found there and the list moves on.
 *
 * `-apple-system` and `BlinkMacSystemFont` are read the same way, as `system-ui`. They are
 * the names pages wrote for the system face before `system-ui` existed, and Safari and
 * Chromium still read them as it. No machine has a family by either name, so asked for as
 * installed families they were passed over, and a list such as `-apple-system,
 * BlinkMacSystemFont, sans-serif` fell to `sans-serif`: the same letters, but set without
 * the tracking the interface face is set with. Matched without regard to case, as CSS
 * matches family names.
 */
internal fun cssUiFontFamily(name: String): FontFamily? = when (name.lowercase()) {
    "ui-sans-serif", "-apple-system", "blinkmacsystemfont" -> platformUiFamily
    "ui-serif" -> systemFontFamily(".AppleSystemUIFontSerif") ?: FontFamily.Serif
    "ui-monospace" -> systemFontFamily(".AppleSystemUIFontMonospaced") ?: FontFamily.Monospace
    "ui-rounded" -> systemFontFamily(".AppleSystemUIFontRounded")
    else -> null
}

/**
 * What is ignored about the fonts [input] names, or null where nothing is.
 *
 * Text with a type role is set in the theme's font for that role, and so is a run with a
 * role of its own. A font list sent for either is thrown away, which a Host has no way to
 * see on screen beyond letters in the wrong face, so it is said. Text that sends no type
 * role at all has the role [TextInput.defaultRole], not no role: naming fonts is not
 * enough, the text has to say it has no role as well.
 */
internal fun ignoredFontsProblem(input: TextInput): String? {
    if (input.noRole) {
        val runs = input.runs.withIndex()
            .filter { (index, run) -> run.role != null && input.runFonts.containsKey(index) }
            .map { it.index }
        if (runs.isEmpty()) return null
        return "run ${runs.joinToString()} names fonts and a type role; a run with a role is set in the theme's font for it, so its fonts are ignored"
    }
    val nodeFonts = input.fonts.isNotEmpty()
    val runFonts = input.runFonts.isNotEmpty()
    if (!nodeFonts && !runFonts) return null
    val named = when {
        nodeFonts && runFonts -> "a font list and run fonts"
        nodeFonts -> "a font list"
        else -> "run fonts"
    }
    val role = input.role?.let { "the type role $it" }
        ?: "no type role, which is the role ${input.defaultRole}"
    return "$named for text with $role: ignored, because text with a role is set in the theme's font for it. " +
        "Send the type role None for text set in its own fonts"
}

/** Which installed family each generic name is, which is the platform's answer. */
internal fun genericFontFamily(family: GenericFamily): FontFamily = when (family) {
    GenericFamily.SystemUi -> platformUiFamily
    GenericFamily.SansSerif -> platformSansSerifFamily
    GenericFamily.Serif -> FontFamily.Serif
    GenericFamily.Monospace -> FontFamily.Monospace
}

/** Where lines may break, beyond where the language itself allows. */
internal enum class BreakMode { Normal, KeepAll, BreakAll }

/** Keeps two letters on one line: CSS `keep-all` between letters of a CJK word. */
private const val WORD_JOINER = '⁠'

/** Lets a line break between two letters: CSS `break-all`. */
private const val ZERO_WIDTH_SPACE = '​'

/**
 * The text with invisible characters put where a break is forbidden or allowed, and where
 * each of the original characters ended up. Both characters are default ignorable, so
 * they take no width and are never drawn: they only change where a line can end.
 *
 * The platform's own line breaking is what decides everything else. It breaks Korean
 * between syllables, which is CSS `normal`, so `keep-all` is the one that has to be asked
 * for, and it differs from platform to platform in ways that this does not.
 */
internal class BrokenText(
    val text: String,
    private val map: IntArray?,
    /** The characters that were put in between the letters, or an empty string where none was. */
    private val inserted: String = "",
) {
    /**
     * [laidOut], which is [text] with its styles, with the characters that were put in marked
     * ([STEERS_LAYOUT]). [original] is the string the Host sent. Where it holds one of them
     * itself, the mark leaves that one out.
     */
    fun marked(laidOut: AnnotatedString, original: String): AnnotatedString {
        if (text.length == original.length) return laidOut
        return AnnotatedString.Builder(laidOut).apply {
            var from = 0
            for (own in original.indices) {
                if (original[own] !in inserted) continue
                val at = position(own)
                if (from < at) addStringAnnotation(STEERS_LAYOUT, inserted, from, at)
                from = at + 1
            }
            if (from < text.length) addStringAnnotation(STEERS_LAYOUT, inserted, from, text.length)
        }.toAnnotatedString()
    }

    /** Where character [index] of the original string is in [text]. */
    fun position(index: Int): Int = map?.get(index) ?: index

    /**
     * The offset in the original string that offset [index] of [text] stands for. The two
     * offsets on either side of an inserted character stand for the same one: the character
     * takes no width, so both are the same place on screen.
     */
    fun original(index: Int): Int {
        val map = map ?: return index
        // The first original offset at or after [index]; the map only grows.
        var low = 0
        var high = map.size - 1
        while (low < high) {
            val middle = (low + high) ushr 1
            if (map[middle] < index) low = middle + 1 else high = middle
        }
        return low
    }
}

/**
 * [laidOut] without the characters [breakText] put in to steer line breaking, its spans kept:
 * what a reader is told and what a test finds by name. [original] is the string the Host sent.
 * A character of [laidOut] that is not the next one of [original] was put in, and only one of
 * the two invisible characters ever is.
 */
internal fun spokenText(laidOut: AnnotatedString, original: String): AnnotatedString {
    if (laidOut.text == original) return laidOut
    // Without the marks first: each piece below would carry a copy of them.
    return unmarked(laidOut).withoutInserted(original) ?: laidOut
}

private fun unmarked(text: AnnotatedString): AnnotatedString =
    text.flatMapAnnotations { if (it.tag == STEERS_LAYOUT) emptyList() else listOf(it) }

/** This text with only the characters of [original], or null where it holds others than those put in. */
private fun AnnotatedString.withoutInserted(original: String): AnnotatedString? {
    val laidOut = this
    val out = AnnotatedString.Builder(laidOut.length)
    var next = 0
    var keptFrom = 0
    for (index in laidOut.indices) {
        val char = laidOut[index]
        if (next < original.length && char == original[next]) {
            next++
        } else if (char == WORD_JOINER || char == ZERO_WIDTH_SPACE || char == LINE_SEPARATOR) {
            if (keptFrom < index) out.append(laidOut.subSequence(keptFrom, index))
            keptFrom = index + 1
        } else {
            // Something else changed the string (an inline placeholder); say it as laid out.
            return null
        }
    }
    if (keptFrom < laidOut.length) out.append(laidOut.subSequence(keptFrom, laidOut.length))
    return out.toAnnotatedString()
}

/**
 * Marks the characters that were put into a text to steer where its lines end, so that a copy
 * can leave them out. The annotation is those characters, and every one of them in the range
 * was put in. One mark spans a whole text, rather than one for each of its letters.
 */
internal const val STEERS_LAYOUT = "org.thisisthepy.compose.steersLayout"

/**
 * What a copy of [selected] puts on the clipboard, one text to a line as Compose gathers them,
 * or null where nothing was put into them and Compose's own copy is right.
 */
internal fun copiedText(selected: List<AnnotatedString>): String? {
    if (selected.none { it.hasStringAnnotations(STEERS_LAYOUT, 0, it.length) }) return null
    return selected.dropLastWhile { it.isEmpty() }.joinToString("\n") { text ->
        val inserted = BooleanArray(text.length)
        for (mark in text.getStringAnnotations(STEERS_LAYOUT, 0, text.length)) {
            for (at in mark.start until mark.end) if (text[at] in mark.item) inserted[at] = true
        }
        buildString(text.length) { text.forEachIndexed { at, char -> if (!inserted[at]) append(char) } }
    }
}

/** Ends a line where [keepWordsWhole] fitted one. */
private const val LINE_SEPARATOR = '\u2028'

/** A text whose lines [keepWordsWhole] fitted, and the width to lay it out at. */
internal class KeptWords(
    /** The text with a line separator at the end of every line that does not end by itself. */
    val resolved: ResolvedText,
    /** The width, in pixels, every line fits: the line's own width, or the widest word's. */
    val layoutWidth: Int,
)

/**
 * The lines of [resolved] at [maxWidth] pixels, set the way CSS sets them where a word wider
 * than its line is not broken inside: each line takes every word that fits, and a word wider
 * than the line has a line of its own and overflows it. Null where that is what laying the
 * text out at [maxWidth] does anyway, which is whenever its widest word fits.
 *
 * Laid out at [maxWidth], Compose would break the wide word where the line ends. Laid out at
 * the wide word's width, the other lines would take more words than fit. So the lines are
 * fitted here, at the line breaker's own opportunities and with the widths of an unbroken
 * layout, and each one is ended with a line separator; laid out at [KeptWords.layoutWidth]
 * the text then breaks exactly there. The separators steer the layout only: [spokenText]
 * leaves them out, as it does the joiners [breakText] puts in.
 *
 * Text with right to left letters is left to Compose: the widths here are read along one
 * direction. So is text wider on one line than a layout can hold ([WIDEST_LINE]), a word of
 * 20,000 letters for one: there is no unbroken layout to read the widths from, and Compose
 * breaks the word where its line ends.
 */
internal fun keepWordsWhole(
    resolved: ResolvedText,
    maxWidth: Int,
    density: Density,
    fontFamilyResolver: FontFamily.Resolver,
): KeptWords? {
    if (!resolved.keepWords || maxWidth == Constraints.Infinity) return null
    val string = resolved.text.text
    val intrinsics = MultiParagraphIntrinsics(resolved.text, resolved.style, resolved.placeholders, density, fontFamilyResolver)
    if (intrinsics.minIntrinsicWidth <= maxWidth || string.any(::rightToLeft)) return null
    if (intrinsics.maxIntrinsicWidth >= WIDEST_LINE) return null
    val unbroken = MultiParagraph(
        intrinsics,
        Constraints.fitPrioritizingWidth(0, ceil(intrinsics.maxIntrinsicWidth).toInt() + 1, 0, Constraints.Infinity),
    )
    fun x(offset: Int): Float = unbroken.getHorizontalPosition(offset, usePrimaryDirection = true)
    // How wide a line from [from] to [to] is: the spaces it ends with hang past its end.
    fun width(from: Int, to: Int): Float {
        var end = to
        while (end > from && string[end - 1].isWhitespace()) end--
        return if (end == from) 0f else kotlin.math.abs(x(end) - x(from))
    }
    val breaks = ArrayList<Int>()
    // Taken from the words themselves, without the space after them. The paragraph's own
    // narrowest width counts that space in, and the text would be laid out that much wider
    // than its widest word.
    var widest = 0f
    var start = 0
    // The farthest opportunity the line from [start] reaches within [maxWidth], or -1.
    var fits = -1
    val ends = lineBreakOpportunities(string)
    var index = 0
    while (index < ends.size) {
        val end = ends[index]
        val ended = string[end - 1].let { it == '\n' || it == '\r' || it == LINE_SEPARATOR || it == '\u2029' }
        val wide = width(start, end)
        when {
            wide <= maxWidth -> {
                if (ended) { start = end; fits = -1 } else fits = end
                index++
            }
            fits > start -> {
                breaks += fits
                start = fits
                fits = -1
            }
            else -> {
                // A word wider than the line: alone on it, and whole.
                widest = maxOf(widest, wide)
                if (!ended && end < string.length) breaks += end
                start = end
                fits = -1
                index++
            }
        }
    }
    val fitted = if (breaks.isEmpty()) {
        resolved
    } else {
        val text = AnnotatedString.Builder(string.length + breaks.size).run {
            var from = 0
            for (at in breaks) {
                append(resolved.text.subSequence(from, at))
                append(LINE_SEPARATOR)
                addStringAnnotation(STEERS_LAYOUT, LINE_SEPARATOR.toString(), length - 1, length)
                from = at
            }
            append(resolved.text.subSequence(from, string.length))
            toAnnotatedString()
        }
        // An offset of the text moves by the separators put in before it.
        fun moved(offset: Int, upTo: Boolean): Int = offset + breaks.count { if (upTo) it < offset else it <= offset }
        ResolvedText(
            text = text,
            style = resolved.style,
            softWrap = resolved.softWrap,
            maxLines = resolved.maxLines,
            overflow = resolved.overflow,
            placeholders = resolved.placeholders.map {
                AnnotatedString.Range(it.item, moved(it.start, upTo = false), moved(it.end, upTo = true))
            },
            inlineContent = resolved.inlineContent,
            minContentText = resolved.minContentText,
            minContentPlaceholders = resolved.minContentPlaceholders,
            runsProblem = resolved.runsProblem,
            problems = resolved.problems,
            runFeaturesProblem = resolved.runFeaturesProblem,
            ignoredFonts = resolved.ignoredFonts,
            keepWords = true,
        )
    }
    return KeptWords(fitted, maxOf(maxWidth, ceil(widest).toInt()))
}

/** A letter of a script written right to left: Hebrew, Arabic, Syriac, Thaana and their forms. */
private fun rightToLeft(char: Char): Boolean {
    val code = char.code
    return code in 0x0590..0x08FF || code in 0xFB1D..0xFDFF || code in 0xFE70..0xFEFF
}

/**
 * [text] with the breaks [mode] asks for. With [splitLongWords] a word of more than
 * [SHORT_LINE] letters may break after any of them, whatever the mode.
 */
internal fun breakText(text: String, mode: BreakMode, splitLongWords: Boolean = false): BrokenText {
    if ((mode == BreakMode.Normal && !splitLongWords) || text.length < 2) return BrokenText(text, null)
    val inserted = if (mode == BreakMode.KeepAll) WORD_JOINER else ZERO_WIDTH_SPACE
    // Where the word at hand ends, and whether it is a long one.
    var wordEnd = 0
    var long = false
    val out = StringBuilder(text.length + text.length / 2)
    val map = IntArray(text.length + 1)
    for (index in text.indices) {
        map[index] = out.length
        val current = text[index]
        out.append(current)
        if (splitLongWords && index >= wordEnd) {
            wordEnd = index + 1
            while (wordEnd < text.length && !text[wordEnd].isWhitespace()) wordEnd++
            long = wordEnd - index > SHORT_LINE
        }
        val next = text.getOrNull(index + 1) ?: continue
        if (long && index + 1 < wordEnd) {
            if (separable(current, next)) out.append(ZERO_WIDTH_SPACE)
            continue
        }
        val insert = when (mode) {
            BreakMode.KeepAll -> letter(current) && letter(next) && (cjk(current) || cjk(next))
            BreakMode.BreakAll -> letter(current) && letter(next) && !joinedJamo(current, next)
            BreakMode.Normal -> false
        }
        if (insert) out.append(inserted)
    }
    map[text.length] = out.length
    return BrokenText(out.toString(), map, if (splitLongWords) "$inserted$ZERO_WIDTH_SPACE" else inserted.toString())
}

/** The number of letters in the longest stretch of [text] with no space in it. */
private fun longestWord(text: String): Int {
    var longest = 0
    var from = 0
    for (index in 0..text.length) {
        if (index == text.length || text[index].isWhitespace()) {
            longest = maxOf(longest, index - from)
            from = index + 1
        }
    }
    return longest
}

/** Whether a line may end between two characters and leave each whole: no accent or joined emoji is torn apart. */
private fun separable(current: Char, next: Char): Boolean = when {
    current.isSurrogate() || next.isSurrogate() -> false
    joinedJamo(current, next) -> false
    else -> !partOfALetter(current.category, before = true) && !partOfALetter(next.category, before = false)
}

/** A mark belongs to the letter before it, and a format character, a joiner for one, to both sides. */
private fun partOfALetter(category: CharCategory, before: Boolean): Boolean = category == CharCategory.FORMAT ||
    (!before && (category == CharCategory.NON_SPACING_MARK || category == CharCategory.COMBINING_SPACING_MARK || category == CharCategory.ENCLOSING_MARK))

/** A letter or digit, whole: half of a surrogate pair is never split from the other. */
private fun letter(char: Char): Boolean = !char.isSurrogate() && char.isLetterOrDigit()

/** Hangul, the CJK ideographs, and the two kana. */
private fun cjk(char: Char): Boolean {
    val code = char.code
    return code in 0xAC00..0xD7A3 || code in 0x1100..0x11FF || code in 0x3130..0x318F ||
        code in 0x4E00..0x9FFF || code in 0x3400..0x4DBF || code in 0x3040..0x30FF
}

/** Conjoining jamo that make one syllable together, which a break would tear apart. */
private fun joinedJamo(first: Char, second: Char): Boolean =
    first.code in 0x1100..0x11FF && second.code in 0x1100..0x11FF

/** The text and its runs, with the breaks [mode] asks for, as one annotated string. */
private fun annotate(
    input: TextInput,
    runs: List<TextRun>,
    /** The features of the runs that name any, by index into [runs]. */
    runFeatures: Map<Int, String>,
    /** The sizes and letter spacing of the runs that set any, by index into [runs]. */
    runMetrics: Map<Int, SpanMetric>,
    mode: BreakMode,
    splitLongWords: Boolean,
    chain: FontChain?,
    tracking: TextTracking?,
    theme: ResolvedTheme,
    assets: AssetCache,
    density: Density,
    sized: (Float) -> TextUnit,
    link: ((TextRun) -> LinkAnnotation.Clickable)?,
    problems: MutableList<String>,
): AnnotatedString {
    val broken = breakText(input.text, mode, splitLongWords)
    val hasTabs = broken.text.indexOf('\t') >= 0
    // Letters the text's first family lacks, set in the family of its chain that has them.
    // Added before the runs, so a run that names its own font sets its letters in that.
    val fallback = chain?.spans(broken.text).orEmpty()
    // Letters the tracked face has no glyph for come from a face its tracking is not for.
    val untracked = tracking?.face?.untracked(broken.text)
    val hasUntracked = untracked != null && untracked.isNotEmpty()
    if (runs.isEmpty() && !hasTabs && fallback.isEmpty() && !hasUntracked) return broken.marked(AnnotatedString(broken.text), input.text)
    val utf8 = if (runs.isEmpty()) null else input.text.encodeToByteArray()
    val laidOut = buildAnnotatedString {
        // Tabs become placeholders, each standing in place of its own character, so the
        // string keeps its length and every run still covers what it covered.
        var tab = 0
        for (char in broken.text) {
            if (char == '\t') {
                appendInlineContent(tabId(tab++), "\t")
            } else {
                append(char)
            }
        }
        for (span in fallback) addStyle(span.item, span.start, span.end)
        if (utf8 != null) runs.forEachIndexed { index, run ->
            val from = broken.position(utf8.decodeToString(0, run.start).length)
            val to = broken.position(utf8.decodeToString(0, run.start + run.length).length)
            // A run of text with no role may name its own font. Where the text has a
            // role, or the run does, the font is the theme's.
            val runChain = input.runFonts[index]
                ?.takeIf { input.noRole && run.role == null }
                ?.let { resolveFontChain(it, assets, problems) }
            // A run of text with no role may set its own size and letter spacing too, and
            // here as well the role wins where the run has one. NaN leaves either to the text.
            val metric = runMetrics[index]?.takeIf { input.noRole && run.role == null }
            val metricSize = metric?.fontSize?.takeUnless { it.isNaN() }
            val metricSpacing = metric?.letterSpacing?.takeUnless { it.isNaN() }
            val spacing = when {
                metricSpacing != null -> metricSpacing
                input.noRole -> runSpacing(input, run, runChain, tracking, theme, metricSize)
                else -> null
            }
            // A span's features replace the paragraph's for its letters, they are not added
            // to them. So a run that names features is given the text's as well, with its
            // own after them, where a tag both name takes the run's value. A run that names
            // none sets nothing and is drawn with the text's.
            val features = runFeatures[index]?.let { appendFontFeatures(input.fontFeatures, it) }
            val style = spanStyle(
                run,
                runChain?.primary,
                theme,
                sized,
                spacing?.let(sized) ?: TextUnit.Unspecified,
                features,
                metricSize?.let(sized),
            )
            addStyle(style, from, to)
            runChain?.spans(broken.text.substring(from, to))?.forEach { span ->
                addStyle(span.item, from + span.start, from + span.end)
            }
            if (link != null && run.handlerId != 0L) addLink(link(run), from, to)
        }
        // After the runs, so a letter drawn from a fallback face inside a run is untracked too.
        if (hasUntracked) {
            val spacing = SpanStyle(letterSpacing = sized(tracking!!.letterSpacing))
            for (at in untracked!!.indices step 2) addStyle(spacing, untracked[at], untracked[at + 1])
        }
    }
    return broken.marked(laidOut, input.text)
}

/**
 * The letter spacing, in sp, of a run of text with no role whose tracking differs from the
 * text's, or null where the run is tracked as the text is.
 *
 * A run set in fonts of its own is tracked by its own first face, or not at all where that
 * face has no table. A run with a role is set at the role's size, and the table gives a
 * different value at a different size.
 */
private fun runSpacing(
    input: TextInput,
    run: TextRun,
    runChain: FontChain?,
    tracking: TextTracking?,
    theme: ResolvedTheme,
    /** The size the run set for itself, which it is tracked at in place of the text's. */
    ownSize: Float? = null,
): Float? {
    val size = ownSize ?: run.role?.let { theme.type(it).size } ?: input.fontSize ?: TextInput.NO_ROLE_FONT_SIZE
    if (runChain != null) {
        val weight = if (run.bold) FontWeight.Bold.weight else input.fontWeight ?: TextInput.NO_ROLE_FONT_WEIGHT
        val face = fontTracking(runChain.primary, weight, input.italic || run.italic)
        if (face == null && tracking == null) return null
        val letterSpacing = input.letterSpacing ?: 0f
        return letterSpacing + (face?.table?.em(size)?.times(size) ?: 0f)
    }
    // A run at the text's own size is tracked as the text is, by the text's style.
    if (tracking == null || (run.role == null && ownSize == null)) return null
    return tracking.spacing(size)
}

/**
 * The Compose style of one span record. Measuring and drawing both build their spans here,
 * so what a span changes about its letters is decided in one place and the two cannot
 * drift apart.
 */
private fun spanStyle(
    run: TextRun,
    family: FontFamily?,
    theme: ResolvedTheme,
    sized: (Float) -> TextUnit,
    letterSpacing: TextUnit = TextUnit.Unspecified,
    fontFeatures: String? = null,
    /** The size a run of text with no role set for itself, which no role can then give. */
    fontSize: TextUnit? = null,
): SpanStyle {
    return SpanStyle(
        color = run.color?.let(theme::color) ?: androidx.compose.ui.graphics.Color.Unspecified,
        // Behind this run's letters only, line by line where it wraps. The line's
        // own background is the node's, and this is the part of it that changed.
        background = runBackground(run, theme),
        fontWeight = if (run.bold) FontWeight.Bold else null,
        fontStyle = if (run.italic) FontStyle.Italic else null,
        fontSize = run.role?.let { sized(theme.type(it).size) } ?: fontSize ?: TextUnit.Unspecified,
        fontFamily = family,
        letterSpacing = letterSpacing,
        fontFeatureSettings = fontFeatures,
        textDecoration = when {
            run.underline && run.strikethrough ->
                TextDecoration.combine(listOf(TextDecoration.Underline, TextDecoration.LineThrough))
            run.underline -> TextDecoration.Underline
            run.strikethrough -> TextDecoration.LineThrough
            else -> null
        },
    )
}

private fun tabId(index: Int): String = "compose-rust-tab-$index"

/**
 * One placeholder per tab, as wide as it takes to reach the next tab stop.
 *
 * The stops are [tabSize] spaces of the text's own font apart, as CSS `tab-size` puts
 * them, and a tab advances to the next one after whatever comes before it on its line. A
 * tab that would advance less than half a space goes on to the stop after, as CSS has it.
 * Only the side that measures the letters can work this out, which is why a Host cannot
 * expand tabs into spaces in a proportional font.
 *
 * "Its line" is the line the text starts it on, counted from the last newline. Text that
 * wraps before a tab puts the tab's stops where the unwrapped line would have them, which
 * is right for `pre` and as close as a layout that has not happened yet can get otherwise.
 */
private fun tabStops(
    text: AnnotatedString,
    style: TextStyle,
    tabSize: Int,
    density: Density,
    fontFamilyResolver: FontFamily.Resolver,
): Pair<List<AnnotatedString.Range<Placeholder>>, Map<String, InlineTextContent>> {
    if (text.text.indexOf('\t') < 0) return emptyList<AnnotatedString.Range<Placeholder>>() to emptyMap()
    // Positions inside a laid out line rather than intrinsic widths: an intrinsic width is
    // rounded up to a whole pixel and leaves out trailing spaces, and either would move every
    // stop after it.
    val space = startOf(AnnotatedString("  "), 1, emptyList(), style, density, fontFamilyResolver)
    val stop = space * (if (tabSize > 0) tabSize else TextInput.DEFAULT_TAB_SIZE)
    val placeholders = mutableListOf<AnnotatedString.Range<Placeholder>>()
    val inline = mutableMapOf<String, InlineTextContent>()
    var tab = 0
    for (index in text.text.indices) {
        if (text.text[index] != '\t') continue
        val lineStart = text.text.lastIndexOf('\n', index - 1) + 1
        val before = placeholders
            .filter { it.start >= lineStart }
            .map { AnnotatedString.Range(it.item, it.start - lineStart, it.end - lineStart) }
        val prefix = startOf(
            text.subSequence(lineStart, index + 1),
            index - lineStart,
            before,
            style,
            density,
            fontFamilyResolver,
        )
        var advance = if (stop > 0f) stop - (prefix % stop) else space
        if (advance < space / 2f) advance += stop
        val placeholder = Placeholder(
            width = with(density) { advance.toSp() },
            height = 0.sp,
            placeholderVerticalAlign = PlaceholderVerticalAlign.AboveBaseline,
        )
        placeholders += AnnotatedString.Range(placeholder, index, index + 1)
        inline[tabId(tab++)] = InlineTextContent(placeholder) {}
    }
    return placeholders to inline
}

/** Where character [offset] of [text] starts, laid out on one line. */
private fun startOf(
    text: AnnotatedString,
    offset: Int,
    placeholders: List<AnnotatedString.Range<Placeholder>>,
    style: TextStyle,
    density: Density,
    fontFamilyResolver: FontFamily.Resolver,
): Float {
    if (offset <= 0) return 0f
    val intrinsics = MultiParagraphIntrinsics(text, style, placeholders, density, fontFamilyResolver)
    val paragraph = MultiParagraph(
        intrinsics,
        Constraints.fitPrioritizingWidth(0, ceil(intrinsics.maxIntrinsicWidth).toInt() + 1, 0, Constraints.Infinity),
    )
    return paragraph.getHorizontalPosition(offset, usePrimaryDirection = true)
}

/**
 * The properties a `Text` node's [TextInput] is read from. [textInput] keeps the value each
 * of them held when it last built one, and builds again only when one of them holds another.
 */
private val TEXT_INPUT_PROPERTIES = arrayOf(
    PropertyKind.Text,
    PropertyKind.Spans,
    PropertyKind.SpanFonts,
    PropertyKind.TypeRole,
    PropertyKind.FontSize,
    PropertyKind.FontWeight,
    PropertyKind.LetterSpacing,
    PropertyKind.LineHeight,
    PropertyKind.MaxLines,
    PropertyKind.SoftWrap,
    PropertyKind.TabSize,
    PropertyKind.WordBreak,
    PropertyKind.OverflowWrap,
    PropertyKind.AbsoluteSize,
    PropertyKind.Font,
    PropertyKind.Color,
    PropertyKind.TextAlign,
    PropertyKind.Overflow,
)

/**
 * The [TextInput] a node last gave, and everything it was read from.
 *
 * Reading a text's input decodes its runs and its fonts and builds a dozen objects, and
 * the text is read on every composition of it. Kept here, a composition in which nothing
 * the text is set from has changed reads the same input again and allocates nothing.
 */
internal class TextInputCache {
    /** What each of [TEXT_INPUT_PROPERTIES] held, by position, compared by identity. */
    val sources = arrayOfNulls<PropertyValue>(TEXT_INPUT_PROPERTIES.size)
    var spanFontFeatures: Map<Int, String>? = null
    var spanMetrics: Map<Int, SpanMetric>? = null
    var fontFeatures: String? = null
    var inheritedStyle: dev.darkpyonix.composerust.ui.node.InheritedTextStyle? = null

    /** Null until the first read, and while a read that found a change is building. */
    var input: TextInput? = null
}

/**
 * What a `Text` node says about how it is set, read off its properties.
 *
 * The same instance comes back for as long as none of what it was read from has changed,
 * so a text read on every composition allocates nothing when it stays as it was. Every
 * property is still read on every call, so a composition that reads the text is told of a
 * change to any of them exactly as it would be if the input were built each time.
 */
internal fun Node.textInput(
    inheritedStyle: dev.darkpyonix.composerust.ui.node.InheritedTextStyle? = null,
): TextInput {
    val cache = textInputCache ?: TextInputCache().also { textInputCache = it }
    val sources = cache.sources
    var changed = false
    for (index in TEXT_INPUT_PROPERTIES.indices) {
        val value = property(TEXT_INPUT_PROPERTIES[index])
        if (value !== sources[index]) {
            sources[index] = value
            changed = true
        }
    }
    // All made when their property arrived and kept on the node. Never read from the
    // bytes here: a table that was refused stays refused.
    val spanFeatures = spanFontFeatures
    val metrics = spanMetrics
    val features = fontFeatures
    val kept = cache.input
    if (!changed && kept != null && spanFeatures === cache.spanFontFeatures &&
        metrics === cache.spanMetrics && features === cache.fontFeatures && inheritedStyle == cache.inheritedStyle
    ) {
        return kept
    }
    // Cleared first, so a build that throws leaves nothing to be taken for current.
    cache.input = null
    val input = buildTextInput(inheritedStyle, spanFeatures, metrics, features)
    cache.spanFontFeatures = spanFeatures
    cache.spanMetrics = metrics
    cache.fontFeatures = features
    cache.inheritedStyle = inheritedStyle
    cache.input = input
    return input
}

/**
 * The input built afresh. Reads no property outside [TEXT_INPUT_PROPERTIES]: one read here
 * and missing there is a change [textInput] would never see.
 */
private fun Node.buildTextInput(
    inheritedStyle: dev.darkpyonix.composerust.ui.node.InheritedTextStyle?,
    spanFeatures: Map<Int, String>?,
    metrics: Map<Int, SpanMetric>?,
    features: String?,
): TextInput {
    val blob = (property(PropertyKind.Spans) as? PropertyValue.Bytes)?.value
    val decoded = blob?.let(::decodeRuns)
    val noRole = (property(PropertyKind.TypeRole) as? PropertyValue.Integer)?.value == TYPE_ROLE_NONE.toLong()
    return TextInput(
        text = text(PropertyKind.Text),
        runs = decoded ?: emptyList(),
        runFonts = bytes(PropertyKind.SpanFonts)?.let(SpanFontRecords::decodeBlob) ?: emptyMap(),
        runFontFeatures = spanFeatures ?: emptyMap(),
        runMetrics = metrics ?: emptyMap(),
        noRole = noRole,
        role = if (noRole) null else (typeRole() ?: inheritedStyle?.typeRole),
        fontSize = floatProp(PropertyKind.FontSize),
        fontWeight = intProp(PropertyKind.FontWeight)?.toInt() ?: inheritedStyle?.fontWeight,
        letterSpacing = letterSpacingProp(),
        lineHeight = lineHeightProp(),
        lineHeightEm = lineHeightEmProp(),
        maxLines = maxLines(),
        softWrap = (property(PropertyKind.SoftWrap) as? PropertyValue.Bool)?.value != false,
        tabSize = intProp(PropertyKind.TabSize)?.toInt() ?: TextInput.DEFAULT_TAB_SIZE,
        wordBreak = role(PropertyKind.WordBreak, WordBreak.entries.toTypedArray()),
        overflowWrap = role(PropertyKind.OverflowWrap, OverflowWrap.entries.toTypedArray()),
        absoluteSize = when (val value = property(PropertyKind.AbsoluteSize)) {
            is PropertyValue.Bool -> value.value
            is PropertyValue.Integer -> value.value != 0L
            else -> false
        },
        fonts = bytes(PropertyKind.Font)?.let(FontRefRecords::decodeBlob) ?: emptyList(),
        color = paintProp(PropertyKind.Color),
        textAlign = role(PropertyKind.TextAlign, TextAlign.entries.toTypedArray()),
        overflow = overflow(),
        fontFeatures = features,
    )
}

/** What is malformed about a `Text` node's run list, or null where nothing is. */
internal fun Node.runsDecodeProblem(): String? {
    val spans = (property(PropertyKind.Spans) as? PropertyValue.Bytes)?.value
    if (spans != null && decodeRuns(spans) == null) {
        return "the run list is not a whole number of records"
    }
    bytes(PropertyKind.SpanFonts)?.let {
        if (SpanFontRecords.decodeBlob(it) == null) return "the run font table does not decode"
    }
    return null
}

/** What is malformed about a `Text` node's font list, or null where nothing is. */
internal fun Node.fontListProblem(): String? {
    bytes(PropertyKind.Font)?.let {
        if (FontRefRecords.decodeBlob(it) == null) return "the font list does not decode"
    }
    return null
}

/** Bytes of one font feature record: four tag bytes, then the value as a little-endian u32. */
internal const val FONT_FEATURE_RECORD_LENGTH = 8

/** The most font features one node may carry. */
internal const val MAX_FONT_FEATURES = 16

/**
 * A `FontFeatureSettings` blob as Compose's `fontFeatureSettings` string, such as
 * `tnum 1, liga 0`, or null where the list is empty or cannot be read.
 *
 * The tags are not quoted. Skia's reader on the desktop, iOS and the web
 * (`FontFeature.parseW3`) takes the first word of each entry as the tag and drops any that
 * is not four characters long, so `"tnum" 1` would be read as no feature at all. HarfBuzz,
 * which Minikin uses on Android, reads a tag with or without quotes.
 *
 * The records keep their order, and a tag that comes twice is written twice: the shapers
 * under Compose (HarfBuzz under Skia, Minikin on Android) let the later value win, as CSS
 * does. A list whose length is not a whole number of records, that holds more than
 * [MAX_FONT_FEATURES] records, or whose tag bytes are not printable ASCII is reported
 * through [onError] and none of it is used, so the text is drawn without features.
 *
 * Called when the property changes, never per frame: the string is kept on the node.
 */
internal fun fontFeatureSettings(bytes: ByteArray, onError: (String) -> Unit): String? {
    if (bytes.size % FONT_FEATURE_RECORD_LENGTH != 0) {
        onError("${bytes.size} bytes is not a whole number of $FONT_FEATURE_RECORD_LENGTH-byte records")
        return null
    }
    val count = bytes.size / FONT_FEATURE_RECORD_LENGTH
    if (count > MAX_FONT_FEATURES) {
        onError("$count features where at most $MAX_FONT_FEATURES are taken")
        return null
    }
    if (count == 0) return null
    val out = StringBuilder(count * 12)
    for (index in 0 until count) {
        val at = index * FONT_FEATURE_RECORD_LENGTH
        for (offset in 0 until 4) {
            val byte = bytes[at + offset].toInt() and 0xFF
            if (byte !in 0x20..0x7E) {
                onError("feature $index has the tag byte 0x${byte.toString(16)}, which is not printable ASCII")
                return null
            }
        }
        val value = (bytes[at + 4].toLong() and 0xFF) or
            ((bytes[at + 5].toLong() and 0xFF) shl 8) or
            ((bytes[at + 6].toLong() and 0xFF) shl 16) or
            ((bytes[at + 7].toLong() and 0xFF) shl 24)
        if (index > 0) out.append(", ")
        for (offset in 0 until 4) out.append((bytes[at + offset].toInt() and 0xFF).toChar())
        out.append(' ').append(value)
    }
    return out.toString()
}

/**
 * A `SpanFontFeatures` table as Compose's `fontFeatureSettings` strings by run index, or
 * null where no run names a feature or the table cannot be read.
 *
 * The table is held to its layout by [SpanFontFeatureRecords.decodeBlob] and each run's
 * records to the rules of [fontFeatureSettings]. The first thing wrong is reported through
 * [onError], once, and none of the table is used: features taken from half a table would
 * set some runs and not others with nothing on screen to say which.
 *
 * Called when the property changes, never per frame: the map is kept on the node.
 */
internal fun spanFontFeatureSettings(bytes: ByteArray, onError: (String) -> Unit): Map<Int, String>? {
    val lists = SpanFontFeatureRecords.decodeBlob(bytes, onError) ?: return null
    val settings = HashMap<Int, String>(lists.size)
    for ((run, records) in lists) {
        var refused = false
        val made = fontFeatureSettings(records) { why ->
            refused = true
            onError("run $run: $why")
        }
        if (refused) return null
        if (made != null) settings[run] = made
    }
    return settings.takeIf { it.isNotEmpty() }
}

/**
 * What is wrong with the runs a feature table names, for a text of [runs] runs, or null
 * where every one of them is a run the text has.
 */
private fun runFeaturesProblem(features: Map<Int, String>, runs: Int): String? {
    if (features.isEmpty()) return null
    for (run in features.keys) {
        if (run < 0 || run >= runs) {
            return "features are named for run $run where the text has $runs runs"
        }
    }
    return null
}

/**
 * What is wrong with the runs a metrics table names, for a text of [runs] runs, or null
 * where every one of them is a run the text has.
 */
internal fun runMetricsProblem(metrics: Map<Int, SpanMetric>, runs: Int): String? {
    for (run in metrics.keys) {
        if (run < 0 || run >= runs) {
            return "sizes or letter spacing are set for run $run where the text has $runs runs"
        }
    }
    return null
}

/**
 * [own] after [base], so a tag both name takes [own]'s value. Either alone is returned as
 * it is, so a style with no features of its own costs nothing to give the node's.
 */
internal fun appendFontFeatures(base: String?, own: String?): String? = when {
    own.isNullOrEmpty() -> base
    base.isNullOrEmpty() -> own
    else -> "$base, $own"
}
