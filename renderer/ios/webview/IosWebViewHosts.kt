package dev.darkpyonix.composerust.ui.platform

import dev.darkpyonix.composerust.foundation.WebViewDataLayout
import dev.darkpyonix.composerust.foundation.ToolkitWebViewHosts
import dev.darkpyonix.composerust.foundation.webViewProfileRoot
import kotlinx.cinterop.toKString
import org.thisisthepy.compose.window.WebViewHost
import org.thisisthepy.compose.window.apple.webview.AppleWebViewHost
import platform.posix.getenv

/**
 * The webviews of the iOS renderer: `WKWebView`, a `UIView` placed in the renderer's native
 * view slot. UIKit runs it on the main thread, so there is nothing to pump.
 */
internal object IosWebViewHosts : ToolkitWebViewHosts() {
    private val shared by lazy { AppleWebViewHost() }

    override fun makeHost(parentHandle: Long): WebViewHost = shared

    override val profileRoot: String? by lazy {
        webViewProfileRoot(WebViewDataLayout.Ios, "") { name -> getenv(name)?.toKString() }
    }
}
