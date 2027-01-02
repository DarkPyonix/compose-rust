package dev.darkpyonix.composerust.test

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import dev.darkpyonix.composerust.foundation.rowAlignedRange
import dev.darkpyonix.composerust.protocol.HostEvent
import dev.darkpyonix.composerust.protocol.Modifier as ProtocolModifier
import dev.darkpyonix.composerust.protocol.Mutation
import dev.darkpyonix.composerust.protocol.PropertyKind
import dev.darkpyonix.composerust.protocol.PropertyValue
import dev.darkpyonix.composerust.protocol.WidgetKind
import dev.darkpyonix.composerust.runtime.ComposeRustContent
import dev.darkpyonix.composerust.runtime.ComposeRustHost
import dev.darkpyonix.composerust.runtime.rememberComposeRustHost
import dev.darkpyonix.composerust.tooling.FakeHostConnection
import dev.darkpyonix.composerust.tooling.HostResponse
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * A grid asks for whole rows.
 *
 * The windowing protocol is the list's and stays the list's: a range of items, and the
 * Host materialises exactly that range. A grid only lays out whole rows, so a range that
 * stopped halfway through one would leave the Renderer holding a row it cannot fill.
 * Rounding is the only thing a grid adds, and it is done where the column count is known.
 *
 * The first tests check that arithmetic. The rest lay a grid out and scroll it, with a Host
 * that answers each request with exactly the items asked for.
 */
@OptIn(ExperimentalTestApi::class)
class LazyGridTest {

    @Test
    fun fr25_a_window_grows_to_the_rows_it_touches() {
        // Three items from index 5, four columns: 5, 6 and 7 are all in the row that
        // holds 4 through 7, so the window grows backwards to 4 and takes that row whole.
        assertEquals(4 to 4, rowAlignedRange(start = 5, count = 3, columns = 4, itemCount = 100))
        // One more item reaches into the next row, and both rows come whole.
        assertEquals(4 to 8, rowAlignedRange(start = 5, count = 4, columns = 4, itemCount = 100))
    }

    @Test
    fun fr25_the_last_row_may_be_short() {
        // Ten items across four columns is two full rows and a half. Asking past the end
        // would be asking for items that are not there.
        assertEquals(8 to 2, rowAlignedRange(start = 9, count = 1, columns = 4, itemCount = 10))
    }

    @Test
    fun fr25_one_column_is_a_list_and_changes_nothing() {
        assertEquals(5 to 3, rowAlignedRange(start = 5, count = 3, columns = 1, itemCount = 100))
    }

    @Test
    fun fr25_an_empty_window_stays_empty() {
        // A grid with nothing on screen asks for nothing, and rounding must not turn that
        // into a request for one row.
        assertEquals(0 to 0, rowAlignedRange(start = 0, count = 0, columns = 4, itemCount = 100))
    }

    @Test
    fun fr25_a_window_already_on_row_boundaries_is_left_alone() {
        assertEquals(8 to 8, rowAlignedRange(start = 8, count = 8, columns = 4, itemCount = 100))
    }

    @Test
    fun fr25_a_grid_of_a_thousand_holds_only_the_rows_near_the_screen() = runComposeUiTest {
        val grid = GridHost(ITEMS, columns = 4)
        show(grid)

        val asked = grid.requests.last()
        assertEquals(0, asked.start, "the grid starts at the top")
        assertEquals(0, asked.count % 4, "whole rows of four: ${grid.windows}")
        assertTrue(asked.count in 4..ITEMS / 10, "a window of ${asked.count} is not the rows near the screen")
        onNodeWithText("item 0").assertIsDisplayed()
        onNodeWithText("item ${ITEMS - 1}").assertDoesNotExist()
        assertEquals((0 until asked.count).toList(), grid.items(), "the items that exist are the window")
    }

    @Test
    fun fr25_scrolling_a_grid_moves_the_window_and_drops_what_it_left() = runComposeUiTest {
        val grid = GridHost(ITEMS, columns = 4)
        show(grid)
        onNode(hasScrollToIndexAction()).performScrollToIndex(FAR)
        waitForIdle()

        val asked = grid.requests.last()
        val window = asked.start until asked.start + asked.count
        assertTrue(FAR in window && 0 !in window, "the window $window did not follow the scroll")
        assertEquals(0 to 0, asked.start % 4 to asked.count % 4, "whole rows of four: ${grid.windows}")
        assertTrue(asked.count <= ITEMS / 10, "a window of ${asked.count} is not the rows near the screen")
        onNodeWithText("item $FAR").assertIsDisplayed()
        onNodeWithText("item 0").assertDoesNotExist()
        assertEquals(window.toList(), grid.items(), "the items that exist are the window")
    }

    /** The width is the window's: the grid is told only how narrow a column may be. */
    @Test
    fun fr25_a_narrower_window_has_fewer_columns_and_keeps_the_order() = runComposeUiTest {
        val grid = GridHost(ITEMS, minColumnWidth = 100f)
        var width by mutableStateOf(400.dp)
        setContent {
            Box(Modifier.size(width, HEIGHT.dp)) { ComposeRustContent(grid.remembered()) }
        }
        waitForIdle()
        onNode(hasScrollToIndexAction()).performScrollToIndex(FAR)
        waitForIdle()
        assertEquals(0, grid.requests.last().start % 4, "rows of four at 400: ${grid.windows}")
        assertRowsOf(4, first = FAR)

        width = 300.dp
        waitForIdle()
        val asked = grid.requests.last()
        assertEquals(0, asked.start % 3, "rows of three at 300: ${grid.windows}")
        assertEquals(0, asked.count % 3, "rows of three at 300: ${grid.windows}")
        val window = asked.start until asked.start + asked.count
        assertEquals(window.toList(), grid.items(), "the items are the window, in order")
        // The first whole row at or after the item that was at the top.
        assertRowsOf(3, first = (FAR + 2) / 3 * 3)
    }

