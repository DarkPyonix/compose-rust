package dev.darkpyonix.composerust.foundation

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onGloballyPositioned
import kotlinx.coroutines.delay

// A `WebView` node is a native view slot whose view the renderer makes itself, with the
// toolkit's webview host (WKWebView, WebView2, WebKitGTK, android.webkit.WebView), rather than
// one the Host made. The slot's placing, clipping, holes, hiding and focus are the `NativeView`
// slot's, unchanged.
//
// This file names no webview and depends on none, so every renderer carries it. A renderer
// built with web content sets [WebViewPlatform.hosts] (WebViewToolkit.kt turns the node's
// settings into the toolkit's webview); one built without it has no hosts, and every `WebView`
// node draws its fallback and reports WebViewUnavailable.
//
// Nothing of the webview is touched before the first `WebView` node: the host of a window is
// made when its first node is, which is when the system's webview library is opened.

/**
 * What one `WebView` node asks for. [url] or [html] (with [baseUrl]) is the content; the rest is
 * read when the view is made, and a change to it makes the view again.
 */
data class WebViewSettings(
    val url: String? = null,
    val html: String? = null,
    val baseUrl: String? = null,
    /**
     * Developer tools for the page. The Host decides: its release profile always sends false,
     * and the renderer, which cannot see that profile, takes the value as it comes.
     */
    val devTools: Boolean = false,
    /** A name for the cookies and storage to keep; null keeps them for this view only. */
    val profile: String? = null,
    val documentStartScripts: List<String> = emptyList(),
    val userAgentSuffix: String? = null,
    /** Custom schemes the Host answers, by name without the colon (`app`). */
    val schemes: List<String> = emptyList(),
    /** Origins (`https://host[:port]`) the page may navigate to without a handler saying so. */
    val allowedOrigins: List<String> = emptyList(),
    /**
     * The one folder whose files a page may open with a `file:` URL, as an absolute path. Null
     * (the wire's empty value) opens no folder: every `file:` navigation is refused.
     */
    val fileRoot: String? = null,
) {
    /** Whether a change from [other] to this can be loaded into the same view. */
    internal fun sameViewAs(other: WebViewSettings): Boolean =
        copy(url = null, html = null, baseUrl = null) == other.copy(url = null, html = null, baseUrl = null)

    /** Whether [other] shows the same content: the address, or the document and its base address. */
    internal fun sameContentAs(other: WebViewSettings): Boolean =
        url == other.url && html == other.html && baseUrl == other.baseUrl
}

/** What the Host's handler for a page's navigation said. */
enum class WebNavigationVerdict {
    /** No handler is set: the renderer allows the application's own origins only. */
    NoHandler,

    /** The handler consumed the event: the navigation is stopped. */
    Consumed,

    /** The handler let it through. */
    Allowed,
}

/**
 * Where a `WebView` node's reports go. The renderer calls these on the window's thread; each
 * one is one event to the Host for the node.
 */
interface WebViewNodeEvents {
    /** The view cannot be made: the system has no webview, or making it failed. Once per node. */
    fun unavailable(reason: String)

    /** A main-frame navigation is about to start. Answered synchronously by the Host's handler. */
    fun navigationStarting(url: String, userInitiated: Boolean): WebNavigationVerdict

    /**
     * The page asked for a new window. None opens. [userInitiated] is true where the platform
     * says the reader asked (the web's frames do); a platform that does not say reports false.
     */
    fun newWindowRequested(url: String, userInitiated: Boolean)
    fun loadFinished(url: String, success: Boolean)
    fun titleChanged(title: String)

    /** One JSON text the page sent through `window.darkpyonix.postMessage`. */
    fun message(json: String)

    /** The page asked one of [WebViewSettings.schemes] for [url]; answered with [WebViewNode.answer]. */
    fun resourceRequested(requestId: Long, url: String, method: String, headers: Map<String, String>, body: ByteArray?)

    /** The page stopped waiting for [requestId]; an answer after this is dropped. */
    fun resourceCancelled(requestId: Long)

    /** The result of [WebViewNode.evaluate] for [requestId]: the completion value's JSON, or the error. */
    fun scriptResult(requestId: Long, result: Result<String>)

    /** Tab went past the page's last element ([forward]) or Shift+Tab past its first. */
    fun focusLeaving(forward: Boolean)

    /** The web content process ended; the node draws its fallback until the page loads again. */
    fun processGone(reason: String)
}

/**
 * One `WebView` node's view, as the node drives it. Every call is on the window's thread.
 */
interface WebViewNode {
    /** Whether the page shows. False before the view is ready, when it cannot be made, and after its process ended. */
    val showing: Boolean

    /** Called when [showing] changes, for the node to swap its fallback for the view. */
    var onShowingChanged: ((Boolean) -> Unit)?

    /** The node's settings now: makes the view the first time, loads or makes it again after. */
    fun update(next: WebViewSettings)

