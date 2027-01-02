package dev.darkpyonix.composerust.test

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.assertWidthIsEqualTo
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import dev.darkpyonix.composerust.protocol.HostEvent
import dev.darkpyonix.composerust.protocol.Modifier as ProtocolModifier
import dev.darkpyonix.composerust.protocol.Mutation
import dev.darkpyonix.composerust.protocol.PropertyKind
import dev.darkpyonix.composerust.protocol.PropertyValue
import dev.darkpyonix.composerust.protocol.WidgetKind
import dev.darkpyonix.composerust.runtime.ComposeRustContent
import dev.darkpyonix.composerust.runtime.ComposeRustHost
import dev.darkpyonix.composerust.runtime.onProtocolError
import dev.darkpyonix.composerust.runtime.rememberComposeRustHost
import dev.darkpyonix.composerust.tooling.FakeHostConnection
import dev.darkpyonix.composerust.tooling.HostResponse
import dev.darkpyonix.composerust.ui.node.NodeTable
import dev.darkpyonix.composerust.ui.node.RenderNodeObserver
import dev.darkpyonix.composerust.ui.node.TableError
import dev.darkpyonix.composerust.ui.node.nodeTestTag
import dev.darkpyonix.composerust.ui.platform.HostCallException

private const val COLUMN = 1
private const val LEFT = 2
private const val RIGHT = 3
private const val BUTTON = 4
private const val CLICK_HANDLER = 77L

private fun twoTextColumn() = listOf(
    Mutation.Create(COLUMN, WidgetKind.Column),
    Mutation.Create(LEFT, WidgetKind.Text),
    Mutation.SetProp(LEFT, PropertyKind.Text, PropertyValue.Text("left")),
    Mutation.Insert(COLUMN, LEFT, 0),
    Mutation.Create(RIGHT, WidgetKind.Text),
    Mutation.SetProp(RIGHT, PropertyKind.Text, PropertyValue.Text("right")),
    Mutation.Insert(COLUMN, RIGHT, 1),
)

@OptIn(ExperimentalTestApi::class)
class InterpreterTest {
    @AfterTest
    fun clearObserver() {
        RenderNodeObserver.onCompose = null
        RenderNodeObserver.onUpdate = null
    }

    @Test
    fun fr1_mutations_build_the_expected_tree() = runComposeUiTest {
        val connection = FakeHostConnection(twoTextColumn())
        setContent { ComposeRustContent(rememberComposeRustHost(connection)) }

        onNodeWithTag(nodeTestTag(COLUMN)).assertIsDisplayed()
        onNodeWithTag(nodeTestTag(LEFT)).assertTextEquals("left")
        onNodeWithTag(nodeTestTag(RIGHT)).assertTextEquals("right")
    }

    @Test
    fun fr1_remove_detaches_the_node_and_its_subtree() = runComposeUiTest {
        val connection = FakeHostConnection(twoTextColumn())
        connection.respondWith { HostResponse(listOf(Mutation.Remove(LEFT))) }
        lateinit var host: ComposeRustHost
        setContent { host = rememberComposeRustHost(connection) ; ComposeRustContent(host) }

        host.dispatch(HostEvent.Clicked(COLUMN, 0))
        waitForIdle()

        onNodeWithTag(nodeTestTag(LEFT)).assertDoesNotExist()
        onNodeWithTag(nodeTestTag(RIGHT)).assertIsDisplayed()
    }

    @Test
    fun fr2_unsupported_property_reports_a_protocol_error_and_keeps_rendering() =
        runComposeUiTest {
            val connection = FakeHostConnection(
                twoTextColumn() + Mutation.SetProp(
                    LEFT,
                    PropertyKind.Placeholder,
                    PropertyValue.Text("nope"),
                ),
            )
            setContent { ComposeRustContent(rememberComposeRustHost(connection)) }
            waitForIdle()

            val errors = connection.events.filterIsInstance<HostEvent.ProtocolError>()
            assertEquals(1, errors.size, "expected exactly one ProtocolError: ${connection.nodeEvents}")
            onNodeWithTag(nodeTestTag(LEFT)).assertTextEquals("left")
        }

