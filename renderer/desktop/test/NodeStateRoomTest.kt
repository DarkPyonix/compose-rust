package dev.darkpyonix.composerust.test

import androidx.compose.runtime.SideEffect
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.runComposeUiTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import dev.darkpyonix.composerust.protocol.Mutation
import dev.darkpyonix.composerust.protocol.PropertyKind
import dev.darkpyonix.composerust.protocol.PropertyValue
import dev.darkpyonix.composerust.protocol.WidgetKind
import dev.darkpyonix.composerust.protocol.Modifier as ProtocolModifier
import dev.darkpyonix.composerust.ui.node.Node
import dev.darkpyonix.composerust.ui.node.NodeTable

/**
 * What a node keeps to be observed grows with what it uses. The protocol has hundreds of
 * property kinds, and a screen has thousands of nodes that each use a few.
 */
@OptIn(ExperimentalTestApi::class)
class NodeStateRoomTest {
    private fun node(widget: WidgetKind = WidgetKind.Text): Node =
        NodeTable().apply { apply(Mutation.Create(1, widget)) }.node(1)!!

    private fun value(number: Int) = PropertyValue.Integer(number.toLong())

    @Test
    fun nfr3_a_node_has_room_only_for_the_property_kinds_it_uses() {
        val props = node().props
        props[PropertyKind.Text] = PropertyValue.Text("text")
        props[PropertyKind.Color] = value(1)
        props[PropertyKind.Enabled] = PropertyValue.Bool(true)
        assertTrue(props.room <= 16, "three kinds have room for ${props.room}")
        // Asking about a kind without observing it keeps nothing of it.
        PropertyKind.entries.forEach { props.peek(it) }
        assertTrue(props.room <= 16, "asking made room for ${props.room}")
    }

    @Test
    fun nfr9_every_property_kind_keeps_its_own_value_in_whatever_order_it_comes() {
        val props = node().props
        val kinds = PropertyKind.entries
        // From both ends towards the middle, so that new kinds go in before others as well as after.
        val order = kinds.indices.map { if (it % 2 == 0) it / 2 else kinds.size - 1 - it / 2 }
        order.forEach { props[kinds[it]] = value(it) }
        kinds.forEachIndexed { index, kind -> assertEquals(value(index), props.peek(kind), "$kind") }
        kinds.forEachIndexed { index, kind -> if (index % 3 == 0) assertEquals(value(index), props.remove(kind)) }
        kinds.forEachIndexed { index, kind ->
            assertEquals(if (index % 3 == 0) null else value(index), props[kind], "$kind")
        }
        assertFalse(props.write(kinds[1], value(1)), "an equal value changes nothing")
        assertNull(props.remove(kinds[0]))
    }

    /** A reader keeps hearing of its kind when the kinds put in before it move it along. */
    @Test
    fun nfr9_a_property_read_before_it_is_there_is_heard_when_it_comes() = runComposeUiTest {
        val props = node().props
        val last = PropertyKind.entries.last()
        val seen = ArrayList<Pair<PropertyValue?, Int>>()
        setContent {
            val now = props[last] to props.shape(last)
            SideEffect { seen += now }
        }
        waitForIdle()
        val missing = null to 0
        runOnIdle { PropertyKind.entries.dropLast(1).forEach { props[it] = value(7) } }
        waitForIdle()
        assertEquals(listOf<Any?>(missing), seen.toList(), "another kind's value is not this reader's")
        runOnIdle { props[last] = value(3) }
        waitForIdle()
        assertEquals(listOf<Any?>(missing, value(3) to 1), seen.toList())
        runOnIdle { props.remove(last) }
        waitForIdle()
        assertEquals(listOf<Any?>(missing, value(3) to 1, missing), seen.toList())
    }

    /** A slot first read after it changed shows what it holds then, and is heard from there on. */
    @Test
    fun nfr9_a_slot_read_late_shows_its_value_and_is_heard_when_it_changes() = runComposeUiTest {
        val slots = node().modifiers
        slots.write(0, ProtocolModifier.Alpha(0.5f))
        slots.write(0, ProtocolModifier.Alpha(0.6f))
        val seen = ArrayList<ProtocolModifier>()
        setContent {
            val now = slots.live(0)
            SideEffect { seen += now }
        }
        waitForIdle()
        runOnIdle { slots.write(0, ProtocolModifier.Alpha(0.7f)) }
        waitForIdle()
        assertEquals(listOf<ProtocolModifier>(ProtocolModifier.Alpha(0.6f), ProtocolModifier.Alpha(0.7f)), seen.toList())
    }

    /** Children counted before anything asks are counted, and one that comes or goes later is heard. */
    @Test
    fun nfr9_a_layout_hears_of_its_first_weighted_child_and_of_its_last_leaving() = runComposeUiTest {
        val table = NodeTable()
        listOf(1 to WidgetKind.Row, 2 to WidgetKind.Text, 3 to WidgetKind.Text).forEach { (id, widget) ->
            table.apply(Mutation.Create(id, widget))
        }
        table.apply(Mutation.SetModifier(2, 0, ProtocolModifier.Weight(1f)))
        table.apply(Mutation.Insert(1, 2, 0))
        table.apply(Mutation.Insert(1, 3, 1))
        val seen = ArrayList<Boolean>()
        setContent {
            val now = table.node(1)!!.childKinds.anyWeighted
            SideEffect { seen += now }
        }
        waitForIdle()
        runOnIdle { table.apply(Mutation.SetModifier(2, 0, ProtocolModifier.Empty)) }
        waitForIdle()
        runOnIdle { table.apply(Mutation.SetModifier(3, 0, ProtocolModifier.Weight(2f))) }
        waitForIdle()
        assertEquals(emptyList(), table.drainErrors())
        assertEquals(listOf(true, false, true), seen.toList())
    }
}
