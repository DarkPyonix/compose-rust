package dev.darkpyonix.composerust.test

import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.Density
import dev.darkpyonix.composerust.design.installPlatformUiFamily
import dev.darkpyonix.composerust.design.platformUiFamily
import dev.darkpyonix.composerust.protocol.FontRef
import dev.darkpyonix.composerust.protocol.GenericFamily
import dev.darkpyonix.composerust.protocol.MeasureRecords
import dev.darkpyonix.composerust.protocol.Modifier as ProtocolModifier
import dev.darkpyonix.composerust.protocol.Mutation
import dev.darkpyonix.composerust.protocol.PropertyKind
import dev.darkpyonix.composerust.protocol.PropertyValue
import dev.darkpyonix.composerust.protocol.TYPE_ROLE_NONE
import dev.darkpyonix.composerust.protocol.WidgetKind
import dev.darkpyonix.composerust.tooling.FakeHostConnection
import dev.darkpyonix.composerust.ui.node.FontTracking
import dev.darkpyonix.composerust.ui.node.fontTracking
import kotlin.math.abs
import org.jetbrains.skia.Font as SkFont
import org.jetbrains.skia.FontHinting
import org.jetbrains.skia.FontMgr
import org.jetbrains.skia.FontStyle as SkFontStyle
import org.jetbrains.skia.FontVariation
import org.jetbrains.skia.TextLine
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * `system-ui` text is as wide as the platform's own text system sets it.
 *
 * One source for two renderers: the desktop's tests compile it, and so do the macOS
 * Kotlin/Native renderer's, through a link in `renderer/macos/test/`. That renderer is the one
 * applications ship with on a Mac, and the face it sets interface text in is found the same
 * way the desktop finds it, so the widths are held to the same numbers in both. It draws
 * through [TextScene] rather than Compose's test rule, which has no Kotlin/Native build.
 *
 * The widths that need SF are checked only where the platform's interface face has a `trak`
 * table, which is macOS. Elsewhere each test checks what holds on every platform.
 */
class SystemUiTextTest {

    /** The tracking of the platform's interface face, or null where it has none. */
    private fun systemTracking(): FontTracking? {
        installPlatformUiFamily()
        return fontTracking(platformUiFamily, 400, false)
    }

    private fun screen(text: String = LINE, fontSize: Float = 16f, width: Float = 400f) = FakeHostConnection(
        listOf(
            Mutation.Create(COLUMN, WidgetKind.Column),
            Mutation.SetModifier(COLUMN, 0, ProtocolModifier.Width(width)),
        ) + textNode(TEXT, text, fontSize) + Mutation.Insert(COLUMN, TEXT, 0),
    )

    private fun textNode(id: Int, text: String, fontSize: Float, weight: Int = 0, italic: Boolean = false) = buildList<Mutation> {
        add(Mutation.Create(id, WidgetKind.Text))
        add(Mutation.SetProp(id, PropertyKind.Text, PropertyValue.Text(text)))
        add(Mutation.SetProp(id, PropertyKind.TypeRole, PropertyValue.Integer(TYPE_ROLE_NONE.toLong())))
        add(Mutation.SetProp(id, PropertyKind.Font, PropertyValue.Bytes(fontBlob(SYSTEM_UI))))
        add(Mutation.SetProp(id, PropertyKind.FontSize, PropertyValue.Float(fontSize)))
        add(Mutation.SetProp(id, PropertyKind.LetterSpacing, PropertyValue.Float(0f)))
        add(Mutation.SetProp(id, PropertyKind.AbsoluteSize, PropertyValue.Integer(1)))
        if (weight != 0) add(Mutation.SetProp(id, PropertyKind.FontWeight, PropertyValue.Integer(weight.toLong())))
        if (italic) add(Mutation.SetProp(id, PropertyKind.Spans, PropertyValue.Bytes(spanRecord(0, text.length, flags = SPAN_ITALIC))))
    }

