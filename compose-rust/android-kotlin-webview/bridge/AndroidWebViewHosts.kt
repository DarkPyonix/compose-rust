package dev.darkpyonix.composerust.ui.platform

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
 */
internal object AndroidWebViewHosts : ToolkitWebViewHosts() {
    private val byWindow = HashMap<Long, AndroidWebViewHost>()

    override fun makeHost(parentHandle: Long): WebViewHost {
        val root = checkNotNull(AndroidNativeViews.lookup(parentHandle)) {
            "the window's native view slot is gone"
        }
        return AndroidWebViewHost(root.context).also { byWindow[parentHandle] = it }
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
