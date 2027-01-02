package dev.darkpyonix.composerust.ui.platform

import dev.darkpyonix.composerust.foundation.NativeHole
import dev.darkpyonix.composerust.foundation.NativeRect
import dev.darkpyonix.composerust.foundation.NativeViewWindowEvents
import dev.darkpyonix.composerust.protocol.NativeViewWire
import org.thisisthepy.compose.window.NativeViews
import org.thisisthepy.compose.window.PixelRect
import org.thisisthepy.compose.window.PixelRoundRect
import org.thisisthepy.compose.window.WindowEvent
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The fork's slots as a list of the calls made on them. */
private class RecordingViews(override var parentHandle: Long = 0x30A12L) : NativeViews {
    val calls = mutableListOf<String>()
    val attached = mutableMapOf<Int, Long>()

    override fun attach(id: Int, handle: Long): Boolean {
        if (handle == 0L || attached.containsValue(handle) || id in attached) return false
        attached[id] = handle
        calls += "attach $id $handle"
        return true
    }

    override fun setFrame(id: Int, x: Int, y: Int, width: Int, height: Int) {
        calls += "frame $id $x $y $width $height"
    }

    override fun setVisibleRegion(id: Int, clip: PixelRect?, holes: List<PixelRoundRect>) {
        calls += "region $id $clip $holes"
    }

    override fun setFrameAndVisibleRegion(
        id: Int,
        x: Int,
        y: Int,
        width: Int,
        height: Int,
        clip: PixelRect?,
        holes: List<PixelRoundRect>,
    ) {
        calls += "frame+region $id $x $y $width $height $clip $holes"
    }

    override fun setVisible(id: Int, visible: Boolean) {
        calls += "visible $id $visible"
    }

    override fun focus(id: Int) {
        calls += "focus $id"
    }

    override fun focusScene() {
        calls += "focusScene"
    }

    override fun detach(id: Int) {
        attached.remove(id)
        calls += "detach $id"
    }
}

private class RecordingEvents : NativeViewWindowEvents {
    val focus = mutableListOf<Pair<Int, Boolean>>()
    val scales = mutableListOf<Float>()

    override fun focusChanged(id: Int, focused: Boolean) {
        focus += id to focused
    }

    override fun scaleChanged(scale: Float) {
        scales += scale
    }
}

private fun focusEvent(kind: Int, id: Int) = WindowEvent(
    kind = kind, x = 0f, y = 0f, buttons = 0, keyCode = id, modifiers = 0, codePoint = 0, text = "",
)

/** The Windows slot adapter, against a recording stand-in for the fork's `WindowsNativeViews`. */
class WindowsNativeViewWindowTest {
    @Test
    fun fr81_parent_handle_is_reported_once_per_window() {
        val views = RecordingViews()
        var scale = 1.5f
        val window = WindowsNativeViewWindow({ views }, { scale })
        assertEquals(0x30A12L, window.parentHandle)
        assertEquals(NativeViewWire.PARENT_WIN32, window.parentKind)
        assertEquals(1.5f, window.scale)
        // A window that has not measured itself yet still reports a usable scale.
        scale = 0f
        assertEquals(1f, window.scale)
    }

    @Test
    fun fr81_view_follows_layout_and_scroll_in_the_same_frame() {
        val views = RecordingViews()
        val window = WindowsNativeViewWindow({ views }, { 1f })
        assertTrue(window.attach(7, 0x40B34L))
        window.setFrameAndVisibleRegion(
            7,
            NativeRect(10, 120, 300, 200),
            NativeRect(0, 100, 640, 380),
            listOf(NativeHole(NativeRect(50, 150, 80, 40), 12)),
        )
        assertEquals(
            "frame+region 7 10 120 300 200 ${PixelRect(0, 100, 640, 380)} " +
                "${listOf(PixelRoundRect(50, 150, 80, 40, 12))}",
            views.calls.last(),
        )
        window.setFrame(7, 10, 20, 300, 200)
        assertEquals("frame 7 10 20 300 200", views.calls.last())
        window.setVisibleRegion(7, null, emptyList())
        assertEquals("region 7 null []", views.calls.last())
    }

    @Test
    fun fr81_detach_removes_without_destroying() {
        val views = RecordingViews()
        val window = WindowsNativeViewWindow({ views }, { 1f })
        assertTrue(window.attach(1, 0x40B34L))
        // The same HWND cannot sit in two slots.
        assertFalse(window.attach(2, 0x40B34L))
        window.setVisible(1, false)
        window.detach(1)
        assertEquals(listOf("attach 1 ${0x40B34L}", "visible 1 false", "detach 1"), views.calls)
        // Detached, the handle is free to be attached again: nothing destroyed it.
        assertTrue(window.attach(2, 0x40B34L))
    }

    @Test
    fun fr81_focus_moves_between_the_view_and_the_scene() {
        val views = RecordingViews()
        val window = WindowsNativeViewWindow({ views }, { 1f })
        val events = RecordingEvents()
        window.events = events
        window.focus(3)
        window.receive(focusEvent(WindowEvent.NATIVE_VIEW_FOCUS_IN, 3))
        window.focusScene()
        window.receive(focusEvent(WindowEvent.NATIVE_VIEW_FOCUS_OUT, 3))
        // Other events are the scene's and say nothing about the slots.
        window.receive(focusEvent(WindowEvent.POINTER_MOVE, 3))
        assertEquals(listOf("focus 3", "focusScene"), views.calls)
        assertEquals(listOf(3 to true, 3 to false), events.focus)
    }

    @Test
    fun fr81_scale_change_is_reported_to_the_renderer() {
        val window = WindowsNativeViewWindow({ RecordingViews() }, { 1.25f })
        val events = RecordingEvents()
        window.events = events
        // The first frame's scale is the one the parent handle was reported with.
        window.scaleSeen(1.25f)
        window.scaleSeen(1.25f)
        // The window moved to a 200% monitor, and back.
        window.scaleSeen(2f)
        window.scaleSeen(2f)
        window.scaleSeen(1.25f)
        // A frame that could not measure its window says nothing.
        window.scaleSeen(0f)
        assertEquals(listOf(2f, 1.25f), events.scales)
    }

    @Test
    fun fr81_pointer_and_other_events_are_left_to_the_scene() {
        val views = RecordingViews()
        val window = WindowsNativeViewWindow({ views }, { 1f })
        val events = RecordingEvents()
        window.events = events
        window.receive(focusEvent(WindowEvent.POINTER_EXIT, 0))
        window.receive(focusEvent(WindowEvent.POINTER_ENTER, 0))
        assertTrue(events.focus.isEmpty())
        assertTrue(views.calls.isEmpty())
    }
}
