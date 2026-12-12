package dev.darkpyonix.composerust.test

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PixelMap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import dev.darkpyonix.composerust.design.HostPlatform
import dev.darkpyonix.composerust.design.resolveTheme
import dev.darkpyonix.composerust.protocol.ColorRole
import dev.darkpyonix.composerust.protocol.ColorScheme
import dev.darkpyonix.composerust.protocol.DesignSystem
import dev.darkpyonix.composerust.protocol.HostEvent
import dev.darkpyonix.composerust.protocol.Modifier as ProtocolModifier
import dev.darkpyonix.composerust.protocol.Mutation
import dev.darkpyonix.composerust.protocol.PropertyKind
import dev.darkpyonix.composerust.protocol.PropertyValue
import dev.darkpyonix.composerust.protocol.ScrollbarWidth
import dev.darkpyonix.composerust.protocol.Theme
import dev.darkpyonix.composerust.protocol.WidgetKind
import dev.darkpyonix.composerust.runtime.ComposeRustContent
import dev.darkpyonix.composerust.runtime.rememberComposeRustHost
import dev.darkpyonix.composerust.tooling.FakeHostConnection
import dev.darkpyonix.composerust.ui.node.NodeTable
import dev.darkpyonix.composerust.ui.node.nodeTestTag
import dev.darkpyonix.composerust.ui.node.scrollbarThickness
import dev.darkpyonix.composerust.ui.node.scrollbarThumb
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val CONTAINER = 1
private const val FIRST_CHILD = 10

/** The length of the container along its scroll axis, in pixels at one pixel to the dp. */
private const val VIEWPORT = 200f

/** The container's size across its scroll axis. */
private const val CROSS = 100f

private val THEME = Theme(DesignSystem.Material3, DesignSystem.Material3, ColorScheme.Light, false)

/**
 * A scroll container [VIEWPORT] long holding [children] children of that length each, with
 * [width] sent as its `ScrollbarWidth`, or nothing sent when it is null.
 */
private fun container(widget: WidgetKind, width: ScrollbarWidth?, children: Int): List<Mutation> = buildList {
    val vertical = widget == WidgetKind.ScrollColumn
    val size = if (vertical) ProtocolModifier.Size(CROSS, VIEWPORT) else ProtocolModifier.Size(VIEWPORT, CROSS)
    add(Mutation.SetTheme(THEME))
    add(Mutation.Create(CONTAINER, widget))
    add(Mutation.SetModifier(CONTAINER, 0, size))
    if (width != null) {
        add(Mutation.SetProp(CONTAINER, PropertyKind.ScrollbarWidth, PropertyValue.Integer((width.ordinal + 1).toLong())))
    }
    for (index in 0 until children) {
        add(Mutation.Create(FIRST_CHILD + index, WidgetKind.Box))
        add(Mutation.SetModifier(FIRST_CHILD + index, 0, size))
        add(Mutation.Insert(CONTAINER, FIRST_CHILD + index, index))
    }
}

@OptIn(ExperimentalTestApi::class)
private fun ComposeUiTest.show(batch: List<Mutation>): FakeHostConnection {
    val connection = FakeHostConnection(batch)
    setContent {
        CompositionLocalProvider(LocalDensity provides Density(1f)) {
            ComposeRustContent(rememberComposeRustHost(connection))
        }
    }
    waitForIdle()
    return connection
}

/**
 * Puts a finger on the container and drags it a quarter of the viewport toward the end
 * without lifting, so the scroll is still in progress, and returns the container's pixels.
 */
@OptIn(ExperimentalTestApi::class)
private fun ComposeUiTest.pixelsWhileDragging(vertical: Boolean): PixelMap {
    mainClock.autoAdvance = false
    onNodeWithTag(nodeTestTag(CONTAINER)).performTouchInput {
        val start = if (vertical) Offset(CROSS / 2, VIEWPORT - 20f) else Offset(VIEWPORT - 20f, CROSS / 2)
        down(start)
        repeat(5) {
            val step = -VIEWPORT / 20
            moveBy(if (vertical) Offset(0f, step) else Offset(step, 0f), delayMillis = 16)
        }
    }
    mainClock.advanceTimeBy(400)
    return onNodeWithTag(nodeTestTag(CONTAINER)).captureToImage().toPixelMap()
}

/** Lifts the finger and lets the bar fade out completely. */
@OptIn(ExperimentalTestApi::class)
private fun ComposeUiTest.releaseAndWait() {
    onNodeWithTag(nodeTestTag(CONTAINER)).performTouchInput { up() }
    mainClock.advanceTimeBy(3_000)
    waitForIdle()
}

/**
 * How many pixels of [color] lie on a line across the scroll axis through the middle of the
 * thumb's travel, counted in from the end edge.
 */
private fun PixelMap.barThickness(vertical: Boolean, color: Color): Int {
    var count = 0
    // The thumb is half the viewport long here and has moved a little, so the line a
    // quarter of the way along always crosses it.
    val along = (VIEWPORT / 4).toInt()
    for (offset in 0 until CROSS.toInt()) {
        val pixel = if (vertical) this[width - 1 - offset, along] else this[along, height - 1 - offset]
        if (pixel.isClose(color)) count++ else if (count > 0) break
    }
    return count
}

