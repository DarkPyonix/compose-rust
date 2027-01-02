package dev.darkpyonix.composerust.foundation

import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import org.thisisthepy.compose.window.WebFocusDirection
import org.thisisthepy.compose.window.WebView
import org.thisisthepy.compose.window.WebViewAvailability
import org.thisisthepy.compose.window.WebViewConfig
import org.thisisthepy.compose.window.WebViewHost
import org.thisisthepy.compose.window.WebViewListener
import org.thisisthepy.compose.window.WebViewState

/** A view that does nothing; these tests are about the hosts and the loop around it. */
private class QuietWebView(override val handle: Long) : WebView {
    override val state = WebViewState.Ready

    override fun loadUrl(url: String) {}
    override fun loadHtml(html: String, baseUrl: String?) {}
    override fun reload() {}
    override fun stop() {}
    override fun goBack() {}
    override fun goForward() {}
    override fun evaluateJavaScript(script: String, onResult: (Result<String>) -> Unit) {}
    override fun postMessage(json: String) {}
    override fun setZoom(factor: Double) {}
    override fun focus(direction: WebFocusDirection) {}
    override fun destroy() {}
}

/** A host standing in for one window's toolkit host: hands out views, remembers its listeners. */
private class StandInHost : WebViewHost {
    override val availability: WebViewAvailability = WebViewAvailability.Available
    val listeners = ArrayList<WebViewListener>()
    override fun create(config: WebViewConfig, listener: WebViewListener): WebView {
        listeners += listener
        return QuietWebView(0x2000L + listeners.size)
    }
}

/**
 * The hosts of a desktop where GTK runs in the window loop, the way the Linux backends are:
 * [timeout] is GLib's next timeout, [descriptors] what GTK waits on, and every question to GTK
 * is counted.
 */
private class GtkLoopHosts(private val failWith: String? = null) : ToolkitWebViewHosts() {
    var timeout = -1
    var descriptors = intArrayOf(11, 12)
    var pumps = 0
    var queries = 0
    val made = ArrayList<Long>()

    override fun makeHost(parentHandle: Long): WebViewHost {
        if (failWith != null) error(failWith)
        made += parentHandle
        return StandInHost()
    }

    override val profileRoot: String? = null

    override fun pump() {
        pumps++
    }

    override fun poll(): WebViewPoll {
        queries++
        return WebViewPoll(descriptors, timeout)
    }
}

private class Window(override val parentHandle: Long) : NativeViewWindow {
    override val parentKind = 1
    override val scale = 1f
    override fun attach(id: Int, handle: Long) = true
    override fun setFrame(id: Int, x: Int, y: Int, width: Int, height: Int) {}
    override fun setVisibleRegion(id: Int, clip: NativeRect?, holes: List<NativeHole>) {}
    override fun setVisible(id: Int, visible: Boolean) {}
    override fun focus(id: Int) {}
    override fun focusScene() {}
    override fun detach(id: Int) {}
    override var events: NativeViewWindowEvents? = null
}

private class Heard : WebViewNodeEvents {
    val unavailable = ArrayList<String>()
    override fun unavailable(reason: String) { unavailable += reason }
    override fun navigationStarting(url: String, userInitiated: Boolean) = WebNavigationVerdict.NoHandler
    override fun newWindowRequested(url: String, userInitiated: Boolean) {}
    override fun loadFinished(url: String, success: Boolean) {}
    override fun titleChanged(title: String) {}
    override fun message(json: String) {}
    override fun resourceRequested(requestId: Long, url: String, method: String, headers: Map<String, String>, body: ByteArray?) {}
    override fun resourceCancelled(requestId: Long) {}
    override fun scriptResult(requestId: Long, result: Result<String>) {}
    override fun focusLeaving(forward: Boolean) {}
    override fun processGone(reason: String) {}
}

/**
 * The desktop backends as the window loops see them: one toolkit host per window, GTK run in
 * the X11 loop only while a view lives, and a system without its webview library reported per
 * node rather than taking the window down.
 */
class DesktopWebViewBackendTest {
    private val frame = 16

    /** The descriptors the last [waitMillis] handed the window's wait. */
    private var waitedOn = IntArray(0)

    /** How long the window loop waits this turn, as the X11 loops ask it. */
    private fun waitMillis(frameMillis: Int): Int {
        var waited = -1L
        WebViewLoop.wait(frameMillis) { millis, descriptors ->
            waited = millis
            waitedOn = descriptors
        }
        return waited.toInt()
    }

