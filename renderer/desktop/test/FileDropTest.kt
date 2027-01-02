package dev.darkpyonix.composerust.test

import dev.darkpyonix.composerust.protocol.HostEvent
import dev.darkpyonix.composerust.protocol.PropertyKind
import dev.darkpyonix.composerust.protocol.WidgetKind
import dev.darkpyonix.composerust.runtime.EventDispatcher
import dev.darkpyonix.composerust.ui.FileDropPresence
import dev.darkpyonix.composerust.ui.joinPaths
import dev.darkpyonix.composerust.ui.node.NodeTable
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * How several paths travel as one string.
 *
 * The requirement asks for two files to arrive as two paths in one event, which means a
 * separator, and the separator has to be a byte no path may contain. A newline is not
 * that: a file called "notes\nfor tuesday" is legal on two of the three desktops, and
 * splitting on newlines would deliver it as two files that do not exist.
 */
class FileDropTest {

    @Test
    fun fr27_two_files_travel_as_one_string() {
        val joined = joinPaths(listOf("/tmp/one.txt", "/tmp/two.txt"))
        assertEquals(listOf("/tmp/one.txt", "/tmp/two.txt"), joined.split('\u0000'))
    }

    @Test
    fun fr27_a_path_with_a_newline_in_it_stays_one_path() {
        val awkward = "/tmp/notes\nfor tuesday.txt"
        val joined = joinPaths(listOf(awkward, "/tmp/plain.txt"))
        assertEquals(listOf(awkward, "/tmp/plain.txt"), joined.split('\u0000'))
    }

    @Test
    fun fr27_a_path_the_platform_could_not_give_is_dropped_and_the_rest_arrive() {
        // An empty string is what a path the toolkit could not turn into text comes back
        // as. Losing that one file must not lose the others.
        val joined = joinPaths(listOf("/tmp/kept.txt", "", "/tmp/also-kept.txt"))
        assertEquals(listOf("/tmp/kept.txt", "/tmp/also-kept.txt"), joined.split('\u0000'))
    }

    @Test
    fun fr27_nothing_dropped_is_an_empty_string() {
        assertEquals("", joinPaths(emptyList()))
    }
}

/**
 * Which nodes are places files may be dropped.
 *
 * The willingness is the widget, not a property: a handler is attached whether or not the
 * screen supplied one, so on any container every container in a tree would pay records
 * for saying nothing about files.
 */
class FileDropTargetTest {

    private val fileHandlers = listOf(
        PropertyKind.OnFilesEntered,
        PropertyKind.OnFilesLeft,
        PropertyKind.OnFilesDropped,
    )

    @Test
    fun fr27_a_drop_target_carries_the_file_handlers() {
        for (property in fileHandlers) {
            assertTrue(NodeTable.supportsProperty(WidgetKind.FileDropTarget, property))
        }
    }

    @Test
    fun fr27_a_plain_container_is_not_a_drop_target() {
        val containers =
            listOf(WidgetKind.Box, WidgetKind.Column, WidgetKind.Card, WidgetKind.Surface)
        for (widget in containers) {
            for (property in fileHandlers) {
                assertFalse(NodeTable.supportsProperty(widget, property))
            }
        }
    }

    @Test
    fun fr27_a_drop_target_places_its_children_like_a_box() {
        assertTrue(NodeTable.supportsProperty(WidgetKind.FileDropTarget, PropertyKind.Alignment))
    }
}

/**
 * What the development shell's drop target tells the Host, whatever order the toolkit's
 * calls come in: every entry ends in exactly one leave or one drop.
 */
class FileDropPresenceTest {

    private val heard = mutableListOf<HostEvent>()
    private val dispatcher = EventDispatcher { event -> heard += event; true }

    private fun presence(nodeId: Int = 1, entered: Long = 7L, left: Long = 9L, dropped: Long = 8L) =
        FileDropPresence(nodeId, entered, left, dropped, dispatcher)

    @Test
    fun fr27_files_that_leave_without_a_drop_report_left() {
        val target = presence()
        target.entered()
        target.exited()
        // The end of the drag after the files already left says nothing more.
        target.ended()
        assertEquals(
            listOf<HostEvent>(HostEvent.FilesEntered(1, 7L), HostEvent.FilesLeft(1, 9L)),
            heard,
        )
    }

    @Test
    fun fr27_a_cancelled_drag_over_the_target_reports_left() {
        val target = presence()
        target.entered()
        target.ended()
        assertEquals(
            listOf<HostEvent>(HostEvent.FilesEntered(1, 7L), HostEvent.FilesLeft(1, 9L)),
            heard,
        )
    }

    @Test
    fun fr27_a_drop_sends_no_left() {
        val target = presence()
        target.entered()
        assertTrue(target.dropped(listOf("/a.txt", "/b.txt")))
        target.exited()
        target.ended()
        assertEquals(
            listOf<HostEvent>(
                HostEvent.FilesEntered(1, 7L),
                HostEvent.FilesDropped(1, 8L, "/a.txt\u0000/b.txt"),
            ),
            heard,
        )
    }

    @Test
    fun fr27_a_drop_that_was_not_files_is_a_leave() {
        val target = presence()
        target.entered()
        assertFalse(target.dropped(null))
        target.ended()
        assertEquals(
            listOf<HostEvent>(HostEvent.FilesEntered(1, 7L), HostEvent.FilesLeft(1, 9L)),
            heard,
        )
    }

    @Test
    fun fr27_moving_between_targets_leaves_the_first() {
        val first = presence(nodeId = 1)
        val second = presence(nodeId = 2, entered = 17L, left = 19L, dropped = 18L)
        first.entered()
        first.exited()
        second.entered()
        assertEquals(
            listOf<HostEvent>(
                HostEvent.FilesEntered(1, 7L),
                HostEvent.FilesLeft(1, 9L),
                HostEvent.FilesEntered(2, 17L),
            ),
            heard,
        )
    }
}
