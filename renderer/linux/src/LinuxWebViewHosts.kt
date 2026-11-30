package dev.darkpyonix.composerust.ui.platform

import dev.darkpyonix.composerust.foundation.WebViewDataLayout
import dev.darkpyonix.composerust.foundation.WebViewHosts
import dev.darkpyonix.composerust.foundation.webViewProfileRoot
import kotlinx.cinterop.toKString
import org.thisisthepy.compose.window.WebViewHost
import org.thisisthepy.compose.window.linux.webview.LinuxWebViewHost
import platform.posix.getenv

/**
 * The webviews of the Kotlin/Native Linux renderer: WebKitGTK 4.1 in an XEmbed plug, one host
 * per X window. GTK runs on the window's thread, in the window loop: while a view lives the loop
 * pumps it every turn and waits no longer than GTK allows. GTK's loop is one for the process,
 * so any host pumps it.
 */
internal class LinuxWebViewHosts(private val application: String) : WebViewHosts {
    private val made = LinkedHashMap<Long, LinuxWebViewHost>()

    override fun host(parentHandle: Long): WebViewHost = made.getOrPut(parentHandle) { LinuxWebViewHost(parentHandle) }

    override val profileRoot: String? by lazy {
        webViewProfileRoot(WebViewDataLayout.Linux, application) { name -> getenv(name)?.toKString() }
    }

    override fun pump() {
        made.values.firstOrNull()?.pump()
    }

    override fun pumpTimeoutMillis(): Int = made.values.firstOrNull()?.pollDescriptors()?.second ?: -1
}
