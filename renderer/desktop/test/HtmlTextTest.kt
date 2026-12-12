package dev.darkpyonix.composerust.test

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import dev.darkpyonix.composerust.ui.node.nodeTestTag
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import dev.darkpyonix.composerust.design.installPlatformUiFamily
import dev.darkpyonix.composerust.protocol.AssetKind
import dev.darkpyonix.composerust.protocol.FontRef
import dev.darkpyonix.composerust.protocol.GenericFamily
import dev.darkpyonix.composerust.protocol.MeasureRecords
import dev.darkpyonix.composerust.protocol.Modifier as ProtocolModifier
import dev.darkpyonix.composerust.protocol.Mutation
import dev.darkpyonix.composerust.protocol.OverflowWrap
import dev.darkpyonix.composerust.protocol.PropertyKind
import dev.darkpyonix.composerust.protocol.PropertyValue
import dev.darkpyonix.composerust.protocol.TYPE_ROLE_NONE
import dev.darkpyonix.composerust.protocol.WidgetKind
import dev.darkpyonix.composerust.protocol.WordBreak
import dev.darkpyonix.composerust.runtime.ComposeRustContent
import dev.darkpyonix.composerust.runtime.LocalZoom
import dev.darkpyonix.composerust.runtime.Zoom
import dev.darkpyonix.composerust.runtime.rememberComposeRustHost
import dev.darkpyonix.composerust.tooling.FakeHostConnection
import dev.darkpyonix.composerust.ui.node.systemFontFamily
import dev.darkpyonix.composerust.ui.node.AssetCache
import dev.darkpyonix.composerust.design.platformUiFamily
import dev.darkpyonix.composerust.foundation.cssUiFontFamily
import dev.darkpyonix.composerust.foundation.resolveFontChain
import dev.darkpyonix.composerust.protocol.HostEvent
import androidx.compose.ui.text.ExperimentalTextApi
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontListFontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.platform.SystemFont
import org.jetbrains.skia.FontMgr
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * Text laid out by CSS: no rung of the type ladder, its own fonts, CSS line breaking, tab
 * stops, and sizes the system's font scale leaves alone.
 *
 * Every case is checked the way the measure call promises: the same text measured and
 * drawn comes out the same, bit for bit, because both go through one resolution function.
 */
@OptIn(ExperimentalTestApi::class)
class HtmlTextTest {

    /** A Text with no role inside a column [width] wide, with [props] on the text. */
    private fun htmlText(width: Float, text: String, vararg props: Pair<PropertyKind, PropertyValue>) =
        listOf(
            Mutation.RegisterAsset(ICON_FONT, AssetKind.Font.ordinal + 1, TinyIconFont.build()),
            Mutation.Create(COLUMN, WidgetKind.Column),
            Mutation.SetModifier(COLUMN, 0, ProtocolModifier.Width(width)),
            Mutation.Create(TEXT, WidgetKind.Text),
            Mutation.SetProp(TEXT, PropertyKind.Text, PropertyValue.Text(text)),
        ) + props.map { (kind, value) -> Mutation.SetProp(TEXT, kind, value) } +
            Mutation.Insert(COLUMN, TEXT, 0)

    private val noRole = PropertyKind.TypeRole to PropertyValue.Integer(TYPE_ROLE_NONE.toLong())

    private fun fonts(refs: List<FontRef>) = PropertyKind.Font to PropertyValue.Bytes(fontBlob(refs))

    /** A family this machine has, by name, or one it surely does not. */
    private val installedName: String =
        listOf("Helvetica", "Arial", "DejaVu Sans", "Noto Sans", "Liberation Sans", "Segoe UI")
            .firstOrNull { systemFontFamily(it) != null } ?: "No Such Family Anywhere"

    private class Case(
        val name: String,
        val text: String,
        val width: Float,
        val props: List<Pair<PropertyKind, PropertyValue>>,
        val request: MeasureRequests.(String, Float) -> MeasureRequests,
    )

