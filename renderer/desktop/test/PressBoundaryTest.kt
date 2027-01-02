package dev.darkpyonix.composerust.test

import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.PixelMap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import dev.darkpyonix.composerust.protocol.ColorRole
import dev.darkpyonix.composerust.protocol.ColorScheme
import dev.darkpyonix.composerust.protocol.DesignSystem
import dev.darkpyonix.composerust.protocol.DesignTokens
import dev.darkpyonix.composerust.protocol.HostEvent
import dev.darkpyonix.composerust.protocol.IconRole
import dev.darkpyonix.composerust.protocol.Modifier as ProtocolModifier
import dev.darkpyonix.composerust.protocol.Mutation
import dev.darkpyonix.composerust.protocol.Paint
import dev.darkpyonix.composerust.protocol.PropertyKind
import dev.darkpyonix.composerust.protocol.PropertyValue
import dev.darkpyonix.composerust.protocol.SemanticsRole
import dev.darkpyonix.composerust.protocol.Theme
import dev.darkpyonix.composerust.protocol.WidgetKind
import dev.darkpyonix.composerust.runtime.ComposeRustContent
import dev.darkpyonix.composerust.runtime.rememberComposeRustHost
import dev.darkpyonix.composerust.tooling.FakeHostConnection
import dev.darkpyonix.composerust.ui.node.nodeTestTag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

private const val PAGE = 1
private const val NODE = 2
private const val OPTION = 3
private const val HANDLER = 77L

/** The page's own room round the node, and the node's size, in dp and, at a density of 1, pixels. */
private const val ROOM = 24f
private const val WIDTH = 80f
private const val HEIGHT = 60f

/** A ground no fill, ink or layer comes near, so what a press touches outside a node shows. */
private const val GROUND = 0xFFFF00FF.toInt()
private const val FILL = 0xFFE0E0E0.toInt()

private val SIZE = ProtocolModifier.Size(WIDTH, HEIGHT)
private val FILLED = ProtocolModifier.Background(Paint.Literal(FILL))
private val LINED = ProtocolModifier.Border(2f, Paint.Literal(FILL))
private val ROUND = ProtocolModifier.Shape(16f, 16f, 16f, 16f)
private val CORNERS = ProtocolModifier.CornerEach(0f, 20f, 4f, 12f)
private val CUT = ProtocolModifier.Clip(true)
private val ROOMY = ProtocolModifier.Padding(8f)
private val SIDES = ProtocolModifier.PaddingEach(4f, 8f, 12f, 2f)
private val MOVED = ProtocolModifier.Offset(6f, 4f)
private val CLICK = ProtocolModifier.Clickable(HANDLER)

/** Takes away the shadow, which is not part of the surface a press covers. */
private val FLAT = ProtocolModifier.Elevation(0f)

/** One pressable node: how it is declared and which system draws it. */
private class Case(
    val widget: WidgetKind,
    val modifiers: List<ProtocolModifier>,
    val system: DesignSystem = DesignSystem.Cupertino,
    val hovers: Boolean = true,
) {
    override fun toString() = "$system $widget $modifiers"
}

private fun case(widget: WidgetKind, vararg modifiers: ProtocolModifier) = Case(widget, modifiers.toList())

/**
 * A press, and a hover, covers the surface of what is pressed: all of it and nothing else.
 *
 * Every tree is one node on a magenta page. The pixels of the page must be the page's own
 * under a press, and every pixel in the surface's colour must change, the ones beside a
 * rounded corner included. Only the blended pixels on the outline itself are left out.
 */