    private fun MeasureRequests.line(
        text: String = LINE,
        fontSize: Float = 16f,
        letterSpacing: Float = 0f,
        fonts: List<FontRef> = SYSTEM_UI,
        weight: Int = 0,
        italic: Boolean = false,
    ) =
        text(
            text,
            role = 0,
            constraint = MeasureRecords.CONSTRAINT_MAX_CONTENT,
            fontSize = fontSize,
            fontWeight = weight,
            italic = italic,
            letterSpacing = letterSpacing,
            fonts = fonts,
            absoluteSize = true,
        )

    /**
     * The line from the report, at 16px in `system-ui`, is as wide as CoreText sets it
     * (355.77px, measured with `CTFontGetAdvancesForGlyphs` on macOS 26) rather than as wide
     * as the untracked advances (370.77px), which is what it measured before. And it is drawn
     * at the width it is measured at.
     */
    @Test
    fun fr40_system_ui_text_is_as_wide_as_core_text_sets_it() {
        val tracking = systemTracking()
        withTextScene(screen()) { scene ->
            val (status, results) = scene.measure(
                MeasureRequests()
                    .line()
                    .line(letterSpacing = Float.NaN)
                    .text(LINE, role = 0, fontSize = 16f, letterSpacing = 0f, fonts = SYSTEM_UI, absoluteSize = true, width = 400f),
            )
            assertEquals(MeasureRecords.CALL_OK, status)
            val (zero, unset, atMost) = results
            assertEquals(zero.width, unset.width, "an explicit zero letter spacing is tracked the same as none")
            assertSameAsDrawn(atMost, scene.drawnLayout(TEXT), 1f, "tracked system-ui text")
            if (tracking == null) return@withTextScene
            // The same line with the tracking taken back out by letter spacing: what it measured
            // before the face was tracked, the sum of SF's own advances.
            val untracked = scene.measure(MeasureRequests().line(letterSpacing = -tracking.table.em(16f) * 16f)).second.single()
            println("system-ui at 16px: ${zero.width}px tracked, ${untracked.width}px untracked")
            assertTrue(abs(untracked.width - UNTRACKED_WIDTH) <= 1f, "SF's advances sum to $UNTRACKED_WIDTH px, measured ${untracked.width}")
            assertTrue(abs(zero.width - CORE_TEXT_WIDTH) <= 1f, "CoreText sets the line at $CORE_TEXT_WIDTH px, measured ${zero.width}")
        }
    }

    /**
     * `-apple-system` and `BlinkMacSystemFont` are the names a page writes for the system
     * face, and a browser on a Mac reads them as `system-ui`. A list that starts with them
     * sets its text in the platform's interface face, tracked, rather than falling through
     * to `sans-serif` and losing SF's tracking. The names are matched as CSS matches family
     * names, whatever their case.
     *
     * The tracking step is checked only where the interface face has a `trak` table; on
     * every platform the list sets the same width as `system-ui` itself.
     */
    @Test
    fun fr40_apple_system_is_set_as_system_ui() {
        val tracking = systemTracking()
        withTextScene(screen()) { scene ->
            val appleSystem = listOf(
                FontRef.System("-apple-system"),
                FontRef.System("BlinkMacSystemFont"),
                FontRef.Generic(GenericFamily.SansSerif),
            )
            val blinkOnly = listOf(FontRef.System("BLINKMACSYSTEMFONT"), FontRef.Generic(GenericFamily.SansSerif))
            val (status, results) = scene.measure(
                MeasureRequests()
                    .line(PANGRAM, 13f, fonts = appleSystem)
                    .line(PANGRAM, 13f)
                    .line(PANGRAM, 13f, fonts = blinkOnly),
            )
            assertEquals(MeasureRecords.CALL_OK, status)
            val (apple, systemUi, blink) = results
            assertEquals(systemUi.width, apple.width, 0.01f, "-apple-system, BlinkMacSystemFont, sans-serif against system-ui")
            assertEquals(systemUi.width, blink.width, 0.01f, "BlinkMacSystemFont in capitals against system-ui")
            if (tracking == null) return@withTextScene
            val untracked = scene.measure(
                MeasureRequests().line(PANGRAM, 13f, letterSpacing = -tracking.table.em(13f) * 13f, fonts = appleSystem),
            ).second.single()
            // SF's normal track at 13 points is -12 units of 2048 per letter.
            val step = PANGRAM.length * 12f / 2048f * 13f
            assertEquals(
                step,
                untracked.width - apple.width,
                0.5f,
                "the list is tracked as system-ui is: ${apple.width}px tracked, ${untracked.width}px untracked",
            )
        }
    }

