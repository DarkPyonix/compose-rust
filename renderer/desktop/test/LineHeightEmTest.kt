package dev.darkpyonix.composerust.test

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import dev.darkpyonix.composerust.design.installPlatformUiFamily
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
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private const val COLUMN = 1
private const val NODE = 2

/** Two words that a 60 dp column breaks onto two lines at 20 sp. */
private const val TWO_LINES = "Relative height"

/**
 * A line height that is a multiple of the font size, like CSS's unitless `line-height`:
 * a 20 sp text at 1.25 is drawn 25 dp from one baseline to the next, on a Text and on the
 * labels of a Button, a Chip and a TextField, and a Text is measured the way it is drawn.
 */
@OptIn(ExperimentalTestApi::class)
class LineHeightEmTest {
    /** At a density whose font scale is one, so an sp is a dp. */
    private val pinned = Density(1.5f, 1f)
    private val sans = listOf(FontRef.Generic(GenericFamily.SansSerif))
    private val noRole = PropertyKind.TypeRole to PropertyValue.Integer(TYPE_ROLE_NONE.toLong())
    private val twentySp = PropertyKind.FontSize to PropertyValue.Float(20f)
    private fun fonts(refs: List<FontRef>) = PropertyKind.Font to PropertyValue.Bytes(fontBlob(refs))
    private fun em(value: Float) = PropertyKind.LineHeightEm to PropertyValue.Float(value)

    private fun inColumn(widget: WidgetKind, width: Float, text: String, vararg props: Pair<PropertyKind, PropertyValue>) =
        listOf(
            Mutation.Create(COLUMN, WidgetKind.Column),
            Mutation.SetModifier(COLUMN, 0, ProtocolModifier.Width(width)),
            Mutation.Create(NODE, widget),
            Mutation.SetProp(NODE, PropertyKind.Text, PropertyValue.Text(text)),
        ) + props.map { (kind, value) -> Mutation.SetProp(NODE, kind, value) } +
            Mutation.Insert(COLUMN, NODE, 0)

    /** From the first line's baseline to the second's, in dp. */
    private fun TextLayoutResult.lineStep(): Float {
        assertTrue(lineCount >= 2, "the case needs two lines to have a step, and has $lineCount")
        return (getLineBaseline(1) - getLineBaseline(0)) / pinned.density
    }

    /**
     * Within one device pixel: Skia sets every line on whole pixels, and at this density
     * 25 dp is 37.5 of them.
     */
    private fun assertNear(expected: Float, actual: Float, case: String, lines: Int = 1) =
        assertTrue(abs(expected - actual) <= lines / pinned.density, "$case: $actual dp, not $expected dp")

    /** The node's drawn text, after `batch` is applied at the pinned density. */
    private fun drawn(batch: List<Mutation>): TextLayoutResult {
        lateinit var layout: TextLayoutResult
        runComposeUiTest {
            startHost(FakeHostConnection(batch), pinned)
            layout = drawnLayout(NODE)
        }
        return layout
    }

    @Test
    fun fr40_line_height_em_measures_as_drawn() {
        installPlatformUiFamily()
        // Text with no role, whose line box is not trimmed: one line is 25 dp, two are 50.
        for ((name, text) in listOf("one line" to "Short", "two lines" to TWO_LINES)) {
            runComposeUiTest {
                startHost(FakeHostConnection(inColumn(WidgetKind.Text, 60f, text, noRole, fonts(sans), twentySp, em(1.25f))), pinned)
                val (status, results) = measure(
                    MeasureRequests().text(text, role = 0, width = 60f, fonts = sans, fontSize = 20f, lineHeightEm = 1.25f),
                )
                assertEquals(MeasureRecords.CALL_OK, status, name)
                val layout = drawnLayout(NODE)
                assertSameAsDrawn(results.single(), layout, pinned.density, "no role, $name")
                // Every line is set on whole pixels, so the height is within a pixel a line.
                assertNear(25f * layout.lineCount, layout.size.height / pinned.density, "no role, $name", layout.lineCount)
                if (layout.lineCount > 1) assertNear(25f, layout.lineStep(), "no role, $name")
            }
        }
        // Text with a role: the step from line to line is 25 dp, measured as drawn.
        runComposeUiTest {
            startHost(FakeHostConnection(inColumn(WidgetKind.Text, 60f, TWO_LINES, twentySp, em(1.25f))), pinned)
            val (status, results) = measure(
                MeasureRequests().text(TWO_LINES, role = 5, width = 60f, fontSize = 20f, lineHeightEm = 1.25f),
            )
            assertEquals(MeasureRecords.CALL_OK, status)
            val layout = drawnLayout(NODE)
            assertSameAsDrawn(results.single(), layout, pinned.density, "role")
            assertNear(25f, layout.lineStep(), "role")
        }
    }

