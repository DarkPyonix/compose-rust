package dev.darkpyonix.composerust.test

import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.RememberObserver
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import dev.darkpyonix.composerust.foundation.NO_FOCUSED_ITEM
import dev.darkpyonix.composerust.protocol.HostEvent
import dev.darkpyonix.composerust.protocol.Modifier as ProtocolModifier
import dev.darkpyonix.composerust.protocol.Mutation
import dev.darkpyonix.composerust.protocol.PropertyKind
import dev.darkpyonix.composerust.protocol.PropertyValue
import dev.darkpyonix.composerust.protocol.WidgetKind
import dev.darkpyonix.composerust.runtime.ComposeRustHost
import dev.darkpyonix.composerust.runtime.rememberComposeRustHost
import dev.darkpyonix.composerust.tooling.FakeHostConnection
import dev.darkpyonix.composerust.tooling.HostResponse
import dev.darkpyonix.composerust.ui.node.RenderNode
import dev.darkpyonix.composerust.ui.node.nodeTestTag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private const val LIST = 1
private const val ASK = 91L
private const val VIEW = 300
private const val ROW = 60

/** The row that holds a text field. */
private const val FIELD_KEY = 3

/**
 * Whether a lazy list can have each row from the Host at the moment Compose composes it.
 *
 * Nothing in the renderer does this yet. The list here is Compose's own, and a row asks for
 * its node while it is being composed, inside the measure of the list. The tests are the
 * questions that decide whether the renderer's lists can be built like this: whether a batch
 * may be applied there, and whether Compose then keeps the place, the focus and the number of
 * rows by itself.
 */
@OptIn(ExperimentalTestApi::class)
class RowsMadeWhenAskedTest {
    private class Rows(count: Int) {
        var keys by mutableStateOf((0 until count).toList())
        val node = HashMap<Int, Int>()
        val asked = ArrayList<Int>()
        private var next = 100
        val connection = FakeHostConnection(
            listOf(Mutation.Create(LIST, WidgetKind.Column), Mutation.Insert(0, LIST, 0)),
        )

        init {
            connection.respondWith { event ->
                if (event is HostEvent.RangeRequested) HostResponse(make(event.start)) else HostResponse()
            }
        }

        /** The batch that makes one row, and nothing else. */
        private fun make(key: Int): List<Mutation> = buildList {
            val box = next
            next += 2
            asked += key
            node[key] = box
            add(Mutation.Create(box, WidgetKind.Box))
            add(Mutation.SetModifier(box, 0, ProtocolModifier.Size(200f, ROW.toFloat())))
            add(Mutation.Create(box + 1, if (key == FIELD_KEY) WidgetKind.TextField else WidgetKind.Text))
            add(Mutation.SetProp(box + 1, PropertyKind.Text, PropertyValue.Text("row $key")))
            add(Mutation.Insert(box, box + 1, 0))
        }
    }

    /** A row's hold on its node: asked for as it is composed, given back as it leaves. */
    private class Hold(val rows: Rows, val host: ComposeRustHost, val key: Int) : RememberObserver {
        val node: Int = run {
            host.dispatch(HostEvent.RangeRequested(LIST, ASK, key, 1, key, NO_FOCUSED_ITEM))
            rows.node.getValue(key)
        }

        override fun onRemembered() = Unit
        override fun onAbandoned() = onForgotten()
        override fun onForgotten() {
            if (rows.node[key] == node) rows.node.remove(key)
        }
    }

    @Composable
    private fun Screen(rows: Rows, state: LazyListState, composed: (Int) -> Unit = {}) {
        CompositionLocalProvider(LocalDensity provides Density(1f)) {
            val host = rememberComposeRustHost(rows.connection)
            LazyColumn(Modifier.size(VIEW.dp), state) {
                items(rows.keys.size, key = { rows.keys[it] }, contentType = { 0 }) { index ->
                    val key = rows.keys[index]
                    composed(key)
                    val hold = remember(key) { Hold(rows, host, key) }
                    RenderNode(hold.node, host.table, host)
                }
            }
        }
    }

    private fun Rows.noErrors() =
        assertEquals(emptyList(), connection.events.filterIsInstance<HostEvent.ProtocolError>().map { it.message })

    private fun ComposeUiTest.first(state: LazyListState) = runOnIdle { state.firstVisibleItemIndex to state.firstVisibleItemScrollOffset }

    /** A batch is applied in the middle of a composition, once for each row and for no other. */
    @Test
    fun a_row_is_made_as_it_is_composed_and_only_then() = runComposeUiTest {
        val rows = Rows(10_000)
        val state = LazyListState()
        val times = HashMap<Int, Int>()
        setContent { Screen(rows, state) { times[it] = (times[it] ?: 0) + 1 } }
        waitForIdle()
        val inView = VIEW / ROW
        assertTrue(rows.asked.containsAll((0 until inView).toList()), "asked for ${rows.asked}")
        assertTrue(rows.asked.size <= inView + 3, "a screen of $inView rows asked for ${rows.asked}")
        assertEquals(rows.asked.distinct(), rows.asked, "a row was made twice")
        // Writing the row's node while composing it must not make the list compose again.
        assertTrue(times.values.all { it == 1 }, "rows composed more than once: ${times.filterValues { it > 1 }}")
        for (key in 0 until inView) onNodeWithTag(nodeTestTag(rows.node.getValue(key))).assertExists()
        rows.noErrors()
    }

    /** No frame of a jump shows a slot without its row, and what left is given back. */
    @Test
    fun a_jump_has_its_rows_in_the_same_frame() = runComposeUiTest {
        val rows = Rows(10_000)
        val state = LazyListState()
        setContent { Screen(rows, state) }
        waitForIdle()
        mainClock.autoAdvance = false
        runOnUiThread { state.requestScrollToItem(7_000, 10) }
        mainClock.advanceTimeByFrame()
        assertEquals(7_000, state.firstVisibleItemIndex)
        val shown = state.layoutInfo.visibleItemsInfo
        assertTrue(shown.all { it.size == ROW }, "sizes ${shown.map { it.size }}")
        assertTrue(shown.all { it.key in rows.node })
        mainClock.autoAdvance = true
        waitForIdle()
        assertTrue(rows.node.size <= VIEW / ROW + 12, "${rows.node.size} rows are kept: ${rows.node.keys}")
        rows.noErrors()
    }

    /** Rows put before the ones in view leave them where they are, with nothing of ours to do it. */
    @Test
    fun rows_put_before_the_view_keep_the_place() = runComposeUiTest {
        val rows = Rows(1_000)
        val state = LazyListState(500, 25)
        setContent { Screen(rows, state) }
        waitForIdle()
        val kept = rows.node.getValue(500)
        runOnUiThread { rows.keys = (5_000 until 5_050).toList() + rows.keys }
        waitForIdle()
        assertEquals(550 to 25, first(state))
        assertEquals(kept, rows.node.getValue(500), "the row in view was made again")
        rows.noErrors()
    }

    /** The row with the keyboard's focus stays while it is out of sight, and is let go after. */
    @Test
    fun a_focused_row_stays_out_of_sight() = runComposeUiTest {
        val rows = Rows(1_000)
        val state = LazyListState()
        setContent { Screen(rows, state) }
        waitForIdle()
        val field = nodeTestTag(rows.node.getValue(FIELD_KEY) + 1)
        onNodeWithTag(field).performClick()
        waitForIdle()
        runOnUiThread { state.requestScrollToItem(900) }
        waitForIdle()
        onNodeWithTag(field).assertIsFocused()
        assertTrue(FIELD_KEY in rows.node)
        rows.noErrors()
    }
}