    /**
     * A parent chain that loops is a malformed tree, not a tree to walk. Inserting a node
     * under one of its own descendants would make the two of them each other's ancestor,
     * and anything that follows the chain (drawing it, or walking up from a node to its
     * root) would recurse until the stack ran out. The Renderer refuses the Insert,
     * reports it, and keeps the tree it had.
     */
    @Test
    fun nfr7_an_insert_that_would_loop_the_parent_chain_is_refused() = runComposeUiTest {
        val connection = FakeHostConnection(
            twoTextColumn() + listOf(
                Mutation.Create(BUTTON, WidgetKind.Column),
                Mutation.Insert(COLUMN, BUTTON, 2),
                // The Column is already the grandparent of this node's parent.
                Mutation.Insert(BUTTON, COLUMN, 0),
            ),
        )
        lateinit var host: ComposeRustHost
        setContent { host = rememberComposeRustHost(connection) ; ComposeRustContent(host) }
        waitForIdle()

        val errors = connection.events.filterIsInstance<HostEvent.ProtocolError>()
        assertEquals(1, errors.size, "expected exactly one ProtocolError: ${connection.nodeEvents}")
        assertEquals(TableError.CYCLIC_INSERT, errors.first().code)
        assertEquals(
            listOf(LEFT, RIGHT, BUTTON),
            host.table.node(COLUMN)!!.children,
            "the refused Insert changed the tree",
        )
        onNodeWithTag(nodeTestTag(LEFT)).assertTextEquals("left")
    }

    /**
     * Node id 0 is the "no node" sentinel, and the Host inserts it where a Dioxus
     * placeholder stands (an empty `for` body). It draws nothing, takes no slot, and the
     * siblings around it keep the positions the Host gave them.
     */
    @Test
    fun fr1_placeholder_node_id_zero_takes_no_slot_and_is_not_an_error() = runComposeUiTest {
        val connection = FakeHostConnection(
            listOf(
                Mutation.Create(COLUMN, WidgetKind.Column),
                Mutation.Create(LEFT, WidgetKind.Text),
                Mutation.SetProp(LEFT, PropertyKind.Text, PropertyValue.Text("left")),
                Mutation.Create(RIGHT, WidgetKind.Text),
                Mutation.SetProp(RIGHT, PropertyKind.Text, PropertyValue.Text("right")),
                Mutation.Insert(COLUMN, LEFT, 0),
                Mutation.Insert(COLUMN, NodeTable.ROOT_ID, 1),
                Mutation.Insert(COLUMN, RIGHT, 2),
            ),
        )
        setContent { ComposeRustContent(rememberComposeRustHost(connection)) }
        waitForIdle()

        assertEquals(
            emptyList(),
            connection.events.filterIsInstance<HostEvent.ProtocolError>(),
            "the placeholder sentinel is not a protocol error",
        )
        onNodeWithTag(nodeTestTag(LEFT)).assertTextEquals("left")
        onNodeWithTag(nodeTestTag(RIGHT)).assertTextEquals("right")
    }

    /**
     * The Rust Host answers a `ProtocolError` event with a protocol-error status,
     * because no handler owns that event. The report failing must not take the composition
     * down; the error still has to surface.
     */
    @Test
    fun nfr7_a_host_that_rejects_the_error_report_does_not_break_the_composition() =
        runComposeUiTest {
            val reported = mutableListOf<TableError>()
            val previous = onProtocolError
            onProtocolError = { error -> reported += error }
            try {
                val connection = FakeHostConnection(twoTextColumn() + Mutation.Remove(999))
                connection.respondWith { throw HostCallException("host rejected the report") }
                setContent { ComposeRustContent(rememberComposeRustHost(connection)) }
                waitForIdle()

                assertEquals(
                    listOf(TableError.UNKNOWN_NODE),
                    reported.map { error -> error.code },
                )
                onNodeWithTag(nodeTestTag(LEFT)).assertTextEquals("left")
            } finally {
                onProtocolError = previous
            }
        }

