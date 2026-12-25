package dev.darkpyonix.composerust.test

import dev.darkpyonix.composerust.protocol.Chrome
import dev.darkpyonix.composerust.protocol.LastWindowClosed
import dev.darkpyonix.composerust.protocol.MessageDuration
import dev.darkpyonix.composerust.protocol.Mutation
import dev.darkpyonix.composerust.protocol.TitleBar
import dev.darkpyonix.composerust.protocol.WidgetKind
import dev.darkpyonix.composerust.protocol.Window
import dev.darkpyonix.composerust.protocol.WindowMode
import dev.darkpyonix.composerust.ui.node.NodeTable
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

// Which window a message is said in. The lines are the interpreter's, so this is proved on
// the node table every renderer shares; drawing a line is the same composable as before,
// handed the window's own line.

private const val FIRST = 10
private const val SECOND = 20

private fun windows(mode: WindowMode) = Mutation.SetWindow(
    Window(
        chrome = Chrome.Modern,
        titleBar = TitleBar.Normal,
        title = "",
        icon = 0,
        width = 0,
        height = 0,
        minWidth = 0,
        minHeight = 0,
        resizable = true,
        zoomLevel = null,
        mode = mode,
        lastWindowClosed = LastWindowClosed.KeepRunning,
    ),
)

private fun message(text: String, window: Int) =
    Mutation.ShowMessage(0L, text, "", MessageDuration.Short, windowId = window)

/** A multi-window table with two windows at the root, the first being the main window. */
private fun twoWindows(): NodeTable = NodeTable().apply {
    apply(windows(WindowMode.Windows))
    apply(Mutation.Create(FIRST, WidgetKind.Window))
    apply(Mutation.Insert(NodeTable.ROOT_ID, FIRST, 0))
    apply(Mutation.Create(SECOND, WidgetKind.Window))
    apply(Mutation.Insert(NodeTable.ROOT_ID, SECOND, 1))
}

class MultiWindowMessageTest {
    /** A message for the second window is in the second window's line and in no other. */
    @Test
    fun fr53_message_goes_to_the_window_that_showed_it() {
        val table = twoWindows()
        table.apply(message("second", SECOND))
        assertEquals("second", table.messageLine(SECOND).current?.text)
        assertNull(table.messageLine(FIRST).current, "the first window says nothing")
        assertNull(table.messageLine(NodeTable.ROOT_ID).current, "nor does a window of no node")

        // And the second window's line does not wait behind the first's.
        table.apply(message("first", FIRST))
        assertEquals("first", table.messageLine(FIRST).current?.text)
        assertEquals("second", table.messageLine(SECOND).current?.text)
        assertEquals(1, table.messageLine(SECOND).size)
    }

    /** A message for 0 in a multi-window application is the first window's. */
    @Test
    fun fr53_message_for_the_main_window_is_the_first_windows() {
        val table = twoWindows()
        table.apply(message("main", 0))
        assertEquals("main", table.messageLine(FIRST).current?.text)
        assertNull(table.messageLine(SECOND).current)
    }

    /**
     * A message for a window that has closed is said in the main window, and is not an
     * error. What the closed window still had waiting goes with it.
     */
    @Test
    fun fr53_message_for_a_closed_window_falls_back_to_the_main_window() {
        val table = twoWindows()
        table.apply(message("waiting", SECOND))
        table.apply(Mutation.Remove(SECOND))
        assertNull(table.messageLine(SECOND).current, "a closed window's line is gone")

        table.apply(message("late", SECOND))
        assertEquals("late", table.messageLine(FIRST).current?.text)
        assertEquals(1, table.messageLine(FIRST).size)
        assertTrue(table.drainErrors().isEmpty(), "a window that is gone is not an error")

        // With no window left at all there is nowhere to say it.
        table.apply(Mutation.Remove(FIRST))
        table.apply(message("nowhere", FIRST))
        assertNull(table.messageLine(NodeTable.ROOT_ID).current)
        assertTrue(table.drainErrors().isEmpty())
    }

    /** A single window application says every message in its one window, as before. */
    @Test
    fun fr53_message_in_a_single_window_app_is_unchanged() {
        val table = NodeTable()
        table.apply(windows(WindowMode.Single))
        table.apply(message("Saved", 0))
        assertEquals("Saved", table.messageLine(NodeTable.ROOT_ID).current?.text)
        assertEquals("Saved", table.messages.current?.text)
        assertTrue(table.drainErrors().isEmpty())
    }
}
