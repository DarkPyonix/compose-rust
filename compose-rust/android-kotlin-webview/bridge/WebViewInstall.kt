package dev.darkpyonix.composerust.ui.platform

/** Gives this renderer its webviews: android.webkit.WebView, made at the first `WebView` node. */
internal fun installWebViews() {
    dev.darkpyonix.composerust.foundation.WebViewPlatform.hosts = AndroidWebViewHosts
}

/**
 * The window whose native view slot has [parentHandle] is going away (its Activity is being
 * destroyed): its web views are destroyed and its host, which holds the Activity's context,
 * is dropped.
 */
internal fun releaseWebViews(parentHandle: Long) {
    AndroidWebViewHosts.releaseWindow(parentHandle)
}
