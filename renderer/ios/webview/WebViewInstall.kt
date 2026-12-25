package dev.darkpyonix.composerust.ui.platform

/** Gives this renderer its webviews: WKWebView, opened at the first `WebView` node. */
internal fun installWebViews() {
    dev.darkpyonix.composerust.foundation.WebViewPlatform.hosts = IosWebViewHosts
}

/**
 * The window whose native view slot has [parentHandle] (its `UIWindow`) is going away with its
 * scene: its web views are destroyed and their open requests end.
 */
internal fun releaseWebViews(parentHandle: Long) {
    IosWebViewHosts.releaseWindow(parentHandle)
}
