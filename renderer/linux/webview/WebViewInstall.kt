package dev.darkpyonix.composerust.ui.platform

/** Gives this renderer its webviews: WebKitGTK, opened with `dlopen` at the first `WebView` node. */
internal fun installWebViews(application: String) {
    dev.darkpyonix.composerust.foundation.WebViewPlatform.hosts = LinuxWebViewHosts(application)
}
