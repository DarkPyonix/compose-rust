package dev.darkpyonix.composerust.test

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.assertWidthIsEqualTo
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.click
import androidx.compose.ui.geometry.Offset
import dev.darkpyonix.composerust.protocol.HostEvent
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.width
import dev.darkpyonix.composerust.protocol.ColorScheme
import dev.darkpyonix.composerust.protocol.DesignSystem
import dev.darkpyonix.composerust.protocol.Modifier as ProtocolModifier
import dev.darkpyonix.composerust.protocol.Mutation
import dev.darkpyonix.composerust.protocol.Paint
import dev.darkpyonix.composerust.protocol.PropertyKind
import dev.darkpyonix.composerust.protocol.PropertyValue
import dev.darkpyonix.composerust.protocol.ShapeRole
import dev.darkpyonix.composerust.protocol.Theme
import dev.darkpyonix.composerust.protocol.WidgetKind
import dev.darkpyonix.composerust.runtime.ComposeRustContent
import dev.darkpyonix.composerust.runtime.rememberComposeRustHost
import dev.darkpyonix.composerust.tooling.FakeHostConnection
import dev.darkpyonix.composerust.ui.node.nodeTestTag
import dev.darkpyonix.composerust.ui.platform.FrameRequestSource
import dev.darkpyonix.composerust.ui.platform.LocalFrameRequests
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

/**
 * A Switch, Slider and Checkbox draw with the colours and the size the Host named, and
 * keep the design system's look for every slot it did not name.
 */
@OptIn(ExperimentalTestApi::class)
class ControlColoursTest {
    private val root = 1
    private val control = 2

    private val ink = 0xFF1C1B19.toInt()
    private val white = 0xFFFFFFFF.toInt()
    private val red = 0xFFFF0000.toInt()
    private val green = 0xFF00FF00.toInt()

    private fun literal(argb: Int) = PropertyValue.Integer((2L shl 32) or (argb.toLong() and 0xffffffffL))

    private fun size(width: Float, height: Float) = PropertyValue.Bytes(
        ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putFloat(width).putFloat(height).array(),
    )

    /** One control on a white 240x80 page, with the properties the test names. */
    private fun render(
        system: DesignSystem,
        widget: WidgetKind,
        properties: List<Pair<PropertyKind, PropertyValue>>,
        extra: List<Mutation> = emptyList(),
        check: androidx.compose.ui.test.ComposeUiTest.(java.awt.image.BufferedImage) -> Unit,
    ) {
        runComposeUiTest {
            val mutations = buildList {
                add(Mutation.SetTheme(Theme(system, system, ColorScheme.Light, false)))
                add(Mutation.Create(root, WidgetKind.Box))
                add(Mutation.SetModifier(root, 0, ProtocolModifier.Size(240f, 80f)))
                add(Mutation.SetModifier(root, 1, ProtocolModifier.Background(Paint.Literal(white))))
                add(Mutation.Create(control, widget))
                properties.forEach { (kind, value) -> add(Mutation.SetProp(control, kind, value)) }
                addAll(extra)
                add(Mutation.Insert(root, control, 0))
            }
            setContent {
                ComposeRustContent(rememberComposeRustHost(FakeHostConnection(mutations)))
            }
            waitForIdle()
            check(onNodeWithTag(nodeTestTag(root)).captureToImage().toAwtImage())
        }
    }

    @Test
    fun fr67_a_switch_with_a_size_and_colours_measures_that_size_and_draws_them() {
        DesignSystem.entries.forEach { system ->
            render(
                system,
                WidgetKind.Switch,
                listOf(
                    PropertyKind.Checked to PropertyValue.Bool(true),
                    PropertyKind.ControlSize to size(36f, 20f),
                    PropertyKind.TrackColor to literal(ink),
                    PropertyKind.ThumbColor to literal(red),
                ),
            ) { image ->
                onNodeWithTag(nodeTestTag(control)).assertWidthIsEqualTo(36.dp)
                onNodeWithTag(nodeTestTag(control)).assertHeightIsEqualTo(20.dp)
                // The track, left of the thumb, and the thumb, 16 dp across at the right end.
                assertEquals(ink, image.getRGB(5, 10), "$system: the checked track")
                assertEquals(red, image.getRGB(26, 10), "$system: the thumb")
                // Outside the 36x20 box is the page.
                assertEquals(white, image.getRGB(40, 10), "$system: beyond the track")
            }
        }
    }

