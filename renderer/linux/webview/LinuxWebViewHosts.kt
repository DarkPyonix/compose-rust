package dev.darkpyonix.composerust.ui.platform

import dev.darkpyonix.composerust.foundation.WebViewDataLayout
import dev.darkpyonix.composerust.foundation.ToolkitWebViewHosts
import dev.darkpyonix.composerust.foundation.WebViewPoll
import dev.darkpyonix.composerust.foundation.webViewProfileRoot
import kotlinx.cinterop.toKString
import org.thisisthepy.compose.window.WebViewHost
import org.thisisthepy.compose.window.linux.webview.LinuxWebViewHost
import platform.posix.getenv

/**
 * The webviews of the Kotlin/Native Linux renderer: WebKitGTK 4.1 in an XEmbed plug, one host
 * per X window. GTK runs on the window's thread, in the window loop: while a view lives the
 * window's wait also ends when one of GTK's descriptors is readable (the X11 window's
 * `pump(timeoutMillis, extraDescriptors)`), is no longer than GLib's next timeout, and GTK is
 * pumped after it every turn. GTK's loop is one for the process, so any host pumps it.
 */
internal class LinuxWebViewHosts(private val application: String) : ToolkitWebViewHosts() {
    override fun makeHost(parentHandle: Long): WebViewHost = LinuxWebViewHost(parentHandle)

    private val gtk: LinuxWebViewHost? get() = hosts.firstOrNull() as LinuxWebViewHost?

    override val profileRoot: String? by lazy {
        webViewProfileRoot(WebViewDataLayout.Linux, application) { name -> getenv(name)?.toKString() }
    }

    override fun pump() {
        gtk?.pump()
    }

    override fun poll(): WebViewPoll? {
        val (descriptors, timeout) = gtk?.pollDescriptors() ?: return null
        return WebViewPoll(descriptors, timeout)
    }
}