    private fun cases(): List<Case> {
        val asset = listOf(FontRef.Asset(ICON_FONT), FontRef.Generic(GenericFamily.SansSerif))
        val system = listOf(FontRef.System(installedName), FontRef.Generic(GenericFamily.Serif))
        val generic = listOf(FontRef.Generic(GenericFamily.Monospace))
        val sans = listOf(FontRef.Generic(GenericFamily.SansSerif))
        val systemUi = listOf(FontRef.Generic(GenericFamily.SystemUi))
        val korean = "다람쥐헌쳇바퀴에 타고파그리고한글 줄바꿈을확인합니다"
        return listOf(
            Case("asset font", "Icon  and words", 120f, listOf(noRole, fonts(asset), PropertyKind.FontSize to PropertyValue.Float(18f))) { text, width ->
                text(text, role = 0, width = width, fontSize = 18f, fonts = asset)
            },
            Case("system font $installedName", "Set in an installed family", 110f, listOf(noRole, fonts(system))) { text, width ->
                text(text, role = 0, width = width, fonts = system)
            },
            // Tracked by the face's `trak` table where the platform's face has one (SF).
            Case("system-ui", "Set in the face of the platform, with 한글 too", 110f, listOf(noRole, fonts(systemUi), PropertyKind.FontSize to PropertyValue.Float(16f))) { text, width ->
                text(text, role = 0, width = width, fontSize = 16f, fonts = systemUi)
            },
            Case("generic font", "Set in the generic monospace", 110f, listOf(noRole, fonts(generic))) { text, width ->
                text(text, role = 0, width = width, fonts = generic)
            },
            Case("korean normal", korean, 90f, listOf(noRole, fonts(sans), PropertyKind.WordBreak to PropertyValue.Integer(WordBreak.Normal.ordinal + 1L))) { text, width ->
                text(text, role = 0, width = width, fonts = sans, wordBreak = WordBreak.Normal.ordinal + 1)
            },
            Case("korean keep-all", korean, 90f, listOf(noRole, fonts(sans), PropertyKind.WordBreak to PropertyValue.Integer(WordBreak.KeepAll.ordinal + 1L))) { text, width ->
                text(text, role = 0, width = width, fonts = sans, wordBreak = WordBreak.KeepAll.ordinal + 1)
            },
            Case(
                "pre with tabs",
                "a\tbb\tccc\n\tindented\tand more",
                60f,
                listOf(noRole, fonts(generic), PropertyKind.SoftWrap to PropertyValue.Bool(false), PropertyKind.TabSize to PropertyValue.Integer(4)),
            ) { text, width ->
                text(text, role = 0, width = width, fonts = generic, wrap = false, tabSize = 4)
            },
            Case("absolute size", "Sized in CSS pixels", 100f, listOf(noRole, fonts(sans), PropertyKind.FontSize to PropertyValue.Float(15f), PropertyKind.AbsoluteSize to PropertyValue.Integer(1))) { text, width ->
                text(text, role = 0, width = width, fonts = sans, fontSize = 15f, absoluteSize = true)
            },
            Case("scaled size", "Sized in scaled pixels", 100f, listOf(noRole, fonts(sans), PropertyKind.FontSize to PropertyValue.Float(15f))) { text, width ->
                text(text, role = 0, width = width, fonts = sans, fontSize = 15f)
            },
            Case(
                "css line height",
                "Each line is its line height, the first and the last as well",
                100f,
                listOf(noRole, fonts(sans), PropertyKind.FontSize to PropertyValue.Float(16f), PropertyKind.LineHeight to PropertyValue.Float(24f)),
            ) { text, width ->
                text(text, role = 0, width = width, fonts = sans, fontSize = 16f, lineHeight = 24f)
            },
            Case(
                "anywhere",
                "Supercalifragilisticexpialidocious word",
                60f,
                listOf(noRole, fonts(sans), PropertyKind.OverflowWrap to PropertyValue.Integer(OverflowWrap.Anywhere.ordinal + 1L)),
            ) { text, width ->
                text(text, role = 0, width = width, fonts = sans, overflowWrap = OverflowWrap.Anywhere.ordinal + 1)
            },
        )
    }

    @Test
    fun fr40_measured_html_text_matches_the_drawn_text() {
        // The platform's interface face, as the application installs it before its first
        // frame, so the system-ui case is set in it.
        installPlatformUiFamily()
        // At the system's own text size. A measure request carries the text size through its
        // zoom rather than through a font scale, so text drawn under another font scale is
        // compared in fr43_measure_follows_zoom, at the zoom that matches it.
        for (case in cases()) {
            runComposeUiTest {
                val pinned = Density(1.5f, 1f)
                startHost(FakeHostConnection(htmlText(case.width, case.text, *case.props.toTypedArray())), pinned)
                val (status, results) = measure(case.request(MeasureRequests(), case.text, case.width))
                assertEquals(MeasureRecords.CALL_OK, status, case.name)
                assertSameAsDrawn(results.single(), drawnLayout(TEXT), pinned.density, case.name)
            }
        }
    }

    /** A word longer than a 140 pixel line, then words that fit, as dioxus-compose#43 found it. */
    private val longWord = "aVeryLongIdentifierWithoutAnySpacesInsideItAtAll"
    private val longWordText = "$longWord then words"
    private val sans = listOf(FontRef.Generic(GenericFamily.SansSerif))
    private val normalWrap = PropertyKind.OverflowWrap to PropertyValue.Integer(OverflowWrap.Normal.ordinal + 1L)
    private val normalBreak = PropertyKind.WordBreak to PropertyValue.Integer(WordBreak.Normal.ordinal + 1L)

    /**
     * CSS `overflow-wrap: normal` keeps a word wider than its line whole: it has a line of its
     * own and overflows it, and the text is as wide as that word. Compose by itself breaks the
     * word where the line ends, which is still what a text that names no `overflow_wrap` gets.
     */
    @Test
    fun fr40_a_word_wider_than_its_line_overflows_it_whole() = runComposeUiTest {
        startHost(FakeHostConnection(emptyList()), Density(1f))
        val (status, results) = measure(
            MeasureRequests()
                .text(longWordText, role = 0, width = 140f, fonts = sans, wordBreak = 1, overflowWrap = OverflowWrap.Normal.ordinal + 1)
                .text(longWord, role = 0, fonts = sans, constraint = MeasureRecords.CONSTRAINT_MAX_CONTENT)
                .text(longWordText, role = 0, width = 140f, fonts = sans),
        )
        assertEquals(MeasureRecords.CALL_OK, status)
        val (kept, word, broken) = results
        assertTrue(word.width > 140f, "the word fits in 140, so this case proves nothing: ${word.width}")
        assertEquals(2, kept.lineCount, "the word on a line of its own, then the words that fit")
        assertTrue(abs(kept.width - word.width) < 0.01f, "as wide as the word: ${kept.width} against ${word.width}")
        assertTrue(kept.lastLineWidth <= 140f, "the last line fits: ${kept.lastLineWidth}")
        assertTrue(broken.lineCount > 2 && broken.width <= 140f, "no overflow_wrap: broken inside, ${broken.lineCount} lines ${broken.width} wide")
    }