    /**
     * A report a node sends on its own, such as a picture whose asset is not registered,
     * is refused by the Rust Host like every other report. What is printed then is the
     * report: the missing asset. It used to be a second error of its own, code 100,
     * "compose_rust_host_dispatch_event returned -1", which said a call failed and lost
     * what the call was about. Android printed one for every picture it could not decode.
     */
    @Test
    fun nfr7_a_refused_report_from_a_node_prints_the_report_not_a_failed_call() =
        runComposeUiTest {
            val reported = mutableListOf<TableError>()
            val previous = onProtocolError
            onProtocolError = { error -> reported += error }
            try {
                val image = 9
                val connection = FakeHostConnection(
                    listOf(
                        Mutation.Create(image, WidgetKind.Image),
                        Mutation.SetModifier(image, 0, ProtocolModifier.Size(32f, 32f)),
                        Mutation.SetProp(image, PropertyKind.Asset, PropertyValue.Integer(4242L)),
                    ),
                )
                // What the Rust Host does with a report: no handler owns it, so it is refused.
                connection.respondWith { event ->
                    if (event is HostEvent.ProtocolError) {
                        throw HostCallException("compose_rust_host_dispatch_event returned -1")
                    }
                    HostResponse()
                }
                setContent { ComposeRustContent(rememberComposeRustHost(connection)) }
                waitForIdle()

                val sent = connection.events.filterIsInstance<HostEvent.ProtocolError>()
                assertEquals(
                    listOf(TableError.UNKNOWN_ASSET),
                    sent.map { event -> event.code },
                    "the missing asset is reported to the Host once",
                )
                assertEquals(
                    listOf(TableError.UNKNOWN_ASSET),
                    reported.map { error -> error.code },
                    "the refused report is printed as itself, and nothing else is",
                )
                assertTrue(
                    reported.single().message.contains("asset 4242"),
                    "the printed report names the asset: ${reported.single().message}",
                )
            } finally {
                onProtocolError = previous
            }
        }

    @Test
    fun fr4_set_prop_does_not_recompose_siblings() = runComposeUiTest {
        val compositions = mutableMapOf<Int, Int>()
        val updates = mutableMapOf<Int, Int>()
        RenderNodeObserver.onCompose = { id -> compositions[id] = (compositions[id] ?: 0) + 1 }
        RenderNodeObserver.onUpdate = { id -> updates[id] = (updates[id] ?: 0) + 1 }
        val connection = FakeHostConnection(twoTextColumn())
        connection.respondWith {
            HostResponse(
                listOf(Mutation.SetProp(LEFT, PropertyKind.Text, PropertyValue.Text("changed"))),
            )
        }
        lateinit var host: ComposeRustHost
        setContent { host = rememberComposeRustHost(connection) ; ComposeRustContent(host) }
        waitForIdle()
        val before = compositions.toMap()
        val updatedBefore = updates.toMap()

        host.dispatch(HostEvent.Clicked(COLUMN, 0))
        waitForIdle()

        // The text is read inside the Text node, not where the node is interpreted, so the
        // change is counted where it is read: once, and showing the new value.
        onNodeWithTag(nodeTestTag(LEFT)).assertTextEquals("changed")
        assertEquals(
            (updatedBefore[LEFT] ?: 0) + 1,
            updates[LEFT],
            "the changed Text must be updated exactly once",
        )
        assertEquals(updatedBefore[RIGHT], updates[RIGHT], "the sibling Text must not be updated")
        assertEquals(before[LEFT], compositions[LEFT], "the changed Text is not interpreted again")
        assertEquals(before[RIGHT], compositions[RIGHT], "the sibling Text must not recompose")
        assertEquals(before[COLUMN], compositions[COLUMN], "the parent Column must not recompose")
    }

