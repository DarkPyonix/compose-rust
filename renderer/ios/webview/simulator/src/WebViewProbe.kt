package dev.darkpyonix.composerust.ui.platform

import dev.darkpyonix.composerust.foundation.WebViewNode
import dev.darkpyonix.composerust.foundation.WebViewNodeEvents
import dev.darkpyonix.composerust.foundation.WebViewSettings
import dev.darkpyonix.composerust.foundation.WebViewSharedCases
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.cinterop.CPointed
import kotlinx.cinterop.interpretObjCPointerOrNull
import kotlinx.cinterop.toCPointer
import kotlinx.coroutines.runBlocking
import platform.Foundation.NSDate
import platform.Foundation.NSRunLoop
import platform.Foundation.compare
import platform.Foundation.dateWithTimeIntervalSinceNow
import platform.Foundation.performSelectorOnMainThread
import platform.Foundation.runUntilDate
import platform.UIKit.UIApplication
import platform.UIKit.UIView
import platform.UIKit.UIViewController
import platform.UIKit.UIWindow
import platform.UIKit.UIWindowScene
import platform.objc.sel_registerName

/**
 * Runs every case of [IosWebViewCases] and prints "webview probe: ..." lines; the last is
 * "webview probe: ok" or "webview probe: N failed", which run-probe.sh reads. Returns the
 * exit status. The application calls it on the main thread once its window is on screen.
 */
fun runWebViewProbe(): Int {
    val cases: List<Pair<String, IosWebViewCases.() -> Unit>> = listOf(
        "fr92_ios_web_view_runs_the_shared_cases" to { fr92_ios_web_view_runs_the_shared_cases() },
        "fr92_ios_process_gone_draws_the_fallback" to { fr92_ios_process_gone_draws_the_fallback() },
        "fr92_ios_closing_a_window_releases_its_web_views" to { fr92_ios_closing_a_window_releases_its_web_views() },
    )
    var failed = 0
    for ((name, case) in cases) {
        probeLog("started $name")
        // Each case has a window of its own, which goes whatever the case did.
        val result = runCatching {
            val instance = IosWebViewCases()
            try {
                instance.case()
            } finally {
                instance.close()
            }
        }
        result.onSuccess { probeLog("passed $name") }.onFailure {
            failed++
            probeLog("FAILED $name: $it")
        }
    }
    probeLog(if (failed == 0) "ok" else "$failed failed")
    return if (failed == 0) 0 else 1
}

private fun probeLog(line: String) = println("webview probe: $line")

/**
 * The iOS webview on the simulator, through `WebView` nodes made the way the renderer makes
 * them: [IosWebViewHosts] over a window's native view slot. The main run loop turns while a
 * case waits, which is where WebKit's callbacks arrive.
 */
internal class IosWebViewCases {
    private val container = UIViewController()
    private val window: UIWindow
    private val slot: IosNativeViewWindow
    private var nextSlot = 1
    private val attached = HashMap<Int, Long>()

    init {
        val scene = UIApplication.sharedApplication.connectedScenes.firstOrNull { it is UIWindowScene } as? UIWindowScene
        window = UIWindow(windowScene = assertNotNull(scene, "the application has a window scene"))
        window.rootViewController = container
        window.makeKeyAndVisible()
        slot = IosNativeViewWindow(window)
    }

    fun close() {
        IosWebViewHosts.releaseWindow(slot.parentHandle)
        slot.close()
        window.hidden = true
        window.windowScene = null
    }

    private fun node(events: WebViewNodeEvents): WebViewNode {
        val id = nextSlot++
        return IosWebViewHosts.node(
            slot.parentHandle,
            attach = { handle ->
                if (handle == 0L) {
                    slot.detach(id)
                    attached.remove(id)
                } else {
                    assertTrue(slot.attach(id, handle), "the ready WKWebView attaches to the native view slot")
                    slot.setVisible(id, true)
                    // No composition runs here to place the slot's view, so it goes into the
                    // window by hand; the slot takes it out again on detach.
                    val view = viewOf(handle)
                    view.setFrame(container.view.bounds)
                    container.view.addSubview(view)
                    attached[id] = handle
                }
            },
            events = events,
        )
    }

    private fun viewOf(handle: Long): UIView =
        assertNotNull(interpretObjCPointerOrNull<UIView>(handle.toCPointer<CPointed>()!!.rawValue), "the handle is a UIView")

    private fun spin(timeoutMillis: Long, condition: () -> Boolean): Boolean {
        val end = NSDate.dateWithTimeIntervalSinceNow(timeoutMillis / 1000.0)
        while (NSDate().compare(end) < 0) {
            if (condition()) return true
            NSRunLoop.currentRunLoop.runUntilDate(NSDate.dateWithTimeIntervalSinceNow(0.05))
        }
        return condition()
    }

    fun fr92_ios_web_view_runs_the_shared_cases() {
        val cases = WebViewSharedCases(::node, { timeout, condition -> spin(timeout, condition) }, pageOrigin = "app://main", log = ::sharedLog)
        runBlocking { cases.runAll() }
        assertEquals(emptyList(), cases.failures)
    }

    // The shared cases end with a verdict of their own, which must not read as the probe's.
    private fun sharedLog(line: String) = probeLog("shared cases: $line")

    fun fr92_ios_process_gone_draws_the_fallback() {
        val events = WebViewSharedCases.Recorder()
        val node = node(events)
        node.update(WebViewSettings(url = "data:text/html,<p>alive"))
        // A node shows as soon as its view is ready, which is before the page has a process.
        assertTrue(spin(WebViewSharedCases.TIMEOUT) { events.loads.isNotEmpty() }, "the page loads before its process ends")
        assertTrue(node.showing, "the page shows before its process ends")
        val view = viewOf(assertNotNull(attached.values.firstOrNull(), "the view was attached"))
        // WebKit has no public call that ends a view's content process; this private one
        // reaches webViewWebContentProcessDidTerminate. It returns nothing, so it cannot go
        // through performSelector: that is declared to return an object, and Kotlin would
        // retain whatever the call left in the return register, which ends in a segmentation
        // fault. On the main thread this runs the method before it returns.
        val kill = sel_registerName("_killWebContentProcess")
        assertTrue(view.respondsToSelector(kill), "this WebKit can end a view's content process")
        view.performSelectorOnMainThread(kill, withObject = null, waitUntilDone = true)
        assertTrue(spin(WebViewSharedCases.TIMEOUT) { events.gone != null }, "the ended content process becomes WebProcessGone")
        assertFalse(node.showing, "the node stops showing and draws its fallback")
        node.dispose()
    }

    fun fr92_ios_closing_a_window_releases_its_web_views() {
        val events = WebViewSharedCases.Recorder()
        val node = node(events)
        node.update(WebViewSettings(url = "data:text/html,<p>alive"))
        assertTrue(spin(WebViewSharedCases.TIMEOUT) { node.showing }, "the page shows")
        assertTrue(attached.isNotEmpty(), "the view is in the window's slot")

        // What sceneDidDisconnect does for the window's handle.
        IosWebViewHosts.releaseWindow(slot.parentHandle)
        assertTrue(attached.isEmpty(), "the released window's view left its slot")
        assertFalse(node.showing, "the released node no longer shows")

        // A node of a window with the same handle afterwards makes its view again.
        val again = node(WebViewSharedCases.Recorder())
        again.update(WebViewSettings(url = "data:text/html,<p>again"))
        assertTrue(spin(WebViewSharedCases.TIMEOUT) { again.showing }, "a later node in the same window shows")
        again.dispose()
        node.dispose()
    }
}
