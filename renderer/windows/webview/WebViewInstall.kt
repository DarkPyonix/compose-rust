package dev.darkpyonix.composerust.ui.platform

/** Gives this renderer its webviews: WebView2, whose loader is opened at the first `WebView` node. */
internal fun installWebViews(application: String) {
    dev.darkpyonix.composerust.foundation.WebViewPlatform.hosts = WindowsWebViewHosts(application)
}