    @Test
    fun fr67_a_slider_draws_the_filled_and_the_remaining_track_in_the_colours_named() {
        listOf(DesignSystem.Material3, DesignSystem.Fluent).forEach { system ->
            render(
                system,
                WidgetKind.Slider,
                listOf(
                    PropertyKind.Value to PropertyValue.Float(0.5f),
                    PropertyKind.Min to PropertyValue.Float(0f),
                    PropertyKind.Max to PropertyValue.Float(1f),
                    PropertyKind.ActiveTrackColor to literal(ink),
                    PropertyKind.TrackColor to literal(green),
                    PropertyKind.ThumbColor to literal(red),
                ),
                extra = listOf(Mutation.SetModifier(control, 0, ProtocolModifier.Size(200f, 48f))),
            ) { image ->
                assertEquals(ink, image.getRGB(30, 24), "$system: the filled part")
                assertEquals(green, image.getRGB(170, 24), "$system: the remaining part")
            }
        }
    }

    @Test
    fun fr67_a_checked_checkbox_is_a_filled_square_with_a_check_in_the_colour_named() {
        DesignSystem.entries.forEach { system ->
            render(
                system,
                WidgetKind.Checkbox,
                listOf(
                    PropertyKind.Checked to PropertyValue.Bool(true),
                    PropertyKind.ControlSize to size(18f, 18f),
                    PropertyKind.ContainerColor to literal(ink),
                    PropertyKind.CheckColor to literal(white),
                ),
                extra = listOf(Mutation.SetModifier(control, 0, ProtocolModifier.ShapeRole(ShapeRole.None))),
            ) { image ->
                onNodeWithTag(nodeTestTag(control)).assertWidthIsEqualTo(18.dp)
                onNodeWithTag(nodeTestTag(control)).assertHeightIsEqualTo(18.dp)
                // The corner of a square filled box is the container colour.
                assertEquals(ink, image.getRGB(1, 1), "$system: the box")
                assertEquals(ink, image.getRGB(16, 2), "$system: the box")
                // The check passes through the middle of the box in white.
                var whitePixels = 0
                for (y in 2 until 16) for (x in 2 until 16) if (image.getRGB(x, y) == white) whitePixels++
                check(whitePixels > 8) { "$system: no white check inside the box ($whitePixels)" }
            }
        }
    }

    /**
     * A Checkbox's corners follow the node's corner modifier in every design system: a box
     * rounded by 5 dp leaves its corner pixel to the page and fills inside it, and a corner
     * radius alone, with no colour and no size, rounds the design system's own box too,
     * Material 3's included.
     */
    @Test
    fun fr67_checkbox_corner_radius_follows_the_corner_modifier() {
        val rounded = Mutation.SetModifier(control, 0, ProtocolModifier.Shape(5f, 5f, 5f, 5f))
        val square = Mutation.SetModifier(control, 0, ProtocolModifier.ShapeRole(ShapeRole.None))
        val checked = PropertyKind.Checked to PropertyValue.Bool(true)
        DesignSystem.entries.forEach { system ->
            render(
                system,
                WidgetKind.Checkbox,
                listOf(
                    checked,
                    PropertyKind.ControlSize to size(18f, 18f),
                    PropertyKind.ContainerColor to literal(ink),
                ),
                extra = listOf(rounded),
            ) { image ->
                assertEquals(white, image.getRGB(0, 0), "$system: the rounded corner is the page")
                assertEquals(white, image.getRGB(17, 17), "$system: the rounded corner is the page")
                assertEquals(ink, image.getRGB(9, 1), "$system: inside the box along its top edge")
                assertEquals(ink, image.getRGB(1, 9), "$system: inside the box along its left edge")
            }
            // With nothing but the corner, the design system's checked box is drawn with it.
            render(system, WidgetKind.Checkbox, listOf(checked), extra = listOf(square)) { image ->
                assertNotEquals(white, image.getRGB(0, 0), "$system: a square checked box fills its corner")
            }
            render(system, WidgetKind.Checkbox, listOf(checked), extra = listOf(rounded)) { image ->
                assertEquals(white, image.getRGB(0, 0), "$system: the corner radius alone rounds the box")
                assertNotEquals(white, image.getRGB(9, 1), "$system: the box is still filled inside")
            }
        }
    }

