package dev.darkpyonix.composerust.ui.platform

import dev.darkpyonix.composerust.foundation.NativeHole
import dev.darkpyonix.composerust.foundation.NativeRect
import dev.darkpyonix.composerust.foundation.NativeViewWindowEvents
import dev.darkpyonix.composerust.protocol.NativeViewWire
import kotlinx.cinterop.objcPtr
import kotlinx.cinterop.toLong
import platform.CoreGraphics.CGRectMake
import platform.UIKit.UITapGestureRecognizer
import platform.UIKit.UIView
import platform.UIKit.UIWindow
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The iOS platform view slot. The view goes into the scene through Compose's `UIKitView`,
 * which this slot hands the composition; the slot itself never adds a container of its own
 * to the window, places the view or cuts holes in it.
 */
class IosNativeViewWindowTest {
    @Test
    fun fr81_ios_view_is_composed_with_uikit_view_not_an_overlay() {
        val window = UIWindow(frame = CGRectMake(0.0, 0.0, 400.0, 800.0))
        val slotWindow = IosNativeViewWindow(window)
        assertTrue(slotWindow.composesViews)
        assertEquals(NativeViewWire.PARENT_UIKIT, slotWindow.parentKind)
        assertNotEquals(0L, slotWindow.parentHandle)

        val focusLog = mutableListOf<Pair<Int, Boolean>>()
        slotWindow.events = object : NativeViewWindowEvents {
            override fun focusChanged(id: Int, focused: Boolean) {
                focusLog += id to focused
            }

            override fun scaleChanged(scale: Float) {}
        }

        val subviewsBefore = window.subviews.size
        assertFalse(slotWindow.attach(1, 0L))

        val child = UIView(frame = CGRectMake(0.0, 0.0, 100.0, 50.0))
        val handle = child.objcPtr().toLong()
        assertTrue(slotWindow.attach(1, handle))
        assertFalse(slotWindow.attach(2, handle), "a view already in the window is refused for another node")
        assertNull(child.superview, "attaching puts nothing over the scene; UIKitView places the view")
        assertEquals(subviewsBefore, window.subviews.size)

        // Frames and regions are Compose's to apply: the view is not moved or masked here.
        slotWindow.setFrameAndVisibleRegion(
            id = 1,
            frame = NativeRect(10, 20, 200, 100),
            clip = NativeRect(10, 20, 200, 100),
            holes = listOf(NativeHole(NativeRect(30, 40, 50, 30), cornerRadius = 8)),
        )
        assertNull(child.superview)
        assertNull(child.layer.mask)

        slotWindow.setVisible(1, true)
        assertFalse(child.hidden)
        slotWindow.setVisible(1, false)
        assertTrue(child.hidden, "hidden, still attached")
        slotWindow.setVisible(1, true)

        slotWindow.focus(1)
        assertEquals(listOf(1 to true), focusLog)
        slotWindow.focusScene()
        assertEquals(listOf(1 to true, 1 to false), focusLog)

        slotWindow.focus(1)
        slotWindow.detach(1)
        assertEquals(listOf(1 to true, 1 to false, 1 to true, 1 to false), focusLog, "taking a focused view out gives focus back")
        assertNull(child.superview)

        assertTrue(slotWindow.attach(3, handle), "the Host still has the view and can attach it again")
        slotWindow.close()
    }

    private fun logging(slotWindow: IosNativeViewWindow): MutableList<Pair<Int, Boolean>> {
        val log = mutableListOf<Pair<Int, Boolean>>()
        slotWindow.events = object : NativeViewWindowEvents {
            override fun focusChanged(id: Int, focused: Boolean) {
                log += id to focused
            }

            override fun scaleChanged(scale: Float) {}
        }
        return log
    }

    @Test
    fun fr81_ios_tap_inside_any_view_focuses_it() {
        val window = UIWindow(frame = CGRectMake(0.0, 0.0, 400.0, 800.0))
        val slotWindow = IosNativeViewWindow(window)
        val log = logging(slotWindow)
        // A plain view, not a text field: any view the Host hands over.
        val child = UIView(frame = CGRectMake(0.0, 0.0, 100.0, 50.0))
        val inner = UIView(frame = CGRectMake(0.0, 0.0, 10.0, 10.0))
        child.addSubview(inner)
        assertTrue(slotWindow.attach(1, child.objcPtr().toLong()))
        slotWindow.setVisible(1, true)

        val tap = child.gestureRecognizers.orEmpty().filterIsInstance<UITapGestureRecognizer>().single()
        assertFalse(tap.cancelsTouchesInView, "the view still gets its own touches")
        slotWindow.pressed(inner)
        assertEquals(listOf(1 to true), log)
        slotWindow.pressed(inner)
        assertEquals(listOf(1 to true), log, "a second tap is not a second report")

        slotWindow.detach(1)
        assertTrue(child.gestureRecognizers.orEmpty().none { it is UITapGestureRecognizer }, "the recognizer leaves with the slot")
        slotWindow.close()
    }

    @Test
    fun fr81_ios_window_deactivation_sends_focus_zero_then_one() {
        val window = UIWindow(frame = CGRectMake(0.0, 0.0, 400.0, 800.0))
        val slotWindow = IosNativeViewWindow(window)
        val log = logging(slotWindow)
        val child = UIView(frame = CGRectMake(0.0, 0.0, 100.0, 50.0))
        assertTrue(slotWindow.attach(1, child.objcPtr().toLong()))
        slotWindow.setVisible(1, true)

        slotWindow.windowFocusChanged(false)
        slotWindow.windowFocusChanged(true)
        assertEquals(emptyList(), log, "nothing focused, nothing said")

        slotWindow.focus(1)
        slotWindow.windowFocusChanged(false)
        slotWindow.windowFocusChanged(true)
        assertEquals(listOf(1 to true, 1 to false, 1 to true), log)
        slotWindow.close()
    }
}
