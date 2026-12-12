package dev.darkpyonix.composerust.ui.platform

import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.unit.dp
import dev.darkpyonix.composerust.foundation.NativeViewWindowEvents
import dev.darkpyonix.composerust.protocol.NativeViewWire
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import java.time.Duration
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The Android platform view slot against a real view tree and a real composition: the Host's
 * view goes into the scene through Compose's `AndroidView`, in the place of its node, and
 * never into a container of the renderer's own laid over the scene.
 */
@RunWith(RobolectricTestRunner::class)
class AndroidNativeViewWindowTest {
    private fun idle() {
        repeat(5) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(20)) }
    }

    private fun isInside(view: View, ancestor: View): Boolean {
        var at: Any? = view.parent
        while (at is View) {
            if (at === ancestor) return true
            at = at.parent
        }
        return false
    }

    @Test
    fun fr81_android_view_is_composed_with_android_view_not_an_overlay() {
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        val root = FrameLayout(activity)
        val window = AndroidNativeViewWindow(root)
        assertTrue(window.composesViews)
        assertEquals(NativeViewWire.PARENT_ANDROID, window.parentKind)
        assertNotEquals(0L, window.parentHandle)

        val focusLog = mutableListOf<Pair<Int, Boolean>>()
        window.events = object : NativeViewWindowEvents {
            override fun focusChanged(id: Int, focused: Boolean) {
                focusLog += id to focused
            }

            override fun scaleChanged(scale: Float) {}
        }

        val hostView = EditText(activity)
        val handle = AndroidNativeViews.register(hostView)
        assertFalse(window.attach(1, 0L), "0 is no view")
        assertTrue(window.attach(1, handle))
        assertFalse(window.attach(2, handle), "a view already in the window is refused for another node")
        assertNull(hostView.parent, "attaching alone puts nothing over the scene")

        val compose = ComposeView(activity)
        compose.setContent { window.ViewContent(1, Modifier.size(100.dp, 40.dp)) }
        root.addView(compose, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        activity.setContentView(root)
        window.setVisible(1, true)
        idle()

        assertTrue(hostView.isAttachedToWindow, "the view is in the window")
        assertTrue(isInside(hostView, compose), "the view sits inside the composition, in its node's place")
        assertNotSame(root, hostView.parent)
        assertEquals(1, root.childCount, "no container of the renderer's own sits beside the scene")
        assertEquals(compose, root.getChildAt(0))

        // A press inside the view gives it focus, and the scene hears so.
        hostView.requestFocus()
        idle()
        assertEquals(listOf(1 to true), focusLog)
        window.focusScene()
        assertEquals(listOf(1 to true, 1 to false), focusLog)
        window.focus(1)
        assertEquals(listOf(1 to true, 1 to false, 1 to true), focusLog)

        // Hidden keeps the view and its state; a hidden view gives focus back.
        hostView.setText("kept")
        window.setVisible(1, false)
        idle()
        assertEquals(View.INVISIBLE, hostView.visibility)
        assertTrue(hostView.isAttachedToWindow)
        assertEquals(1 to false, focusLog.last())
        window.setVisible(1, true)
        idle()
        assertEquals(View.VISIBLE, hostView.visibility)
        assertEquals("kept", hostView.text.toString())

        // Taking it out leaves the window and does not destroy it: the Host still has it.
        window.detach(1)
        idle()
        assertNull(hostView.parent)
        assertFalse(hostView.isAttachedToWindow)
        assertEquals("kept", hostView.text.toString())

        // The same view can be attached again.
        assertTrue(window.attach(3, handle))
        window.close()
        assertEquals(0L, window.parentHandle)
    }

    @Test
    fun fr81_android_window_deactivation_sends_focus_zero_then_one() {
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        val root = FrameLayout(activity)
        val window = AndroidNativeViewWindow(root)
        val focusLog = mutableListOf<Pair<Int, Boolean>>()
        window.events = object : NativeViewWindowEvents {
            override fun focusChanged(id: Int, focused: Boolean) {
                focusLog += id to focused
            }

            override fun scaleChanged(scale: Float) {}
        }
        val hostView = EditText(activity)
        assertTrue(window.attach(1, AndroidNativeViews.register(hostView)))
        window.setVisible(1, true)

        // Nothing focused: deactivation says nothing.
        window.windowFocusChanged(false)
        window.windowFocusChanged(true)
        assertEquals(emptyList(), focusLog)

        window.focus(1)
        window.windowFocusChanged(false)
        window.windowFocusChanged(true)
        assertEquals(listOf(1 to true, 1 to false, 1 to true), focusLog)
        window.close()
    }
}
