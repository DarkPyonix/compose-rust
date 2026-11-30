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
private class RecordingViews(override var parentHandle: Long = 0x4200001L) : NativeViews {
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

/** The native image windows' slot adapter, against a recording stand-in for the fork's `NativeViews`. */
class PlatformNativeViewWindowTest {
    @Test
    fun fr81_parent_handle_is_reported_once_per_window() {
        val views = RecordingViews()
        var scale = 1.5f
        val window = PlatformNativeViewWindow({ views }, NativeViewWire.PARENT_X11, { scale })
        assertTrue(window.hasSlots)
        assertEquals(0x4200001L, window.parentHandle)
        assertEquals(NativeViewWire.PARENT_X11, window.parentKind)
        assertEquals(1.5f, window.scale)
        // A window that has not measured itself yet still reports a usable scale.
        scale = 0f
        assertEquals(1f, window.scale)
    }

    @Test
    fun fr81_native_view_errors_are_protocol_errors_where_the_window_has_no_slot() {
        val window = PlatformNativeViewWindow({ null }, NativeViewWire.PARENT_X11, { 1f })
        // A window layer without a slot: the process says so before its Host starts.
        assertFalse(window.hasSlots)
        assertEquals(0L, window.parentHandle)
        assertFalse(window.attach(1, 77L))
        window.setVisible(1, true)
        window.detach(1)
    }

    @Test
    fun fr81_view_follows_layout_and_scroll_in_the_same_frame() {
        val views = RecordingViews()
        val window = PlatformNativeViewWindow({ views }, NativeViewWire.PARENT_X11, { 1f })
        assertTrue(window.attach(7, 0x5000001L))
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
        val window = PlatformNativeViewWindow({ views }, NativeViewWire.PARENT_X11, { 1f })
        assertTrue(window.attach(1, 0x5000001L))
        // The same X window cannot sit in two slots.
        assertFalse(window.attach(2, 0x5000001L))
        window.setVisible(1, false)
        window.detach(1)
        assertEquals(listOf("attach 1 ${0x5000001L}", "visible 1 false", "detach 1"), views.calls)
        // Detached, the handle is free to be attached again: nothing destroyed it.
        assertTrue(window.attach(2, 0x5000001L))
    }

    @Test
    fun fr81_focus_moves_between_the_view_and_the_scene() {
        val views = RecordingViews()
        val window = PlatformNativeViewWindow({ views }, NativeViewWire.PARENT_X11, { 1f })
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
        val window = PlatformNativeViewWindow({ RecordingViews() }, NativeViewWire.PARENT_X11, { 2f })
        val events = RecordingEvents()
        window.scaleChanged(2f)
        window.events = events
        window.scaleChanged(2f)
        window.scaleChanged(0f)
        assertEquals(listOf(2f, 1f), events.scales)
    }

    @Test
    fun fr81_graalvm_macos_window_reports_an_appkit_parent() {
        // The GraalVM macOS window goes through the same adapter as the X11 one, as an AppKit
        // parent: the content view's handle and the window's backing scale.
        val views = RecordingViews(parentHandle = 0x600000c0L)
        val window = PlatformNativeViewWindow({ views }, NativeViewWire.PARENT_APPKIT, { 2f })
        assertTrue(window.hasSlots)
        assertEquals(NativeViewWire.PARENT_APPKIT, window.parentKind)
        assertEquals(0x600000c0L, window.parentHandle)
        assertEquals(2f, window.scale)
        assertTrue(window.attach(4, 0x600000d0L))
        assertEquals("attach 4 ${0x600000d0L}", views.calls.last())
    }

    @Test
    fun fr81_graalvm_macos_window_without_a_slot_refuses_at_runtime() {
        // A window whose layer has no slot answers so at runtime, not by a rule for the path:
        // the same window lights up once its layer gives one.
        var views: NativeViews? = null
        val window = PlatformNativeViewWindow({ views }, NativeViewWire.PARENT_APPKIT, { 2f })
        assertFalse(window.hasSlots)
        assertFalse(window.attach(4, 0x600000d0L))
        views = RecordingViews(parentHandle = 0x600000c0L)
        assertTrue(window.hasSlots)
        assertTrue(window.attach(4, 0x600000d0L))
    }
}
