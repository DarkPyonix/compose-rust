package dev.darkpyonix.composerust.test

import androidx.compose.runtime.SideEffect
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.IntRect
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import dev.darkpyonix.composerust.protocol.FormatOp
import dev.darkpyonix.composerust.protocol.MediaOp
import dev.darkpyonix.composerust.protocol.Modifier as ProtocolModifier
import dev.darkpyonix.composerust.protocol.Mutation
import dev.darkpyonix.composerust.protocol.PropertyKind
import dev.darkpyonix.composerust.protocol.PropertyValue
import dev.darkpyonix.composerust.protocol.WidgetKind
import dev.darkpyonix.composerust.ui.node.Node
import dev.darkpyonix.composerust.ui.node.NodeTable
import dev.darkpyonix.composerust.ui.node.RichRequest

/**
 * The state few nodes use is made when a node first needs it: an ordinary node has none, and
 * a composable that read that something is missing is told when it appears.
 */
@OptIn(ExperimentalTestApi::class)
class NodeRareStateTest {
    private fun tableOf(vararg kinds: WidgetKind) = NodeTable().apply {
        kinds.forEachIndexed { index, kind -> apply(Mutation.Create(index + 1, kind)) }
    }

    @Test
    fun nfr3_an_ordinary_node_makes_none_of_the_rarely_used_state() {
        val table = tableOf(WidgetKind.Column, WidgetKind.Text, WidgetKind.Button)
        table.apply(Mutation.SetProp(2, PropertyKind.Text, PropertyValue.Text("text")))
        table.apply(Mutation.SetModifier(1, 0, ProtocolModifier.Padding(8f)))
        table.apply(Mutation.Insert(1, 2, 0))
        table.apply(Mutation.Insert(1, 3, 1))
        assertEquals(emptyList(), table.drainErrors())
        for (id in 1..3) {
            val node = table.node(id)!!
            // Everything can be read, and taken away, without making any of it.
            assertNull(node.hostText)
            assertEquals(0L, node.focusRequestRevision)
            assertTrue(node.pendingRich.isEmpty())
            assertTrue(node.takePendingRich().isEmpty())
            assertEquals(0L, node.richRevision)
            assertFalse(node.placementWanted)
            assertNull(node.placedBounds)
            assertNull(node.mediaCommands)
            assertEquals(0L, node.mediaCommandRevision)
            node.fontFeatures = null
            node.spanFontFeatures = null
            node.spanMetrics = null
            node.nativeHandle = 0L
            node.nativeFocusRequest = null
            node.placedBounds = null
            node.unwatchPlacement()
            node.forgetPending()
            assertFalse(node.hasRareState, "node $id")
        }
    }

    @Test
    fun nfr3_each_font_setting_is_kept_when_another_is_set_or_taken_away() {
        val node = tableOf(WidgetKind.Text).node(1)!!
        val runs = mapOf(1 to "tnum 1")
        node.fontFeatures = "liga 0"
        node.spanFontFeatures = runs
        assertEquals("liga 0", node.fontFeatures)
        assertSame(runs, node.spanFontFeatures)
        node.fontFeatures = null
        assertNull(node.fontFeatures)
        assertSame(runs, node.spanFontFeatures)
        assertNull(node.spanMetrics)
    }

    @Test
    fun nfr3_a_watch_that_ends_forgets_the_place() {
        val node = tableOf(WidgetKind.Box).node(1)!!
        node.placedBounds = IntRect(0, 0, 1, 1)
        assertNull(node.placedBounds, "nobody watches")
        node.watchPlacement()
        node.watchPlacement()
        node.placedBounds = IntRect(0, 0, 4, 4)
        node.unwatchPlacement()
        assertTrue(node.placementWanted)
        assertEquals(IntRect(0, 0, 4, 4), node.placedBounds)
        node.unwatchPlacement()
        assertFalse(node.placementWanted)
        assertNull(node.placedBounds)
    }

    /** Each value is read while it is missing, in a composition of its own, and then set. */
    private fun heard(kind: WidgetKind, read: (Node) -> Any?, set: (NodeTable, Node) -> Unit) = runComposeUiTest {
        val table = tableOf(kind)
        val node = table.node(1)!!
        val seen = mutableListOf<Any?>()
        setContent {
            val now = read(node)
            SideEffect { seen += now }
        }
        waitForIdle()
        assertFalse(node.hasRareState, "reading made it")
        val missing = seen.single()
        runOnIdle { set(table, node) }
        waitForIdle()
        assertEquals(2, seen.size, "the composition was told once: $seen")
        assertNotEquals(missing, seen.last())
        assertEquals(read(node), seen.last())
    }

    @Test
    fun nfr3_a_focus_request_is_heard_by_a_node_without_one() =
        heard(WidgetKind.Button, { it.focusRequestRevision }) { table, _ -> table.requestNodeFocus(1) }

    @Test
    fun nfr3_text_from_the_host_is_heard_by_a_field_without_any() =
        heard(WidgetKind.TextField, { it.hostText?.text }) { table, _ ->
            table.apply(Mutation.SetText(1, "from the host", 0, 0))
        }

    @Test
    fun nfr3_a_rich_text_request_is_heard_by_a_field_without_any() =
        heard(WidgetKind.TextField, { it.richRevision }) { _, node ->
            node.queueRich(RichRequest.Format(FormatOp.Bold, 2, null))
        }

    @Test
    fun nfr3_font_features_are_heard_by_a_text_without_any() =
        heard(WidgetKind.Text, { it.fontFeatures }) { _, node -> node.fontFeatures = "tnum 1" }

    @Test
    fun nfr3_a_watch_is_heard_by_a_node_nobody_watched() =
        heard(WidgetKind.Box, { it.placementWanted }) { _, node -> node.watchPlacement() }

    @Test
    fun nfr3_a_native_view_is_heard_by_a_slot_without_one() =
        heard(WidgetKind.NativeView, { it.nativeHandle }) { _, node -> node.nativeHandle = 0x10L }

    @Test
    fun nfr3_a_media_command_is_heard_by_a_player_without_any() =
        heard(WidgetKind.AudioPlayer, { it.mediaCommandRevision }) { table, _ ->
            table.apply(Mutation.MediaAction(1, MediaOp.Play, 0L))
        }

    /** The second group to appear is heard as the first was. */
    @Test
    fun nfr3_a_group_that_appears_after_another_is_heard() = runComposeUiTest {
        val node = tableOf(WidgetKind.Text).node(1)!!
        node.fontFeatures = "tnum 1"
        var wanted: Boolean? = null
        setContent {
            val now = node.placementWanted
            SideEffect { wanted = now }
        }
        waitForIdle()
        assertEquals(false, wanted)
        runOnIdle { node.watchPlacement() }
        waitForIdle()
        assertEquals(true, wanted)
        assertEquals("tnum 1", node.fontFeatures)
    }
}
