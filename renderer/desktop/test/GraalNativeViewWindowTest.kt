package dev.darkpyonix.composerust.ui.platform

import dev.darkpyonix.composerust.foundation.NativeHole
import dev.darkpyonix.composerust.foundation.NativeRect
import dev.darkpyonix.composerust.foundation.NativeViewWindowEvents
import dev.darkpyonix.composerust.foundation.ToolkitWebViewHosts
import dev.darkpyonix.composerust.foundation.WebNavigationVerdict
import dev.darkpyonix.composerust.foundation.WebViewNodeEvents
import dev.darkpyonix.composerust.foundation.WebViewPlatform
import dev.darkpyonix.composerust.foundation.WebViewSettings
import dev.darkpyonix.composerust.foundation.webViewNode
import dev.darkpyonix.composerust.protocol.NativeViewWire
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.thisisthepy.compose.window.NativeViews
import org.thisisthepy.compose.window.PixelRect
import org.thisisthepy.compose.window.PixelRoundRect
import org.thisisthepy.compose.window.WebFocusDirection
import org.thisisthepy.compose.window.WebView
import org.thisisthepy.compose.window.WebViewAvailability
import org.thisisthepy.compose.window.WebViewConfig
import org.thisisthepy.compose.window.WebViewHost
import org.thisisthepy.compose.window.WebViewListener
import org.thisisthepy.compose.window.WebViewState
import org.thisisthepy.compose.window.WindowEvent

/** The fork's slots of a GraalVM window (X11, AppKit or Win32) as a list of the calls made on them. */
private class RecordingSlots(override var parentHandle: Long) : NativeViews {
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

private class RecordingWindowEvents : NativeViewWindowEvents {
    val focus = mutableListOf<Pair<Int, Boolean>>()
    val scales = mutableListOf<Float>()
    override fun focusChanged(id: Int, focused: Boolean) { focus += id to focused }
    override fun scaleChanged(scale: Float) { scales += scale }
}

private class QuietView(override val handle: Long) : WebView {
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

/** One window's toolkit host: hands out views made against [parent], and makes them ready on request. */
private class ParentHost(val parent: Long) : WebViewHost {
    override val availability: WebViewAvailability = WebViewAvailability.Available
    val listeners = ArrayList<WebViewListener>()
    val views = ArrayList<QuietView>()
    override fun create(config: WebViewConfig, listener: WebViewListener): WebView {
        listeners += listener
        return QuietView(parent + 0x100L + views.size).also { views += it }
    }
    fun ready() = listeners.last().onReady(views.last())
}

/** The GraalVM hosts as GraalWebViewHosts makes them: one per window, against the window's parent handle. */
private class ParentHosts : ToolkitWebViewHosts() {
    val made = ArrayList<ParentHost>()
    override fun makeHost(parentHandle: Long): WebViewHost = ParentHost(parentHandle).also { made += it }
    override val profileRoot: String? = null
}

private class NodeEvents : WebViewNodeEvents {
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

private fun focusEvent(kind: Int, id: Int) = WindowEvent(
    kind = kind, x = 0f, y = 0f, buttons = 0, keyCode = id, modifiers = 0, codePoint = 0, text = "",
)

/**
 * A `WebView` in a GraalVM image attaches to its window: the GraalVM X11, AppKit and Win32 windows hand
 * the fork's native view slots to the renderer through [GraalNativeViewWindow], so the webview
 * host is made against the window's real parent, its view is placed, clipped and holed by the
 * fork, and its focus is reported, as on the Kotlin/Native windows.
 */
class GraalNativeViewWindowTest {
    @AfterTest
    fun noViewsLeft() {
        WebViewPlatform.live = 0
        WebViewPlatform.hosts = null
    }

    private val kinds = listOf(
        "X11" to NativeViewWire.PARENT_X11,
        "AppKit" to NativeViewWire.PARENT_APPKIT,
        "Win32" to NativeViewWire.PARENT_WIN32,
    )

