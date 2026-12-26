package dev.darkpyonix.composerust.ui.platform

/**
 * Gives this renderer its webviews. This is the renderer built without web content: it has
 * none, and every `WebView` node draws its fallback and reports that the renderer was built
 * without it. An application with the Cargo feature `webview` gets the file in the renderer's
 * `webview/` folder in this one's place, put into its Gradle sources by the Host's build script.
 */
internal fun installWebViews() {}

/** A window is going away. This renderer made no web views in it, so there is nothing to end. */
@Suppress("UNUSED_PARAMETER")
internal fun releaseWebViews(parentHandle: Long) {}

/** An Activity of the application is up. This renderer has no web screens to open from it. */
@Suppress("UNUSED_PARAMETER")
internal fun attachWebScreens(activity: android.app.Activity) {}
