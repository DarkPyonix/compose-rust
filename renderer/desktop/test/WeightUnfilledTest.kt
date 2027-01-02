package dev.darkpyonix.composerust.test

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.Density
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
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertTrue

private const val ROW = 1
private const val LABEL = 2
private const val BADGE = 3
private const val INNER = 4

private const val OVERFLOW_ELLIPSIS = 2L

/**
 * Verifies #981 (`Modifier::weight_unfilled(f32)` / wire tag 48, Compose `weight(fill = false)`):
 * a short child keeps its intrinsic width so a trailing sibling sits immediately beside it, while
 * a long child is constrained to the remaining space so the trailing sibling still fits.
 */
@OptIn(ExperimentalTestApi::class)
class WeightUnfilledTest {
    @Test
    fun fr13_weight_unfilled_short_child_keeps_intrinsic_width_and_sibling_sits_beside() = runComposeUiTest {
        val batch = listOf(
            Mutation.Create(ROW, WidgetKind.Row),
            Mutation.SetModifier(ROW, 0, ProtocolModifier.Width(300f)),
            Mutation.Create(LABEL, WidgetKind.Text),
            Mutation.SetProp(LABEL, PropertyKind.Text, PropertyValue.Text("Hi")),
            Mutation.SetProp(LABEL, PropertyKind.MaxLines, PropertyValue.Integer(1L)),
            Mutation.SetProp(LABEL, PropertyKind.Overflow, PropertyValue.Integer(OVERFLOW_ELLIPSIS)),
            Mutation.SetModifier(LABEL, 0, ProtocolModifier.WeightUnfilled(1f)),
            Mutation.Insert(ROW, LABEL, 0),
            Mutation.Create(BADGE, WidgetKind.Box),
            Mutation.SetModifier(BADGE, 0, ProtocolModifier.Size(40f, 20f)),
            Mutation.Insert(ROW, BADGE, 1),
        )
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f)) {
                ComposeRustContent(rememberComposeRustHost(FakeHostConnection(batch)))
            }
        }
        waitForIdle()

        val labelBounds = onNodeWithTag(nodeTestTag(LABEL)).getUnclippedBoundsInRoot()
        val badgeBounds = onNodeWithTag(nodeTestTag(BADGE)).getUnclippedBoundsInRoot()

        assertTrue(
            labelBounds.width.value > 0f && labelBounds.width.value < 100f,
            "Short unfilled-weight Text should keep intrinsic width (< 100 px), got ${labelBounds.width.value}",
        )
        assertTrue(
            abs(badgeBounds.left.value - labelBounds.right.value) < 1f,
            "40 px Box should sit immediately beside short Text (text right=${labelBounds.right.value}, box left=${badgeBounds.left.value})",
        )
        assertTrue(
            abs(badgeBounds.width.value - 40f) < 1f,
            "Sibling Box should keep its 40 px width, got ${badgeBounds.width.value}",
        )
    }

    @Test
    fun fr13_weight_unfilled_long_child_elides_to_remaining_space_and_sibling_fits() = runComposeUiTest {
        val batch = listOf(
            Mutation.Create(ROW, WidgetKind.Row),
            Mutation.SetModifier(ROW, 0, ProtocolModifier.Width(200f)),
            Mutation.Create(LABEL, WidgetKind.Text),
            Mutation.SetProp(
                LABEL,
                PropertyKind.Text,
                PropertyValue.Text("A very long title that must truncate cleanly before the sibling badge"),
            ),
            Mutation.SetProp(LABEL, PropertyKind.MaxLines, PropertyValue.Integer(1L)),
            Mutation.SetProp(LABEL, PropertyKind.Overflow, PropertyValue.Integer(OVERFLOW_ELLIPSIS)),
            Mutation.SetModifier(LABEL, 0, ProtocolModifier.WeightUnfilled(1f)),
            Mutation.Insert(ROW, LABEL, 0),
            Mutation.Create(BADGE, WidgetKind.Box),
            Mutation.SetModifier(BADGE, 0, ProtocolModifier.Size(60f, 20f)),
            Mutation.Insert(ROW, BADGE, 1),
        )
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f)) {
                ComposeRustContent(rememberComposeRustHost(FakeHostConnection(batch)))
            }
        }
        waitForIdle()

        val labelBounds = onNodeWithTag(nodeTestTag(LABEL)).getUnclippedBoundsInRoot()
        val badgeBounds = onNodeWithTag(nodeTestTag(BADGE)).getUnclippedBoundsInRoot()

        assertTrue(
            labelBounds.width.value <= 140.5f,
            "Long unfilled-weight Text should be constrained to <= 140 px, got ${labelBounds.width.value}",
        )
        assertTrue(
            abs(badgeBounds.width.value - 60f) < 1f,
            "Sibling Box should keep its 60 px width, got ${badgeBounds.width.value}",
        )
        assertTrue(
            badgeBounds.right.value <= 200.5f,
            "Sibling Box should fit cleanly inside 200 px Row, got right=${badgeBounds.right.value}",
        )
    }

    /**
     * In every layout that stacks its children downwards, a short child with an unfilled
     * weight keeps its own height and the next one follows it at once, and a tall one stops
     * where the room left for it ends. In one that scrolls the room does not end.
     */
    @Test
    fun fr13_weight_unfilled_holds_in_every_vertical_layout() {
        for (stack in listOf(WidgetKind.Column, WidgetKind.Card, WidgetKind.Surface, WidgetKind.ScrollColumn)) {
            val (short, afterShort) = stacked(stack, 30f)
            assertTrue(abs(short - 30f) < 1f, "$stack: a 30 px child is $short px high")
            assertTrue(abs(afterShort) < 1f, "$stack: the next child is $afterShort px below the short one")
            val (tall, afterTall) = stacked(stack, 500f)
            if (stack == WidgetKind.ScrollColumn) {
                // It scrolls, so there is no end to the room and the child is as tall as it is.
                assertTrue(abs(tall - 500f) < 1f, "$stack: a 500 px child is $tall px high")
            } else {
                assertTrue(tall in 100f..260.5f, "$stack: a 500 px child is $tall px high, with 260 px left for it at most")
            }
            assertTrue(abs(afterTall) < 1f, "$stack: the next child is $afterTall px below the tall one")
        }
    }

    /**
     * A weighted column holding [content] px, then a 40 px box, in a [stack] 300 px high: the
     * weighted child's height, and the room between the two.
     */
    private fun stacked(stack: WidgetKind, content: Float): Pair<Float, Float> {
        var result = 0f to 0f
        runComposeUiTest {
            val batch = listOf(
                Mutation.Create(ROW, stack),
                Mutation.SetModifier(ROW, 0, ProtocolModifier.Size(200f, 300f)),
                Mutation.Create(LABEL, WidgetKind.Column),
                Mutation.SetModifier(LABEL, 0, ProtocolModifier.WeightUnfilled(1f)),
                // A weighted child that states no minimum is kept as tall as its content.
                Mutation.SetModifier(LABEL, 1, ProtocolModifier.SizeIn(Float.NaN, Float.NaN, 0f, Float.NaN)),
                Mutation.Create(INNER, WidgetKind.Box),
                Mutation.SetModifier(INNER, 0, ProtocolModifier.Size(50f, content)),
                Mutation.Insert(LABEL, INNER, 0),
                Mutation.Insert(ROW, LABEL, 0),
                Mutation.Create(BADGE, WidgetKind.Box),
                Mutation.SetModifier(BADGE, 0, ProtocolModifier.Size(50f, 40f)),
                Mutation.Insert(ROW, BADGE, 1),
            )
            setContent {
                CompositionLocalProvider(LocalDensity provides Density(1f)) {
                    ComposeRustContent(rememberComposeRustHost(FakeHostConnection(batch)))
                }
            }
            waitForIdle()
            val weighted = onNodeWithTag(nodeTestTag(LABEL)).getUnclippedBoundsInRoot()
            val next = onNodeWithTag(nodeTestTag(BADGE)).getUnclippedBoundsInRoot()
            result = (weighted.bottom - weighted.top).value to (next.top - weighted.bottom).value
        }
        return result
    }
}
