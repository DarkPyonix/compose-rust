package dev.darkpyonix.composerust.ui.platform

/** Gives this renderer its webviews: WKWebView, opened at the first `WebView` node. */
internal fun installWebViews() {
    dev.darkpyonix.composerust.foundation.WebViewPlatform.hosts = MacosWebViewHosts
}
