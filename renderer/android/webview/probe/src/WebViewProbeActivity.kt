package dev.darkpyonix.composerust.ui.platform

import android.app.Activity
import android.os.Bundle
import android.util.Log
import android.view.ViewGroup
import android.widget.FrameLayout
import dev.darkpyonix.composerust.foundation.WebNavigationVerdict
import dev.darkpyonix.composerust.foundation.WebViewNode
import dev.darkpyonix.composerust.foundation.WebViewNodeEvents
import dev.darkpyonix.composerust.foundation.WebViewSettings
import dev.darkpyonix.composerust.foundation.WebViewSharedCases
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Runs the Android webview cases on the device, through `WebView` nodes made the way the
 * renderer makes them: [AndroidWebViewHosts] over this Activity's native view slot.
 *
 * The intent extra `mode` picks what runs:
 * - `shared` (the default): the shared cases, which include the application scheme served
 *   from `https://main.app.localhost` and reported as `app://main/...`;
 * - `process-gone`: the page's render process is killed, and the node reports WebProcessGone,
 *   stops showing, and its dead view leaves the view tree;
 * - `unavailable`: run with the system WebView disabled; the node reports WebViewUnavailable
 *   once, with a reason, and nothing crashes.
 *
 * Every line goes to logcat as "webview probe: ..." under DxcWebViewProbe; the last is
 * "webview probe: ok" or "webview probe: N failed".
 */
class WebViewProbeActivity : Activity() {
    private lateinit var slot: AndroidNativeViewWindow
    private val scope = MainScope()
    private val failures = ArrayList<String>()

    private fun log(line: String) = Log.i(TAG, "webview probe: $line")

    private fun check(ok: Boolean, what: String) {
        if (ok) log("pass: $what") else {
            failures += what
            log("FAIL: $what")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = FrameLayout(this)
        setContentView(root, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        slot = AndroidNativeViewWindow(root)
        val mode = intent.getStringExtra("mode") ?: "shared"
        scope.launch {
            try {
                when (mode) {
                    "shared" -> shared()
                    "process-gone" -> processGone()
                    "unavailable" -> unavailable()
                    else -> check(false, "a known mode ($mode)")
                }
            } catch (error: Throwable) {
                check(false, "the $mode cases ran to the end ($error)")
            }
            log(if (failures.isEmpty()) "ok" else "${failures.size} failed")
        }
    }

    private var nextSlot = 1

    /** A node in this Activity's slot, as the renderer's `WebView` node makes it. */
    private fun node(events: WebViewNodeEvents): WebViewNode {
        val id = nextSlot++
        return AndroidWebViewHosts.node(
            slot.parentHandle,
            attach = { handle ->
                if (handle == 0L) slot.detach(id) else {
                    check(slot.attach(id, handle), "the ready view attaches to the native view slot")
                    slot.setFrame(id, 0, 0, 800, 1200)
                    slot.setVisible(id, true)
                }
            },
            events = events,
        )
    }

    private suspend fun waitUntil(timeoutMillis: Long, condition: () -> Boolean): Boolean {
        val end = System.currentTimeMillis() + timeoutMillis
        while (System.currentTimeMillis() < end) {
            if (condition()) return true
            delay(50)
        }
        return condition()
    }

    private suspend fun shared() {
        val cases = WebViewSharedCases(::node, ::waitUntil, pageOrigin = "https://main.app.localhost", log = ::log)
        cases.runAll()
        failures += cases.failures
    }

    private suspend fun processGone() {
        val events = WebViewSharedCases.Recorder()
        val node = node(events)
        node.update(WebViewSettings(url = "data:text/html,<p>alive"))
        check(waitUntil(WebViewSharedCases.TIMEOUT) { node.showing }, "the page shows before its process ends")
        val webView = slotViews().firstOrNull()
        node.update(WebViewSettings(url = "chrome://crash"))
        check(waitUntil(WebViewSharedCases.TIMEOUT) { events.gone != null }, "onRenderProcessGone becomes WebProcessGone (${events.gone})")
        check(!node.showing, "the node stops showing and draws its fallback")
        check(webView == null || webView.parent == null, "the dead WebView left the view tree")
        node.dispose()
    }

    /** The WebViews this Activity's slot holds now. */
    private fun slotViews(): List<android.webkit.WebView> {
        val found = ArrayList<android.webkit.WebView>()
        fun walk(view: android.view.View) {
            if (view is android.webkit.WebView) found += view
            if (view is ViewGroup) for (i in 0 until view.childCount) walk(view.getChildAt(i))
        }
        walk(window.decorView)
        return found
    }

    private suspend fun unavailable() {
        val events = WebViewSharedCases.Recorder()
        events.verdict = { WebNavigationVerdict.NoHandler }
        val node = node(events)
        node.update(WebViewSettings(url = "data:text/html,<p>x"))
        node.update(WebViewSettings(url = "data:text/html,<p>y"))
        check(waitUntil(WebViewSharedCases.TIMEOUT) { events.unavailable != null }, "a disabled system WebView becomes WebViewUnavailable")
        check(events.unavailableCount == 1, "WebViewUnavailable comes once per node (${events.unavailableCount})")
        check(!events.unavailable.isNullOrEmpty(), "WebViewUnavailable says why (${events.unavailable})")
        check(!node.showing, "the node draws its fallback")
        node.dispose()
    }

    override fun onDestroy() {
        slot.close()
        super.onDestroy()
    }

    private companion object {
        const val TAG = "DxcWebViewProbe"
    }
}
