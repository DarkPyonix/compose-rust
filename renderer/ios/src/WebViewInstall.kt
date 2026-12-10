package dev.darkpyonix.composerust.ui.platform

/**
 * Gives this renderer its webviews. This is the renderer built without web content: it has
 * none, and every `WebView` node draws its fallback and reports that the renderer was built
 * without it. A build with COMPOSE_RUST_WEBVIEW=1 puts the file in this module's `webview/`
 * folder in this one's place (scripts/webview-variant.sh).
 */
internal fun installWebViews() {}

/** A window is going away. This renderer made no web views in it, so there is nothing to end. */
@Suppress("UNUSED_PARAMETER")
internal fun releaseWebViews(parentHandle: Long) {}
