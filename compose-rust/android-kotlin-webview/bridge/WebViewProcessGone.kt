package dev.darkpyonix.composerust.ui.platform

import org.thisisthepy.compose.window.WebView
import org.thisisthepy.compose.window.WebViewConfig
import org.thisisthepy.compose.window.WebViewHost
import org.thisisthepy.compose.window.WebViewListener

/**
 * A [WebViewHost] that takes a view down the moment its web content process ends, before the
 * node hears about it.
 *
 * Android's WebView cannot be used again once `onRenderProcessGone` has been answered: drawing
 * it or calling into it can end the application's process. The node keeps its view until its
 * settings change or it leaves the tree, and draws its fallback meanwhile, so the view has to
 * be out of the view tree and destroyed by then. [bury] does that for one view; destroying a
 * view twice is a no-op in the toolkit, so the node's own takedown later is harmless.
 *
 * Nothing here names Android, so the desktop tests run it against fakes.
 */
internal class ProcessGoneBuryingHost(
    private val inner: WebViewHost,
    private val bury: (WebView) -> Unit,
) : WebViewHost {
    override val availability get() = inner.availability

    override fun create(config: WebViewConfig, listener: WebViewListener): WebView {
        val watching = Watching(listener)
        return inner.create(config, watching).also { watching.made(it) }
    }

    private inner class Watching(private val node: WebViewListener) : WebViewListener by node {
        private var view: WebView? = null
        private var buried = false

        fun made(view: WebView) {
            if (this.view == null) this.view = view
        }

        override fun onReady(view: WebView) {
            this.view = view
            node.onReady(view)
        }

        override fun onProcessGone(reason: String) {
            val view = view
            if (view != null && !buried) {
                buried = true
                bury(view)
            }
            node.onProcessGone(reason)
        }
    }
}
