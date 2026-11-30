package dev.darkpyonix.composerust.ui.platform

import dev.darkpyonix.composerust.foundation.WebViewDataLayout
import dev.darkpyonix.composerust.foundation.ToolkitWebViewHosts
import dev.darkpyonix.composerust.foundation.webViewProfileRoot
import org.thisisthepy.compose.window.WebViewHost
import org.thisisthepy.compose.window.graalvm.webview.GraalWebViewHost

/**
 * The webviews of the native image, on every desktop: the system's webview C the image links,
 * one host per window. On Linux the window loop pumps GTK every turn while a view lives; on
 * Windows and macOS both calls do nothing.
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

    override fun pumpTimeoutMillis(): Int = loop?.pollDescriptors()?.second ?: -1
}