@OptIn(ExperimentalTestApi::class)
class PressBoundaryTest {
    private fun tree(case: Case) = buildList {
        add(Mutation.SetTheme(Theme(case.system, case.system, ColorScheme.Light, false)))
        add(Mutation.Create(PAGE, WidgetKind.Column))
        add(Mutation.SetModifier(PAGE, 0, ProtocolModifier.Background(Paint.Literal(GROUND))))
        add(Mutation.SetModifier(PAGE, 1, ProtocolModifier.Padding(ROOM)))
        add(Mutation.Create(NODE, case.widget))
        if (case.modifiers.none { it is ProtocolModifier.Clickable }) {
            add(Mutation.SetProp(NODE, PropertyKind.OnClick, PropertyValue.Integer(HANDLER)))
        }
        // A tint that covers the surface at once and leaves it its size.
        val all = case.modifiers + ProtocolModifier.PressFeedback(1f, 0.5f)
        all.forEachIndexed { index, value -> add(Mutation.SetModifier(NODE, index, value)) }
        add(Mutation.Insert(PAGE, NODE, 0))
        if (case.widget == WidgetKind.Chip || case.widget == WidgetKind.FloatingAction) {
            add(Mutation.SetProp(NODE, PropertyKind.Text, PropertyValue.Text("New")))
        }
        if (case.widget == WidgetKind.Dropdown) {
            add(Mutation.Create(OPTION, WidgetKind.Text))
            add(Mutation.SetProp(OPTION, PropertyKind.Text, PropertyValue.Text("One")))
            add(Mutation.Insert(NODE, OPTION, 0))
        }
    }

    private fun ComposeUiTest.picture(): PixelMap = onRoot().captureToImage().toPixelMap()

    private class Pictures(val rest: PixelMap, val hovered: PixelMap, val pressed: PixelMap)

    private fun pictures(case: Case): Pictures {
        var result: Pictures? = null
        runComposeUiTest {
            val connection = FakeHostConnection(tree(case))
            setContent {
                CompositionLocalProvider(LocalDensity provides Density(1f)) {
                    ComposeRustContent(rememberComposeRustHost(connection))
                }
            }
            waitForIdle()
            val rest = picture()
            onNodeWithTag(nodeTestTag(NODE)).performMouseInput { moveTo(center) }
            waitForIdle()
            val hovered = picture()
            mainClock.autoAdvance = false
            onNodeWithTag(nodeTestTag(NODE)).performMouseInput { press() }
            mainClock.advanceTimeBy(400)
            result = Pictures(rest, hovered, picture())
            assertEquals(
                emptyList(),
                connection.events.filterIsInstance<HostEvent.ProtocolError>().map { it.message },
                "$case",
            )
        }
        return result!!
    }

    private fun PixelMap.argb(x: Int, y: Int) = this[x, y].toArgb()

    private inline fun PixelMap.forEachPixel(visit: (x: Int, y: Int, argb: Int) -> Unit) {
        for (y in 0 until height) for (x in 0 until width) visit(x, y, argb(x, y))
    }

    /** The colour most of the node is drawn in, which is its surface's. */
    private fun PixelMap.surfaceColour(): Int {
        val counts = HashMap<Int, Int>()
        forEachPixel { _, _, argb ->
            if (argb != GROUND && (argb ushr 24) == 0xFF) counts[argb] = (counts[argb] ?: 0) + 1
        }
        return counts.maxBy { it.value }.key
    }

    private fun assertCoversTheSurface(name: String, surface: Int, rest: PixelMap, touched: PixelMap) {
        var spilled = 0
        var missed = 0
        var covered = 0
        var first: String? = null
        rest.forEachPixel { x, y, argb ->
            val changed = touched.argb(x, y) != argb
            when (argb) {
                GROUND -> if (changed) {
                    spilled++
                    if (first == null) first = "spills at ($x, $y)"
                }
                surface -> if (changed) {
                    covered++
                } else {
                    missed++
                    if (first == null) first = "misses ($x, $y)"
                }
            }
        }
        assertTrue(covered + missed > 300, "$name: found only ${covered + missed} pixels of a surface")
        assertEquals(0 to 0, spilled to missed, "$name: pixels outside the surface to pixels missed on it; it $first")
    }

