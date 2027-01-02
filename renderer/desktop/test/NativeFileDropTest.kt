package dev.darkpyonix.composerust.test

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import dev.darkpyonix.composerust.protocol.HostEvent
import dev.darkpyonix.composerust.runtime.EventDispatcher
import dev.darkpyonix.composerust.ui.platform.NativeFileDrops
import org.thisisthepy.compose.window.WindowEvent
import dev.darkpyonix.composerust.ui.platform.routeFileDrop
import dev.darkpyonix.composerust.ui.platform.splitDroppedPaths
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Files let go over a window that has no toolkit to tell which node they are over.
 *
 * The window reports a place and a list of paths; the node that takes files has said where
 * it is. These check that the one under the place gets the files, once, and that a place
 * nobody claims gets nothing.
 */
class NativeFileDropTest {

    private val heard = mutableListOf<HostEvent>()
    private val dispatcher = EventDispatcher { event -> heard += event; true }

    @AfterTest
    fun clear() {
        NativeFileDrops.unregister(1)
        NativeFileDrops.unregister(2)
    }

    @Test
    fun fr27_files_let_go_over_a_target_reach_that_target() {
        NativeFileDrops.register(0, 1, Rect(0f, 0f, 100f, 100f), entered = 7L, left = null, dropped = 8L, dispatcher)
        val taken = NativeFileDrops.drop(0, Offset(50f, 50f), listOf("/a.txt", "/b.txt"))
        assertTrue(taken)
        assertEquals(listOf<HostEvent>(HostEvent.FilesDropped(1, 8L, "/a.txt\u0000/b.txt")), heard)
    }

    @Test
    fun fr27_files_let_go_where_no_target_is_reach_nothing() {
        NativeFileDrops.register(0, 1, Rect(0f, 0f, 100f, 100f), entered = null, left = null, dropped = 8L, dispatcher)
        assertFalse(NativeFileDrops.drop(0, Offset(500f, 500f), listOf("/a.txt")))
        assertTrue(heard.isEmpty())
    }

    @Test
    fun fr27_the_target_drawn_on_top_gets_the_files() {
        NativeFileDrops.register(0, 1, Rect(0f, 0f, 200f, 200f), entered = null, left = null, dropped = 1L, dispatcher)
        NativeFileDrops.register(0, 2, Rect(50f, 50f, 100f, 100f), entered = null, left = null, dropped = 2L, dispatcher)
        NativeFileDrops.drop(0, Offset(60f, 60f), listOf("/a.txt"))
        assertEquals(listOf<HostEvent>(HostEvent.FilesDropped(2, 2L, "/a.txt")), heard)
    }

    @Test
    fun fr27_entering_is_said_once_per_target_not_on_every_move() {
        NativeFileDrops.register(0, 1, Rect(0f, 0f, 100f, 100f), entered = 7L, left = null, dropped = 8L, dispatcher)
        NativeFileDrops.enter(0, Offset(10f, 10f))
        NativeFileDrops.enter(0, Offset(20f, 20f))
        assertEquals(listOf<HostEvent>(HostEvent.FilesEntered(1, 7L)), heard)
        NativeFileDrops.leave(0)
        NativeFileDrops.enter(0, Offset(10f, 10f))
        assertEquals(2, heard.size)
    }

    @Test
    fun fr27_the_window_routes_its_file_events_to_the_target() {
        NativeFileDrops.register(0, 1, Rect(0f, 0f, 100f, 100f), entered = 7L, left = null, dropped = 8L, dispatcher)
        routeFileDrop(0, WindowEvent.FILES_ENTERED, Offset(5f, 5f)) { "" }
        routeFileDrop(0, WindowEvent.FILES_DROPPED, Offset(5f, 5f)) { "/x\u0000/y" }
        assertEquals(
            listOf<HostEvent>(
                HostEvent.FilesEntered(1, 7L),
                HostEvent.FilesDropped(1, 8L, "/x\u0000/y"),
            ),
            heard,
        )
    }