    /**
     * SF is one variable face with an optical size axis (`opsz`, 17 to 96), and CoreText and
     * Chromium set that axis to the size of the text. From 20 points SF draws its tighter
     * Display design. Set at the size, the pangram is as wide as the font itself says it is
     * at that optical size, kerned, with SF's tracking added; and as wide as CoreText and
     * Chromium set it (recorded in VS Code on macOS). 11px is below the axis, so it is set at
     * 17. Without the optical size the 20px line measured about 420.6px, 32px too wide.
     *
     * The 20px line is also drawn, and drawn at the width it is measured at.
     */
    @Test
    fun fr40_system_ui_sets_sf_at_its_optical_size() {
        systemTracking() ?: return
        val face = assertNotNull(
            FontMgr.default.matchFamilyStyle(".AppleSystemUIFont", SkFontStyle.NORMAL),
            "the platform has a trak table, so it has SF",
        )
        val axis = assertNotNull(face.variationAxes?.firstOrNull { it.tag == "opsz" }, "SF has an optical size axis")
        withTextScene(screen(PANGRAM, 20f, width = 500f)) { scene ->
            val (status, results) = scene.measure(
                MeasureRequests()
                    .line(PANGRAM, 11f)
                    .line(PANGRAM, 13f)
                    .line(PANGRAM, 20f)
                    .text(PANGRAM, role = 0, fontSize = 20f, letterSpacing = 0f, fonts = SYSTEM_UI, absoluteSize = true, width = 500f),
            )
            assertEquals(MeasureRecords.CALL_OK, status)
            for (index in OPTICAL_SIZES.indices) {
                val size = OPTICAL_SIZES[index]
                val opsz = size.coerceIn(axis.minValue, axis.maxValue)
                val font = SkFont(face.makeClone(arrayOf(FontVariation("opsz", opsz))), size).apply {
                    isSubpixel = true
                    isLinearMetrics = true
                    hinting = FontHinting.NONE
                }
                val kerned = TextLine.make(PANGRAM, font).width
                val reference = kerned + PANGRAM.length * OPTICAL_TRAK[index] / 2048f * size
                val measured = results[index].width
                println("system-ui pangram at ${size}px (opsz $opsz): $measured px, reference $reference px, Chromium ${OPTICAL_CHROMIUM[index]} px")
                // Skia answers a line's width in whole pixels, rounded up, so the measured
                // width is the font's own or up to a pixel over it.
                assertTrue(
                    measured >= reference - 0.5f && measured <= reference + 1f,
                    "at ${size}px against SF's own widths at opsz $opsz: $measured px, the font says $reference px",
                )
                assertEquals(OPTICAL_CHROMIUM[index], measured, 1f, "at ${size}px against CoreText and Chromium")
            }
            assertSameAsDrawn(results[3], scene.drawnLayout(TEXT), 1f, "system-ui pangram at 20px")
        }
    }