    /**
     * A mixed Checkbox is a filled box with a dash across its middle in the check colour,
     * and no check, in every design system, whether or not the Host also says it is checked.
     */
    @Test
    fun fr67_mixed_checkbox_draws_a_dash() {
        DesignSystem.entries.forEach { system ->
            listOf(false, true).forEach { checked ->
                render(
                    system,
                    WidgetKind.Checkbox,
                    listOf(
                        PropertyKind.Checked to PropertyValue.Bool(checked),
                        PropertyKind.Indeterminate to PropertyValue.Bool(true),
                        PropertyKind.ControlSize to size(18f, 18f),
                        PropertyKind.ContainerColor to literal(ink),
                        PropertyKind.CheckColor to literal(white),
                    ),
                    extra = listOf(Mutation.SetModifier(control, 0, ProtocolModifier.ShapeRole(ShapeRole.None))),
                ) { image ->
                    val state = "$system (checked: $checked)"
                    // The box is filled.
                    assertEquals(ink, image.getRGB(1, 1), "$state: the box")
                    assertEquals(ink, image.getRGB(9, 3), "$state: above the dash")
                    // The dash runs across the middle row in the check colour.
                    for (x in 6..12) assertEquals(white, image.getRGB(x, 9), "$state: the dash at x=$x")
                    // Where the check's short stroke would end, low in the box, there is none.
                    assertEquals(ink, image.getRGB(7, 13), "$state: no check")
                    assertEquals(ink, image.getRGB(13, 6), "$state: no check")
                }
            }
        }
    }

    /**
     * A Checkbox's outline colour is its border in every design system, unchecked, checked
     * and mixed alike, and a box that names none has no pixel of it.
     */
    @Test
    fun fr67_checkbox_outline_color_draws_the_border() {
        val square = Mutation.SetModifier(control, 0, ProtocolModifier.ShapeRole(ShapeRole.None))
        val side = PropertyKind.ControlSize to size(30f, 30f)
        DesignSystem.entries.forEach { system ->
            val states = listOf(
                "unchecked" to listOf(PropertyKind.Checked to PropertyValue.Bool(false)),
                "checked" to listOf(
                    PropertyKind.Checked to PropertyValue.Bool(true),
                    PropertyKind.ContainerColor to literal(ink),
                ),
                "mixed" to listOf(
                    PropertyKind.Indeterminate to PropertyValue.Bool(true),
                    PropertyKind.ContainerColor to literal(ink),
                ),
            )
            states.forEach { (state, properties) ->
                render(
                    system,
                    WidgetKind.Checkbox,
                    properties + side + (PropertyKind.OutlineColor to literal(red)),
                    extra = listOf(square),
                ) { image ->
                    // Down the left edge of the box, away from the corners.
                    for (y in 6..24) {
                        val pixel = image.getRGB(0, y)
                        val reddish = ((pixel shr 16) and 0xff) > 0xa0 && ((pixel shr 8) and 0xff) < 0x60
                        check(reddish) { "$system ($state): the border at (0, $y) is ${Integer.toHexString(pixel)}, not red" }
                    }
                }
            }
            render(system, WidgetKind.Checkbox, listOf(side), extra = listOf(square)) { image ->
                assertEquals(0, near(image, red), "$system: no red in a box that names no outline")
            }
        }
    }