    private fun check(cases: List<Case>) = cases.forEach { case ->
        val pictures = pictures(case)
        val surface = if (FILLED in case.modifiers) FILL else pictures.rest.surfaceColour()
        if (case.hovers) assertCoversTheSurface("hover over $case", surface, pictures.rest, pictures.hovered)
        assertCoversTheSurface("press on $case", surface, pictures.rest, pictures.pressed)
    }

    /** Whatever order a container's modifiers stand in, its press is where its fill is. */
    @Test
    fun fr51_a_press_covers_a_containers_fill_in_every_order() {
        val orders = listOf(
            listOf(SIZE, FILLED),
            listOf(SIZE, ROUND, FILLED, ROOMY),
            listOf(SIZE, FILLED, ROUND, ROOMY),
            listOf(SIZE, FILLED, ROOMY, ROUND),
            listOf(SIZE, ROOMY, FILLED),
            listOf(SIZE, ROOMY, ROUND, FILLED),
            listOf(SIZE, ROOMY, FILLED, ROUND),
            listOf(SIZE, SIDES, ROUND, FILLED),
            listOf(SIZE, CORNERS, FILLED, SIDES),
            listOf(SIZE, SIDES, CORNERS, CUT, FILLED),
            listOf(SIZE, ROOMY, ROUND, FILLED, SIDES),
            listOf(ROOMY, SIZE, ROUND, FILLED),
            listOf(SIZE, ROUND, FILLED, MOVED),
            listOf(SIZE, ROOMY, MOVED, ROUND, FILLED),
            listOf(MOVED, SIZE, ROOMY, FILLED),
        )
        for (widget in listOf(WidgetKind.Box, WidgetKind.Row, WidgetKind.Column)) {
            check(orders.map { Case(widget, it) })
        }
    }

    /** The `Clickable` modifier says that a node is pressed, not where. */
    @Test
    fun fr51_a_press_covers_the_fill_wherever_the_clickable_stands() {
        val drawn = listOf(SIZE, ROUND, ROOMY, FILLED, ROOMY)
        check((0..drawn.size).map { at -> Case(WidgetKind.Box, drawn.take(at) + CLICK + drawn.drop(at)) })
        check(listOf(case(WidgetKind.Button, CLICK, SIZE, FILLED), case(WidgetKind.Card, CLICK, FLAT, SIZE, FILLED)))
    }

    /** A card, a panel and a button have the design system's corner, and so has a fill of the Host's. */
    @Test
    fun fr51_a_press_covers_the_surface_a_design_system_draws() {
        val orders = listOf(
            listOf(SIZE),
            listOf(SIZE, ROOMY),
            listOf(SIZE, ROUND, ROOMY),
            listOf(SIZE, FILLED),
            listOf(SIZE, FILLED, ROOMY),
            listOf(SIZE, ROOMY, FILLED),
            listOf(SIZE, ROUND, FILLED, ROOMY),
            listOf(SIZE, CORNERS, FILLED, SIDES),
        )
        for (widget in listOf(WidgetKind.Card, WidgetKind.Surface, WidgetKind.Button)) {
            check(orders.map { Case(widget, listOf(FLAT) + it) })
        }
    }

    /** A field that opens a list, a chip and a floating action, each with a fill of the Host's. */
    @Test
    fun fr51_a_press_covers_the_fill_of_a_field_a_chip_and_an_action() {
        val orders = listOf(listOf(FILLED), listOf(FILLED, ROOMY), listOf(ROUND, FILLED, ROOMY))
        check(
            orders.map { Case(WidgetKind.Dropdown, listOf(SIZE) + it, DesignSystem.Fluent) } +
                Case(WidgetKind.Dropdown, listOf(SIZE, ROOMY), DesignSystem.Fluent) +
                Case(WidgetKind.Chip, listOf(FILLED, ProtocolModifier.Padding(12f)), hovers = false) +
                Case(WidgetKind.FloatingAction, listOf(FILLED, ProtocolModifier.Padding(16f)), DesignSystem.Fluent, hovers = false),
        )
    }

