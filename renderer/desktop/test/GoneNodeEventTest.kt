package dev.darkpyonix.composerust.test

import dev.darkpyonix.composerust.protocol.HostEvent
import dev.darkpyonix.composerust.protocol.Mutation
import dev.darkpyonix.composerust.protocol.NestedScrollPhase
import dev.darkpyonix.composerust.protocol.NestedScrollPointer
import dev.darkpyonix.composerust.protocol.NestedScrollSource
import dev.darkpyonix.composerust.protocol.WidgetKind
import dev.darkpyonix.composerust.runtime.ComposeRustHost
import dev.darkpyonix.composerust.tooling.FakeHostConnection
import dev.darkpyonix.composerust.ui.node.IntIdSet
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * An event for a node the Host has removed is not sent.
 *
 * What is on screen for a node goes one composition after the batch that removed it, and in
 * between it can still lose the focus or see a key go up. The Host has no handler for that any
 * more and refuses the event.
 */
class GoneNodeEventTest {
    private fun started(connection: FakeHostConnection) = ComposeRustHost(connection).also { it.start() }

    private val tree = listOf(
        Mutation.Create(COLUMN, WidgetKind.Column),
        Mutation.Create(BOX, WidgetKind.Box),
        Mutation.Insert(COLUMN, BOX, 0),
        Mutation.Create(INNER, WidgetKind.Box),
        Mutation.Insert(BOX, INNER, 0),
    )

    @Test
    fun nfr7_an_event_for_a_removed_node_is_not_sent() {
        val connection = FakeHostConnection(tree)
        val host = started(connection)
        host.dispatch(HostEvent.FocusLost(INNER, HANDLER))
        assertEquals(listOf<HostEvent>(HostEvent.FocusLost(INNER, HANDLER)), connection.nodeEvents)

        connection.scheduleFrame(listOf(Mutation.Remove(BOX)))
        host.renderFrame(0L)
        assertEquals(0L, host.dispatchForResult(HostEvent.FocusLost(INNER, HANDLER)), "a child of the removed node")
        host.dispatch(HostEvent.Clicked(BOX, HANDLER))
        host.dispatchNestedScroll(
            BOX, HANDLER, NestedScrollPhase.entries.first(), NestedScrollSource.entries.first(),
            NestedScrollPointer.entries.first(), 0f, 1f, 0f, 0f,
        )
        host.dispatch(HostEvent.Clicked(COLUMN, HANDLER))
        assertEquals(
            listOf<HostEvent>(HostEvent.FocusLost(INNER, HANDLER), HostEvent.Clicked(COLUMN, HANDLER)),
            connection.nodeEvents,
            "only the node still in the tree is heard of",
        )
    }

    /** The Host was told the platform view has the focus, so it is told that the view gave it back. */
    @Test
    fun fr81_focus_given_back_by_a_removed_view_is_sent() {
        val connection = FakeHostConnection(tree)
        val host = started(connection)
        connection.scheduleFrame(listOf(Mutation.Remove(BOX)))
        host.renderFrame(0L)
        host.dispatch(HostEvent.NativeViewFocus(BOX, HANDLER, true))
        host.dispatch(HostEvent.NativeViewFocus(BOX, HANDLER, false))
        assertEquals(listOf<HostEvent>(HostEvent.NativeViewFocus(BOX, HANDLER, false)), connection.nodeEvents)
    }

    /** The answer to a position query names a request, and the Host waits for it either way. */
    @Test
    fun nfr7_an_answer_without_a_handler_is_sent_for_a_removed_node() {
        val connection = FakeHostConnection(tree)
        val host = started(connection)
        connection.scheduleFrame(listOf(Mutation.Remove(BOX)))
        host.renderFrame(0L)
        val answer = HostEvent.PositionRect(BOX, 0L, 7, false, 0f, 0f, 0f, 0f)
        host.dispatch(answer)
        assertEquals(listOf<HostEvent>(answer), connection.nodeEvents)
    }

    @Test
    fun nfr7_a_node_made_again_under_its_id_is_heard_of() {
        val connection = FakeHostConnection(tree)
        val host = started(connection)
        connection.scheduleFrame(listOf(Mutation.Remove(BOX), Mutation.Create(BOX, WidgetKind.Box)))
        host.renderFrame(0L)
        host.dispatch(HostEvent.Clicked(BOX, HANDLER))
        assertEquals(listOf<HostEvent>(HostEvent.Clicked(BOX, HANDLER)), connection.nodeEvents)
    }

    /** The set behind it, against the standard one, through growth, clashes and removals. */
    @Test
    fun nfr7_the_id_set_answers_as_a_set_does() {
        val random = Random(1193)
        val ids = IntIdSet()
        val expected = HashSet<Int>()
        repeat(20_000) {
            val id = random.nextInt(-300, 300)
            if (random.nextInt(3) == 0) {
                ids.remove(id)
                expected.remove(id)
            } else if (id != 0) {
                ids.add(id)
                expected.add(id)
            }
            val asked = random.nextInt(-300, 300)
            assertEquals(asked in expected, ids.contains(asked), "id $asked")
        }
        assertEquals(expected.size, ids.size)
        assertEquals(expected, (-300 until 300).filterTo(HashSet()) { ids.contains(it) })
        ids.clear()
        assertEquals(0, (-300 until 300).count { ids.contains(it) })
    }

    private companion object {
        const val COLUMN = 1
        const val BOX = 2
        const val INNER = 3
        const val HANDLER = 31L
    }
}