    /**
     * The Host's answer to request [requestId]: its status, MIME type, the response headers
     * (name to value) and the body. Dropped when the page gave up on it or it was answered.
     */
    fun answer(requestId: Long, status: Int, mime: String, headers: Map<String, String>, body: ByteArray)

    /** The Host failed request [requestId]: the page sees a network error. */
    fun fail(requestId: Long)

    /** Closes every request nobody answered in time. Called by the node on a timer. */
    fun expire()

    fun evaluate(requestId: Long, script: String)
    fun postMessage(json: String)
    fun reload()
    fun stop()
    fun goBack()
    fun goForward()
    fun setZoom(factor: Double)

    /** Keyboard focus into the page: its first element when [forward], its last when not, or wherever it was. */
    fun focus(forward: Boolean?)

    /** The node left the tree: the view is detached, then destroyed, and every open request ends. */
    fun dispose()
}

/**
 * How a renderer built with web content makes webviews. Set in [WebViewPlatform.hosts] before
 * its Host starts.
 */
interface WebViewHosts {
    /**
     * A view for one `WebView` node of the window whose native view slot has [parentHandle].
     * [attach] puts a ready view's slot handle into the node's slot (0 takes it out); [events]
     * hears what the page does. Nothing is made until the node's first [WebViewNode.update].
     */
    fun node(parentHandle: Long, attach: (handle: Long) -> Unit, events: WebViewNodeEvents): WebViewNode

    /**
     * The webview's own loop, for a window loop that has to run it (WebKitGTK on X11): runs what
     * it has ready, and never waits. Does nothing where the system runs it itself.
     */
    fun pump() {}

    /**
     * What the webview's loop waits on, for a window loop that runs it: the descriptors to wait
     * on beside the window's own, and the longest the wait may be before the next [pump]. Null
     * where the system runs the loop itself.
     */
    fun poll(): WebViewPoll? = null
}

/**
 * What a webview's loop waits on this turn: [descriptors] to wake the window's wait when one is
 * readable (they are never read by the window), and [timeoutMillis], the longest the wait may be
 * before the loop has work of its own due (-1 for no limit).
 */
class WebViewPoll(val descriptors: IntArray, val timeoutMillis: Int)

/** The webview hosts of this process, and how many views are alive. */
object WebViewPlatform {
    /** Null in a renderer built without web content. */
    var hosts: WebViewHosts? = null

    /** How many `WebView` views are alive in the process: the window loop runs the webview's loop while any are. */
    var live: Int = 0
}

/**
 * The part of a window loop that belongs to webviews. While a view is alive the window's wait
 * also ends when one of the webview's descriptors is readable, is no longer than the webview's
 * next timer allows, and the webview's own loop runs every turn after it; with none alive the
 * wait is the window's alone, and the loop is what it was.
 */
object WebViewLoop {
    /** What the window waits on beside its own while no view is alive: nothing. */
    val noDescriptors: IntArray = IntArray(0)

    /**
     * The window's wait for this turn: calls [windowWait] with how long it may wait, given the
     * [frameMillis] it would wait otherwise, and the webview descriptors to wait on beside its
     * own. Asks the webview once, and not at all while no view is alive.
     */
    inline fun wait(frameMillis: Int, windowWait: (timeoutMillis: Long, descriptors: IntArray) -> Unit) {
        val poll = if (WebViewPlatform.live == 0) null else WebViewPlatform.hosts?.poll()
        if (poll == null) {
            windowWait(frameMillis.toLong(), noDescriptors)
        } else {
            val limit = poll.timeoutMillis
            windowWait((if (limit < 0) frameMillis else minOf(frameMillis, limit)).toLong(), poll.descriptors)
        }
    }

    /** Runs what the webview's loop has ready. Called once a turn, after the window's wait. */
    fun pump() {
        if (WebViewPlatform.live == 0) return
        WebViewPlatform.hosts?.pump()
    }
}

/**
 * A node whose view cannot be made, for [reason]: it draws its fallback and reports
 * WebViewUnavailable once, at its first settings. Commands do nothing, a script fails with its
 * request id, and a request cannot arrive.
 */
class UnavailableWebViewNode(private val reason: String, private val events: WebViewNodeEvents) : WebViewNode {
    private var reported = false
    override val showing: Boolean get() = false
    override var onShowingChanged: ((Boolean) -> Unit)? = null

    override fun update(next: WebViewSettings) {
        if (reported) return
        reported = true
        events.unavailable(reason)
    }

    override fun answer(requestId: Long, status: Int, mime: String, headers: Map<String, String>, body: ByteArray) {}
    override fun fail(requestId: Long) {}
    override fun expire() {}
    override fun evaluate(requestId: Long, script: String) {
        events.scriptResult(requestId, Result.failure(IllegalStateException(reason)))
    }
    override fun postMessage(json: String) {}
    override fun reload() {}
    override fun stop() {}
    override fun goBack() {}
    override fun goForward() {}
    override fun setZoom(factor: Double) {}
    override fun focus(forward: Boolean?) {}
    override fun dispose() {}
}

