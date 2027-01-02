package dev.darkpyonix.composerust.test

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.width
import dev.darkpyonix.composerust.protocol.Modifier as ProtocolModifier
import dev.darkpyonix.composerust.protocol.Mutation
import dev.darkpyonix.composerust.protocol.PropertyKind
import dev.darkpyonix.composerust.protocol.PropertyValue
import dev.darkpyonix.composerust.protocol.WidgetKind
import dev.darkpyonix.composerust.runtime.ComposeRustContent
import dev.darkpyonix.composerust.runtime.rememberComposeRustHost
import dev.darkpyonix.composerust.tooling.FakeHostConnection
import dev.darkpyonix.composerust.ui.node.nodeTestTag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private const val ROW = 1
private const val PANE_A = 2
private const val PANE_B = 3
private const val WIDE = 4
private const val TEXT = 5
private const val ROOT = 6
private const val REFERENCE = 7
private const val REFERENCE_TEXT = 8

/**
 * Two weighted panes in a 300 px Row, the second holding content whose minimum width is wider
 * than its half. Both panes must stay inside the Row: the wide pane keeps its minimum width by
 * taking room from its weighted sibling, and when even that cannot fit, the Row's edge wins.
 */
@OptIn(ExperimentalTestApi::class)
class WeightedOverflowTest {
    private fun bounds(wideWidth: Float): Triple<Float, Float, Float> {
        var result = Triple(0f, 0f, 0f)
        runComposeUiTest {
            val batch = listOf(
                Mutation.Create(ROW, WidgetKind.Row),
                Mutation.SetModifier(ROW, 0, ProtocolModifier.Width(300f)),
                Mutation.Create(PANE_A, WidgetKind.Box),
                Mutation.SetModifier(PANE_A, 0, ProtocolModifier.Weight(1f)),
                Mutation.Insert(ROW, PANE_A, 0),
                Mutation.Create(PANE_B, WidgetKind.Box),
                Mutation.SetModifier(PANE_B, 0, ProtocolModifier.Weight(1f)),
                Mutation.Insert(ROW, PANE_B, 1),
                Mutation.Create(WIDE, WidgetKind.Box),
                Mutation.SetModifier(WIDE, 0, ProtocolModifier.Size(wideWidth, 20f)),
                Mutation.Insert(PANE_B, WIDE, 0),
            )
            setContent {
                CompositionLocalProvider(LocalDensity provides Density(1f)) {
                    ComposeRustContent(rememberComposeRustHost(FakeHostConnection(batch)))
                }
            }
            waitForIdle()
            val a = onNodeWithTag(nodeTestTag(PANE_A)).getUnclippedBoundsInRoot()
            val b = onNodeWithTag(nodeTestTag(PANE_B)).getUnclippedBoundsInRoot()
            result = Triple(a.width.value, b.width.value, b.right.value)
        }
        return result
    }

    @Test
    fun fr70_weighted_child_keeps_its_min_width_inside_the_parent() {
        val (a, b, right) = bounds(250f)
        assertTrue(right <= 300.5f, "the wide pane ends at $right, past the 300 px Row")
        assertTrue(b >= 249.5f, "the wide pane is $b px, narrower than its 250 px minimum")
        assertTrue(a in 49.5f..50.5f, "the other pane should take the 50 px left over, got $a")
    }

    @Test
    fun fr70_weighted_child_wider_than_the_parent_stops_at_the_parent_edge() {
        val (_, _, right) = bounds(400f)
        assertTrue(right <= 300.5f, "the wide pane ends at $right, past the 300 px Row")
    }

    /** The main-axis sizes of two weighted panes in a 300 px stack, 250 px of content in the second. */
    private fun shares(stack: WidgetKind, minimum: ProtocolModifier?): Pair<Float, Float> {
        val row = stack == WidgetKind.Row
        var sizes = 0f to 0f
        runComposeUiTest {
            val batch = buildList {
                add(Mutation.Create(ROW, stack))
                add(Mutation.SetModifier(ROW, 0, if (row) ProtocolModifier.Width(300f) else ProtocolModifier.Height(300f)))
                listOf(PANE_A, PANE_B).forEachIndexed { index, pane ->
                    add(Mutation.Create(pane, WidgetKind.Box))
                    add(Mutation.SetModifier(pane, 0, ProtocolModifier.Weight(1f)))
                    if (minimum != null) add(Mutation.SetModifier(pane, 1, minimum))
                    add(Mutation.Insert(ROW, pane, index))
                }
                add(Mutation.Create(WIDE, WidgetKind.Box))
                add(Mutation.SetModifier(WIDE, 0, if (row) ProtocolModifier.Size(250f, 20f) else ProtocolModifier.Size(20f, 250f)))
                add(Mutation.Insert(PANE_B, WIDE, 0))
            }
            setContent {
                CompositionLocalProvider(LocalDensity provides Density(1f)) {
                    ComposeRustContent(rememberComposeRustHost(FakeHostConnection(batch)))
                }
            }
            waitForIdle()
            fun main(id: Int) = onNodeWithTag(nodeTestTag(id)).getUnclippedBoundsInRoot()
                .let { if (row) it.width.value else it.height.value }
            sizes = main(PANE_A) to main(PANE_B)
        }
        return sizes
    }