    @Test
    fun fr92_graalvm_web_view_attaches_to_the_window_slot() {
        for ((name, kind) in kinds) {
            val slots = RecordingSlots(parentHandle = 0x4200001L)
            val window = GraalNativeViewWindow({ slots }, kind, { 2f })
            assertEquals(kind, window.parentKind, "$name: the parent kind")
            assertEquals(2f, window.scale, "$name: the scale")
            val hosts = ParentHosts()
            WebViewPlatform.hosts = hosts

            // As HostWebView does: the node's ready view goes into the window's slot.
            val attached = ArrayList<Long>()
            val events = NodeEvents()
            val node = webViewNode(window, { handle ->
                attached += handle
                if (handle != 0L) window.attach(7, handle) else window.detach(7)
            }, events)
            node.update(WebViewSettings(url = "https://example.com/"))
            assertEquals(emptyList(), events.unavailable, "$name: a GraalVM window has a slot, so no fallback")
            assertEquals(listOf(0x4200001L), hosts.made.map { it.parent }, "$name: the host is made against the window's parent")

            hosts.made.single().ready()
            val view = hosts.made.single().views.single().handle
            assertEquals(listOf(view), attached, "$name: the ready view is attached")
            assertEquals(mapOf(7 to view), slots.attached, "$name: the view is in the fork's slot")
            assertTrue(node.showing, "$name: the view shows")

            node.dispose()
            assertEquals(emptyMap(), slots.attached, "$name: taken out of the slot when the node leaves")
            WebViewPlatform.hosts = null
            WebViewPlatform.live = 0
        }
    }

    @Test
    fun fr92_graalvm_closed_window_gets_the_fallback() {
        WebViewPlatform.hosts = ParentHosts()
        val events = NodeEvents()
        val window = GraalNativeViewWindow({ null }, NativeViewWire.PARENT_X11, { 1f })
        assertEquals(0L, window.parentHandle)
        assertFalse(window.attach(1, 77L))
        webViewNode(window, {}, events).update(WebViewSettings(url = "https://example.com/"))
        assertEquals(1, events.unavailable.size, "a window with no slots draws the fallback")
    }

    @Test
    fun fr92_web_view_is_clipped_and_holed_like_a_native_view_on_graalvm() {
        for ((name, kind) in kinds) {
            val slots = RecordingSlots(parentHandle = 0x4200001L)
            val window = GraalNativeViewWindow({ slots }, kind, { 1f })
            assertTrue(window.attach(7, 0x5000001L), "$name: attach")
            window.setFrameAndVisibleRegion(
                7,
                NativeRect(10, 120, 300, 200),
                NativeRect(0, 100, 640, 380),
                listOf(NativeHole(NativeRect(50, 150, 80, 40), 12)),
            )
            assertEquals(
                "frame+region 7 10 120 300 200 ${PixelRect(0, 100, 640, 380)} " +
                    "${listOf(PixelRoundRect(50, 150, 80, 40, 12))}",
                slots.calls.last(),
                "$name: frame, clip and hole reach the fork in one call",
            )
            window.setVisible(7, false)
            assertEquals("visible 7 false", slots.calls.last(), "$name: hidden")
        }
    }

    @Test
    fun fr92_focus_enters_and_leaves_the_page_on_graalvm() {
        for ((name, kind) in kinds) {
            val slots = RecordingSlots(parentHandle = 0x4200001L)
            val window = GraalNativeViewWindow({ slots }, kind, { 1f })
            val heard = RecordingWindowEvents()
            window.events = heard
            window.focus(7)
            window.focusScene()
            assertEquals(listOf("focus 7", "focusScene"), slots.calls, "$name: focus goes to the fork's slots")
            window.onWindowEvent(focusEvent(WindowEvent.NATIVE_VIEW_FOCUS_IN, 7))
            window.onWindowEvent(focusEvent(WindowEvent.POINTER_MOVE, 7))
            window.onWindowEvent(focusEvent(WindowEvent.NATIVE_VIEW_FOCUS_OUT, 7))
            assertEquals(listOf(7 to true, 7 to false), heard.focus, "$name: the page's focus is reported, nothing else")
            window.onScaleChanged(2f)
            window.onScaleChanged(0f)
            assertEquals(listOf(2f, 1f), heard.scales, "$name: scale changes are reported")
        }
    }
}