    @Test
    fun fr25_items_that_measure_nothing_do_not_keep_asking() = runComposeUiTest {
        val grid = GridHost(EMPTY_ITEMS, columns = 4, empty = true)
        show(grid)
        assertTrue(grid.requests.isNotEmpty(), "the grid has to ask for a range")
        assertTrue(grid.requests.last().count < EMPTY_ITEMS / 2, "empty items made the grid ask for all: ${grid.windows}")
        assertTrue(grid.requests.size < 40, "the grid never settled on a window: ${grid.windows}")
        val settled = grid.requests.size
        repeat(5) {
            mainClock.advanceTimeByFrame()
            waitForIdle()
        }
        assertEquals(settled, grid.requests.size, "an idle grid went on asking: ${grid.windows}")
    }

    private fun ComposeUiTest.show(grid: GridHost) {
        setContent { Box(Modifier.size(400.dp, HEIGHT.dp)) { ComposeRustContent(grid.remembered()) } }
        waitForIdle()
    }

    /** Two rows from [first], which starts one, read left to right and then down. */
    private fun ComposeUiTest.assertRowsOf(columns: Int, first: Int) {
        val at = (first until first + 2 * columns).map { onNodeWithText("item $it").getUnclippedBoundsInRoot() }
        for ((offset, bounds) in at.withIndex()) {
            val start = at[offset - offset % columns]
            assertTrue(abs((bounds.top - start.top).value) < 1f, "item ${first + offset} is not in its row of $columns")
            if (offset % columns > 0) {
                assertTrue(bounds.left > at[offset - 1].left, "item ${first + offset} is not right of the one before")
            }
        }
        assertTrue(at[columns].top > at[0].top, "item ${first + columns} does not start the next row")
        assertTrue(abs((at[columns].left - at[0].left).value) < 1f, "item ${first + columns} is not under item $first")
    }

    /** A grid of [count] items and a Host that sends exactly the window it is asked for. */
    private class GridHost(
        count: Int,
        columns: Int? = null,
        minColumnWidth: Float? = null,
        private val empty: Boolean = false,
    ) {
        private val connection = FakeHostConnection(
            buildList {
                add(Mutation.Create(GRID, WidgetKind.LazyGrid))
                add(Mutation.SetModifier(GRID, 0, ProtocolModifier.FillMaxWidth))
                add(Mutation.SetProp(GRID, PropertyKind.ItemCount, PropertyValue.Integer(count.toLong())))
                add(Mutation.SetProp(GRID, PropertyKind.OnRangeRequested, PropertyValue.Integer(HANDLER)))
                columns?.let { add(Mutation.SetProp(GRID, PropertyKind.Columns, PropertyValue.Integer(it.toLong()))) }
                minColumnWidth?.let { add(Mutation.SetProp(GRID, PropertyKind.MinColumnWidth, PropertyValue.Float(it))) }
                add(Mutation.Insert(0, GRID, 0))
            },
        )
        private var host: ComposeRustHost? = null
        private var sent = 0

        init {
            connection.respondWith { event ->
                if (event is HostEvent.RangeRequested) HostResponse(answer(event)) else HostResponse()
            }
        }

        @androidx.compose.runtime.Composable
        fun remembered(): ComposeRustHost = rememberComposeRustHost(connection).also { host = it }

        val requests: List<HostEvent.RangeRequested> get() = connection.events.filterIsInstance<HostEvent.RangeRequested>()

        val windows: List<Pair<Int, Int>> get() = requests.map { it.start to it.count }

        /** The indices of the items that exist under the grid, in order. */
        fun items(): List<Int> {
            val table = assertNotNull(host).table
            return table.node(GRID)!!.children.map { box ->
                table.node(box)!!.text(PropertyKind.ItemKey).removePrefix("key-").toInt()
            }
        }

        private fun answer(asked: HostEvent.RangeRequested): List<Mutation> = buildList {
            for (offset in 0 until sent) add(Mutation.Remove(FIRST_ITEM + offset * 2))
            for (offset in 0 until asked.count) {
                val box = FIRST_ITEM + offset * 2
                val index = asked.start + offset
                add(Mutation.Create(box, WidgetKind.Box))
                add(Mutation.SetProp(box, PropertyKind.ItemKey, PropertyValue.Text("key-$index")))
                add(Mutation.SetProp(box, PropertyKind.ItemIndex, PropertyValue.Integer(index.toLong())))
                add(Mutation.Create(box + 1, if (empty) WidgetKind.Box else WidgetKind.Text))
                if (!empty) add(Mutation.SetProp(box + 1, PropertyKind.Text, PropertyValue.Text("item $index")))
                add(Mutation.Insert(box, box + 1, 0))
                add(Mutation.Insert(GRID, box, offset))
            }
            sent = asked.count
        }
    }

    private companion object {
        const val GRID = 1
        const val HANDLER = 92L

        /** The first item's node; each item is a box and what is in it. */
        const val FIRST_ITEM = 100
        const val ITEMS = 1_000
        const val HEIGHT = 200

        /** Starts a row of four, and does not start a row of three. */
        const val FAR = 500

        /** Few enough that a grid that walks all of them ends with a count and not a hang. */
        const val EMPTY_ITEMS = 200
    }
}