    /**
     * A node that comes or goes composes its parent again and nobody else: not the nodes beside
     * it, not the ones in another branch and not the parent's own parent.
     */
    @Test
    fun fr4_a_node_that_comes_or_goes_recomposes_only_its_parent() = runComposeUiTest {
        val page = 10
        val list = 11
        val first = 12
        val second = 13
        val other = 14
        val otherText = 15
        val added = 16
        val compositions = mutableMapOf<Int, Int>()
        RenderNodeObserver.onCompose = { id -> compositions[id] = (compositions[id] ?: 0) + 1 }
        val connection = FakeHostConnection(
            buildList {
                add(Mutation.Create(page, WidgetKind.Column))
                add(Mutation.Create(list, WidgetKind.Column))
                add(Mutation.Insert(page, list, 0))
                for ((index, id) in listOf(first, second).withIndex()) {
                    add(Mutation.Create(id, WidgetKind.Text))
                    add(Mutation.SetProp(id, PropertyKind.Text, PropertyValue.Text("row $id")))
                    add(Mutation.Insert(list, id, index))
                }
                add(Mutation.Create(other, WidgetKind.Row))
                add(Mutation.Create(otherText, WidgetKind.Text))
                add(Mutation.Insert(other, otherText, 0))
                add(Mutation.Insert(page, other, 1))
            },
        )
        val batches = ArrayDeque(
            listOf(
                listOf(
                    Mutation.Create(added, WidgetKind.Text),
                    Mutation.SetProp(added, PropertyKind.Text, PropertyValue.Text("added")),
                    Mutation.Insert(list, added, 1),
                ),
                listOf(Mutation.Remove(added)),
            ),
        )
        connection.respondWith { event -> HostResponse(if (event is HostEvent.Clicked) batches.removeFirst() else emptyList()) }
        lateinit var host: ComposeRustHost
        setContent { host = rememberComposeRustHost(connection); ComposeRustContent(host) }
        waitForIdle()

        for (step in listOf("added", "removed")) {
            compositions.clear()
            runOnUiThread { host.dispatch(HostEvent.Clicked(list, 0)) }
            waitForIdle()
            if (step == "added") {
                onNodeWithTag(nodeTestTag(added)).assertTextEquals("added")
            } else {
                onNodeWithTag(nodeTestTag(added)).assertDoesNotExist()
            }
            assertEquals(1, compositions[list], "the parent, once a child was $step")
            for (id in listOf(page, first, second, other, otherText)) {
                assertEquals(null, compositions[id], "node $id composed again when another node was $step")
            }
        }
    }

    /** An id taken out and given to another node in one batch shows the other node. */
    @Test
    fun pr2_an_id_used_again_in_the_same_batch_is_the_new_node() = runComposeUiTest {
        val connection = FakeHostConnection(twoTextColumn())
        connection.respondWith { event ->
            if (event !is HostEvent.Clicked) return@respondWith HostResponse()
            HostResponse(
                listOf(
                    Mutation.Remove(LEFT),
                    Mutation.Create(LEFT, WidgetKind.Text),
                    Mutation.SetProp(LEFT, PropertyKind.Text, PropertyValue.Text("another")),
                    Mutation.Insert(COLUMN, LEFT, 0),
                ),
            )
        }
        lateinit var host: ComposeRustHost
        setContent { host = rememberComposeRustHost(connection); ComposeRustContent(host) }
        waitForIdle()
        runOnUiThread { host.dispatch(HostEvent.Clicked(COLUMN, 0)) }
        waitForIdle()
        onNodeWithTag(nodeTestTag(LEFT)).assertTextEquals("another")
    }

