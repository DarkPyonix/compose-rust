package dev.darkpyonix.composerust.ui.platform

import android.view.ViewGroup
import dev.darkpyonix.composerust.foundation.ToolkitWebViewHosts
import org.thisisthepy.compose.window.WebView
import org.thisisthepy.compose.window.WebViewHost
import org.thisisthepy.compose.window.android.webview.AndroidWebViewHost

/**
 * The webviews of the Android renderer: `android.webkit.WebView`, one host per Activity window,
 * made with that window's context so a view belongs to the Activity it is shown in. The slot
 * takes views by the handles [AndroidNativeViews] gives them, so a ready view is registered
 * there before it is attached and let go when it is taken down. Android's own loop runs the
 * webview, so there is nothing to pump.
 *
 * What the toolkit does for Android, and this file relies on:
 * - An application scheme `s` is served from `https://<host>.s.localhost/<path>`, one origin
 *   per scheme, because Android's WebView opens no document on a scheme of its own. Every URL
 *   it reports (navigation, load, request, message origin) is turned back into `s://host/path`,
 *   so the node and the Host see one form on every system.
 * - `shouldInterceptRequest` runs on a WebView thread. The toolkit posts the request to the main
 *   thread, where the node reports it, and the WebView thread waits for the answer; the node's
 *   30 second limit ends a request nobody answers.
 * - No WebView package, or one without document-start scripts and web message listeners, makes
 *   the host unavailable, and the node reports why and draws its fallback.
 *
 * A page's history is the application's to walk with `go_back`: the system back gesture goes
 * to the window's back handling, which the WebView does not take.
 */
internal object AndroidWebViewHosts : ToolkitWebViewHosts() {
    private val byWindow = HashMap<Long, AndroidWebViewHost>()

    /** The toolkit host under each host this object made, so [closeHost] finds its window. */
    private val inner = HashMap<WebViewHost, AndroidWebViewHost>()

    override fun makeHost(parentHandle: Long): WebViewHost {
        val root = checkNotNull(AndroidNativeViews.lookup(parentHandle)) {
            "the window's native view slot is gone"
        }
        val host = AndroidWebViewHost(root.context)
        byWindow[parentHandle] = host
        return ProcessGoneBuryingHost(host) { view -> bury(host, view) }.also { inner[it] = host }
    }

    /** The window is gone: its host, and the Activity context it was made with, are let go. */
    override fun closeHost(host: WebViewHost) {
        val android = inner.remove(host) ?: return
        byWindow.values.remove(android)
    }

    /**
     * Takes a view whose web content process ended out of the view tree and destroys it: the
     * WebView must not draw or be called again. The node keeps drawing its fallback.
     */
    private fun bury(host: AndroidWebViewHost, view: WebView) {
        host.viewOf(view.handle)?.let { platformView ->
            (platformView.parent as? ViewGroup)?.removeView(platformView)
        }
        view.destroy()
    }

    /** Cookies and storage are the WebView's own, in the application's data folder. */
    override val profileRoot: String? = null

    /** A named profile is the WebView's own (androidx.webkit's profile store), by its name. */
    override fun profileDirectory(profile: String?): String? = profile?.takeIf { it.isNotEmpty() }

    override fun slotHandle(view: WebView): Long {
        val platformView = byWindow.values.firstNotNullOfOrNull { it.viewOf(view.handle) } ?: return 0L
        return AndroidNativeViews.register(platformView)
    }

    override fun releaseSlotHandle(handle: Long) {
        AndroidNativeViews.unregister(handle)
    }
}
