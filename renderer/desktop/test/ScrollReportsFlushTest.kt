package dev.darkpyonix.composerust.test

import dev.darkpyonix.composerust.foundation.ScrollPort
import dev.darkpyonix.composerust.foundation.ScrollReports
import dev.darkpyonix.composerust.foundation.ScrollSample
import dev.darkpyonix.composerust.protocol.HostEvent
import dev.darkpyonix.composerust.protocol.Mutation
import dev.darkpyonix.composerust.protocol.PropertyKind
import dev.darkpyonix.composerust.protocol.PropertyValue
import dev.darkpyonix.composerust.protocol.WidgetKind
import dev.darkpyonix.composerust.ui.node.NodeTable
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A scroll report goes only to a handler the Host still has. The Host refuses a report for
 * a handler it has forgotten, and the Renderer then prints `dispatch_event returned -1`.
 *
 * A container's composition runs a frame after the batch that removed its node or replaced
 * its handler, and the container can still say it moved in between (its first layout does).
 * Nothing it says then is sent. Neither is a report for a container that an earlier report's
 * answer, in the same frame, removed.
 */
class ScrollReportsFlushTest {
    /** The handler each node has in the node table, as the Host last set it. */
    private val handlers = HashMap<Int, Long>()

    private val reports = ScrollReports { port -> handlers[port.nodeId] }

    private val sample = ScrollSample(
        item = 0, x = 0, y = 40, maxX = -1, maxY = 400,
        viewportWidth = 100, viewportHeight = 100,
        canScrollBackward = true, canScrollForward = true, moving = false,
    )

    /** A container whose node has [handler], composed and listening, as its composition leaves it. */
    private fun port(nodeId: Int, handler: Long): ScrollPort {
        handlers[nodeId] = handler
        return ScrollPort(nodeId).apply {
            handlerId = handler
            sampler = { sample }
        }
    }

    /** What the node table does when a batch removes a container's node. */
    private fun remove(port: ScrollPort) {
        handlers.remove(port.nodeId)
        reports.forget(port)
    }

    private fun handlersOf(events: List<HostEvent>): List<Long> =
        events.filterIsInstance<HostEvent.ScrollChanged>().map { it.handlerId }

    private fun flush(onEach: (HostEvent) -> Unit = {}): List<HostEvent> {
        val sent = ArrayList<HostEvent>()
        reports.flush { event ->
            sent += event
            onEach(event)
        }
        return sent
    }

    @Test
    fun fr80_a_container_removed_by_an_earlier_report_in_the_flush_sends_nothing() {
        val first = port(nodeId = 10, handler = 1)
        val second = port(nodeId = 11, handler = 2)
        reports.changed(first)
        reports.changed(second)

        // The Host's answer to the first report removes the second container.
        val sent = flush { event -> if (event is HostEvent.ScrollChanged && event.handlerId == 1L) remove(second) }

        assertEquals(listOf(1L), handlersOf(sent))
    }

    @Test
    fun fr80_every_container_still_on_screen_reports_in_the_flush() {
        val first = port(nodeId = 10, handler = 1)
        val second = port(nodeId = 11, handler = 2)
        reports.changed(first)
        reports.changed(second)

        assertEquals(listOf(1L, 2L), handlersOf(flush()))
    }

    @Test
    fun fr80_a_removed_container_that_still_moves_before_its_composition_goes_reports_nothing() {
        val port = port(nodeId = 10, handler = 1)
        reports.changed(port)
        // A batch outside any flush removes the node: the window's first size report, say.
        remove(port)
        // The container is still composed until the next frame, and its first layout gives
        // it a range, which it says as a move.
        reports.changed(port)

        assertFalse(reports.hasPending, "a removed container waits for no frame")
        assertTrue(flush().isEmpty())
    }

    @Test
    fun fr80_a_container_whose_node_left_the_table_reports_nothing() {
        val port = port(nodeId = 10, handler = 1)
        reports.changed(port)
        // Gone from the table without the port being told, as when the whole table is
        // thrown away for a resync.
        handlers.remove(10)

        assertTrue(flush().isEmpty())
        reports.changed(port)
        assertFalse(reports.hasPending)
    }

    @Test
    fun fr80_a_replaced_handler_is_reported_to_once_its_composition_attaches_it() {
        val port = port(nodeId = 10, handler = 1)
        reports.changed(port)
        // A batch gives the node a new handler. The Host has forgotten the old one, and the
        // composition attaches the new one in its next pass.
        handlers[10] = 5

        assertTrue(flush().isEmpty(), "nothing goes to the handler the Host replaced")

        reports.forget(port)
        port.handlerId = 5
        port.sampler = { sample }
        port.sent = null
        reports.changed(port)
        assertEquals(listOf(5L), handlersOf(flush()))
    }

    @Test
    fun fr80_a_report_left_to_the_composition_is_not_sent_once_the_node_is_gone() {
        val port = port(nodeId = 10, handler = 1)
        val sent = ArrayList<HostEvent>()
        // The flush that left this container's report to its composition.
        reports.flush { sent += it }
        remove(port)

        reports.late(port)

        assertTrue(sent.isEmpty())
    }

    @Test
    fun fr80_the_node_table_sends_no_report_for_a_container_it_removed_or_whose_handler_it_replaced() {
        val table = NodeTable()
        val list = 3
        val other = 4
        for (node in listOf(list, other)) {
            table.apply(Mutation.Create(node, WidgetKind.ScrollColumn))
            table.apply(Mutation.SetProp(node, PropertyKind.OnScrollChanged, PropertyValue.Integer(node * 10L)))
        }
        val removed = table.node(list)!!.scroll!!
        val replaced = table.node(other)!!.scroll!!
        for (port in listOf(removed, replaced)) {
            // What the container's composition does once it is composed.
            port.handlerId = port.nodeId * 10L
            port.sampler = { sample }
            table.scrolls.changed(port)
        }

        table.apply(Mutation.Remove(list))
        table.apply(Mutation.SetProp(other, PropertyKind.OnScrollChanged, PropertyValue.Integer(99L)))
        // Both are still composed, and the removed one's first layout says it moved.
        table.scrolls.changed(removed)

        val sent = ArrayList<HostEvent>()
        table.scrolls.flush { sent += it }
        assertTrue(sent.isEmpty(), "reports for a removed node or a replaced handler: $sent")
        assertTrue(table.drainErrors().isEmpty())
    }
}