    @Test
    fun pr2_batch_applies_as_one_transaction() = runComposeUiTest {
        val seen = mutableListOf<String>()
        val connection = FakeHostConnection(twoTextColumn())
        connection.respondWith {
            HostResponse(
                listOf(
                    Mutation.SetProp(LEFT, PropertyKind.Text, PropertyValue.Text("intermediate")),
                    Mutation.SetProp(LEFT, PropertyKind.Text, PropertyValue.Text("final")),
                ),
            )
        }
        lateinit var host: ComposeRustHost
        setContent {
            host = rememberComposeRustHost(connection)
            ComposeRustContent(host)
        }
        RenderNodeObserver.onCompose = { id ->
            if (id == LEFT) seen += host.table.node(LEFT)?.text(PropertyKind.Text).orEmpty()
        }
        waitForIdle()

        host.dispatch(HostEvent.Clicked(COLUMN, 0))
        waitForIdle()

        onNodeWithTag(nodeTestTag(LEFT)).assertTextEquals("final")
        assertTrue(
            "intermediate" !in seen,
            "no intermediate state of a batch may reach the screen, saw $seen",
        )
    }

    @Test
    fun fr3_one_click_produces_exactly_one_clicked_event() = runComposeUiTest {
        val connection = FakeHostConnection(
            listOf(
                Mutation.Create(BUTTON, WidgetKind.Button),
                Mutation.SetProp(BUTTON, PropertyKind.Text, PropertyValue.Text("go")),
                Mutation.SetProp(
                    BUTTON,
                    PropertyKind.OnClick,
                    PropertyValue.Integer(CLICK_HANDLER),
                ),
            ),
        )
        setContent { ComposeRustContent(rememberComposeRustHost(connection)) }

        onNodeWithTag(nodeTestTag(BUTTON)).performClick()
        waitForIdle()

        assertEquals(
            listOf(HostEvent.Clicked(BUTTON, CLICK_HANDLER)),
            connection.nodeEvents,
        )
    }

    @Test
    fun fr10_modifier_list_rebuilds_the_compose_chain() = runComposeUiTest {
        val connection = FakeHostConnection(
            listOf(
                Mutation.Create(COLUMN, WidgetKind.Box),
                Mutation.SetModifier(COLUMN, 0, ProtocolModifier.Size(40f, 20f)),
            ),
        )
        setContent { ComposeRustContent(rememberComposeRustHost(connection)) }

        onNodeWithTag(nodeTestTag(COLUMN)).assertWidthIsEqualTo(40.dp)
        onNodeWithTag(nodeTestTag(COLUMN)).assertHeightIsEqualTo(20.dp)
    }

    @Test
    fun fr_matchparent_fills_box_without_sizing_it() = runComposeUiTest {
        val connection = FakeHostConnection(listOf(
            Mutation.Create(COLUMN, WidgetKind.Box),
            Mutation.Create(LEFT, WidgetKind.Box),
            Mutation.SetModifier(LEFT, 0, ProtocolModifier.Size(40f, 20f)),
            Mutation.Insert(COLUMN, LEFT, 0),
            Mutation.Create(RIGHT, WidgetKind.Box),
            Mutation.SetModifier(RIGHT, 0, ProtocolModifier.MatchParentSize),
            Mutation.Insert(COLUMN, RIGHT, 1),
        ))
        setContent { ComposeRustContent(rememberComposeRustHost(connection)) }
        onNodeWithTag(nodeTestTag(COLUMN)).assertWidthIsEqualTo(40.dp)
        onNodeWithTag(nodeTestTag(COLUMN)).assertHeightIsEqualTo(20.dp)
        onNodeWithTag(nodeTestTag(RIGHT)).assertWidthIsEqualTo(40.dp)
        onNodeWithTag(nodeTestTag(RIGHT)).assertHeightIsEqualTo(20.dp)
    }

    @Test
    fun fr12_handler_result_is_returned_to_compose() = runComposeUiTest {
        val connection = FakeHostConnection(twoTextColumn())
        connection.respondWith { HostResponse(result = 1) }
        lateinit var host: ComposeRustHost
        setContent { host = rememberComposeRustHost(connection) ; ComposeRustContent(host) }

        assertTrue(host.dispatch(HostEvent.Clicked(COLUMN, CLICK_HANDLER)), "result 1 is consumed")

        connection.respondWith { HostResponse(result = 0) }
        assertTrue(
            !host.dispatch(HostEvent.Clicked(COLUMN, CLICK_HANDLER)),
            "result 0 is not consumed",
        )
    }
}
