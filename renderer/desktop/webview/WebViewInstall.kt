package dev.darkpyonix.composerust.ui.platform

/** Gives the native image its webviews: the system's webview C, opened at the first `WebView` node. */
internal fun installWebViews(application: String, os: String) {
    dev.darkpyonix.composerust.foundation.WebViewPlatform.hosts = GraalWebViewHosts(application, os)
}
