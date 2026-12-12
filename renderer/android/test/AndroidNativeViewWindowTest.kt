package dev.darkpyonix.composerust.ui.platform

import android.widget.EditText
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.compose.ui.platform.ComposeView
import dev.darkpyonix.composerust.foundation.NativeViewWindowEvents
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The Android platform view slot's focus reports as its window loses and gets back the
 * system's focus. The slot in a real composition is a device case, in the probe app
 * (`scrollprobe/src/NativeViewProbeActivity.kt`): a `ComposeView` needs its libraries'
 * resources, and a unit test has none.
 */
@RunWith(RobolectricTestRunner::class)
class AndroidNativeViewWindowTest {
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
