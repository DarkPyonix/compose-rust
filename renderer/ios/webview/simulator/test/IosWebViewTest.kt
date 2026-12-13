package dev.darkpyonix.composerust.ui.platform

import dev.darkpyonix.composerust.foundation.WebViewNode
import dev.darkpyonix.composerust.foundation.WebViewNodeEvents
import dev.darkpyonix.composerust.foundation.WebViewSettings
import dev.darkpyonix.composerust.foundation.WebViewSharedCases
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.cinterop.interpretObjCPointerOrNull
import kotlinx.cinterop.toCPointer
import kotlinx.cinterop.CPointed
import kotlinx.coroutines.runBlocking
import platform.CoreGraphics.CGRectMake
import platform.Foundation.NSDate
import platform.Foundation.NSRunLoop
import platform.Foundation.compare
import platform.Foundation.dateWithTimeIntervalSinceNow
import platform.Foundation.runUntilDate
import platform.UIKit.UIWindow
import platform.WebKit.WKWebView
import platform.objc.sel_registerName
import platform.darwin.NSObject

// The iOS webview on the simulator, through `WebView` nodes made the way the renderer makes
// them: IosWebViewHosts over a UIWindow's native view slot. The main run loop turns while a
// case waits, which is where WebKit's callbacks arrive.
class IosWebViewTest {
    private val window = UIWindow(frame = CGRectMake(0.0, 0.0, 400.0, 800.0))
    private val slot = IosNativeViewWindow(window)
    private var nextSlot = 1
    private val attached = HashMap<Int, Long>()

    init {
        window.makeKeyAndVisible()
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
                    slot.setFrame(id, 0, 0, 400, 800)
                    slot.setVisible(id, true)
                    attached[id] = handle
                }
            },
            events = events,
        )
    }

    private fun spin(timeoutMillis: Long, condition: () -> Boolean): Boolean {
        val end = NSDate.dateWithTimeIntervalSinceNow(timeoutMillis / 1000.0)
        while (NSDate().compare(end) < 0) {
            if (condition()) return true
            NSRunLoop.currentRunLoop.runUntilDate(NSDate.dateWithTimeIntervalSinceNow(0.05))
        }
        return condition()
    }

    @Test
    fun fr92_ios_web_view_runs_the_shared_cases() {
        val lines = ArrayList<String>()
        val cases = WebViewSharedCases(::node, { timeout, condition -> spin(timeout, condition) }, pageOrigin = "app://main", log = { lines += it })
        runBlocking { cases.runAll() }
        assertEquals(emptyList(), cases.failures, lines.joinToString("\n"))
    }

    @Test
    fun fr92_ios_process_gone_draws_the_fallback() {
        val events = WebViewSharedCases.Recorder()
        val node = node(events)
        node.update(WebViewSettings(url = "data:text/html,<p>alive"))
        assertTrue(spin(WebViewSharedCases.TIMEOUT) { node.showing }, "the page shows before its process ends")
        val handle = assertNotNull(attached.values.firstOrNull(), "the view was attached")
        val view = interpretObjCPointerOrNull<NSObject>(handle.toCPointer<CPointed>()!!.rawValue) as WKWebView
        // WebKit has no public call that ends a view's content process; this private one is
        // what its own tests use, and it reaches webViewWebContentProcessDidTerminate.
        view.performSelector(sel_registerName("_killWebContentProcess"))
        assertTrue(spin(WebViewSharedCases.TIMEOUT) { events.gone != null }, "the ended content process becomes WebProcessGone")
        assertFalse(node.showing, "the node stops showing and draws its fallback")
        node.dispose()
    }

    @Test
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
