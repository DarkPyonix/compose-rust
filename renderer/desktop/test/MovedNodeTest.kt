package dev.darkpyonix.composerust.test

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.MouseButton
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.Density
import dev.darkpyonix.composerust.foundation.pointerKindBit
import dev.darkpyonix.composerust.protocol.HostEvent
import dev.darkpyonix.composerust.protocol.Modifier as ProtocolModifier
import dev.darkpyonix.composerust.protocol.Mutation
import dev.darkpyonix.composerust.protocol.Paint
import dev.darkpyonix.composerust.protocol.PointerKind
import dev.darkpyonix.composerust.protocol.PropertyKind
import dev.darkpyonix.composerust.protocol.PropertyValue
import dev.darkpyonix.composerust.protocol.WidgetKind
import dev.darkpyonix.composerust.runtime.ComposeRustContent
import dev.darkpyonix.composerust.runtime.rememberComposeRustHost
import dev.darkpyonix.composerust.tooling.FakeHostConnection
import dev.darkpyonix.composerust.ui.node.nodeTestTag
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private const val PAGE = 1
private const val FIRST = 2
private const val MIDDLE = 3
private const val LAST = 4

/** Two pixels to the dp, so a position in the wrong unit shows. */
private const val SCALE = 2f

private val POINTER_KINDS = listOf(
    PointerKind.Down, PointerKind.Up, PointerKind.Move, PointerKind.Enter, PointerKind.Leave, PointerKind.ContextMenu,
).fold(0) { mask, kind -> mask or pointerKindBit(kind) }.toLong()

private fun at(x: Float, y: Float) = Offset(x * SCALE, y * SCALE)

private fun MutableList<Mutation>.node(id: Int, vararg modifiers: ProtocolModifier, click: Boolean = true) {
    add(Mutation.Create(id, WidgetKind.Box))
    modifiers.forEachIndexed { index, modifier -> add(Mutation.SetModifier(id, index, modifier)) }
    add(Mutation.SetProp(id, PropertyKind.OnPointer, PropertyValue.Integer(100L + id)))
    add(Mutation.SetProp(id, PropertyKind.PointerKinds, PropertyValue.Integer(POINTER_KINDS)))
    if (click) add(Mutation.SetProp(id, PropertyKind.OnClick, PropertyValue.Integer(200L + id)))
    add(Mutation.Insert(PAGE, id, id - FIRST))
}

/** A page of 400 by 100 dp that places its children by their offsets, as an HTML page does. */
private fun page(children: MutableList<Mutation>.() -> Unit) = buildList {
    add(Mutation.Create(PAGE, WidgetKind.AbsoluteBox))
    add(Mutation.SetModifier(PAGE, 0, ProtocolModifier.RequiredSize(400f, 100f)))
    children()
}

/** Three tabs of 80 by 30 dp, from 20, 120 and 220 dp and 10 dp down. The last lies over the others. */
private val TABS = listOf(FIRST to 20f, MIDDLE to 120f, LAST to 220f)

private fun tabs() = page {
    for ((id, left) in TABS) node(id, ProtocolModifier.Offset(left, 10f), ProtocolModifier.RequiredSize(80f, 30f))
}

