package dev.darkpyonix.composerust.ui.platform

import dev.darkpyonix.composerust.foundation.WebViewDataLayout
import dev.darkpyonix.composerust.foundation.ToolkitWebViewHosts
import dev.darkpyonix.composerust.foundation.webViewProfileRoot
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.toKString
import org.thisisthepy.compose.window.WebViewHost
import org.thisisthepy.compose.window.linux.webview.LinuxWebViewHost
import platform.posix.POLLIN
import platform.posix.getenv
import platform.posix.poll
import platform.posix.pollfd

/**
 * The webviews of the Kotlin/Native Linux renderer: WebKitGTK 4.1 in an XEmbed plug, one host
 * per X window. GTK runs on the window's thread, in the window loop: while a view lives the loop
 * pumps it every turn and waits no longer than GTK allows. GTK's loop is one for the process,
 * so any host pumps it.
 *
 * The window's wait is on its X connection only, so GTK's descriptors cannot wake it. What
 * they have ready is picked up at the next turn instead: a descriptor that is ready now makes
 * the wait zero, and otherwise the wait is no longer than GLib's next timeout and never longer
 * than a frame, which the window loop caps it at.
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

    override fun pumpTimeoutMillis(): Int {
        val (descriptors, timeout) = gtk?.pollDescriptors() ?: return -1
        return if (anyReady(descriptors)) 0 else timeout
    }

    /** Whether any of [descriptors] has something to read now. Never waits. */
    private fun anyReady(descriptors: IntArray): Boolean {
        if (descriptors.isEmpty()) return false
        return memScoped {
            val polled = allocArray<pollfd>(descriptors.size)
            for (index in descriptors.indices) {
                polled[index].fd = descriptors[index]
                polled[index].events = POLLIN.toShort()
                polled[index].revents = 0
            }
            poll(polled, descriptors.size.toULong(), 0) > 0
        }
    }
}
