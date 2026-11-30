package dev.darkpyonix.composerust.ui.platform

/** Gives this renderer its webviews: android.webkit.WebView, made at the first `WebView` node. */
internal fun installWebViews() {
    dev.darkpyonix.composerust.foundation.WebViewPlatform.hosts = AndroidWebViewHosts
}