    @Test
    fun fr27_files_that_leave_without_a_drop_report_left() {
        NativeFileDrops.register(0, 1, Rect(0f, 0f, 100f, 100f), entered = 7L, left = 9L, dropped = 8L, dispatcher)
        NativeFileDrops.enter(0, Offset(10f, 10f))
        NativeFileDrops.enter(0, Offset(20f, 20f))
        NativeFileDrops.leave(0)
        NativeFileDrops.leave(0)
        assertEquals(
            listOf<HostEvent>(HostEvent.FilesEntered(1, 7L), HostEvent.FilesLeft(1, 9L)),
            heard,
            "one leave for one entry, however often the window says the files left",
        )
    }

    @Test
    fun fr27_files_moved_onto_empty_space_report_left() {
        NativeFileDrops.register(0, 1, Rect(0f, 0f, 100f, 100f), entered = 7L, left = 9L, dropped = 8L, dispatcher)
        NativeFileDrops.enter(0, Offset(10f, 10f))
        NativeFileDrops.enter(0, Offset(500f, 500f))
        NativeFileDrops.leave(0)
        assertEquals(
            listOf<HostEvent>(HostEvent.FilesEntered(1, 7L), HostEvent.FilesLeft(1, 9L)),
            heard,
        )
    }

    @Test
    fun fr27_a_drop_sends_no_left() {
        NativeFileDrops.register(0, 1, Rect(0f, 0f, 100f, 100f), entered = 7L, left = 9L, dropped = 8L, dispatcher)
        NativeFileDrops.enter(0, Offset(10f, 10f))
        assertTrue(NativeFileDrops.drop(0, Offset(10f, 10f), listOf("/a.txt")))
        // The window may still say the files left after a drop; the target has heard all
        // it will about them.
        NativeFileDrops.leave(0)
        assertEquals(
            listOf<HostEvent>(HostEvent.FilesEntered(1, 7L), HostEvent.FilesDropped(1, 8L, "/a.txt")),
            heard,
        )
    }

    @Test
    fun fr27_a_drop_the_target_did_not_take_is_a_leave() {
        NativeFileDrops.register(0, 1, Rect(0f, 0f, 100f, 100f), entered = 7L, left = 9L, dropped = 8L, dispatcher)
        NativeFileDrops.enter(0, Offset(10f, 10f))
        assertFalse(NativeFileDrops.drop(0, Offset(10f, 10f), emptyList()))
        assertEquals(
            listOf<HostEvent>(HostEvent.FilesEntered(1, 7L), HostEvent.FilesLeft(1, 9L)),
            heard,
        )
    }

    @Test
    fun fr27_moving_between_targets_leaves_the_first() {
        NativeFileDrops.register(0, 1, Rect(0f, 0f, 100f, 100f), entered = 7L, left = 9L, dropped = 8L, dispatcher)
        NativeFileDrops.register(0, 2, Rect(100f, 0f, 200f, 100f), entered = 17L, left = 19L, dropped = 18L, dispatcher)
        NativeFileDrops.enter(0, Offset(50f, 50f))
        NativeFileDrops.enter(0, Offset(150f, 50f))
        NativeFileDrops.drop(0, Offset(150f, 50f), listOf("/a.txt"))
        assertEquals(
            listOf<HostEvent>(
                HostEvent.FilesEntered(1, 7L),
                HostEvent.FilesLeft(1, 9L),
                HostEvent.FilesEntered(2, 17L),
                HostEvent.FilesDropped(2, 18L, "/a.txt"),
            ),
            heard,
        )
    }

    @Test
    fun fr27_the_window_routes_files_leaving_it_to_the_target() {
        NativeFileDrops.register(0, 1, Rect(0f, 0f, 100f, 100f), entered = 7L, left = 9L, dropped = 8L, dispatcher)
        routeFileDrop(0, WindowEvent.FILES_ENTERED, Offset(5f, 5f)) { "" }
        routeFileDrop(0, WindowEvent.FILES_EXITED, Offset(-1f, 5f)) { "" }
        assertEquals(
            listOf<HostEvent>(HostEvent.FilesEntered(1, 7L), HostEvent.FilesLeft(1, 9L)),
            heard,
        )
    }