    @AfterTest
    fun noViewsLeft() {
        WebViewPlatform.live = 0
        WebViewPlatform.hosts = null
    }

    @Test
    fun fr92_linux_loop_pumps_gtk_only_while_a_web_view_lives() {
        val hosts = GtkLoopHosts()
        WebViewPlatform.hosts = hosts

        // No view: the loop is what it was, and GTK is neither asked nor run.
        assertEquals(frame, waitMillis(frame))
        assertEquals(0, waitedOn.size, "no view: the window waits on its own descriptors alone")
        WebViewLoop.pump()
        assertEquals(0, hosts.pumps)
        assertEquals(0, hosts.queries, "no view: GTK's descriptors are not asked for")

        val node = webViewNode(Window(7L), {}, Heard())
        node.update(WebViewSettings(url = "https://example.com/"))

        // GTK's descriptors are waited on beside the window's own, so work arriving on one of
        // them ends the wait at once.
        assertEquals(frame, waitMillis(frame))
        assertEquals(listOf(11, 12), waitedOn.toList(), "the window does not wait on GTK's descriptors")

        // A page timer due in 4 ms: the window wakes for it with no input.
        hosts.timeout = 4
        assertEquals(4, waitMillis(frame))
        WebViewLoop.pump()
        assertEquals(1, hosts.pumps)

        // GLib with no timeout never lets the wait grow past a frame.
        hosts.timeout = -1
        assertEquals(frame, waitMillis(frame))

        // A timeout longer than a frame is capped by the frame.
        hosts.timeout = 250
        assertEquals(frame, waitMillis(frame))

        // GTK with something ready now (timeout 0): the window does not wait at all.
        hosts.timeout = 0
        assertEquals(0, waitMillis(frame))
        WebViewLoop.pump()
        assertEquals(2, hosts.pumps)

        node.dispose()
        val asked = hosts.queries
        assertEquals(frame, waitMillis(frame), "the last view gone: the loop waits as it did")
        assertEquals(0, waitedOn.size, "the last view gone: GTK's descriptors are not waited on")
        WebViewLoop.pump()
        assertEquals(2, hosts.pumps, "the last view gone: GTK is not run")
        assertEquals(asked, hosts.queries, "the last view gone: GTK's descriptors are not waited on")
    }

    @Test
    fun fr92_linux_loop_counts_every_view_of_every_window() {
        val hosts = GtkLoopHosts()
        WebViewPlatform.hosts = hosts
        hosts.timeout = 3

        val first = webViewNode(Window(7L), {}, Heard())
        val second = webViewNode(Window(7L), {}, Heard())
        val other = webViewNode(Window(9L), {}, Heard())
        for (node in listOf(first, second, other)) node.update(WebViewSettings(url = "https://example.com/"))
        assertEquals(listOf(7L, 9L), hosts.made, "one host per window, made at its first view")

        first.dispose()
        other.dispose()
        assertEquals(3, waitMillis(frame), "a view still lives, so GTK still runs")
        second.dispose()
        assertEquals(frame, waitMillis(frame))
        assertEquals(0, WebViewPlatform.live)
    }

    @Test
    fun fr92_unavailable_web_view_draws_the_fallback() {
        val reason = "WebKitGTK 4.1 is not installed (libwebkit2gtk-4.1.so.0)"
        WebViewPlatform.hosts = GtkLoopHosts(failWith = reason)

        val first = Heard()
        val node = webViewNode(Window(7L), {}, first)
        node.update(WebViewSettings(url = "https://example.com/"))
        node.update(WebViewSettings(url = "https://example.com/other"))
        assertEquals(listOf(reason), first.unavailable, "once per node, with the reason")
        assertFalse(node.showing, "the fallback is drawn")

        val second = Heard()
        val sibling = webViewNode(Window(7L), {}, second)
        sibling.update(WebViewSettings(url = "https://example.com/"))
        assertEquals(listOf(reason), second.unavailable, "every node hears it")

        assertEquals(0, WebViewPlatform.live, "no view lives, so the loop never touches GTK")
        assertEquals(frame, waitMillis(frame))
    }

    @Test
    fun fr92_a_window_without_a_slot_gets_the_fallback() {
        WebViewPlatform.hosts = GtkLoopHosts()
        val heard = Heard()
        webViewNode(null, {}, heard).update(WebViewSettings(url = "https://example.com/"))
        val closed = Heard()
        webViewNode(Window(0L), {}, closed).update(WebViewSettings(url = "https://example.com/"))
        assertEquals(1, heard.unavailable.size)
        assertEquals(1, closed.unavailable.size)
    }
}