    /** With no fill, the outline a node draws is where its press ends. */
    @Test
    fun fr55_a_press_ends_at_the_line_round_a_node_without_a_fill() {
        for (order in listOf(listOf(SIZE, LINED, ROOMY), listOf(SIZE, ROOMY, LINED), listOf(SIZE, SIDES, ROUND, LINED))) {
            val case = Case(WidgetKind.Box, order)
            val pictures = pictures(case)
            val line = boxOf { x, y -> pictures.rest.argb(x, y) == FILL }
            val pressed = boxOf { x, y -> pictures.pressed.argb(x, y) != pictures.rest.argb(x, y) }
            // The line is drawn over the press, so the press shows from its inner edge.
            assertEquals(line, pressed.grownBy(2), "$case")
        }
    }

    /** With neither, the press covers the node and the room inside it, as it always has. */
    @Test
    fun fr55_a_press_covers_the_padding_of_a_node_that_draws_nothing() {
        val pictures = pictures(case(WidgetKind.Box, SIZE, ROOMY))
        val pressed = boxOf { x, y -> pictures.pressed.argb(x, y) != pictures.rest.argb(x, y) }
        val left = ROOM.toInt()
        assertEquals(listOf(left, left, left + WIDTH.toInt() - 1, left + HEIGHT.toInt() - 1), pressed)
    }

    /** The left, top, right and bottom pixel that [holds] is true of, on the page with its room. */
    private fun boxOf(holds: (x: Int, y: Int) -> Boolean): List<Int> {
        val found = ArrayList<Pair<Int, Int>>()
        for (y in 0 until (HEIGHT + 2 * ROOM).toInt()) {
            for (x in 0 until (WIDTH + 2 * ROOM).toInt()) if (holds(x, y)) found += x to y
        }
        assertTrue(found.isNotEmpty(), "no pixel was found")
        return listOf(found.minOf { it.first }, found.minOf { it.second }, found.maxOf { it.first }, found.maxOf { it.second })
    }

    private fun List<Int>.grownBy(by: Int) = listOf(this[0] - by, this[1] - by, this[2] + by, this[3] + by)

    /** Material marks the icon of a destination with a pill, and a press shows on that pill. */
    @Test
    fun fr51_a_press_on_a_destination_covers_its_mark() {
        val container = 0xFF000000.toInt() or DesignTokens.of(DesignSystem.Material3).color(ColorRole.SurfaceContainer, dark = false)
        val mark = 0xFF000000.toInt() or DesignTokens.of(DesignSystem.Material3).color(ColorRole.SurfaceVariant, dark = false)
        assertNotEquals(container, mark)
        val navigation = 1
        val destinations = listOf(2, 3)
        for (pressed in destinations) runDesktopComposeUiTest(400, 600) {
            val batch = buildList {
                add(Mutation.SetTheme(Theme(DesignSystem.Material3, DesignSystem.Material3, ColorScheme.Light, false)))
                add(Mutation.Create(navigation, WidgetKind.Navigation))
                add(Mutation.SetProp(navigation, PropertyKind.SelectedIndex, PropertyValue.Integer(0)))
                destinations.forEachIndexed { index, id ->
                    add(Mutation.Create(id, WidgetKind.NavigationItem))
                    add(Mutation.SetProp(id, PropertyKind.Text, PropertyValue.Text("Place")))
                    add(Mutation.SetProp(id, PropertyKind.Icon, PropertyValue.Integer(IconRole.Home.ordinal + 1L)))
                    add(Mutation.Insert(navigation, id, index))
                }
            }
            setContent {
                CompositionLocalProvider(LocalDensity provides Density(1f)) {
                    ComposeRustContent(
                        rememberComposeRustHost(FakeHostConnection(batch)),
                        Modifier.requiredSize(400.dp, 600.dp),
                    )
                }
            }
            waitForIdle()
            val rest = picture()
            mainClock.autoAdvance = false
            onNodeWithTag(nodeTestTag(pressed), useUnmergedTree = true).performMouseInput {
                moveTo(center)
                press()
            }
            mainClock.advanceTimeBy(400)
            val touched = picture()
            val changed = ArrayList<Pair<Int, Int>>()
            var missed = 0
            rest.forEachPixel { x, y, argb ->
                if (touched.argb(x, y) != argb) {
                    changed += x to y
                } else if (argb == mark && pressed == destinations.first()) {
                    missed++
                }
            }
            assertEquals(0, missed, "pixels of the chosen destination's mark the press left as they were")
            val width = changed.maxOf { it.first } - changed.minOf { it.first } + 1
            val height = changed.maxOf { it.second } - changed.minOf { it.second } + 1
            assertEquals(56 to 34, width to height, "the press on destination $pressed is the size of the mark")
        }
    }