/** A node is pressed, hovered, faded and found where it is drawn, wherever its offset put it. */
@OptIn(ExperimentalTestApi::class)
class MovedNodeTest {
    private fun ComposeUiTest.show(tree: List<Mutation>): FakeHostConnection {
        val connection = FakeHostConnection(tree)
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(SCALE)) {
                ComposeRustContent(rememberComposeRustHost(connection))
            }
        }
        waitForIdle()
        return connection
    }

    private fun FakeHostConnection.pointers(vararg kinds: PointerKind) =
        events.filterIsInstance<HostEvent.Pointer>().filter { it.kind in kinds }

    private fun assertNear(expected: Float, actual: Float, what: String) =
        assertTrue(abs(expected - actual) <= 0.6f, "$what: expected about $expected, got $actual")

    private fun ComposeUiTest.press(x: Float, y: Float, button: MouseButton = MouseButton.Primary) {
        onNodeWithTag(nodeTestTag(PAGE)).performMouseInput {
            moveTo(at(x, y))
            press(button)
            release(button)
        }
        waitForIdle()
    }

    @Test
    fun fr46_a_moved_node_hears_a_press_and_a_menu_where_it_is_drawn() {
        for ((id, left) in TABS) runComposeUiTest {
            val connection = show(tabs())
            press(left + 30f, 25f)
            press(left + 30f, 25f, MouseButton.Secondary)
            val heard = connection.pointers(PointerKind.Down, PointerKind.ContextMenu)
            assertEquals(
                listOf(id to PointerKind.Down, id to PointerKind.ContextMenu),
                heard.map { it.nodeId to it.kind },
                "the tab at $left and no other",
            )
            for (event in heard) {
                assertNear(30f, event.x, "x in its own box")
                assertNear(15f, event.y, "y in its own box")
            }
            assertEquals(listOf(id), connection.events.filterIsInstance<HostEvent.Clicked>().map { it.nodeId })
        }
    }

    /** The corner every offset starts from, and the gap between two tabs, belong to none. */
    @Test
    fun fr46_a_moved_node_does_not_hear_where_it_was_moved_from() = runComposeUiTest {
        val connection = show(tabs())
        for ((x, y) in listOf(5f to 5f, 60f to 5f, 110f to 25f, 30f to 60f)) {
            press(x, y)
            press(x, y, MouseButton.Secondary)
        }
        assertEquals(emptyList(), connection.events.filterIsInstance<HostEvent.Pointer>())
    }

    @Test
    fun fr46_a_moved_node_is_entered_and_left_where_it_is_drawn() = runComposeUiTest {
        val connection = show(tabs())
        onNodeWithTag(nodeTestTag(PAGE)).performMouseInput {
            moveTo(at(5f, 5f))
            moveTo(at(50f, 25f))
            moveTo(at(110f, 25f))
            moveTo(at(250f, 25f))
        }
        waitForIdle()
        assertEquals(
            listOf(FIRST to PointerKind.Enter, FIRST to PointerKind.Leave, LAST to PointerKind.Enter),
            connection.pointers(PointerKind.Enter, PointerKind.Leave).map { it.nodeId to it.kind },
        )
    }

    /** A drag from the first tab stays the first tab's, over the last one, in its own box. */
    @Test
    fun fr46_a_drag_from_a_moved_node_stays_with_it() = runComposeUiTest {
        val connection = show(tabs())
        onNodeWithTag(nodeTestTag(PAGE)).performMouseInput {
            moveTo(at(50f, 25f))
            press()
            moveTo(at(150f, 25f))
            moveTo(at(250f, 35f))
            release()
        }
        waitForIdle()
        val heard = connection.pointers(PointerKind.Down, PointerKind.Move, PointerKind.Up)
            .dropWhile { it.kind != PointerKind.Down }
        assertEquals(PointerKind.Down, heard.first().kind)
        val drag = heard.takeWhile { it.kind != PointerKind.Up } + heard.first { it.kind == PointerKind.Up }
        assertEquals(setOf(FIRST), drag.map { it.nodeId }.toSet())
        assertNear(230f, drag.last().x, "x in the first tab's box")
        assertNear(25f, drag.last().y, "y in the first tab's box")
    }

    /** An offset after the size, and one on either side of a transform, move the listening too. */
    @Test
    fun fr46_an_offset_anywhere_in_the_list_moves_the_listening() {
        val size = ProtocolModifier.RequiredSize(80f, 40f)
        val offset = ProtocolModifier.Offset(100f, 20f)
        // rotate(180deg) about the middle: the box covers itself, and its corners change places.
        val turned = ProtocolModifier.Transform(-1f, 0f, 0f, -1f, 0f, 0f, 0.5f, 0.5f)
        val lists = listOf(
            Triple("size, offset", listOf(size, offset), 10f to 5f),
            Triple("weight, offset, size", listOf(ProtocolModifier.Weight(1f), offset, size), 10f to 5f),
            Triple("offset, size, transform", listOf(offset, size, turned), 70f to 35f),
        )
        for ((name, modifiers, expected) in lists) runComposeUiTest {
            val connection = show(page { node(FIRST, *modifiers.toTypedArray(), click = false) })
            press(20f, 10f)
            assertEquals(emptyList(), connection.pointers(PointerKind.Down), "$name: not where it was moved from")
            press(110f, 25f)
            val down = connection.pointers(PointerKind.Down).single()
            assertNear(expected.first, down.x, "$name: x")
            assertNear(expected.second, down.y, "$name: y")
        }
    }

    /** A button lays its own padding out, so the list its chain is made of is not the node's: the offset is still applied once. */
    @Test
    fun fr46_a_button_padded_before_its_offset_is_moved_once() = runComposeUiTest {
        show(
            page {
                add(Mutation.Create(FIRST, WidgetKind.Button))
                add(Mutation.SetModifier(FIRST, 0, ProtocolModifier.PaddingEach(4f, 4f, 4f, 4f)))
                add(Mutation.SetModifier(FIRST, 1, ProtocolModifier.Offset(100f, 20f)))
                add(Mutation.SetModifier(FIRST, 2, ProtocolModifier.RequiredSize(80f, 40f)))
                add(Mutation.Insert(PAGE, FIRST, 0))
            },
        )
        val page = onNodeWithTag(nodeTestTag(PAGE)).fetchSemanticsNode().boundsInRoot
        val box = onNodeWithTag(nodeTestTag(FIRST)).fetchSemanticsNode().boundsInRoot
        assertNear(100f * SCALE, box.left - page.left, "left")
        assertNear(20f * SCALE, box.top - page.top, "top")
    }

    /**
     * A node that hears keys takes focus itself, ahead of its other modifiers. Assistive
     * technology is told the outermost box a node has, which is that one.
     */
    @Test
    fun fr71_a_moved_node_is_found_where_it_is_drawn() = runComposeUiTest {
        show(
            page {
                for ((id, left) in TABS) {
                    node(id, ProtocolModifier.Offset(left, 10f), ProtocolModifier.RequiredSize(80f, 30f))
                    add(Mutation.SetProp(id, PropertyKind.OnKeyDown, PropertyValue.Integer(300L + id)))
                    add(Mutation.SetProp(id, PropertyKind.AccessibleName, PropertyValue.Text("tab $id")))
                }
            },
        )
        for ((id, left) in TABS) {
            assertEquals(
                Rect(at(left, 10f), at(left + 80f, 40f)),
                onNodeWithTag(nodeTestTag(id)).fetchSemanticsNode().boundsInRoot,
                "tab $id",
            )
        }
    }

    /** What a hover fades is what the mouse is over. */
    @Test
    fun fr55_a_moved_node_fades_when_the_mouse_is_over_it() = runComposeUiTest {
        val black = Paint.Literal(0xFF000000.toInt())
        show(
            page {
                add(Mutation.SetModifier(PAGE, 1, ProtocolModifier.Background(Paint.Literal(-1))))
                for ((id, left) in TABS) {
                    node(
                        id,
                        ProtocolModifier.Offset(left, 10f),
                        ProtocolModifier.RequiredSize(80f, 30f),
                        ProtocolModifier.HoverStyle(null, 0f, null, 0f),
                        ProtocolModifier.Background(black),
                    )
                }
            },
        )
        fun shown(): List<Boolean> = onNodeWithTag(nodeTestTag(PAGE)).captureToImage().toPixelMap().let { map ->
            TABS.map { (_, left) -> map[((left + 5f) * SCALE).toInt(), (15f * SCALE).toInt()] == Color.Black }
        }
        for ((x, expected) in listOf(5f to listOf(true, true, true), 50f to listOf(false, true, true), 250f to listOf(true, true, false))) {
            onNodeWithTag(nodeTestTag(PAGE)).performMouseInput { moveTo(at(x, 25f)) }
            waitForIdle()
            assertEquals(expected, shown(), "with the mouse at $x")
        }
    }

    /** The larger touch area is round the box that is drawn. */
    @Test
    fun fr55_a_moved_nodes_touch_target_is_round_the_box_it_is_drawn_in() = runComposeUiTest {
        val connection = show(
            page {
                add(Mutation.Create(FIRST, WidgetKind.Box))
                add(Mutation.SetModifier(FIRST, 0, ProtocolModifier.Offset(100f, 40f)))
                add(Mutation.SetModifier(FIRST, 1, ProtocolModifier.RequiredSize(20f, 20f)))
                add(Mutation.SetModifier(FIRST, 2, ProtocolModifier.MinTouchTarget(44f)))
                add(Mutation.SetProp(FIRST, PropertyKind.OnClick, PropertyValue.Integer(202L)))
                add(Mutation.Insert(PAGE, FIRST, 0))
            },
        )
        press(10f, 10f)
        assertEquals(emptyList(), connection.events.filterIsInstance<HostEvent.Clicked>())
        press(92f, 50f)
        press(110f, 50f)
        assertEquals(2, connection.events.filterIsInstance<HostEvent.Clicked>().size)
    }

    /** rotate(90deg) about the middle, as `transform` is sent. */
    private val quarterTurn = ProtocolModifier.Transform(0f, 1f, -1f, 0f, 0f, 0f, 0.5f, 0.5f)

    /** 80 by 30 dp laid out from 100, 30, so it is drawn from 125, 5 and is 30 by 80. */
    @Test
    fun fr55_a_turned_node_fades_when_the_mouse_is_over_what_is_drawn() = runComposeUiTest {
        show(
            page {
                add(Mutation.SetModifier(PAGE, 1, ProtocolModifier.Background(Paint.Literal(-1))))
                node(
                    FIRST,
                    ProtocolModifier.Offset(100f, 30f),
                    ProtocolModifier.RequiredSize(80f, 30f),
                    quarterTurn,
                    ProtocolModifier.HoverStyle(null, 0f, null, 0f),
                    ProtocolModifier.Background(Paint.Literal(0xFF000000.toInt())),
                )
            },
        )
        for ((point, expected) in listOf((105f to 45f) to true, (140f to 10f) to false)) {
            onNodeWithTag(nodeTestTag(PAGE)).performMouseInput { moveTo(at(point.first, point.second)) }
            waitForIdle()
            val middle = onNodeWithTag(nodeTestTag(PAGE)).captureToImage()
                .toPixelMap()[(140f * SCALE).toInt(), (45f * SCALE).toInt()]
            assertEquals(expected, middle == Color.Black, "with the mouse at $point")
        }
    }

    /** 20 by 60 dp laid out from 100, 20, drawn from 80, 40, with 12 dp more to press above and below. */
    @Test
    fun fr55_a_turned_nodes_touch_target_is_round_what_is_drawn() = runComposeUiTest {
        val connection = show(
            page {
                add(Mutation.Create(FIRST, WidgetKind.Box))
                add(Mutation.SetModifier(FIRST, 0, ProtocolModifier.Offset(100f, 20f)))
                add(Mutation.SetModifier(FIRST, 1, ProtocolModifier.RequiredSize(20f, 60f)))
                add(Mutation.SetModifier(FIRST, 2, quarterTurn))
                add(Mutation.SetModifier(FIRST, 3, ProtocolModifier.MinTouchTarget(44f)))
                add(Mutation.SetProp(FIRST, PropertyKind.OnClick, PropertyValue.Integer(202L)))
                add(Mutation.Insert(PAGE, FIRST, 0))
            },
        )
        press(110f, 24f)
        assertEquals(emptyList(), connection.events.filterIsInstance<HostEvent.Clicked>(), "only the laid out box is here")
        press(85f, 32f)
        press(135f, 50f)
        assertEquals(2, connection.events.filterIsInstance<HostEvent.Clicked>().size)
    }

    @Test
    fun fr71_a_turned_node_is_found_where_it_is_drawn() = runComposeUiTest {
        show(
            page {
                node(FIRST, ProtocolModifier.Offset(100f, 20f), ProtocolModifier.RequiredSize(20f, 60f), quarterTurn)
                add(Mutation.SetProp(FIRST, PropertyKind.OnKeyDown, PropertyValue.Integer(302L)))
            },
        )
        val box = onNodeWithTag(nodeTestTag(FIRST)).fetchSemanticsNode().boundsInRoot
        assertNear(80f * SCALE, box.left, "left")
        assertNear(40f * SCALE, box.top, "top")
        assertNear(140f * SCALE, box.right, "right")
        assertNear(60f * SCALE, box.bottom, "bottom")
    }

    /** `overflow: hidden` with a radius: the corner that is cut away is not the node. */
    @Test
    fun fr46_a_corner_that_is_cut_away_hears_nothing() = runComposeUiTest {
        val connection = show(
            page {
                node(
                    FIRST,
                    ProtocolModifier.Offset(100f, 10f),
                    ProtocolModifier.RequiredSize(80f, 80f),
                    ProtocolModifier.CornerEach(40f, 40f, 40f, 40f),
                    ProtocolModifier.Clip(true),
                    click = false,
                )
            },
        )
        press(103f, 13f)
        assertEquals(emptyList(), connection.pointers(PointerKind.Down))
        press(140f, 50f)
        val down = connection.pointers(PointerKind.Down).single()
        assertNear(40f, down.x, "x")
        assertNear(40f, down.y, "y")
    }

    /** 100 dp wide in a parent of 50, so 25 stick out on either side. */
    @Test
    fun fr46_a_node_larger_than_its_parent_hears_all_over() = runComposeUiTest {
        val connection = show(
            page {
                add(Mutation.Create(LAST, WidgetKind.Box))
                add(Mutation.SetModifier(LAST, 0, ProtocolModifier.Offset(100f, 10f)))
                add(Mutation.SetModifier(LAST, 1, ProtocolModifier.RequiredSize(50f, 50f)))
                add(Mutation.Insert(PAGE, LAST, 0))
                add(Mutation.Create(FIRST, WidgetKind.Box))
                add(Mutation.SetModifier(FIRST, 0, ProtocolModifier.RequiredSize(100f, 20f)))
                add(Mutation.SetProp(FIRST, PropertyKind.OnPointer, PropertyValue.Integer(102L)))
                add(Mutation.SetProp(FIRST, PropertyKind.PointerKinds, PropertyValue.Integer(POINTER_KINDS)))
                add(Mutation.Insert(LAST, FIRST, 0))
            },
        )
        press(80f, 20f)
        press(170f, 20f)
        assertEquals(listOf(5, 95), connection.pointers(PointerKind.Down).map { it.x.roundToInt() })
    }
}
