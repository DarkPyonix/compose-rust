package dev.darkpyonix.composerust.ui.platform

import dev.darkpyonix.composerust.foundation.WebViewDataLayout
import dev.darkpyonix.composerust.foundation.ToolkitWebViewHosts
import dev.darkpyonix.composerust.foundation.WebViewPoll
import dev.darkpyonix.composerust.foundation.webViewProfileRoot
import org.thisisthepy.compose.window.WebViewHost
import org.thisisthepy.compose.window.graalvm.webview.GraalWebViewHost

/**
 * The webviews of the native image, on every desktop: the system's webview C the image links,
 * one host per window. On Linux, while a view lives, the X11 window's wait also ends when one
 * of GTK's descriptors is readable (`pump(timeoutMillis, extraDescriptors)`), is no longer than
 * GLib's next timeout, and GTK is pumped after it every turn. On Windows and macOS the C has no
 * descriptors and no timeout, and pumping does nothing.
 */
internal class GraalWebViewHosts(private val application: String, private val os: String) : ToolkitWebViewHosts() {
    override fun makeHost(parentHandle: Long): WebViewHost = GraalWebViewHost(parentHandle)

    private val loop: GraalWebViewHost? get() = hosts.firstOrNull() as GraalWebViewHost?

    override val profileRoot: String? by lazy {
        val layout = when {
            os.startsWith("Windows") -> WebViewDataLayout.Windows
            os.startsWith("Mac") -> WebViewDataLayout.MacOs
            else -> WebViewDataLayout.Linux
        }
        webViewProfileRoot(layout, application, System::getenv)
    }

    override fun pump() {
        loop?.pump()
    }

    override fun poll(): WebViewPoll? {
        val (descriptors, timeout) = loop?.pollDescriptors() ?: return null
        return WebViewPoll(descriptors, timeout)
    }
}