    @Test
    fun fr27_a_path_the_window_could_not_give_is_dropped_and_the_rest_arrive() {
        assertEquals(listOf("/a", "/b"), splitDroppedPaths("/a\u0000\u0000/b"))
        assertTrue(splitDroppedPaths("").isEmpty())
    }

    /**
     * The Windows Kotlin/Native window hands its file events over whole: the place in x and
     * y, and the paths in the text with NUL between them.
     */
    @Test
    fun fr27_windows_window_file_events_reach_the_target_under_them() {
        NativeFileDrops.register(0, 1, Rect(0f, 0f, 100f, 100f), entered = 7L, left = null, dropped = 8L, dispatcher)
        fun event(kind: Int, text: String = "") = WindowEvent(
            kind = kind, x = 5f, y = 5f, buttons = 0, modifiers = 0,
            keyCode = 0, codePoint = 0, text = text,
        )
        assertTrue(routeFileDrop(0, event(WindowEvent.FILES_ENTERED)))
        assertTrue(routeFileDrop(0, event(WindowEvent.FILES_DROPPED, "C:\\a b.txt\u0000C:\\c.txt")))
        assertFalse(routeFileDrop(0, event(WindowEvent.POINTER_DOWN)), "a press is not a file event")
        assertEquals(
            listOf<HostEvent>(
                HostEvent.FilesEntered(1, 7L),
                HostEvent.FilesDropped(1, 8L, "C:\\a b.txt\u0000C:\\c.txt"),
            ),
            heard,
        )
    }

    /** Two windows have targets at the same place, and each window's files reach its own. */
    @Test
    fun fr27_files_reach_the_target_of_the_window_they_are_over() {
        NativeFileDrops.register(10, 1, Rect(0f, 0f, 100f, 100f), entered = 7L, left = 9L, dropped = 8L, dispatcher)
        NativeFileDrops.register(20, 2, Rect(0f, 0f, 100f, 100f), entered = 17L, left = 19L, dropped = 18L, dispatcher)
        assertTrue(NativeFileDrops.drop(10, Offset(50f, 50f), listOf("/a.txt")))
        assertTrue(NativeFileDrops.drop(20, Offset(50f, 50f), listOf("/b.txt")))
        assertFalse(NativeFileDrops.drop(30, Offset(50f, 50f), listOf("/c.txt")), "a window with no target")
        assertEquals(
            listOf<HostEvent>(HostEvent.FilesDropped(1, 8L, "/a.txt"), HostEvent.FilesDropped(2, 18L, "/b.txt")),
            heard,
        )
    }

    /** The window the files left can say so after the next one said they came. */
    @Test
    fun fr27_a_late_leave_of_one_window_ends_only_its_own_entry() {
        NativeFileDrops.register(10, 1, Rect(0f, 0f, 100f, 100f), entered = 7L, left = 9L, dropped = 8L, dispatcher)
        NativeFileDrops.register(20, 2, Rect(0f, 0f, 100f, 100f), entered = 17L, left = 19L, dropped = 18L, dispatcher)
        NativeFileDrops.enter(10, Offset(50f, 50f))
        NativeFileDrops.enter(20, Offset(50f, 50f))
        NativeFileDrops.leave(10)
        NativeFileDrops.drop(20, Offset(50f, 50f), listOf("/a.txt"))
        NativeFileDrops.leave(20)
        assertEquals(
            listOf<HostEvent>(
                HostEvent.FilesEntered(1, 7L),
                HostEvent.FilesEntered(2, 17L),
                HostEvent.FilesLeft(1, 9L),
                HostEvent.FilesDropped(2, 18L, "/a.txt"),
            ),
            heard,
        )
    }
}
