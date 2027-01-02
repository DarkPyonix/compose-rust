package dev.darkpyonix.composerust.test

import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.Density
import dev.darkpyonix.composerust.protocol.ColorRole
import dev.darkpyonix.composerust.protocol.ColorScheme
import dev.darkpyonix.composerust.protocol.DesignSystem
import dev.darkpyonix.composerust.protocol.Modifier as ProtocolModifier
import dev.darkpyonix.composerust.protocol.Mutation
import dev.darkpyonix.composerust.protocol.Paint
import dev.darkpyonix.composerust.protocol.PropertyKind
import dev.darkpyonix.composerust.protocol.PropertyValue
import dev.darkpyonix.composerust.protocol.Theme
import dev.darkpyonix.composerust.protocol.WidgetKind
import dev.darkpyonix.composerust.runtime.ComposeRustContent
import dev.darkpyonix.composerust.runtime.rememberComposeRustHost
import dev.darkpyonix.composerust.tooling.FakeHostConnection
import dev.darkpyonix.composerust.ui.node.nodeTestTag
import dev.darkpyonix.composerust.ui.pressInEasing
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

private const val PAGE = 1
private const val NODE = 2
private const val HANDLER = 77L

private const val WHITE = 0xFFFFFFFF.toInt()
private const val BLACK = 0xFF000000.toInt()
private const val RED = 0xFFFF0000.toInt()
private const val BLUE = 0xFF0000FF.toInt()
private const val GREEN = 0xFF00FF00.toInt()

/**
 * The hover style, the focus ring and the press style, measured in pixels.
 *
 * Every tree is a white page with 20 dp of padding round one pressable node, at a density
 * of 1, so a dp is a pixel and the node's top left corner is at (20, 20) on the page. The
 * modifier indices are the slots the Host's writer gives each modifier.
 */
@OptIn(ExperimentalTestApi::class)
class HoverFocusPressStyleTest {
    private fun theme() =
        Mutation.SetTheme(Theme(DesignSystem.Material3, DesignSystem.Material3, ColorScheme.Light, false))

    private fun page(
        widget: WidgetKind = WidgetKind.Box,
        width: Float = 80f,
        height: Float = 80f,
        fill: Paint? = Paint.Literal(WHITE),
        modifiers: List<Pair<Int, ProtocolModifier>> = emptyList(),
    ) = buildList {
        add(theme())
        add(Mutation.Create(PAGE, WidgetKind.Box))
        add(Mutation.SetModifier(PAGE, 14, ProtocolModifier.Background(Paint.Literal(WHITE))))
        add(Mutation.SetModifier(PAGE, 22, ProtocolModifier.Padding(20f)))
        add(Mutation.Create(NODE, widget))
        add(Mutation.SetProp(NODE, PropertyKind.OnClick, PropertyValue.Integer(HANDLER)))
        add(Mutation.SetModifier(NODE, 3, ProtocolModifier.Size(width, height)))
        if (fill != null) add(Mutation.SetModifier(NODE, 14, ProtocolModifier.Background(fill)))
        modifiers.forEach { (slot, value) -> add(Mutation.SetModifier(NODE, slot, value)) }
        add(Mutation.Insert(PAGE, NODE, 0))
    }

    private fun ComposeUiTest.show(batch: List<Mutation>) = show(FakeHostConnection(batch))