/**
 * The view for a `WebView` node in [window]: the platform's, or one that reports why there is
 * none (a renderer built without web content, a window with no native view slot, a closed one).
 */
fun webViewNode(window: NativeViewWindow?, attach: (handle: Long) -> Unit, events: WebViewNodeEvents): WebViewNode {
    val hosts = WebViewPlatform.hosts
        ?: return UnavailableWebViewNode("this renderer was built without web content", events)
    if (window == null) return UnavailableWebViewNode("this window has no native view slot", events)
    if (window.parentHandle == 0L) return UnavailableWebViewNode("the window is closed", events)
    return hosts.node(window.parentHandle, attach, events)
}

/**
 * The folder a named profile keeps its cookies and storage in, under [root]. The name is the
 * application's; anything in it that could leave the root or is not portable in a folder name
 * becomes `_`.
 */
fun webViewProfileDirectory(root: String?, profile: String?): String? {
    if (root == null || profile.isNullOrEmpty()) return null
    val safe = buildString {
        for (c in profile) append(if (c.isLetterOrDigit() || c == '-' || c == '_') c else '_')
    }.let { if (it.all { c -> c == '_' }) "profile" else it }
    val separator = if (root.contains('\\') && !root.contains('/')) '\\' else '/'
    return root.trimEnd('/', '\\') + separator + safe
}


/**
 * A `WebView` node: a native view slot whose view the renderer makes from [settings]. Until the
 * view is ready, when it cannot be made, and after its content process ended, [fallback] (the
 * node's children) is drawn in its place. [onNode] receives the view the node's commands go to,
 * and null when the node leaves.
 *
 * [focus] is the last `FocusNativeView` for the node (true into the page, false back to the
 * scene, null before one came), and [focusRevision] makes a second request of the same kind a
 * new one.
 */
@Composable
internal fun HostWebView(
    nodeId: Int,
    modifier: Modifier,
    settings: WebViewSettings,
    visible: Boolean,
    events: WebViewNodeEvents,
    onNode: (WebViewNode?) -> Unit,
    focus: Boolean? = null,
    focusRevision: Long = 0L,
    fallback: @Composable BoxScope.() -> Unit,
) {
    val views = LocalNativeViews.current
    val window = LocalNativeViewWindow.current
    var showing by remember { mutableStateOf(false) }
    val node = remember(nodeId, window) {
        webViewNode(window, { handle -> views?.attach(nodeId, handle) }, events)
            .also { it.onShowingChanged = { value -> showing = value } }
    }
    DisposableEffect(views, node) {
        views?.enter(nodeId)
        onNode(node)
        onDispose {
            onNode(null)
            node.dispose()
            views?.leave(nodeId)
        }
    }
    DisposableEffect(node, settings) {
        node.update(settings)
        onDispose { }
    }
    DisposableEffect(views, nodeId, visible, showing) {
        views?.setWantsVisible(nodeId, visible && showing)
        onDispose { }
    }
    LaunchedEffect(views, node, focus, focusRevision) {
        when (focus) {
            null -> Unit
            // The slot moves the window's keyboard focus to the view, and the page puts it
            // where it last was.
            true -> {
                views?.focusView(nodeId, true)
                node.focus(null)
            }
            false -> views?.focusView(nodeId, false)
        }
    }
    LaunchedEffect(node) {
        while (true) {
            delay(1_000)
            node.expire()
        }
    }
    Box(modifier.onGloballyPositioned { coordinates -> views?.positioned(nodeId, coordinates) }) {
        if (!showing) fallback()
    }
}

/** The systems whose folders [webViewProfileRoot] knows. */
enum class WebViewDataLayout { MacOs, Ios, Linux, Windows }

/**
 * The folder named webview profiles live in: under the application's data folder, in a
 * `webview` folder of their own. Null where the environment names no data folder.
 */
fun webViewProfileRoot(layout: WebViewDataLayout, application: String, environment: (String) -> String?): String? {
    val home = environment("HOME")?.takeIf { it.startsWith("/") }
    return when (layout) {
        WebViewDataLayout.MacOs -> home?.let { "$it/Library/Application Support/$application/webview" }
        // The home of an iOS application is its own container already.
        WebViewDataLayout.Ios -> home?.let { "$it/Library/Application Support/webview" }
        WebViewDataLayout.Linux -> {
            val data = environment("XDG_DATA_HOME")?.takeIf { it.startsWith("/") } ?: home?.let { "$it/.local/share" }
            data?.let { "$it/$application/webview" }
        }
        WebViewDataLayout.Windows ->
            environment("LOCALAPPDATA")?.takeIf { it.isNotEmpty() }?.let { "$it\\$application\\webview" }
    }
}
