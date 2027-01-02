package dev.darkpyonix.composerust.test

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import dev.darkpyonix.composerust.protocol.MeasureRecords
import dev.darkpyonix.composerust.protocol.Modifier as ProtocolModifier
import dev.darkpyonix.composerust.protocol.Mutation
import dev.darkpyonix.composerust.protocol.PropertyKind
import dev.darkpyonix.composerust.protocol.PropertyValue
import dev.darkpyonix.composerust.protocol.WidgetKind
import dev.darkpyonix.composerust.tooling.FakeHostConnection
import dev.darkpyonix.composerust.ui.node.nodeTestTag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private const val PAGE = 1
private const val ROW = 2
private const val WORD = 3
private const val AFTER = 4

/** The widest line a layout constraint can hold, in pixels. */
private const val WIDEST = 262_142f

/** A word of 60,000 letters with nowhere to break, as base64 or a one-line JSON is: past [WIDEST] in any face. */
private val LONG_WORD = "aGVsbG8w".repeat(7_500)

/**
 * Text of any length is drawn. A word too wide for a layout to hold is broken where its line
 * ends, all of it, and the string a reader or the clipboard gets is the one the Host sent.
 */
@OptIn(ExperimentalTestApi::class)
class LongWordTest {
    private fun text(id: Int, value: String, vararg more: Mutation): List<Mutation> = listOf(
        Mutation.Create(id, WidgetKind.Text),
        Mutation.SetProp(id, PropertyKind.Text, PropertyValue.Text(value)),
    ) + more