private fun Color.isClose(other: Color): Boolean =
    abs(red - other.red) < 0.02f && abs(green - other.green) < 0.02f &&
        abs(blue - other.blue) < 0.02f && alpha > 0.95f

/**
 * Whether anything is drawn on that line over the window's own fill. The window paints the
 * theme's background behind the container, and the children here paint nothing.
 */
private fun PixelMap.anyBar(vertical: Boolean): Boolean {
    val along = (VIEWPORT / 4).toInt()
    return (0 until CROSS.toInt()).any { offset ->
        val pixel = if (vertical) this[width - 1 - offset, along] else this[along, height - 1 - offset]
        !pixel.isClose(windowFill)
    }
}

private val resolved = resolveTheme(THEME, HostPlatform.Unknown, systemDark = false, highContrast = { false })
private val windowFill: Color = resolved.color(ColorRole.Background)
private val outlineVariant: Color = resolved.color(ColorRole.OutlineVariant)

/** A scroll container draws its scrollbar from the design system's scroll tokens. */
@OptIn(ExperimentalTestApi::class)
class ScrollbarTokensTest {
    /**
     * With nothing sent, an overflowing column shows a 4 dp bar in the outline variant
     * colour while it scrolls, and the bar is gone once the scroll stops.
     */
    @Test
    fun fr62_scrollbar_auto_follows_design_system_tokens() = runComposeUiTest {
        val connection = show(container(WidgetKind.ScrollColumn, width = null, children = 2))
        val pixels = pixelsWhileDragging(vertical = true)
        assertEquals(4, pixels.barThickness(vertical = true, outlineVariant), "the bar's thickness while scrolling")
        releaseAndWait()
        val after = onNodeWithTag(nodeTestTag(CONTAINER)).captureToImage().toPixelMap()
        assertFalse(after.anyBar(vertical = true), "the bar is still drawn after the scroll stopped")
        assertEquals(emptyList(), connection.errors())
    }

    /** `Thin` draws the bar at half the token thickness. */
    @Test
    fun fr62_scrollbar_thin_is_half_the_token_thickness() = runComposeUiTest {
        show(container(WidgetKind.ScrollRow, ScrollbarWidth.Thin, children = 2))
        val pixels = pixelsWhileDragging(vertical = false)
        assertEquals(2, pixels.barThickness(vertical = false, outlineVariant), "a thin bar's thickness")
        assertEquals(2.dp, scrollbarThickness(ScrollbarWidth.Thin, 4.dp))
    }

    /** `None` draws no bar, and the container still scrolls under a drag. */
    @Test
    fun fr62_scrollbar_none_hides_the_bar_and_keeps_scrolling() = runComposeUiTest {
        val connection = show(container(WidgetKind.ScrollRow, ScrollbarWidth.None, children = 2))
        val before = onNodeWithTag(nodeTestTag(FIRST_CHILD)).getUnclippedBoundsInRoot().left
        val pixels = pixelsWhileDragging(vertical = false)
        assertFalse(pixels.anyBar(vertical = false), "a container with no scrollbar drew one")
        val after = onNodeWithTag(nodeTestTag(FIRST_CHILD)).getUnclippedBoundsInRoot().left
        assertTrue(after < before, "the content did not scroll: $before then $after")
        assertNull(scrollbarThickness(ScrollbarWidth.None, 4.dp))
        assertEquals(emptyList(), connection.errors())
    }

    /** Content that fits has nothing to scroll, so no bar is drawn. */
    @Test
    fun fr62_scrollbar_not_drawn_without_overflow() {
        assertNull(scrollbarThumb(viewport = VIEWPORT, value = 0, maxValue = 0))
        assertNotNull(scrollbarThumb(viewport = VIEWPORT, value = 0, maxValue = 200))
        val (start, length) = scrollbarThumb(viewport = 200f, value = 200, maxValue = 200)!!
        assertEquals(100f, length, "a viewport showing half the content has a thumb half its length")
        assertEquals(100f, start, "at the end the thumb reaches the end")
        runComposeUiTest {
            show(container(WidgetKind.ScrollColumn, width = null, children = 1))
            val pixels = pixelsWhileDragging(vertical = true)
            assertFalse(pixels.anyBar(vertical = true), "a column whose content fits drew a bar")
        }
    }

    /** The lazy containers and other widgets do not take the property. */
    @Test
    fun fr62_scrollbar_width_belongs_to_the_plain_scroll_containers() {
        assertTrue(NodeTable.supportsProperty(WidgetKind.ScrollRow, PropertyKind.ScrollbarWidth))
        assertTrue(NodeTable.supportsProperty(WidgetKind.ScrollColumn, PropertyKind.ScrollbarWidth))
        assertFalse(NodeTable.supportsProperty(WidgetKind.LazyColumn, PropertyKind.ScrollbarWidth))
        assertFalse(NodeTable.supportsProperty(WidgetKind.Row, PropertyKind.ScrollbarWidth))
    }
}

private fun FakeHostConnection.errors(): List<Any> = events.filterIsInstance<HostEvent.ProtocolError>()