    /**
     * The pangram screen, set the way the renderers set it before they took the platform's
     * interface face by name (the toolkit's default family) and the way they set it now.
     *
     * Every line is measured and drawn in both, and each is drawn at the width it is measured
     * at. Where `COMPOSE_RUST_TEXT_CAPTURE` names a directory, the widths go into
     * `system-ui-widths.tsv` there and each screen into a PNG at twice the size, so CI can
     * hold the widths to Chromium's and a person can lay the two pictures side by side.
     */
    @Test
    fun fr40_system_ui_pangram_screen_before_and_after_the_platform_face() {
        val directory = textCaptureDirectory()
        val rows = StringBuilder("state\tline\tsize\tweight\titalic\tmeasured\tdrawn\n")
        val kept = platformUiFamily
        try {
            for (state in listOf("before", "after")) {
                if (state == "before") platformUiFamily = FontFamily.Default else installPlatformUiFamily()
                withTextScene(pangramScreen(), widthDp = SCREEN_WIDTH, heightDp = SCREEN_HEIGHT) { scene ->
                    val requests = MeasureRequests()
                    PANGRAM_LINES.forEach { line -> requests.line(PANGRAM, line.size, weight = line.weight, italic = line.italic) }
                    val (status, results) = scene.measure(requests)
                    assertEquals(MeasureRecords.CALL_OK, status, "$state: the screen was measured")
                    PANGRAM_LINES.forEachIndexed { index, line ->
                        val drawn = scene.drawnLayout(FIRST_LINE + index).let { it.getLineRight(0) - it.getLineLeft(0) }
                        val measured = results[index].width
                        assertEquals(results[index].lastLineWidth, drawn, 0.05f, "$state: the ${line.label} line at ${line.size}px is drawn as measured")
                        rows.append("$state\t${line.label}\t${line.size}\t${line.weight.takeIf { it != 0 } ?: 400}\t${line.italic}\t$measured\t$drawn\n")
                    }
                }
                if (directory != null) {
                    withTextScene(pangramScreen(), Density(2f), SCREEN_WIDTH, SCREEN_HEIGHT) { scene ->
                        writeTextCapture(directory, "system-ui-$state.png", scene.png())
                    }
                }
            }
        } finally {
            platformUiFamily = kept
        }
        print(rows)
        if (directory != null) writeTextCapture(directory, "system-ui-widths.tsv", rows.toString().encodeToByteArray())
    }

    private class PangramLine(val label: String, val size: Float, val weight: Int = 0, val italic: Boolean = false)

    private fun pangramScreen() = FakeHostConnection(
        buildList<Mutation> {
            add(Mutation.Create(COLUMN, WidgetKind.Column))
            add(Mutation.SetModifier(COLUMN, 0, ProtocolModifier.Width(SCREEN_WIDTH.toFloat())))
            PANGRAM_LINES.forEachIndexed { index, line ->
                addAll(textNode(FIRST_LINE + index, PANGRAM, line.size, line.weight, line.italic))
                add(Mutation.Insert(COLUMN, FIRST_LINE + index, index))
            }
        },
    )

    private companion object {
        const val COLUMN = 1
        const val TEXT = 2
        const val FIRST_LINE = 10
        const val SPAN_ITALIC = 2
        const val SCREEN_WIDTH = 1100
        const val SCREEN_HEIGHT = 320
        const val LINE = "This page is HTML and CSS, laid out by the Host."
        const val CORE_TEXT_WIDTH = 355.77f
        const val UNTRACKED_WIDTH = 370.77f
        val SYSTEM_UI = listOf(FontRef.Generic(GenericFamily.SystemUi))
        const val PANGRAM = "The quick brown fox jumps over the lazy dog"
        val OPTICAL_SIZES = floatArrayOf(11f, 13f, 20f)
        /** SF's normal track at those sizes, in font units of 2048 per em. */
        val OPTICAL_TRAK = floatArrayOf(12f, -12f, -46f)
        /** The pangram's width in CoreText and Chromium at those sizes. */
        val OPTICAL_CHROMIUM = floatArrayOf(234.11f, 270.12f, 388.66f)
        /** The lines of the pangram screen, top to bottom. */
        val PANGRAM_LINES = listOf(
            PangramLine("regular", 11f),
            PangramLine("regular", 13f),
            PangramLine("regular", 20f),
            PangramLine("regular", 32f),
            PangramLine("regular", 48f),
            PangramLine("bold", 20f, weight = 700),
            PangramLine("italic", 20f, italic = true),
        )
    }
}

/** The environment variable that names where the pangram screen's widths and pictures go. */
internal const val TEXT_CAPTURE_ENV = "COMPOSE_RUST_TEXT_CAPTURE"
