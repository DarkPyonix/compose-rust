package dev.darkpyonix.composerust.ui.platform

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.thisisthepy.compose.window.WebFocusDirection
import org.thisisthepy.compose.window.WebView
import org.thisisthepy.compose.window.WebViewAvailability
import org.thisisthepy.compose.window.WebViewConfig
import org.thisisthepy.compose.window.WebViewHost
import org.thisisthepy.compose.window.WebViewListener
import org.thisisthepy.compose.window.WebViewState

// The Android renderer's process-gone handling (renderer/android/webview/WebViewProcessGone.kt,
// linked into these tests): it names no Android type, so it runs here against fakes.

private class GoneView(override val handle: Long, private val log: MutableList<String>) : WebView {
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
    override fun destroy() { log += "destroy $handle" }
}

private class GoneHost(private val log: MutableList<String>) : WebViewHost {
    override val availability: WebViewAvailability = WebViewAvailability.Available
    val listeners = ArrayList<WebViewListener>()
    val views = ArrayList<GoneView>()

    override fun create(config: WebViewConfig, listener: WebViewListener): WebView {
        listeners += listener
        return GoneView(0x2000L + views.size, log).also { views += it }
    }
}

private class NodeListener(private val log: MutableList<String>) : WebViewListener {
    override fun onReady(view: WebView) { log += "ready ${view.handle}" }
    override fun onTitleChanged(title: String) { log += "title $title" }
    override fun onProcessGone(reason: String) { log += "gone $reason" }
}

class AndroidWebViewProcessGoneTest {
    @Test
    fun fr92_android_process_gone_takes_the_dead_view_down_before_the_node_hears() {
        val log = ArrayList<String>()
        val inner = GoneHost(log)
        val host = ProcessGoneBuryingHost(inner) { view -> log += "bury ${view.handle}"; view.destroy() }
        val view = host.create(WebViewConfig(url = "app://main/"), NodeListener(log))
        inner.listeners.single().onReady(view)
        inner.listeners.single().onProcessGone("the web content process crashed")

        assertEquals(
            listOf("ready 8192", "bury 8192", "destroy 8192", "gone the web content process crashed"),
            log,
        )
    }

    @Test
    fun fr92_android_process_gone_buries_a_view_that_was_never_ready() {
        val log = ArrayList<String>()
        val inner = GoneHost(log)
        val host = ProcessGoneBuryingHost(inner) { view -> log += "bury ${view.handle}" }
        host.create(WebViewConfig(), NodeListener(log))
        inner.listeners.single().onProcessGone("ended")
        inner.listeners.single().onProcessGone("ended")

        assertEquals(listOf("bury 8192", "gone ended", "gone ended"), log)
    }

    @Test
    fun fr92_android_other_events_reach_the_node_unchanged() {
        val log = ArrayList<String>()
        val inner = GoneHost(log)
        val host = ProcessGoneBuryingHost(inner) { error("nothing ended") }
        host.create(WebViewConfig(), NodeListener(log))
        inner.listeners.single().onTitleChanged("Hello")

        assertTrue(log == listOf("title Hello"))
        assertEquals(WebViewAvailability.Available, host.availability)
    }
}