    /** Draws a [word] in [holder], a node 400 dp wide at one pixel to the dp. */
    private fun drawn(holder: List<Mutation>, word: List<Mutation>, wraps: Boolean = true) = runComposeUiTest {
        startHost(
            FakeHostConnection(
                holder + word + Mutation.Insert(ROW, WORD, 0),
            ),
            Density(1f),
        )
        val layout = drawnLayout(WORD)
        val laidOut = layout.layoutInput.text.text
        assertEquals(laidOut.length, layout.getLineEnd(layout.lineCount - 1), "every letter is laid out")
        assertTrue(layout.lineCount > 1, "a word no layout can hold is broken into lines")
        if (wraps) {
            val widest = (0 until layout.lineCount).maxOf { layout.getLineRight(it) }
            assertTrue(widest <= 400f, "every line fits the room there is, the widest is $widest")
        }
        val spoken = onNodeWithTag(nodeTestTag(WORD), useUnmergedTree = true).fetchSemanticsNode().config
            .getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text }
        assertEquals(LONG_WORD, spoken, "the string is the one the Host sent")
        assertEquals(LONG_WORD, laidOut.filter { it != '\u200B' }, "and only breaks are put into what is laid out")
    }

    private fun holder(widget: WidgetKind) = listOf(
        Mutation.Create(ROW, widget),
        Mutation.SetModifier(ROW, 0, ProtocolModifier.Width(400f)),
    )

    @Test
    fun nfr7_a_word_too_wide_to_lay_out_wraps_in_a_weighted_row() =
        drawn(holder(WidgetKind.Row), text(WORD, LONG_WORD, Mutation.SetModifier(WORD, 0, ProtocolModifier.Weight(1f))))

    @Test
    fun nfr7_a_word_too_wide_to_lay_out_wraps_in_a_column() =
        drawn(holder(WidgetKind.Column), text(WORD, LONG_WORD))

    @Test
    fun nfr7_a_word_too_wide_to_lay_out_wraps_at_the_width_the_host_gave() =
        drawn(holder(WidgetKind.Column), text(WORD, LONG_WORD, Mutation.SetModifier(WORD, 0, ProtocolModifier.Width(400f))))

    /** A strip that scrolls sideways has no width to wrap in, so the line ends where a layout does. */
    @Test
    fun nfr7_a_word_too_wide_to_lay_out_is_drawn_in_a_strip_that_scrolls() =
        drawn(holder(WidgetKind.ScrollRow), text(WORD, LONG_WORD), wraps = false)

    /** Text that does not wrap, a line of code, is broken only where no layout could hold it. */
    @Test
    fun nfr7_a_line_too_wide_to_lay_out_is_broken_even_where_it_does_not_wrap() = drawn(
        holder(WidgetKind.ScrollRow),
        text(WORD, LONG_WORD, Mutation.SetProp(WORD, PropertyKind.SoftWrap, PropertyValue.Bool(false))),
        wraps = false,
    )

    /** The words beside it keep to their own rule: a word that fits a layout is still kept whole. */
    @Test
    fun nfr7_a_word_that_can_be_laid_out_is_still_kept_whole() = runComposeUiTest {
        startHost(
            FakeHostConnection(
                holder(WidgetKind.Row) +
                    text(WORD, "a".repeat(2_000), Mutation.SetModifier(WORD, 0, ProtocolModifier.Weight(1f))) +
                    Mutation.Insert(ROW, WORD, 0),
            ),
            Density(1f),
        )
        assertEquals(1, drawnLayout(WORD).lineCount)
    }

    /** The measure call answers what is drawn, in sizes a layout can be given back. */
    @Test
    fun nfr7_the_measure_call_answers_a_word_too_wide_to_lay_out() = runComposeUiTest {
        startHost(FakeHostConnection(listOf(Mutation.Create(PAGE, WidgetKind.Column))), Density(1f))
        val (_, results) = measure(
            MeasureRequests()
                .text(LONG_WORD, constraint = MeasureRecords.CONSTRAINT_AT_MOST, width = 400f)
                .text(LONG_WORD, constraint = MeasureRecords.CONSTRAINT_MIN_CONTENT)
                .text(LONG_WORD, constraint = MeasureRecords.CONSTRAINT_MAX_CONTENT)
                .text(LONG_WORD, constraint = MeasureRecords.CONSTRAINT_MAX_CONTENT, wrap = false),
        )
        val (fitted, narrowest, widest, line) = results
        assertTrue(fitted.width <= 400f && fitted.lineCount > 1, "at 400: ${fitted.width} in ${fitted.lineCount} lines")
        assertTrue(narrowest.width in 1f..100f, "the narrowest is about a letter, got ${narrowest.width}")
        assertTrue(widest.width <= WIDEST, "the widest is a width a layout can hold, got ${widest.width}")
        assertTrue(line.width <= WIDEST, "also for text that does not wrap, got ${line.width}")
    }

    /**
     * Four times the letters take about four times as long, drawn or measured, and not sixteen.
     * A ratio and not a number of milliseconds, which a slow machine would change.
     */
    @Test
    fun nfr9_the_time_a_long_word_takes_does_not_grow_with_its_square() = runComposeUiTest {
        startHost(FakeHostConnection(listOf(Mutation.Create(PAGE, WidgetKind.Column))), Density(1f))
        fun timed(letters: Int, constraint: Int): Long = (1..3).minOf {
            val word = "aGVsbG8w".repeat(letters / 8)
            val started = System.nanoTime()
            val (_, results) = measure(MeasureRequests().text(word, constraint = constraint, width = 400f))
            assertTrue(results.single().lineCount > 1, "the word is broken into lines")
            System.nanoTime() - started
        }
        for (constraint in listOf(MeasureRecords.CONSTRAINT_AT_MOST, MeasureRecords.CONSTRAINT_MIN_CONTENT)) {
            timed(60_000, constraint) // the font and the classes are loaded here
            val short = timed(60_000, constraint)
            val long = timed(240_000, constraint)
            println("nfr9 long word, constraint $constraint: ${short / 1_000_000} ms for 60,000 letters, ${long / 1_000_000} ms for 240,000")
            assertTrue(long < short * 9, "240,000 letters took $long ns, 60,000 took $short ns")
        }
    }

    /** A long answer is taller than a layout constraint can hold. The box the Host sized for it is drawn. */
    @Test
    fun nfr7_a_box_taller_than_a_constraint_can_hold_is_drawn() {
        for (size in listOf(
            ProtocolModifier.RequiredSize(400f, 400_000f),
            ProtocolModifier.Size(400f, 400_000f),
            ProtocolModifier.Height(400_000f),
        )) {
            runComposeUiTest {
                startHost(
                    FakeHostConnection(
                        listOf(
                            Mutation.Create(PAGE, WidgetKind.ScrollColumn),
                            Mutation.Create(ROW, WidgetKind.Box),
                            Mutation.SetModifier(ROW, 0, size),
                            Mutation.Insert(PAGE, ROW, 0),
                        ) + text(AFTER, "after") + Mutation.Insert(PAGE, AFTER, 1),
                    ),
                    Density(1f),
                )
                val after = onNodeWithTag(nodeTestTag(AFTER)).getUnclippedBoundsInRoot()
                assertTrue(after.top >= 399_000.dp, "what follows $size starts below all of it, at ${after.top}")
            }
        }
    }
}
