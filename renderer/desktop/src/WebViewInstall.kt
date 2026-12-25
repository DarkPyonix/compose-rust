package dev.darkpyonix.composerust.ui.platform

/**
 * Gives the native image its webviews, kept under [application]'s data folder on [os]. This is
 * the image built without web content: it has none, and every `WebView` node draws its
 * fallback and reports that the renderer was built without it. A build with
 * COMPOSE_RUST_WEBVIEW=1 puts the file in this module's `webview/` folder in this one's place
 * (scripts/webview-variant.sh).
 */
@Suppress("UNUSED_PARAMETER")
internal fun installWebViews(application: String, os: String) {}