    /** The menu entry the keyboard is on is marked on its own surface, in its own corners. */
    @Test
    fun fr51_the_keyboards_mark_on_a_menu_entry_covers_its_surface() = runComposeUiTest {
        val dialog = 2
        val menu = 3
        val entries = listOf(10, 11)
        val batch = buildList {
            add(Mutation.Create(PAGE, WidgetKind.Box))
            add(Mutation.Create(dialog, WidgetKind.Dialog))
            add(Mutation.SetProp(dialog, PropertyKind.Open, PropertyValue.Bool(true)))
            add(Mutation.SetProp(dialog, PropertyKind.OnDismiss, PropertyValue.Integer(HANDLER)))
            add(Mutation.Insert(PAGE, dialog, 0))
            add(Mutation.Create(menu, WidgetKind.Column))
            add(Mutation.SetModifier(menu, 0, ProtocolModifier.Semantics(SemanticsRole.Menu, 0)))
            add(Mutation.SetModifier(menu, 1, ProtocolModifier.Background(Paint.Literal(GROUND))))
            add(Mutation.Insert(dialog, menu, 0))
            entries.forEachIndexed { index, id ->
                val selected = if (index == 0) 2 shl 2 else 1 shl 2
                val look = listOf(
                    ProtocolModifier.Semantics(SemanticsRole.MenuItem, selected),
                    SIZE, ROOMY, ProtocolModifier.Shape(20f, 20f, 20f, 20f), FILLED,
                )
                add(Mutation.Create(id, WidgetKind.Box))
                add(Mutation.SetProp(id, PropertyKind.OnClick, PropertyValue.Integer(HANDLER)))
                look.forEachIndexed { slot, value -> add(Mutation.SetModifier(id, slot, value)) }
                add(Mutation.Insert(menu, id, index))
            }
        }
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f)) {
                ComposeRustContent(rememberComposeRustHost(FakeHostConnection(batch)))
            }
        }
        waitForIdle()
        fun menuPicture() = onNodeWithTag(nodeTestTag(menu)).captureToImage().toPixelMap()
        val rest = menuPicture()
        onNodeWithTag(nodeTestTag(entries[0])).performKeyInput { pressKey(Key.DirectionDown) }
        waitForIdle()
        onNodeWithTag(nodeTestTag(entries[1])).assertIsFocused()
        val marked = menuPicture()
        // The second entry is the lower half of the menu.
        var covered = 0
        rest.forEachPixel { x, y, argb ->
            if (y < HEIGHT.toInt()) return@forEachPixel
            when (argb) {
                GROUND -> assertEquals(GROUND, marked.argb(x, y), "the mark is outside the entry at ($x, $y)")
                FILL -> {
                    assertNotEquals(FILL, marked.argb(x, y), "the mark leaves out the entry's pixel at ($x, $y)")
                    covered++
                }
            }
        }
        assertTrue(covered > 300, "found only $covered pixels of the entry")
    }
}