    /**
     * The Host gives the drawn text the width it measured at. The drawn lines are the measured
     * ones, the word overflows the node's end, and a reader is told the string the Host sent,
     * without the line ends that steer the layout.
     */
    @Test
    fun fr40_a_word_kept_whole_is_drawn_as_measured() = runComposeUiTest {
        val pinned = Density(1.5f, 1f)
        startHost(
            FakeHostConnection(
                listOf(
                    Mutation.Create(COLUMN, WidgetKind.Column),
                    Mutation.Create(TEXT, WidgetKind.Text),
                    Mutation.SetProp(TEXT, PropertyKind.Text, PropertyValue.Text(longWordText)),
                    Mutation.SetProp(TEXT, noRole.first, noRole.second),
                    Mutation.SetProp(TEXT, PropertyKind.Font, PropertyValue.Bytes(fontBlob(sans))),
                    Mutation.SetProp(TEXT, normalWrap.first, normalWrap.second),
                    Mutation.SetProp(TEXT, normalBreak.first, normalBreak.second),
                    Mutation.SetModifier(TEXT, 0, ProtocolModifier.Width(140f)),
                    Mutation.Insert(COLUMN, TEXT, 0),
                ),
            ),
            pinned,
        )
        val (status, results) = measure(
            MeasureRequests().text(longWordText, role = 0, width = 140f, fonts = sans, wordBreak = 1, overflowWrap = OverflowWrap.Normal.ordinal + 1),
        )
        assertEquals(MeasureRecords.CALL_OK, status)
        val drawn = drawnLayout(TEXT)
        assertSameAsDrawn(results.single(), drawn, pinned.density, "kept whole")
        assertEquals(2, drawn.lineCount)
        assertEquals(longWord, drawn.layoutInput.text.text.substring(0, drawn.getLineEnd(0)).trimEnd())
        assertTrue('\u2028' in drawn.layoutInput.text.text, "the layout has no line end after the word")
        val config = onNodeWithTag(nodeTestTag(TEXT)).fetchSemanticsNode().config
        assertEquals(longWordText, config.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text })
    }

    /**
     * A word wider than its parent overflows whole and is drawn past the parent's edge, as
     * CSS draws it, and the measure call answers the full width. Only the same text drawn in
     * a `Row` that splits its width by weight is clipped at the edge of its room.
     */
    @Test
    fun fr70_text_outside_a_weighted_row_overflows_unclipped() = runComposeUiTest {
        val room = 140f
        val outer = 10
        val row = 11
        val weighted = 12
        fun textProps(id: Int) = listOf(
            Mutation.Create(id, WidgetKind.Text),
            Mutation.SetProp(id, PropertyKind.Text, PropertyValue.Text(longWordText)),
            Mutation.SetProp(id, noRole.first, noRole.second),
            Mutation.SetProp(id, PropertyKind.Font, PropertyValue.Bytes(fontBlob(sans))),
            Mutation.SetProp(id, normalWrap.first, normalWrap.second),
        )
        startHost(
            FakeHostConnection(
                listOf(
                    Mutation.Create(outer, WidgetKind.Column),
                    Mutation.SetModifier(outer, 0, ProtocolModifier.Width(room * 4)),
                    // Outside a weighted Row: the Host gives the text the width it measured at.
                    Mutation.Create(COLUMN, WidgetKind.Column),
                    Mutation.SetModifier(COLUMN, 0, ProtocolModifier.Width(room)),
                ) + textProps(TEXT) + listOf(
                    Mutation.SetModifier(TEXT, 0, ProtocolModifier.Width(room)),
                    Mutation.Insert(COLUMN, TEXT, 0),
                    // Inside a weighted Row of the same width.
                    Mutation.Create(row, WidgetKind.Row),
                    Mutation.SetModifier(row, 0, ProtocolModifier.Width(room)),
                ) + textProps(weighted) + listOf(
                    Mutation.SetModifier(weighted, 0, ProtocolModifier.Weight(1f)),
                    Mutation.Insert(row, weighted, 0),
                    Mutation.Insert(outer, COLUMN, 0),
                    Mutation.Insert(outer, row, 1),
                ),
            ),
            Density(1f),
        )
        val (status, results) = measure(
            MeasureRequests()
                .text(longWordText, role = 0, width = room, fonts = sans, overflowWrap = OverflowWrap.Normal.ordinal + 1)
                .text(longWord, role = 0, fonts = sans, constraint = MeasureRecords.CONSTRAINT_MAX_CONTENT),
        )
        assertEquals(MeasureRecords.CALL_OK, status)
        val (measured, word) = results
        assertTrue(word.width > room + 2f, "the word fits in $room, so this case proves nothing: ${word.width}")
        assertTrue(abs(measured.width - word.width) < 0.01f, "the measure call answers the full width: ${measured.width} against ${word.width}")

        val pixels = onRoot().captureToImage().toPixelMap()
        fun strip(id: Int): Triple<Float, Float, IntRange> {
            val node = onNodeWithTag(nodeTestTag(id), useUnmergedTree = true).fetchSemanticsNode()
            val layout = drawnLayout(id)
            val line = (0 until layout.lineCount).first { longWord in layout.layoutInput.text.text.substring(layout.getLineStart(it), layout.getLineEnd(it)) }
            val top = node.positionInRoot.y + layout.getLineTop(line)
            val bottom = node.positionInRoot.y + layout.getLineBottom(line)
            val rows = kotlin.math.ceil(top).toInt() until bottom.toInt()
            assertTrue(
                rows.first >= 0 && rows.last < pixels.height,
                "node $id: rows $rows are outside the ${pixels.width} by ${pixels.height} picture; the node is at " +
                    "${node.positionInRoot}, ${node.size} in size, and line $line of ${layout.lineCount} runs from " +
                    "${layout.getLineTop(line)} to ${layout.getLineBottom(line)} in a layout ${layout.size}",
            )
            return Triple(node.positionInRoot.x + room, node.positionInRoot.x + layout.getLineRight(line), rows)
        }
        fun drawnPast(edge: Float, end: Float, rows: IntRange): Boolean {
            val from = kotlin.math.ceil(edge).toInt() + 1
            val to = minOf(end.toInt(), pixels.width - 2)
            assertTrue(to > from, "there is a strip past the edge to look at, $from to $to")
            return rows.any { y -> (from..to).any { x -> pixels[x, y] != pixels[pixels.width - 1, y] } }
        }

        val (edge, end, rows) = strip(TEXT)
        assertTrue(end >= edge + 2f, "outside a weighted Row the word is laid out past the edge, to $end")
        assertTrue(drawnPast(edge, end, rows), "outside a weighted Row the word is drawn past the edge at $edge, unclipped")

        val text = onNodeWithTag(nodeTestTag(weighted), useUnmergedTree = true).fetchSemanticsNode()
        assertEquals(room.toInt(), text.size.width, "in a weighted Row the text takes the room it was given")
        val (weightedEdge, weightedEnd, weightedRows) = strip(weighted)
        assertTrue(weightedEnd >= weightedEdge + 2f, "in a weighted Row the word is laid out whole, to $weightedEnd")
        assertTrue(!drawnPast(weightedEdge, weightedEnd, weightedRows), "in a weighted Row the word is clipped at $weightedEdge")
    }

    @Test
    fun fr40_normal_line_height_matches_the_drawn_text() {
        installPlatformUiFamily()
        val text = "Text with normal line height uses font metrics"
        val sans = listOf(FontRef.Generic(GenericFamily.SansSerif))
        val noRole = PropertyKind.TypeRole to PropertyValue.Integer(TYPE_ROLE_NONE.toLong())
        runComposeUiTest {
            val pinned = Density(1.5f, 1f)
            startHost(
                FakeHostConnection(
                    htmlText(
                        1000f,
                        text,
                        noRole,
                        fonts(sans),
                        PropertyKind.FontSize to PropertyValue.Float(16f),
                        PropertyKind.LineHeight to PropertyValue.Float(Float.NaN),
                    ),
                ),
                pinned,
            )
            val (status, results) = measure(
                MeasureRequests().text(
                    text,
                    role = 0,
                    width = 1000f,
                    fonts = sans,
                    fontSize = 16f,
                    lineHeight = Float.NaN,
                ),
            )
            assertEquals(MeasureRecords.CALL_OK, status)
            assertSameAsDrawn(results.single(), drawnLayout(TEXT), pinned.density, "normal line height")
        }
    }

    /**
     * A CSS line box is exactly its line height, a single line included, with the room the
     * glyphs leave split evenly above and below them. The pairs are ones whose ratio a float
     * holds exactly, so the height can be compared without a tolerance.
     */
    @Test
    fun fr40_a_line_is_exactly_its_css_line_height() = runComposeUiTest {
        startHost(FakeHostConnection(htmlText(200f, "x")), Density(1f))
        val sans = listOf(FontRef.Generic(GenericFamily.SansSerif))
        val pairs = listOf(16f to 24f, 32f to 40f, 12f to 18f)
        var requests = MeasureRequests()
        for ((size, lineHeight) in pairs) {
            requests = requests.text("Hello, Dioxus", role = 0, fonts = sans, fontSize = size, lineHeight = lineHeight, width = 400f)
        }
        requests = requests
            .text("Hello, Dioxus", role = 0, fonts = sans, fontSize = 16f, width = 400f)
            .text("first line\nsecond line", role = 0, fonts = sans, fontSize = 16f, lineHeight = 24f, width = 400f)
        val (status, results) = measure(requests)
        assertEquals(MeasureRecords.CALL_OK, status)
        pairs.forEachIndexed { index, (size, lineHeight) ->
            val line = results[index]
            assertEquals(1, line.lineCount, "font size $size: one line")
            assertEquals(lineHeight, line.height, "font size $size with line height $lineHeight: a single line is its line height")
        }
        val natural = results[pairs.size]
        val twoLines = results[pairs.size + 1]
        assertEquals(2, twoLines.lineCount, "two lines")
        assertEquals(48f, twoLines.height, "two lines of line height 24 are 48 tall")
        // Half-leading: the baseline moves down by half of what the line height adds to the
        // font's own height, as in a browser, not by none of it (the first line's top trimmed)
        // and not by all of it.
        val shift = results[0].firstBaseline - natural.firstBaseline
        val half = (24f - natural.height) / 2f
        assertTrue(abs(shift - half) <= 0.75f, "the extra room is split evenly: baseline moved $shift, half the room is $half")
    }

    /** CSS keep-all breaks Korean only at spaces, so its narrowest is a whole word. */
    @Test
    fun fr40_keep_all_keeps_korean_words_whole() = runComposeUiTest {
        startHost(FakeHostConnection(htmlText(200f, "x")), Density(1f))
        val sans = listOf(FontRef.Generic(GenericFamily.SansSerif))
        val text = "가나다라마바사아 자차카"
        val (_, results) = measure(
            MeasureRequests()
                .text(text, role = 0, fonts = sans, constraint = MeasureRecords.CONSTRAINT_MIN_CONTENT, wordBreak = WordBreak.Normal.ordinal + 1)
                .text(text, role = 0, fonts = sans, constraint = MeasureRecords.CONSTRAINT_MIN_CONTENT, wordBreak = WordBreak.KeepAll.ordinal + 1)
                .text("가", role = 0, fonts = sans, constraint = MeasureRecords.CONSTRAINT_MAX_CONTENT),
        )
        val (normal, keepAll, syllable) = results
        assertTrue(abs(normal.width - syllable.width) < 1f, "normal breaks between syllables: ${normal.width} against ${syllable.width}")
        assertTrue(keepAll.width > syllable.width * 6, "keep-all broke inside a word: ${keepAll.width}")
    }

    /** A tab advances to the next stop, which is tab-size spaces of the text's own font. */
    @Test
    fun fr40_a_tab_reaches_the_next_tab_stop() = runComposeUiTest {
        startHost(FakeHostConnection(htmlText(200f, "x")), Density(1f))
        val mono = listOf(FontRef.Generic(GenericFamily.Monospace))
        val (_, results) = measure(
            MeasureRequests()
                .text("a\tb", role = 0, fonts = mono, wrap = false, tabSize = 4, constraint = MeasureRecords.CONSTRAINT_MAX_CONTENT)
                .text("aaaab", role = 0, fonts = mono, wrap = false, constraint = MeasureRecords.CONSTRAINT_MAX_CONTENT)
                .text("abcd\tb", role = 0, fonts = mono, wrap = false, tabSize = 4, constraint = MeasureRecords.CONSTRAINT_MAX_CONTENT)
                .text("abcdaaaab", role = 0, fonts = mono, wrap = false, constraint = MeasureRecords.CONSTRAINT_MAX_CONTENT),
        )
        // Within a pixel: each width is a whole number of pixels, rounded up from the
        // paragraph's own, and a tab's advance is not rounded the way a glyph's is.
        assertTrue(abs(results[0].width - results[1].width) <= 1f, "a tab after one column reaches column four: ${results[0].width} against ${results[1].width}")
        assertTrue(abs(results[2].width - results[3].width) <= 1f, "a tab at a stop goes on to the next one: ${results[2].width} against ${results[3].width}")
    }

    /** A registered icon font's private use glyph is drawn in that font, at its own width. */
    @Test
    fun fr40_an_icon_font_glyph_is_drawn_in_its_font() = runComposeUiTest {
        val icon = "\uEA60"
        startHost(
            FakeHostConnection(
                htmlText(200f, icon, noRole, fonts(listOf(FontRef.Asset(ICON_FONT))), PropertyKind.FontSize to PropertyValue.Float(20f)),
            ),
            Density(1f),
        )
        val drawn = drawnLayout(TEXT)
        // The glyph is one and a half em wide, which no fallback face makes it, so at 20 it
        // is 30 wide only if it was drawn in the registered font.
        assertEquals(GLYPH_AT_20, drawn.size.width.toFloat(), "the glyph was not drawn in the registered font")
        assertTrue(drawn.size.height > 0)
        val (_, results) = measure(
            MeasureRequests().text(
                icon,
                role = 0,
                fontSize = 20f,
                fonts = listOf(FontRef.Asset(ICON_FONT)),
                constraint = MeasureRecords.CONSTRAINT_MAX_CONTENT,
            ),
        )
        assertEquals(GLYPH_AT_20, results.single().width, "measured in the registered font")
    }

    /** Two Texts side by side: one in CSS pixels with no role, one in the Body rung. */
    private fun absoluteAndRole(sans: List<FontRef>) = listOf(
        Mutation.Create(COLUMN, WidgetKind.Column),
        Mutation.SetModifier(COLUMN, 0, ProtocolModifier.Width(400f)),
        Mutation.Create(TEXT, WidgetKind.Text),
        Mutation.SetProp(TEXT, PropertyKind.Text, PropertyValue.Text("Absolute")),
        noRole.let { (kind, value) -> Mutation.SetProp(TEXT, kind, value) },
        Mutation.SetProp(TEXT, PropertyKind.Font, PropertyValue.Bytes(fontBlob(sans))),
        Mutation.SetProp(TEXT, PropertyKind.FontSize, PropertyValue.Float(16f)),
        Mutation.SetProp(TEXT, PropertyKind.AbsoluteSize, PropertyValue.Integer(1)),
        Mutation.Create(ROLE_TEXT, WidgetKind.Text),
        Mutation.SetProp(ROLE_TEXT, PropertyKind.Text, PropertyValue.Text("Absolute")),
        Mutation.SetProp(ROLE_TEXT, PropertyKind.TypeRole, PropertyValue.Integer(5)),
        Mutation.Insert(COLUMN, TEXT, 0),
        Mutation.Insert(COLUMN, ROLE_TEXT, 1),
    )

    /**
     * At twice the system font scale, text in CSS pixels stays the size it was, measured and
     * drawn, and text with a role grows.
     */
    @Test
    fun fr40_absolute_size_ignores_the_system_font_scale() {
        val sans = listOf(FontRef.Generic(GenericFamily.SansSerif))
        val answers = listOf(1f, 2f).map { fontScale ->
            var answer: Triple<MeasuredResult, Int, Int>? = null
            runComposeUiTest {
                startHost(FakeHostConnection(absoluteAndRole(sans)), Density(1f, fontScale))
                val drawn = drawnLayout(TEXT)
                val (_, results) = measure(
                    MeasureRequests().text("Absolute", role = 0, fonts = sans, fontSize = 16f, absoluteSize = true, width = 400f),
                )
                assertSameAsDrawn(results.single(), drawn, 1f, "absolute at $fontScale")
                answer = Triple(results.single(), drawn.size.width, drawnLayout(ROLE_TEXT).size.width)
            }
            answer!!
        }
        val (normal, doubled) = answers
        assertEquals(normal.first.width, doubled.first.width, "absolute text grew with the font scale")
        assertEquals(normal.first.height, doubled.first.height)
        assertEquals(normal.second, doubled.second, "absolute text was drawn larger")
        assertTrue(doubled.third > normal.third * 3 / 2, "text with a role did not grow with the font scale")
    }

    /**
     * A request's zoom is the zoom of the region it belongs to: measured at the
     * composition's density times the zoom, with no font scale, it is the size the same
     * text drawn at that density is, in the region's CSS pixels.
     */
    @Test
    fun fr43_measure_follows_zoom() {
        val sans = listOf(FontRef.Generic(GenericFamily.SansSerif))
        val text = "Zoomed text that wraps across a few lines here"
        for (zoom in listOf(1.25f, 1.5f, 2f)) {
            var drawn: TextLayoutResult? = null
            runComposeUiTest {
                // Drawn where the region would be: at the zoomed density, font scale one.
                startHost(
                    FakeHostConnection(htmlText(120f, text, noRole, fonts(sans), PropertyKind.FontSize to PropertyValue.Float(15f))),
                    Density(zoom, 1f),
                )
                drawn = drawnLayout(TEXT)
            }
            runComposeUiTest {
                // Measured from a composition at density one, through the request's zoom.
                startHost(FakeHostConnection(htmlText(120f, "x")), Density(1f, 1f))
                val (status, results) = measure(
                    MeasureRequests().text(text, role = 0, fonts = sans, fontSize = 15f, width = 120f, zoom = zoom),
                )
                assertEquals(MeasureRecords.CALL_OK, status)
                assertSameAsDrawn(results.single(), drawn!!, zoom, "at zoom $zoom")
            }
        }
    }

    /**
     * Under a window zoom the root density already carries `1.2^level`, and an island is
     * drawn at the display scale times k. A request must be answered at the island's
     * density, or the Host lays the page out at a size that is not the one drawn.
     */
    @Test
    fun fr43_measure_matches_the_island_draw_at_a_nonzero_level() {
        val sans = listOf(FontRef.Generic(GenericFamily.SansSerif))
        val text = "Zoomed island text that wraps across a few lines here"
        val display = 1.5f
        for (level in listOf(2, 0, -2)) {
            runComposeUiTest {
                val zoom = Zoom({ 1.25f })
                zoom.setLevel(level)
                val island = listOf(
                    Mutation.Create(COLUMN, WidgetKind.AbsoluteBox),
                    Mutation.SetProp(COLUMN, PropertyKind.IslandZoom, PropertyValue.Float(zoom.k)),
                    Mutation.Create(TEXT, WidgetKind.Text),
                    Mutation.SetModifier(TEXT, 0, ProtocolModifier.Width(120f)),
                    Mutation.SetProp(TEXT, PropertyKind.Text, PropertyValue.Text(text)),
                    Mutation.SetProp(TEXT, PropertyKind.TypeRole, PropertyValue.Integer(TYPE_ROLE_NONE.toLong())),
                    Mutation.SetProp(TEXT, PropertyKind.Font, PropertyValue.Bytes(fontBlob(sans))),
                    Mutation.SetProp(TEXT, PropertyKind.FontSize, PropertyValue.Float(15f)),
                    Mutation.SetProp(TEXT, PropertyKind.AbsoluteSize, PropertyValue.Integer(1)),
                    Mutation.Insert(COLUMN, TEXT, 0),
                )
                val connection = FakeHostConnection(island)
                setContent {
                    CompositionLocalProvider(
                        LocalZoom provides zoom,
                        LocalDensity provides zoom.density(display),
                    ) {
                        ComposeRustContent(rememberComposeRustHost(connection))
                    }
                }
                waitForIdle()
                val (status, results) = measure(
                    MeasureRequests().text(
                        text, role = 0, fonts = sans, fontSize = 15f, width = 120f,
                        absoluteSize = true, zoom = zoom.k,
                    ),
                )
                assertEquals(MeasureRecords.CALL_OK, status)
                assertSameAsDrawn(results.single(), drawnLayout(TEXT), display * zoom.k, "at level $level")
            }
        }
    }

    /**
     * Text in CSS pixels has no font scale whatever the composition's, and changes size only
     * with the zoom.
     */
    @Test
    fun fr43_absolute_size_ignores_font_scale() {
        val sans = listOf(FontRef.Generic(GenericFamily.SansSerif))
        val widths = listOf(1f, 3f).map { fontScale ->
            var pixels = 0f to 0f
            runComposeUiTest {
                startHost(FakeHostConnection(htmlText(400f, "x")), Density(1f, fontScale))
                val (_, results) = measure(
                    MeasureRequests()
                        .text("Absolute words", role = 0, fonts = sans, fontSize = 16f, absoluteSize = true, constraint = MeasureRecords.CONSTRAINT_MAX_CONTENT)
                        .text("Absolute words", role = 0, fonts = sans, fontSize = 16f, absoluteSize = true, constraint = MeasureRecords.CONSTRAINT_MAX_CONTENT, zoom = 2f),
                )
                // In device pixels: CSS pixels times the density they were measured at.
                pixels = results[0].width to results[1].width * 2f
            }
            pixels
        }
        assertEquals(widths[0], widths[1], "the composition's font scale reached text in CSS pixels")
        val (atOne, atTwo) = widths[0]
        assertTrue(abs(atTwo - 2 * atOne) <= 2f, "zoom two did not double the size: $atOne and $atTwo")
    }

    /** A font sent for text that has a role is ignored, and the theme's font is used. */
    @Test
    fun fr40_a_font_on_text_with_a_role_is_ignored() = runComposeUiTest {
        // The icon font has a glyph for `A` too, one and a half em wide, so `A` set in it
        // is unmistakable.
        val letter = "A"
        startHost(
            FakeHostConnection(
                htmlText(
                    200f,
                    letter,
                    PropertyKind.TypeRole to PropertyValue.Integer(5),
                    fonts(listOf(FontRef.Asset(ICON_FONT))),
                    PropertyKind.FontSize to PropertyValue.Float(20f),
                ),
            ),
            Density(1f),
        )
        val drawn = drawnLayout(TEXT)
        val (_, results) = measure(
            MeasureRequests()
                .text(letter, role = 5, fontSize = 20f, fonts = listOf(FontRef.Asset(ICON_FONT)), width = 200f)
                .text(letter, role = 5, fontSize = 20f, width = 200f)
                .text(letter, role = 0, fontSize = 20f, fonts = listOf(FontRef.Asset(ICON_FONT)), width = 200f),
        )
        assertSameAsDrawn(results[1], drawn, 1f, "the role's font")
        assertEquals(results[1].width, results[0].width, "the font was not ignored when measuring")
        assertNotEquals(GLYPH_AT_20, drawn.size.width.toFloat(), "drawn in the font a role should have ignored")
        assertEquals(GLYPH_AT_20, results[2].width, "without a role the same font is used")
    }

    /**
     * A font list on text that has a role is not used, and the Host is told so. Text that
     * sends no type role at all has the Body role, which is the case that is easiest to
     * miss, so it is reported too. Text with no role uses its fonts and reports nothing.
     */
    @Test
    fun fr40_an_ignored_font_on_drawn_text_is_reported() = runComposeUiTest {
        val list = fonts(listOf(FontRef.Generic(GenericFamily.Serif)))
        fun text(id: Int, vararg props: Pair<PropertyKind, PropertyValue>) =
            listOf(
                Mutation.Create(id, WidgetKind.Text),
                Mutation.SetProp(id, PropertyKind.Text, PropertyValue.Text("words")),
            ) + props.map { (kind, value) -> Mutation.SetProp(id, kind, value) } + Mutation.Insert(COLUMN, id, id - TEXT)
        val connection = FakeHostConnection(
            listOf(Mutation.Create(COLUMN, WidgetKind.Column)) +
                text(TEXT, PropertyKind.TypeRole to PropertyValue.Integer(5), list) +
                text(ROLE_TEXT, list) +
                text(ROLE_TEXT + 1, noRole, list),
        )
        startHost(connection, Density(1f))
        val errors = connection.events.filterIsInstance<HostEvent.ProtocolError>()
        val byNode = errors.groupBy { it.nodeId }
        assertEquals(setOf(TEXT, ROLE_TEXT), byNode.keys, "$errors")
        for (error in errors) {
            assertTrue(error.message.contains("ignored"), error.message)
            assertTrue(error.message.contains("None"), "the report says how to have the fonts used: ${error.message}")
        }
        assertTrue(
            byNode.getValue(ROLE_TEXT).single().message.contains("no type role, which is the role Body"),
            "text that sent no role is told it has the Body role: ${byNode.getValue(ROLE_TEXT).single().message}",
        )
    }

    /**
     * A measure request with a role and a font list is reported once, however many such
     * requests a call carries, and a request with no role is not reported at all.
     */
    @Test
    fun fr40_an_ignored_font_in_a_measure_request_is_reported_once() = runComposeUiTest {
        val connection = FakeHostConnection(htmlText(200f, "x"))
        val host = startHost(connection, Density(1f))
        val serif = listOf(FontRef.Generic(GenericFamily.Serif))
        measure(
            MeasureRequests()
                .text("one", role = 5, fonts = serif, width = 200f)
                .text("two", role = 5, fonts = serif, width = 200f)
                .text("three", role = 0, fonts = serif, width = 200f),
        )
        connection.scheduleFrame(emptyList())
        runOnIdle { host.renderFrame(0L) }
        waitForIdle()
        val errors = connection.events.filterIsInstance<HostEvent.ProtocolError>()
            .filter { it.message.contains("measure request") }
        assertEquals(1, errors.size, "$errors")
        assertTrue(errors.single().message.contains("ignored"), errors.single().message)
    }

    private val onApple = System.getProperty("os.name").orEmpty().let { it.startsWith("Mac") || it.contains("iOS") }

    /** The identity every font of [family] is asked for by, or null where it is not a list of installed faces. */
    @OptIn(ExperimentalTextApi::class)
    private fun installedIdentity(family: FontFamily): String? =
        (family as? FontListFontFamily)?.fonts?.map { (it as? SystemFont)?.identity }?.distinct()?.singleOrNull()

    /**
     * CSS's `ui-monospace` is the platform's monospaced interface face: SF Mono on Apple's
     * platforms, the platform's monospace elsewhere. It is used before the next name in the
     * list, which is how a browser reads `ui-monospace, Menlo, monospace`.
     */
    @Test
    fun fr40_ui_monospace_is_the_platform_monospaced_face() {
        val chain = resolveFontChain(
            listOf(FontRef.System("ui-monospace"), FontRef.System("Menlo"), FontRef.Generic(GenericFamily.Monospace)),
            AssetCache(),
            mutableListOf(),
        )
        if (onApple) {
            assertEquals(".AppleSystemUIFontMonospaced", installedIdentity(chain.primary))
            assertTrue((chain.primary as FontListFontFamily).fonts.size > 1, "SF Mono is built with all its faces")
        } else {
            assertEquals(FontFamily.Monospace, chain.primary)
        }
        assertEquals(1, chain.members.size, "a family that answers takes every letter, so the list stops there")
    }

    /** The other three `ui-` names, each the face its name says, or passed over where there is none. */
    @Test
    fun fr40_ui_generic_names_are_the_platform_interface_faces() {
        assertSame(platformUiFamily, cssUiFontFamily("ui-sans-serif"))
        assertSame(platformUiFamily, cssUiFontFamily("UI-Sans-Serif"), "CSS names are not case sensitive")
        val serif = cssUiFontFamily("ui-serif")
        val rounded = cssUiFontFamily("ui-rounded")
        if (onApple) {
            assertEquals(".AppleSystemUIFontSerif", serif?.let(::installedIdentity))
            assertEquals(".AppleSystemUIFontRounded", rounded?.let(::installedIdentity))
        } else {
            assertEquals(FontFamily.Serif, serif)
            assertNull(rounded)
            val chain = resolveFontChain(
                listOf(FontRef.System("ui-rounded"), FontRef.Generic(GenericFamily.Serif)),
                AssetCache(),
                mutableListOf(),
            )
            assertEquals(FontFamily.Serif, chain.primary, "a ui- name with no face is passed over")
        }
        assertNull(cssUiFontFamily("ui-cursive"), "only the four ui- names CSS defines are read this way")
        assertNull(cssUiFontFamily("Georgia"))
    }

    /** A serif family with its own bold and italic, by name, on this machine, or null where none is installed. */
    private val styledFamily: String? =
        listOf("Georgia", "Times New Roman", "DejaVu Serif", "Liberation Serif", "Noto Serif")
            .firstOrNull { name ->
                val manager = FontMgr.default
                val bold = manager.matchFamilyStyle(name, org.jetbrains.skia.FontStyle.BOLD)
                val italic = manager.matchFamilyStyle(name, org.jetbrains.skia.FontStyle.ITALIC)
                bold?.familyName.equals(name, true) && bold!!.fontStyle.weight.value >= 600 &&
                    italic?.familyName.equals(name, true) && italic!!.fontStyle.slant != org.jetbrains.skia.FontSlant.UPRIGHT
            }

    /**
     * An installed family is built with every face it has, so bold text in it is set in its
     * own bold and italic text in its own italic, not in its regular face drawn heavier or
     * slanted. Measured against the advance of the real faces: a regular face made bold or
     * oblique keeps the regular face's advances, and these faces' differ.
     */
    @OptIn(ExperimentalTextApi::class)
    @Test
    fun fr40_an_installed_family_is_set_in_its_own_bold_and_italic() = runComposeUiTest {
        val name = styledFamily ?: return@runComposeUiTest
        val family = assertIs<FontListFontFamily>(systemFontFamily(name), "$name is installed, so it is a family of its faces")
        val styles = family.fonts.map { (it.weight.weight >= 600) to (it.style == FontStyle.Italic) }.toSet()
        assertEquals(setOf(false to false, true to false, false to true, true to true), styles, "$name: ${family.fonts}")

        startHost(FakeHostConnection(htmlText(400f, "x")), Density(1f))
        val text = "mmmmmmmmmm"
        val size = 20f
        val list = listOf(FontRef.System(name), FontRef.Generic(GenericFamily.Serif))
        val (_, results) = measure(
            MeasureRequests()
                .text(text, role = 0, fontSize = size, fontWeight = 400, fonts = list, width = 400f)
                .text(text, role = 0, fontSize = size, fontWeight = 700, fonts = list, width = 400f)
                .text(text, role = 0, fontSize = size, fontWeight = 400, italic = true, fonts = list, width = 400f),
        )
        fun advance(style: org.jetbrains.skia.FontStyle): Float {
            val face = FontMgr.default.matchFamilyStyle(name, style)!!
            return org.jetbrains.skia.Font(face, size).measureTextWidth(text)
        }
        val regular = advance(org.jetbrains.skia.FontStyle.NORMAL)
        val bold = advance(org.jetbrains.skia.FontStyle.BOLD)
        val italic = advance(org.jetbrains.skia.FontStyle.ITALIC)
        assertTrue(abs(results[0].width - regular) <= 1f, "$name regular: ${results[0].width} against $regular")
        assertTrue(abs(bold - regular) > 2f, "$name's bold has the advances of its regular, so this case proves nothing")
        assertTrue(abs(results[1].width - bold) <= 1f, "$name bold is set in $name Bold: ${results[1].width} against $bold")
        if (abs(italic - regular) > 2f) {
            assertTrue(abs(results[2].width - italic) <= 1f, "$name italic is set in $name Italic: ${results[2].width} against $italic")
        }
    }

    private companion object {
        const val COLUMN = 1
        const val TEXT = 2
        const val ROLE_TEXT = 3
        const val ICON_FONT = 31
        const val GLYPH_AT_20 = 20f * TinyIconFont.WIDTH_PER_SIZE
    }
}
