package dev.darkpyonix.composerust.ui.platform

import dev.darkpyonix.composerust.foundation.WebViewDataLayout
import dev.darkpyonix.composerust.foundation.ToolkitWebViewHosts
import dev.darkpyonix.composerust.foundation.webViewProfileRoot
import kotlinx.cinterop.toKString
import org.thisisthepy.compose.window.WebViewHost
import org.thisisthepy.compose.window.apple.webview.AppleWebViewHost
import platform.Foundation.NSProcessInfo
import platform.posix.getenv

/**
 * The webviews of the macOS renderer: `WKWebView` from the system's WebKit. AppKit runs the
 * webview on the main thread, so there is nothing for the window loop to pump. One host serves
 * every window, as a `WKWebView` is made without a parent and placed with the window's slot.
 */
internal object MacosWebViewHosts : ToolkitWebViewHosts() {
    private val shared by lazy { AppleWebViewHost() }

    override fun makeHost(parentHandle: Long): WebViewHost = shared

    override val profileRoot: String? by lazy {
        webViewProfileRoot(
            WebViewDataLayout.MacOs,
            NSProcessInfo.processInfo.processName.ifEmpty { "compose-rust" },
        ) { name -> getenv(name)?.toKString() }
    }
}