    @Test
    fun fr40_line_height_em_wins_over_line_height() {
        installPlatformUiFamily()
        val forty = PropertyKind.LineHeight to PropertyValue.Float(40f)
        val cases = listOf(
            Triple("both", 1.25f, 25f),
            Triple("NaN multiple", Float.NaN, 40f),
            Triple("zero multiple", 0f, 40f),
            Triple("negative multiple", -1.25f, 40f),
        )
        for ((name, multiple, step) in cases) {
            runComposeUiTest {
                startHost(
                    FakeHostConnection(inColumn(WidgetKind.Text, 60f, TWO_LINES, noRole, fonts(sans), twentySp, forty, em(multiple))),
                    pinned,
                )
                val (status, results) = measure(
                    MeasureRequests().text(
                        TWO_LINES, role = 0, width = 60f, fonts = sans, fontSize = 20f, lineHeight = 40f, lineHeightEm = multiple,
                    ),
                )
                assertEquals(MeasureRecords.CALL_OK, status, name)
                val layout = drawnLayout(NODE)
                assertSameAsDrawn(results.single(), layout, pinned.density, name)
                assertNear(step, layout.lineStep(), name)
            }
        }
    }

    /**
     * A label at 1.25 steps 1.25 times its font size from line to line, and is the same
     * height as the label given the same line height in sp.
     */
    private fun assertLabel(
        widget: WidgetKind,
        sized: Boolean,
        vararg extra: Pair<PropertyKind, PropertyValue>,
        text: String = TWO_LINES,
    ) {
        val size = if (sized) arrayOf(twentySp) else emptyArray()
        val relative = drawn(inColumn(widget, 60f, text, *size, *extra, em(1.25f)))
        val fontSize = relative.layoutInput.style.fontSize.value
        if (sized) assertEquals(20f, fontSize, "$widget label size")
        assertNear(1.25f * fontSize, relative.lineStep(), "$widget label")
        val inSp = drawn(
            inColumn(widget, 60f, text, *size, *extra, PropertyKind.LineHeight to PropertyValue.Float(1.25f * fontSize)),
        )
        // Within a pixel a line: a line height that lands on half a pixel is rounded either
        // way, and the two are worked out along different sums.
        assertTrue(
            abs(inSp.size.height - relative.size.height) <= relative.lineCount,
            "$widget label at 1.25 is ${relative.size.height}px high, and ${inSp.size.height}px at ${1.25f * fontSize} sp",
        )
    }

    @Test
    fun fr15_button_label_line_height_em_draws_25dp() =
        assertLabel(WidgetKind.Button, sized = true, PropertyKind.MaxLines to PropertyValue.Integer(2))

    /** A chip takes no size of its own, so its label steps 1.25 times its role's size. */
    @Test
    fun fr15_chip_label_line_height_em_draws_25dp() =
        assertLabel(WidgetKind.Chip, sized = false, PropertyKind.MaxLines to PropertyValue.Integer(2))

    /** A field is as wide as its frame wants, so its two lines are two typed lines. */
    @Test
    fun fr15_text_field_line_height_em_draws_25dp() =
        assertLabel(
            WidgetKind.TextField,
            sized = true,
            PropertyKind.Multiline to PropertyValue.Bool(true),
            text = "Relative\nheight",
        )
}