    private fun bar(thickness: Float, inset: Float, radius: Float) = PropertyValue.Bytes(
        ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN)
            .putFloat(thickness).putFloat(inset).putFloat(radius).array(),
    )

    private fun isRed(pixel: Int) = ((pixel shr 16) and 0xff) > 0xa0 && ((pixel shr 8) and 0xff) < 0x60

    /**
     * A Checkbox's outline width is drawn in every state and every design system, on a box
     * the application filled as well: a 3 dp red border reaches the third column of pixels,
     * which the 1.5 dp line a named colour gets by default does not.
     */
    @Test
    fun fr67_checkbox_outline_width_draws_in_every_state() {
        val square = Mutation.SetModifier(control, 0, ProtocolModifier.ShapeRole(ShapeRole.None))
        val look = listOf(
            PropertyKind.ControlSize to size(30f, 30f),
            PropertyKind.ContainerColor to literal(ink),
            PropertyKind.OutlineColor to literal(red),
        )
        DesignSystem.entries.forEach { system ->
            val states = listOf(
                "unchecked" to listOf(PropertyKind.Checked to PropertyValue.Bool(false)),
                "checked" to listOf(PropertyKind.Checked to PropertyValue.Bool(true)),
                "mixed" to listOf(PropertyKind.Indeterminate to PropertyValue.Bool(true)),
            )
            states.forEach { (state, properties) ->
                render(
                    system,
                    WidgetKind.Checkbox,
                    properties + look + (PropertyKind.OutlineWidth to PropertyValue.Float(3f)),
                    extra = listOf(square),
                ) { image ->
                    for (y in 6..24) for (x in 0..2) {
                        val pixel = image.getRGB(x, y)
                        check(isRed(pixel)) { "$system ($state): the border at ($x, $y) is ${Integer.toHexString(pixel)}, not red" }
                    }
                    // Below the tick, whose round cap at (6.6, 15.6) reaches (5, 15).
                    if (state == "checked") {
                        assertEquals(ink, image.getRGB(5, 24), "$system ($state): the box is filled inside the border")
                    }
                }
            }
            // Without a width, the named colour keeps today's thinner line.
            render(system, WidgetKind.Checkbox, states[0].second + look, extra = listOf(square)) { image ->
                check(!isRed(image.getRGB(2, 15))) { "$system: a box with no outline width draws a thinner border" }
            }
        }
    }

    /**
     * An unfilled mixed 18 dp box with a 1.5 dp outline and a bar 2 dp thick, inset 3 dp,
     * radius 1: the border and the bar take the checked fill colour, the inside around the
     * bar is not filled, and the bar spans from 3 dp inside the border on each side across
     * the middle two rows, in every design system.
     */
    @Test
    fun fr67_unfilled_mixed_checkbox_draws_an_inset_bar() {
        DesignSystem.entries.forEach { system ->
            render(
                system,
                WidgetKind.Checkbox,
                listOf(
                    PropertyKind.Indeterminate to PropertyValue.Bool(true),
                    PropertyKind.ControlSize to size(18f, 18f),
                    PropertyKind.ContainerColor to literal(ink),
                    PropertyKind.CheckColor to literal(white),
                    PropertyKind.OutlineWidth to PropertyValue.Float(1.5f),
                    PropertyKind.MixedFill to PropertyValue.Bool(false),
                    PropertyKind.MixedBar to bar(2f, 3f, 1f),
                ),
                extra = listOf(Mutation.SetModifier(control, 0, ProtocolModifier.ShapeRole(ShapeRole.None))),
            ) { image ->
                // The border's outer column is ink, down the left and the right.
                for (y in 4..13) {
                    assertEquals(ink, image.getRGB(0, y), "$system: the left border at y=$y")
                    assertEquals(ink, image.getRGB(17, y), "$system: the right border at y=$y")
                }
                // The bar: rows 8 and 9, from x = 1.5 + 3 = 4.5 to 18 - 4.5 = 13.5. Its 1 dp
                // corners antialias the end columns 4, 5, 12 and 13, so only 6 to 11 are solid.
                for (y in 8..9) for (x in 6..11) {
                    assertEquals(ink, image.getRGB(x, y), "$system: the bar at ($x, $y)")
                }
                // Between the border and the bar, and above and below the bar, the box is not filled.
                for (x in listOf(2, 3, 14, 15)) {
                    assertNotEquals(ink, image.getRGB(x, 9), "$system: the gap beside the bar at x=$x")
                }
                for (y in listOf(3, 6, 11, 14)) {
                    assertNotEquals(ink, image.getRGB(9, y), "$system: the inside at y=$y is not filled")
                }
            }
        }
    }

    /**
     * A Checkbox that received the outline width, the mixed fill and the mixed bar and then
     * had them removed draws the same pixels as one that never had them, mixed and checked.
     */
    @Test
    fun fr67_checkbox_outline_width_and_mixed_shape_default_unchanged() {
        val square = Mutation.SetModifier(control, 0, ProtocolModifier.ShapeRole(ShapeRole.None))
        DesignSystem.entries.forEach { system ->
            listOf(
                PropertyKind.Indeterminate to PropertyValue.Bool(true),
                PropertyKind.Checked to PropertyValue.Bool(true),
            ).forEach { state ->
                val base = listOf(state, PropertyKind.ControlSize to size(18f, 18f))
                var plain: java.awt.image.BufferedImage? = null
                render(system, WidgetKind.Checkbox, base, extra = listOf(square)) { plain = it }
                val given = listOf(
                    PropertyKind.OutlineWidth to PropertyValue.Float(3f),
                    PropertyKind.MixedFill to PropertyValue.Bool(false),
                    PropertyKind.MixedBar to bar(2f, 3f, 1f),
                )
                val removed = given.map { (kind, _) -> Mutation.SetProp(control, kind, PropertyValue.None) }
                render(system, WidgetKind.Checkbox, base + given, extra = listOf(square) + removed) { image ->
                    val before = plain!!
                    for (y in 0 until 18) for (x in 0 until 18) {
                        assertEquals(before.getRGB(x, y), image.getRGB(x, y), "$system ($state): pixel ($x, $y)")
                    }
                }
            }
        }
    }

    /** How many pixels of the 30 by 30 corner of `image` are within a small distance of `argb`. */
    private fun near(image: java.awt.image.BufferedImage, argb: Int): Int {
        var count = 0
        for (y in 0 until 30) for (x in 0 until 30) {
            val pixel = image.getRGB(x, y)
            val close = (0..2).all { shift ->
                val a = (pixel shr (shift * 8)) and 0xff
                val b = (argb shr (shift * 8)) and 0xff
                kotlin.math.abs(a - b) <= 24
            }
            if (close) count++
        }
        return count
    }

    @Test
    fun fr67_radio_button_colours() {
        DesignSystem.entries.forEach { system ->
            for (selected in listOf(true, false)) {
                render(
                    system,
                    WidgetKind.RadioButton,
                    listOf(
                        PropertyKind.Checked to PropertyValue.Bool(selected),
                        PropertyKind.ControlSize to size(30f, 30f),
                        PropertyKind.ContainerColor to literal(red),
                        PropertyKind.CheckColor to literal(green),
                    ),
                ) { image ->
                    onNodeWithTag(nodeTestTag(control)).assertWidthIsEqualTo(30.dp)
                    onNodeWithTag(nodeTestTag(control)).assertHeightIsEqualTo(30.dp)
                    // The ring is drawn in the colour named, selected or not.
                    val ring = near(image, red)
                    check(ring >= 8) { "$system (selected: $selected): the ring is not red ($ring pixels)" }
                    // A selected button's dot is the dot colour; an unselected one has none.
                    if (selected) {
                        assertEquals(green, image.getRGB(15, 15), "$system: the dot")
                    } else {
                        assertNotEquals(green, image.getRGB(15, 15), "$system: no dot when not selected")
                    }
                    // The button is a circle: its corner is the page.
                    assertEquals(white, image.getRGB(0, 0), "$system: outside the ring")
                }
            }
            // A radio button that names nothing keeps the design system's own colours.
            render(
                system,
                WidgetKind.RadioButton,
                listOf(PropertyKind.Checked to PropertyValue.Bool(true)),
            ) { image ->
                assertEquals(0, near(image, red), "$system: no red in the default radio button")
                assertEquals(0, near(image, green), "$system: no green in the default radio button")
            }
        }
    }

    @Test
    fun fr67_radio_button_without_ring_colour_keeps_the_system_fill() {
        // Only the dot colour is named, so the fill a selected button gets in these systems
        // stays the design system's own: every pixel that differs from the default button
        // is part of the dot in the middle, none of it is the ring or the fill around it.
        listOf(DesignSystem.Cupertino, DesignSystem.Gnome, DesignSystem.LiquidGlass).forEach { system ->
            val selected = listOf(PropertyKind.Checked to PropertyValue.Bool(true), PropertyKind.ControlSize to size(30f, 30f))
            val plain = snapshot(system, WidgetKind.RadioButton, selected)
            val dotted = snapshot(system, WidgetKind.RadioButton, selected + (PropertyKind.CheckColor to literal(green)))
            val width = 240
            val left = plain.pixels.indices.filter { plain.pixels[it] != dotted.pixels[it] }
            check(left.isNotEmpty()) { "$system: the dot colour changed nothing" }
            left.forEach { index ->
                val x = index % width
                val y = index / width
                check(x in 8..22 && y in 8..22) { "$system: pixel ($x, $y) outside the dot changed, so the fill did not stay the system's" }
            }
        }
    }

    /** The measured size of the control and the page around it, after the Host sent `afterwards`, if it did. */
    private class Snapshot(val width: Float, val height: Float, val pixels: List<Int>)

    private fun snapshot(
        system: DesignSystem,
        widget: WidgetKind,
        properties: List<Pair<PropertyKind, PropertyValue>>,
        afterwards: List<Mutation> = emptyList(),
        extra: List<Mutation> = emptyList(),
    ): Snapshot {
        lateinit var result: Snapshot
        runComposeUiTest {
            val frames = FrameRequestSource()
            val mutations = buildList {
                add(Mutation.SetTheme(Theme(system, system, ColorScheme.Light, false)))
                add(Mutation.Create(root, WidgetKind.Box))
                add(Mutation.SetModifier(root, 0, ProtocolModifier.Size(240f, 80f)))
                add(Mutation.SetModifier(root, 1, ProtocolModifier.Background(Paint.Literal(white))))
                add(Mutation.Create(control, widget))
                properties.forEach { (kind, value) -> add(Mutation.SetProp(control, kind, value)) }
                addAll(extra)
                add(Mutation.Insert(root, control, 0))
            }
            val connection = FakeHostConnection(mutations)
            setContent {
                CompositionLocalProvider(LocalFrameRequests provides frames) {
                    ComposeRustContent(rememberComposeRustHost(connection))
                }
            }
            waitForIdle()
            if (afterwards.isNotEmpty()) {
                connection.scheduleFrame(afterwards)
                frames.request()
                waitForIdle()
            }
            val bounds = onNodeWithTag(nodeTestTag(control)).getUnclippedBoundsInRoot()
            val image = onNodeWithTag(nodeTestTag(root)).captureToImage().toAwtImage()
            val pixels = buildList { for (y in 0 until image.height) for (x in 0 until image.width) add(image.getRGB(x, y)) }
            result = Snapshot(bounds.width.value, bounds.height.value, pixels)
        }
        return result
    }

    @Test
    fun fr67_removing_the_colours_and_size_returns_the_defaults() {
        val named = listOf(
            PropertyKind.ControlSize to size(36f, 20f),
            PropertyKind.TrackColor to literal(ink),
            PropertyKind.ThumbColor to literal(red),
        )
        DesignSystem.entries.forEach { system ->
            val checked = PropertyKind.Checked to PropertyValue.Bool(true)
            val reference = snapshot(system, WidgetKind.Switch, listOf(checked))
            val styled = snapshot(system, WidgetKind.Switch, listOf(checked) + named)
            assertEquals(36f, styled.width, "$system: the size was applied")
            assertNotEquals(reference.pixels, styled.pixels, "$system: the colours were applied")
            val removed = snapshot(
                system,
                WidgetKind.Switch,
                listOf(checked) + named,
                afterwards = named.map { (kind, _) -> Mutation.SetProp(control, kind, PropertyValue.None) },
            )
            assertEquals(reference.width, removed.width, "$system: the width after the removal")
            assertEquals(reference.height, removed.height, "$system: the height after the removal")
            assertEquals(reference.pixels, removed.pixels, "$system: the pixels after the removal")
        }
    }

    @Test
    fun fr67_removing_the_checkbox_colours_and_size_returns_the_defaults() {
        val named = listOf(
            PropertyKind.ControlSize to size(30f, 30f),
            PropertyKind.ContainerColor to literal(ink),
            PropertyKind.CheckColor to literal(red),
        )
        DesignSystem.entries.forEach { system ->
            val checked = PropertyKind.Checked to PropertyValue.Bool(true)
            val reference = snapshot(system, WidgetKind.Checkbox, listOf(checked))
            val styled = snapshot(system, WidgetKind.Checkbox, listOf(checked) + named)
            assertEquals(30f, styled.width, "$system: the size was applied")
            assertNotEquals(reference.pixels, styled.pixels, "$system: the colours were applied")
            val removed = snapshot(
                system,
                WidgetKind.Checkbox,
                listOf(checked) + named,
                afterwards = named.map { (kind, _) -> Mutation.SetProp(control, kind, PropertyValue.None) },
            )
            assertEquals(reference.width, removed.width, "$system: the width after the removal")
            assertEquals(reference.height, removed.height, "$system: the height after the removal")
            assertEquals(reference.pixels, removed.pixels, "$system: the pixels after the removal")
        }
    }

    @Test
    fun fr67_control_look_is_not_recomputed_for_unchanged_properties() {
        val system = DesignSystem.entries.first()
        val theme = dev.darkpyonix.composerust.design.ResolvedTheme(
            system = system,
            tokens = dev.darkpyonix.composerust.protocol.DesignTokens.of(system),
            rules = dev.darkpyonix.composerust.design.rulesFor(system),
            dark = false,
        )
        val node = dev.darkpyonix.composerust.ui.node.Node(control, WidgetKind.Switch)
        node.props[PropertyKind.TrackColor] = literal(ink)
        val looks = mutableListOf<dev.darkpyonix.composerust.design.ControlLook>()
        runComposeUiTest {
            val tick = androidx.compose.runtime.mutableIntStateOf(0)
            setContent {
                tick.intValue
                looks += dev.darkpyonix.composerust.design.rememberControlLook(node, theme)
            }
            waitForIdle()
            tick.intValue = 1
            waitForIdle()
            node.props[PropertyKind.TrackColor] = literal(red)
            waitForIdle()
        }
        check(looks.size >= 2) { "the content was composed ${looks.size} times" }
        assertEquals(true, looks[0] === looks[1], "an unchanged node gets the look it had")
        assertEquals(false, looks.last() === looks[0], "a changed colour makes a new look")
    }

    /**
     * A thumb sized by the application is drawn at that diameter in every design system,
     * the slider keeps the height it had, dragging the thumb moves the value, and where the
     * slider is drawn shorter than 44 dp a press just below it still lands on it.
     */
    @Test
    fun fr67_slider_thumb_size() {
        val blue = 0xFF0000FF.toInt()
        val handler = 61L
        DesignSystem.entries.forEach { system ->
            fun mutations(thumb: Float?) = buildList {
                add(Mutation.SetTheme(Theme(system, system, ColorScheme.Light, false)))
                add(Mutation.Create(root, WidgetKind.Box))
                add(Mutation.SetModifier(root, 0, ProtocolModifier.Size(240f, 80f)))
                add(Mutation.SetModifier(root, 1, ProtocolModifier.Background(Paint.Literal(blue))))
                add(Mutation.Create(control, WidgetKind.Slider))
                add(Mutation.SetProp(control, PropertyKind.Value, PropertyValue.Float(0.5f)))
                add(Mutation.SetProp(control, PropertyKind.Min, PropertyValue.Float(0f)))
                add(Mutation.SetProp(control, PropertyKind.Max, PropertyValue.Float(1f)))
                add(Mutation.SetProp(control, PropertyKind.ThumbColor, literal(red)))
                add(Mutation.SetProp(control, PropertyKind.OnValueChange, PropertyValue.Integer(handler)))
                if (thumb != null) add(Mutation.SetProp(control, PropertyKind.ThumbSize, PropertyValue.Float(thumb)))
                add(Mutation.SetModifier(control, 0, ProtocolModifier.Width(200f)))
                add(Mutation.Insert(root, control, 0))
            }
            var defaultHeight = 0f
            runComposeUiTest {
                setContent { ComposeRustContent(rememberComposeRustHost(FakeHostConnection(mutations(null)))) }
                waitForIdle()
                defaultHeight = onNodeWithTag(nodeTestTag(control)).getUnclippedBoundsInRoot().height.value
            }
            runComposeUiTest {
                val connection = FakeHostConnection(mutations(12f))
                setContent { ComposeRustContent(rememberComposeRustHost(connection)) }
                waitForIdle()
                val bounds = onNodeWithTag(nodeTestTag(control)).getUnclippedBoundsInRoot()
                assertEquals(defaultHeight, bounds.height.value, "$system: the slider's height")

                // The thumb sits in the middle of a 200 dp slider at 0.5. Down that column,
                // everything that is not the page is the thumb, the track having a smaller
                // height or a gap there.
                val image = onNodeWithTag(nodeTestTag(root)).captureToImage().toAwtImage()
                var painted = 0
                for (y in 0 until image.height) {
                    val pixel = image.getRGB(100, y)
                    val far = (0..2).any { shift ->
                        val a = (pixel shr (shift * 8)) and 0xff
                        val b = (blue shr (shift * 8)) and 0xff
                        kotlin.math.abs(a - b) > 40
                    }
                    if (far) painted++
                }
                check(painted in 11..13) { "$system: the thumb is $painted px tall, not 12" }

                // Dragging the thumb to the right moves the value up.
                onNodeWithTag(nodeTestTag(control)).performTouchInput {
                    down(center)
                    moveBy(Offset(30f, 0f))
                    moveBy(Offset(30f, 0f))
                    up()
                }
                waitForIdle()
                val dragged = connection.nodeEvents.filterIsInstance<HostEvent.ValueChanged>()
                check(dragged.isNotEmpty() && dragged.last().value > 0.6) { "$system: the drag moved nothing: $dragged" }

                // A slider drawn shorter than 44 dp still takes a press just under its edge.
                val height = bounds.height.value
                if (height < 40f) {
                    val below = height + (44f - height) / 4f
                    onNodeWithTag(nodeTestTag(control)).performTouchInput { click(Offset(40f, below)) }
                    waitForIdle()
                    val pressed = connection.nodeEvents.filterIsInstance<HostEvent.ValueChanged>().last()
                    check(pressed.value < 0.3) { "$system: a press ${below - height} dp below the slider missed it: $pressed" }
                }
            }
        }
    }

    @Test
    fun fr15_progress_indicator_draws_named_colors() {
        listOf(DesignSystem.Material3, DesignSystem.Cupertino).forEach { system ->
            render(
                system,
                WidgetKind.ProgressIndicator,
                listOf(
                    PropertyKind.Value to PropertyValue.Float(0.5f),
                    PropertyKind.Determinate to PropertyValue.Bool(true),
                    PropertyKind.Circular to PropertyValue.Bool(false),
                    PropertyKind.Color to literal(ink),
                    PropertyKind.TrackColor to literal(green),
                ),
                extra = listOf(Mutation.SetModifier(control, 0, ProtocolModifier.Size(200f, 10f))),
            ) { image ->
                var indicatorFound = false
                var trackFound = false
                for (y in 0 until 10) {
                    if (image.getRGB(30, y) == ink) indicatorFound = true
                    if (image.getRGB(170, y) == green) trackFound = true
                }
                check(indicatorFound) { "$system: indicator ink not found at x=30" }
                check(trackFound) { "$system: track green not found at x=170" }
            }
        }
    }
    /**
     * A hit area larger than the control keeps the control at its own size. A 14 dp checkbox
     * in a 26x21 dp target draws a 14x14 box in the middle of it, leaves the rest to the
     * page, and still toggles from the target's corners.
     */
    @Test
    fun fr67_checkbox_in_a_larger_hit_area_draws_its_own_size_centred() {
        val handler = 7L
        DesignSystem.entries.forEach { system ->
            val mutations = listOf(
                Mutation.SetTheme(Theme(system, system, ColorScheme.Light, false)),
                Mutation.Create(root, WidgetKind.Box),
                Mutation.SetModifier(root, 0, ProtocolModifier.Size(240f, 80f)),
                Mutation.SetModifier(root, 1, ProtocolModifier.Background(Paint.Literal(white))),
                Mutation.Create(control, WidgetKind.Checkbox),
                Mutation.SetProp(control, PropertyKind.Checked, PropertyValue.Bool(true)),
                Mutation.SetProp(control, PropertyKind.ControlSize, size(14f, 14f)),
                Mutation.SetProp(control, PropertyKind.ContainerColor, literal(ink)),
                Mutation.SetProp(control, PropertyKind.CheckColor, literal(white)),
                Mutation.SetProp(control, PropertyKind.OnValueChange, PropertyValue.Integer(handler)),
                Mutation.SetModifier(control, 0, ProtocolModifier.ShapeRole(ShapeRole.None)),
                Mutation.SetModifier(control, 1, ProtocolModifier.Size(26f, 21f)),
                Mutation.Insert(root, control, 0),
            )
            runComposeUiTest {
                val connection = FakeHostConnection(mutations)
                setContent { ComposeRustContent(rememberComposeRustHost(connection)) }
                waitForIdle()
                onNodeWithTag(nodeTestTag(control)).assertWidthIsEqualTo(26.dp)
                onNodeWithTag(nodeTestTag(control)).assertHeightIsEqualTo(21.dp)

                // The box spans x 6 to 20 and y 3.5 to 17.5; outside it the page shows.
                val image = onNodeWithTag(nodeTestTag(root)).captureToImage().toAwtImage()
                assertEquals(ink, image.getRGB(7, 5), "$system: the box's top left")
                assertEquals(ink, image.getRGB(19, 16), "$system: the box's bottom right")
                assertEquals(white, image.getRGB(1, 1), "$system: the hit area's corner is not drawn")
                assertEquals(white, image.getRGB(3, 10), "$system: left of the box")
                assertEquals(white, image.getRGB(23, 10), "$system: right of the box")
                assertEquals(white, image.getRGB(13, 1), "$system: above the box")
                assertEquals(white, image.getRGB(13, 19), "$system: below the box")

                // Both corners of the target, outside the drawn box, still toggle it.
                onNodeWithTag(nodeTestTag(control)).performTouchInput { click(Offset(1f, 1f)) }
                waitForIdle()
                onNodeWithTag(nodeTestTag(control)).performTouchInput { click(Offset(25f, 20f)) }
                waitForIdle()
                val toggles = connection.nodeEvents.filterIsInstance<HostEvent.ValueChanged>()
                assertEquals(2, toggles.size, "$system: presses in the hit area: $toggles")
            }
        }
    }
}
