package dev.darkpyonix.composerust.android

import android.os.Bundle
import android.util.Log
import android.view.Choreographer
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
import dev.darkpyonix.composerust.ui.platform.AndroidNativeViewWindow
import dev.darkpyonix.composerust.ui.platform.AndroidNativeViews
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/**
 * The Android platform view slot against a real view tree and a real composition, on a device
 * or emulator: the Host's view goes into the scene through Compose's `AndroidView`, in the
 * place of its node, and never into a container of the renderer's own laid over the scene.
 *
 * It runs here and not as a unit test because it composes a `ComposeView`, which needs the
 * resources of the libraries it is built from, and a unit test has none of them.
 *
 * Every line goes to logcat as "nativeview probe: ..." under DxcNativeViewProbe; the last is
 * "nativeview probe: ok" or "nativeview probe: N failed". Nothing waits on wall time: each
 * step waits for frames.
 */
class NativeViewProbeActivity : ComponentActivity() {
    private val scope = MainScope()
    private val failures = ArrayList<String>()
    private var case = ""

    private fun log(line: String) = Log.i(TAG, "nativeview probe: $line")

    private fun check(ok: Boolean, what: String) {
        if (ok) {
            log("pass: $case: $what")
        } else {
            failures += "$case: $what"
            log("FAIL: $case: $what")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        scope.launch {
            case = "fr81_android_view_is_composed_with_android_view_not_an_overlay"
            log("start: $case")
            try {
                fr81_android_view_is_composed_with_android_view_not_an_overlay()
            } catch (error: CancellationException) {
                // The activity was destroyed, as a configuration change does, and the
                // one that replaces it runs every case again. This one says nothing, so
                // the run script reads that one's verdict, not cases that never ran.
                throw error
            } catch (error: Throwable) {
                check(false, "ran to the end ($error)")
            }
            log(if (failures.isEmpty()) "ok" else "${failures.size} failed")
        }
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private suspend fun awaitFrame(): Long = suspendCancellableCoroutine { continuation ->
        Choreographer.getInstance().postFrameCallback { continuation.resume(it) }
    }

    /** Frames enough for a composition, a layout and what a focus change posts. */
    private suspend fun settle() {
        repeat(6) { awaitFrame() }
    }

    private fun isInside(view: View, ancestor: View): Boolean {
        var at: Any? = view.parent
        while (at is View) {
            if (at === ancestor) return true
            at = at.parent
        }
        return false
    }

    private suspend fun fr81_android_view_is_composed_with_android_view_not_an_overlay() {
        val root = FrameLayout(this)
        val window = AndroidNativeViewWindow(root)
        check(window.composesViews, "the window composes its views")
        check(window.parentKind == NativeViewWire.PARENT_ANDROID, "the parent is an Android one")
        check(window.parentHandle != 0L, "the parent has a handle")

        val focusLog = mutableListOf<Pair<Int, Boolean>>()
        window.events = object : NativeViewWindowEvents {
            override fun focusChanged(id: Int, focused: Boolean) {
                focusLog += id to focused
            }

            override fun scaleChanged(scale: Float) {}
        }

        val hostView = EditText(this)
        val handle = AndroidNativeViews.register(hostView)
        check(!window.attach(1, 0L), "0 is no view")
        check(window.attach(1, handle), "the view is attached")
        check(!window.attach(2, handle), "a view already in the window is refused for another node")
        check(hostView.parent == null, "attaching alone puts nothing over the scene")

        val compose = ComposeView(this)
        compose.setContent { window.ViewContent(1, Modifier.size(100.dp, 40.dp)) }
        root.addView(compose, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        setContentView(root)
        window.setVisible(1, true)
        settle()

        check(hostView.isAttachedToWindow, "the view is in the window")
        check(isInside(hostView, compose), "the view sits inside the composition, in its node's place")
        check(hostView.parent !== root, "the view is not a child of the root")
        check(root.childCount == 1, "no container of the renderer's own sits beside the scene (${root.childCount} children)")
        check(root.getChildAt(0) === compose, "the scene is the root's one child")

        // Focus in the view, and the scene hears so.
        hostView.requestFocus()
        settle()
        check(focusLog == listOf(1 to true), "the view's focus is reported ($focusLog)")
        window.focusScene()
        check(focusLog == listOf(1 to true, 1 to false), "giving focus to the scene is reported ($focusLog)")
        window.focus(1)
        check(focusLog == listOf(1 to true, 1 to false, 1 to true), "giving it back is reported ($focusLog)")

        // Hidden keeps the view and its state; a hidden view gives focus back.
        hostView.setText("kept")
        window.setVisible(1, false)
        settle()
        check(hostView.visibility == View.INVISIBLE, "a hidden view is invisible")
        check(hostView.isAttachedToWindow, "a hidden view stays in the window")
        check(focusLog.last() == (1 to false), "a hidden view gives focus back ($focusLog)")
        window.setVisible(1, true)
        settle()
        check(hostView.visibility == View.VISIBLE, "shown again, it is visible")
        check(hostView.text.toString() == "kept", "and has kept its text")

        // Taking it out leaves the window and does not destroy it: the Host still has it.
        window.detach(1)
        settle()
        check(hostView.parent == null, "a detached view has no parent")
        check(!hostView.isAttachedToWindow, "a detached view is out of the window")
        check(hostView.text.toString() == "kept", "a detached view keeps its text")

        // The same view can be attached again.
        check(window.attach(3, handle), "the same view can be attached again")
        window.close()
        check(window.parentHandle == 0L, "a closed window has no parent handle")
    }

    companion object {
        const val TAG = "DxcNativeViewProbe"
    }
}
