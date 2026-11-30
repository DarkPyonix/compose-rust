package dev.darkpyonix.composerust.ui.platform

import dev.darkpyonix.composerust.foundation.WebViewDataLayout
import dev.darkpyonix.composerust.foundation.WebViewHosts
import dev.darkpyonix.composerust.foundation.webViewProfileRoot
import org.thisisthepy.compose.window.WebViewHost
import org.thisisthepy.compose.window.windows.webview.WindowsWebViewHost

/**
 * The webviews of the Kotlin/Native Windows renderer: WebView2, each view a child window of the
 * window it is made against, one host per window. WebView2 runs on the window's message pump,
 * so there is nothing more for the loop to pump.
 */
internal class WindowsWebViewHosts(private val application: String) : WebViewHosts {
    private val made = LinkedHashMap<Long, WindowsWebViewHost>()

    override fun host(parentHandle: Long): WebViewHost = made.getOrPut(parentHandle) { WindowsWebViewHost(parentHandle) }

    override val profileRoot: String? by lazy {
        webViewProfileRoot(WebViewDataLayout.Windows, application, ::environmentVariable)
    }
}