    private fun ComposeUiTest.show(connection: FakeHostConnection) {
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f)) {
                ComposeRustContent(rememberComposeRustHost(connection))
            }
        }
        waitForIdle()
    }

    /**
     * A pixel of the page, in page coordinates. The page fills the root from its top left
     * corner; the root is captured, because a capture of the page's own node leaves out its
     * padding, and with it the ring drawn outside the node and the node's press scale.
     */
    private fun ComposeUiTest.pagePixel(x: Int, y: Int): Int =
        onRoot().captureToImage().toPixelMap()[x, y].toArgb()

    private fun ComposeUiTest.hover() {
        onNodeWithTag(nodeTestTag(NODE)).performMouseInput { moveTo(center) }
        waitForIdle()
    }

    private fun ComposeUiTest.leave() {
        onNodeWithTag(nodeTestTag(NODE)).performMouseInput { moveTo(Offset(-15f, -15f)) }
        waitForIdle()
    }

    private fun red(argb: Int) = (argb shr 16) and 0xFF
    private fun green(argb: Int) = (argb shr 8) and 0xFF
    private fun blue(argb: Int) = argb and 0xFF
    private fun luma(argb: Int) = 0.299 * red(argb) + 0.587 * green(argb) + 0.114 * blue(argb)

    private fun assertNear(expected: Int, actual: Int, tolerance: Int, message: String) {
        assertTrue(abs(expected - actual) <= tolerance, "$message: expected $expected, was $actual")
    }

    @Test
    fun fr55_hover_style_fills_the_hovered_surface() {
        runComposeUiTest {
            show(page(modifiers = listOf(39 to ProtocolModifier.HoverStyle(Paint.Literal(RED), 0.5f, null, 1f))))
            assertEquals(WHITE, pagePixel(60, 60), "nothing is laid over a node the mouse is not over")
            hover()
            val hovered = pagePixel(60, 60)
            // Red at half its alpha over white, not the default dark 8% layer.
            assertNear(255, red(hovered), 2, "red")
            assertNear(128, green(hovered), 3, "green")
            assertNear(128, blue(hovered), 3, "blue")
            leave()
            assertEquals(WHITE, pagePixel(60, 60), "the layer goes when the mouse leaves")
        }
    }

    @Test
    fun fr55_hover_style_swaps_the_border_colour() {
        runComposeUiTest {
            show(
                page(
                    modifiers = listOf(
                        19 to ProtocolModifier.Border(4f, Paint.Literal(BLUE)),
                        39 to ProtocolModifier.HoverStyle(null, 0f, Paint.Literal(GREEN), 1f),
                    ),
                ),
            )
            // (21, 60) is inside the node's left border.
            val resting = pagePixel(21, 60)
            assertTrue(blue(resting) > 200 && green(resting) < 60, "the border is blue at rest: ${resting.toUInt().toString(16)}")
            hover()
            val hovered = pagePixel(21, 60)
            assertTrue(green(hovered) > 200 && blue(hovered) < 60, "the border is green while hovered: ${hovered.toUInt().toString(16)}")
            leave()
            assertEquals(resting, pagePixel(21, 60), "the border colour comes back when the mouse leaves")
        }
    }

    @Test
    fun fr55_hover_style_content_alpha() {
        runComposeUiTest {
            show(page(fill = Paint.Literal(BLACK), modifiers = listOf(39 to ProtocolModifier.HoverStyle(null, 0f, null, 0.88f))))
            assertEquals(BLACK, pagePixel(60, 60), "the node is opaque at rest")
            hover()
            // Black, under the default 8% layer, at 88% over the white page: 12% of 255
            // is 30.6, and the layer adds about 2.
            val hovered = pagePixel(60, 60)
            assertNear(32, red(hovered), 5, "the node fades to 0.88 while hovered")
            leave()
            assertEquals(BLACK, pagePixel(60, 60), "the node is opaque again once the mouse leaves")
        }
    }

    @Test
    fun fr55_button_has_the_default_hover() {
        fun hoveredPixel(widget: WidgetKind): Pair<Int, Int> {
            var result = 0 to 0
            runComposeUiTest {
                show(page(widget = widget))
                val resting = pagePixel(60, 60)
                hover()
                result = resting to pagePixel(60, 60)
            }
            return result
        }
        val (boxResting, boxHovered) = hoveredPixel(WidgetKind.Box)
        val (buttonResting, buttonHovered) = hoveredPixel(WidgetKind.Button)
        assertEquals(WHITE, boxResting)
        assertEquals(WHITE, buttonResting, "the button's own white background")
        assertNotEquals(boxResting, boxHovered, "a container without a hover style has the default layer")
        assertNotEquals(buttonResting, buttonHovered, "a button now has a hover")
        assertEquals(boxHovered, buttonHovered, "the button's hover is the same OnSurface 8% layer")
    }

    /**
     * The hover style is drawn on every surface that can be pressed: a container with a click
     * handler, a node with the `Clickable` modifier, and a button.
     */
    @Test
    fun fr55_hover_style_applies_to_every_pressable_surface() {
        val style = 39 to ProtocolModifier.HoverStyle(Paint.Literal(RED), 0.5f, null, 1f)
        val surfaces = mapOf(
            "a container with OnClick" to page(modifiers = listOf(style)),
            "a node with Clickable" to
                page(modifiers = listOf(12 to ProtocolModifier.Clickable(HANDLER), style))
                    .filterNot { it is Mutation.SetProp && it.property == PropertyKind.OnClick },
            "a button" to page(widget = WidgetKind.Button, modifiers = listOf(style)),
        )
        for ((name, batch) in surfaces) {
            runComposeUiTest {
                show(batch)
                assertEquals(WHITE, pagePixel(60, 60), "$name is white at rest")
                hover()
                val hovered = pagePixel(60, 60)
                assertNear(255, red(hovered), 2, "$name: red")
                assertNear(128, green(hovered), 3, "$name: green")
                assertNear(128, blue(hovered), 3, "$name: blue")
                leave()
                assertEquals(WHITE, pagePixel(60, 60), "$name keeps the layer after the mouse leaves")
            }
        }
    }

    /** What a hover looks like is the renderer's to draw: the Host hears nothing of it. */
    @Test
    fun fr55_hover_style_sends_the_host_no_event() {
        for (widget in listOf(WidgetKind.Box, WidgetKind.Button)) {
            runComposeUiTest {
                val style = ProtocolModifier.HoverStyle(Paint.Literal(RED), 0.5f, Paint.Literal(GREEN), 0.88f)
                val connection = FakeHostConnection(page(widget = widget, modifiers = listOf(39 to style)))
                show(connection)
                val before = connection.events.toList()
                hover()
                assertNotEquals(WHITE, pagePixel(60, 60), "the mouse is not over the $widget, so this shows nothing")
                leave()
                assertEquals(before, connection.events.toList(), "a hover over a $widget reached the Host")
            }
        }
    }

    @Test
    fun fr55_button_draws_the_keyboard_focus_ring() {
        // (60, 21) is just inside the top edge of an 80 by 40 button.
        runComposeUiTest {
            show(page(widget = WidgetKind.Button, height = 40f))
            val resting = pagePixel(60, 21)
            onNodeWithTag(nodeTestTag(NODE)).requestFocus()
            waitForIdle()
            assertNotEquals(resting, pagePixel(60, 21), "keyboard focus draws the ring")
        }
        runComposeUiTest {
            show(page(widget = WidgetKind.Button, height = 40f))
            val resting = pagePixel(60, 21)
            onNodeWithTag(nodeTestTag(NODE)).performMouseInput {
                moveTo(center)
                press()
                release()
                moveTo(Offset(-15f, -15f))
            }
            mainClock.advanceTimeBy(500)
            waitForIdle()
            assertEquals(resting, pagePixel(60, 21), "focus a pointer gave draws no ring")
        }
    }

    @Test
    fun fr55_focus_ring_offset_and_colour() {
        runComposeUiTest {
            show(
                page(
                    height = 40f,
                    modifiers = listOf(40 to ProtocolModifier.FocusRing(Paint.Literal(RED), 2f, 2f)),
                ),
            )
            // The node's left edge is at x = 20. A 2 dp ring 2 dp out covers x = 16 and 17.
            val row = 40
            assertEquals(WHITE, pagePixel(17, row), "no ring before focus")
            onNodeWithTag(nodeTestTag(NODE)).requestFocus()
            waitForIdle()
            assertEquals(RED, pagePixel(17, row), "the ring is the given colour")
            assertEquals(RED, pagePixel(16, row), "the ring is the given width")
            assertEquals(WHITE, pagePixel(15, row), "the ring ends 4 dp out")
            assertEquals(WHITE, pagePixel(19, row), "the ring starts 2 dp out")
            assertEquals(WHITE, pagePixel(21, row), "nothing is drawn inside the node")
            // The ring takes no room: the node is where it was.
            assertEquals(20f, onNodeWithTag(nodeTestTag(NODE)).fetchSemanticsNode().boundsInRoot.left)
        }
    }

    @Test
    fun fr51_press_style_tint() {
        fun pressed(style: ProtocolModifier.PressStyle?): Pair<Int, Int> {
            var result = 0 to 0
            runComposeUiTest {
                show(
                    page(
                        fill = Paint.Role(ColorRole.Primary),
                        modifiers = buildList {
                            add(28 to ProtocolModifier.PressFeedback(1f, 0.5f))
                            if (style != null) add(41 to style)
                        },
                    ),
                )
                hover()
                val hovered = pagePixel(60, 60)
                onNodeWithTag(nodeTestTag(NODE)).performMouseInput { press() }
                waitForIdle()
                result = hovered to pagePixel(60, 60)
            }
            return result
        }
        val nan = Float.NaN
        val (hovered, tinted) = pressed(ProtocolModifier.PressStyle(Paint.Role(ColorRole.OnPrimary), nan, 0f, 0f, 0f))
        assertTrue(luma(tinted) > luma(hovered) + 40, "an OnPrimary tint lightens the pressed Primary surface")
        val (plainHovered, plain) = pressed(null)
        assertTrue(luma(plain) < luma(plainHovered), "without a press style the tint is the dark content colour")
    }

    @Test
    fun fr51_press_style_easing() {
        // The default curve, and the given one in its place.
        assertEquals(CubicBezierEasing(0f, 0f, 0.58f, 1f), pressInEasing(null))
        val nan = Float.NaN
        assertEquals(CubicBezierEasing(0f, 0f, 0.58f, 1f), pressInEasing(ProtocolModifier.PressStyle(null, nan, 0f, 0f, 0f)))
        val given = pressInEasing(ProtocolModifier.PressStyle(null, 0.2f, 0f, 0f, 1f))
        assertEquals(CubicBezierEasing(0.2f, 0f, 0f, 1f), given)

        // Halfway through the 180 ms press the given curve is further along than the
        // default; the press-in animation of a pressed node runs along this curve.
        val default = pressInEasing(null)
        assertTrue(
            given.transform(0.5f) > default.transform(0.5f) + 0.05f,
            "the given curve is further along at the midpoint: ${given.transform(0.5f)} against ${default.transform(0.5f)}",
        )
    }

    /**
     * The node itself shrinks along the given curve: halfway into the press it is smaller than
     * a node on the default curve. Letting go has one curve, so both grow back alike.
     */
    @Test
    fun fr51_press_style_easing_shrinks_the_node() {
        val nan = Float.NaN
        val (defaultIn, defaultOut) = pressedEdges(ProtocolModifier.PressStyle(null, nan, 0f, 0f, 0f))
        val (givenIn, givenOut) = pressedEdges(ProtocolModifier.PressStyle(null, 0.2f, 0f, 0f, 1f))
        assertTrue(defaultIn > 24, "the press shrank nothing: the left edge is at $defaultIn, from 20 at rest")
        assertTrue(defaultIn < 39, "the press is over, not halfway: the left edge is at $defaultIn, 40 at the end")
        assertTrue(givenIn >= defaultIn + 2, "the given curve's edge is at $givenIn, the default's at $defaultIn")
        assertTrue(defaultOut in 21..39, "the release is not on its way: the left edge is at $defaultOut")
        assertTrue(abs(givenOut - defaultOut) <= 1, "letting go is at $givenOut with a given curve and $defaultOut without")
    }

    /**
     * The left edge of a black node pressed to half its size, halfway into the press and some
     * frames into the release. The edge goes from 20 to 40 and back.
     */
    private fun pressedEdges(style: ProtocolModifier.PressStyle): Pair<Int, Int> {
        var result = 0 to 0
        runComposeUiTest {
            show(
                page(
                    fill = Paint.Literal(BLACK),
                    modifiers = listOf(28 to ProtocolModifier.PressFeedback(0.5f, 0f), 41 to style),
                ),
            )
            fun edge(): Int {
                val row = onRoot().captureToImage().toPixelMap()
                return (0 until 60).first { luma(row[it, 60].toArgb()) < 128 }
            }
            hover()
            mainClock.autoAdvance = false
            onNodeWithTag(nodeTestTag(NODE)).performMouseInput { press() }
            // The animation's own first frame, whenever the press reaches it, then 80 of 180 ms.
            var frames = 0
            while (edge() == 20 && frames++ < 20) mainClock.advanceTimeByFrame()
            repeat(5) { mainClock.advanceTimeByFrame() }
            val pressed = edge()
            mainClock.advanceTimeBy(400)
            val held = edge()
            onNodeWithTag(nodeTestTag(NODE)).performMouseInput { release() }
            frames = 0
            while (edge() == held && frames++ < 40) mainClock.advanceTimeByFrame()
            repeat(2) { mainClock.advanceTimeByFrame() }
            result = pressed to edge()
        }
        return result
    }
}