    private fun least(width: Float = Float.NaN, height: Float = Float.NaN) =
        ProtocolModifier.SizeIn(minWidth = width, maxWidth = Float.NaN, minHeight = height, maxHeight = Float.NaN)

    @Test
    fun fr70_a_stated_minimum_replaces_the_longest_word() {
        assertEquals(150f to 150f, shares(WidgetKind.Row, least(width = 0f)), "equal shares of a Row")
        assertEquals(150f to 150f, shares(WidgetKind.Column, least(height = 0f)), "equal shares of a Column")
        // Nothing stated on the axis the panes are stacked along: the content keeps its size.
        assertEquals(50f to 250f, shares(WidgetKind.Row, null))
        assertEquals(50f to 250f, shares(WidgetKind.Row, least(height = 0f)))
        assertEquals(50f to 250f, shares(WidgetKind.Column, null))
        assertEquals(50f to 250f, shares(WidgetKind.Column, least(width = 0f)))
    }

    /** 80 px is stated and is more than the pane's share of 50, and less than its 250 px content. */
    @Test
    fun fr70_a_stated_minimum_is_the_floor_of_a_weighted_child() = runComposeUiTest {
        val batch = listOf(
            Mutation.Create(ROW, WidgetKind.Row),
            Mutation.SetModifier(ROW, 0, ProtocolModifier.Width(300f)),
            Mutation.Create(PANE_A, WidgetKind.Box),
            Mutation.SetModifier(PANE_A, 0, ProtocolModifier.Weight(5f)),
            Mutation.Insert(ROW, PANE_A, 0),
            Mutation.Create(PANE_B, WidgetKind.Box),
            Mutation.SetModifier(PANE_B, 0, ProtocolModifier.Weight(1f)),
            Mutation.SetModifier(PANE_B, 1, least(width = 80f)),
            Mutation.Insert(ROW, PANE_B, 1),
            Mutation.Create(WIDE, WidgetKind.Box),
            Mutation.SetModifier(WIDE, 0, ProtocolModifier.Size(250f, 20f)),
            Mutation.Insert(PANE_B, WIDE, 0),
        )
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f)) {
                ComposeRustContent(rememberComposeRustHost(FakeHostConnection(batch)))
            }
        }
        waitForIdle()
        fun width(id: Int) = onNodeWithTag(nodeTestTag(id)).getUnclippedBoundsInRoot().width.value
        assertEquals(220f to 80f, width(PANE_A) to width(PANE_B))
    }

    /**
     * A Row that takes its height from its content (a child fills the height) asks how tall the
     * panes are at the widths they are drawn at. The text's half is 150 px, but its sibling's
     * minimum leaves it 50, where it has more lines.
     */
    @Test
    fun fr70_row_is_as_tall_as_its_text_at_the_width_the_sibling_leaves() = runComposeUiTest {
        val words = PropertyValue.Text("one two six ten one two six ten one two six ten")
        val batch = listOf(
            Mutation.Create(ROOT, WidgetKind.Column),
            Mutation.Create(ROW, WidgetKind.Row),
            Mutation.SetModifier(ROW, 0, ProtocolModifier.Width(300f)),
            Mutation.Create(PANE_A, WidgetKind.Column),
            Mutation.SetModifier(PANE_A, 0, ProtocolModifier.Weight(1f)),
            Mutation.Create(TEXT, WidgetKind.Text),
            Mutation.SetProp(TEXT, PropertyKind.Text, words),
            Mutation.Insert(PANE_A, TEXT, 0),
            Mutation.Insert(ROW, PANE_A, 0),
            Mutation.Create(PANE_B, WidgetKind.Box),
            Mutation.SetModifier(PANE_B, 0, ProtocolModifier.Weight(1f)),
            Mutation.SetModifier(PANE_B, 1, ProtocolModifier.FillMaxHeight),
            Mutation.Create(WIDE, WidgetKind.Box),
            Mutation.SetModifier(WIDE, 0, ProtocolModifier.Size(250f, 20f)),
            Mutation.Insert(PANE_B, WIDE, 0),
            Mutation.Insert(ROW, PANE_B, 1),
            Mutation.Insert(ROOT, ROW, 0),
            Mutation.Create(REFERENCE, WidgetKind.Column),
            Mutation.SetModifier(REFERENCE, 0, ProtocolModifier.Width(50f)),
            Mutation.Create(REFERENCE_TEXT, WidgetKind.Text),
            Mutation.SetProp(REFERENCE_TEXT, PropertyKind.Text, words),
            Mutation.Insert(REFERENCE, REFERENCE_TEXT, 0),
            Mutation.Insert(ROOT, REFERENCE, 1),
        )
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f)) {
                ComposeRustContent(rememberComposeRustHost(FakeHostConnection(batch)))
            }
        }
        waitForIdle()
        fun boundsOf(id: Int) = onNodeWithTag(nodeTestTag(id)).getUnclippedBoundsInRoot()
        assertEquals(50f, boundsOf(PANE_A).width.value, 0.5f, "the text's pane takes what its sibling leaves")
        assertEquals(
            boundsOf(REFERENCE).height.value,
            boundsOf(ROW).height.value,
            0.5f,
            "the Row is as tall as the same text in 50 px",
        )
    }
}
