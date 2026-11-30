package dev.darkpyonix.composerust.foundation

import androidx.compose.foundation.layout.Box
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
import org.thisisthepy.compose.window.NavigationDecision
import org.thisisthepy.compose.window.WebFocusDirection
import org.thisisthepy.compose.window.WebResourceHandler
import org.thisisthepy.compose.window.WebResourceReply
import org.thisisthepy.compose.window.WebResourceRequest
import org.thisisthepy.compose.window.WebView
import org.thisisthepy.compose.window.WebViewAvailability
import org.thisisthepy.compose.window.WebViewConfig
import org.thisisthepy.compose.window.WebViewHost
import org.thisisthepy.compose.window.WebViewListener
import org.thisisthepy.compose.window.WebViewOrigins

// A `WebView` node is a native view slot whose view the renderer makes itself, with the
// toolkit's webview host (WKWebView, WebView2, WebKitGTK), rather than one the Host made. The
// slot's placing, clipping, holes, hiding and focus are the `NativeView` slot's, unchanged; this
// file turns the node's settings into the toolkit's `WebViewConfig`, attaches the view once the
// toolkit says it is ready, and turns what the page does into reports for the Host.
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
    /** Asked for by the application; never granted in a release build. */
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
     * Windows: the folder of a Fixed Version WebView2 runtime the application ships, in place of
     * the installed Evergreen runtime. Unused where the webview is the system's.
     */
    val runtimeDirectory: String? = null,
) {
    /** Whether a change from [other] to this can be loaded into the same view. */
    internal fun sameViewAs(other: WebViewSettings): Boolean =
        copy(url = null, html = null, baseUrl = null) == other.copy(url = null, html = null, baseUrl = null)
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

    fun newWindowRequested(url: String)
    fun loadFinished(url: String, success: Boolean)
    fun titleChanged(title: String)

    /** One JSON text the page sent through `window.darkpyonix.postMessage`. */
    fun message(json: String)

    /** The page asked one of [WebViewSettings.schemes] for [url]; answered with [WebViewNodeController.answer]. */
    fun resourceRequested(requestId: Long, url: String, method: String, headers: Map<String, String>, body: ByteArray?)

    /** The page stopped waiting for [requestId]; an answer after this is dropped. */
    fun resourceCancelled(requestId: Long)

    /** The result of [WebViewNodeController.evaluate] for [requestId]: the completion value's JSON, or the error. */
    fun scriptResult(requestId: Long, result: Result<String>)

    /** Tab went past the page's last element ([forward]) or Shift+Tab past its first. */
    fun focusLeaving(forward: Boolean)

    /** The web content process ended; the node draws its fallback until the page loads again. */
    fun processGone(reason: String)
}

/**
 * How a renderer makes webviews. A renderer built with web content sets [WebViewPlatform.hosts]
 * before its Host starts; without it every `WebView` node draws its fallback and reports that
 * this renderer has no webview.
 */
interface WebViewHosts {
    /**
     * The webview host of the window whose native view slot has [parentHandle]. Called at the
     * window's first `WebView` node, never before, because making the host is what opens the
     * system's webview library.
     */
    fun host(parentHandle: Long): WebViewHost

    /** Where named profiles keep their cookies and storage, one folder each. Null keeps none. */
    val profileRoot: String?

    /**
     * The webview's own loop, for a window loop that has to run it (WebKitGTK on X11): runs what
     * it has ready, and never waits. Does nothing where the system runs it itself.
     */
    fun pump() {}

    /** The longest the window loop may wait before the next [pump], in milliseconds; -1 for no limit. */
    fun pumpTimeoutMillis(): Int = -1
}

/** The webview hosts of this process, and whether this is a release build. */
object WebViewPlatform {
    var hosts: WebViewHosts? = null

    /** A release build: no page gets developer tools, whatever the application asked. */
    var release: Boolean = true

    /** How many `WebView` views are alive in the process: the window loop runs the webview's loop while any are. */
    var live: Int = 0
        internal set
}

/**
 * The part of a window loop that belongs to webviews. While a view is alive the loop runs the
 * webview's own loop every turn and waits no longer than it allows; with none alive both are
 * nothing, and the loop is what it was.
 */
object WebViewLoop {
    /** How long the window may wait this turn, given the [frameMillis] it would wait otherwise. */
    fun waitMillis(frameMillis: Int): Int {
        if (WebViewPlatform.live == 0) return frameMillis
        val limit = WebViewPlatform.hosts?.pumpTimeoutMillis() ?: -1
        return if (limit < 0) frameMillis else minOf(frameMillis, limit)
    }

    /** Runs what the webview's loop has ready. Called once a turn, after the window's wait. */
    fun pump() {
        if (WebViewPlatform.live == 0) return
        WebViewPlatform.hosts?.pump()
    }
}

/** The webview hosts of one window, made at its first `WebView` node. */
internal class WindowWebViews(private val window: NativeViewWindow?) {
    private var made: WebViewHost? = null
    private var failure: String? = null

    /** The window's host, or why there is none. */
    fun host(): Result<WebViewHost> {
        made?.let { return Result.success(it) }
        failure?.let { return Result.failure(IllegalStateException(it)) }
        val hosts = WebViewPlatform.hosts
        val reason = when {
            hosts == null -> "this renderer was built without web content"
            window == null -> "this window has no native view slot"
            window.parentHandle == 0L -> "the window is closed"
            else -> null
        }
        if (reason != null) return Result.failure(IllegalStateException(reason))
        return try {
            val host = hosts!!.host(window!!.parentHandle)
            made = host
            Result.success(host)
        } catch (error: Throwable) {
            failure = error.message ?: error.toString()
            Result.failure(error)
        }
    }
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
 * One `WebView` node's view: made from its settings, attached to the slot when ready, loaded
 * again when its content changes, made again when anything else does, and taken down with the
 * node. Every call is on the window's thread.
 *
 * [attach] puts a ready view's handle into the node's slot (0 takes it out); [events] hears
 * what the page does.
 */
class WebViewNodeController internal constructor(
    private val host: () -> Result<WebViewHost>,
    private val attach: (handle: Long) -> Unit,
    private val events: WebViewNodeEvents,
    private val profileRoot: String?,
    private val release: Boolean,
    private val clockMillis: () -> Long,
) {
    /** A controller over [host], for a renderer that has its host already (and for tests). */
    constructor(
        host: WebViewHost,
        attach: (handle: Long) -> Unit,
        events: WebViewNodeEvents,
        profileRoot: String? = null,
        release: Boolean = true,
        clockMillis: () -> Long = { System.nanoTime() / 1_000_000 },
    ) : this({ Result.success(host) }, attach, events, profileRoot, release, clockMillis)

    private var settings: WebViewSettings? = null
    private var view: WebView? = null
    private var generation = 0
    private var reportedUnavailable = false
    private var counted = false

    /** Whether the page shows. False before the view is ready, when it cannot be made, and after its process ended. */
    var showing: Boolean = false
        private set

    /** Called when [showing] changes, for the node to swap its fallback for the view. */
    var onShowingChanged: ((Boolean) -> Unit)? = null

    private class Pending(val reply: WebResourceReply, val deadline: Long)

    private val pending = LinkedHashMap<Long, Pending>()
    private var nextRequest = 1L

    /** The node's settings now: makes the view the first time, loads or makes it again after. */
    fun update(next: WebViewSettings) {
        val current = settings
        settings = next
        val view = view
        when {
            current == null || view == null && !reportedUnavailable -> make(next)
            view == null -> Unit
            !next.sameViewAs(current) -> {
                takeDown()
                make(next)
            }
            next.url != current.url || next.html != current.html || next.baseUrl != current.baseUrl -> load(view, next)
        }
    }

    private fun load(view: WebView, settings: WebViewSettings) {
        when {
            settings.url != null -> view.loadUrl(settings.url)
            settings.html != null -> view.loadHtml(settings.html, settings.baseUrl)
            else -> view.loadUrl("about:blank")
        }
    }

    private fun unavailable(reason: String) {
        setShowing(false)
        if (reportedUnavailable) return
        reportedUnavailable = true
        events.unavailable(reason)
    }

    private fun make(settings: WebViewSettings) {
        val host = host().getOrElse { error ->
            unavailable(error.message ?: error.toString())
            return
        }
        when (val availability = host.availability) {
            is WebViewAvailability.Unavailable -> {
                unavailable(availability.reason)
                return
            }
            WebViewAvailability.Available -> Unit
        }
        val made = ++generation
        val config = try {
            configOf(settings)
        } catch (error: IllegalArgumentException) {
            unavailable(error.message ?: error.toString())
            return
        }
        val origins = ownOrigins(settings)
        view = try {
            host.create(config, Listener(made, origins))
        } catch (error: Throwable) {
            unavailable(error.message ?: error.toString())
            return
        }
        if (!counted) {
            counted = true
            WebViewPlatform.live++
        }
    }

    internal fun configOf(settings: WebViewSettings): WebViewConfig = WebViewConfig(
        url = settings.url,
        html = if (settings.url == null) settings.html else null,
        baseUrl = if (settings.url == null) settings.baseUrl else null,
        schemes = settings.schemes.associateWith { scheme -> WebResourceHandler { request, reply -> requested(request, reply) } },
        documentStartScripts = settings.documentStartScripts,
        profileDirectory = webViewProfileDirectory(profileRoot, settings.profile),
        devTools = settings.devTools && !release,
        userAgentSuffix = settings.userAgentSuffix,
        runtimeDirectory = settings.runtimeDirectory,
    )

    /** The origins a page may go to with no handler: the content's, the custom schemes, and the allowed list. */
    private fun ownOrigins(settings: WebViewSettings): WebViewOrigins {
        val origins = WebViewOrigins(settings.schemes.toSet())
        origins.loadedByApplication(settings.url)
        origins.loadedByApplication(settings.baseUrl)
        for (origin in settings.allowedOrigins) origins.loadedByApplication(origin)
        return origins
    }

    private fun requested(request: WebResourceRequest, reply: WebResourceReply) {
        val id = nextRequest++
        pending[id] = Pending(reply, clockMillis() + RESOURCE_TIMEOUT_MILLIS)
        request.onCancelled = {
            if (pending.remove(id) != null) events.resourceCancelled(id)
        }
        events.resourceRequested(id, request.url, request.method, request.headers, request.body)
    }

    /** The Host's answer to request [requestId]. Dropped when the page gave up on it or it was answered. */
    fun answer(requestId: Long, status: Int, mime: String, body: ByteArray) {
        val request = pending.remove(requestId) ?: return
        request.reply.respond(status, if (mime.isEmpty()) emptyMap() else mapOf("Content-Type" to mime), body)
    }

    /** The Host failed request [requestId]: the page sees a network error. */
    fun fail(requestId: Long) {
        pending.remove(requestId)?.reply?.fail()
    }

    /**
     * Closes every request nobody answered in time with a 404, so a page never waits on a Host
     * that lost track of one. Called by the node on a timer.
     */
    fun expire() {
        if (pending.isEmpty()) return
        val now = clockMillis()
        val due = pending.filterValues { it.deadline <= now }.keys
        for (id in due) pending.remove(id)?.reply?.respond(404, emptyMap(), ByteArray(0))
    }

    fun evaluate(requestId: Long, script: String) {
        val view = view
        if (view == null || !showing) {
            events.scriptResult(requestId, Result.failure(IllegalStateException("the page is not loaded")))
            return
        }
        view.evaluateJavaScript(script) { result -> events.scriptResult(requestId, result) }
    }

    fun postMessage(json: String) {
        view?.postMessage(json)
    }

    fun reload() {
        val view = view ?: return
        view.reload()
    }

    fun stop() {
        view?.stop()
    }

    fun goBack() {
        view?.goBack()
    }

    fun goForward() {
        view?.goForward()
    }

    fun setZoom(factor: Double) {
        view?.setZoom(factor)
    }

    /** Keyboard focus into the page: its first element when [forward], its last when not, or wherever it was. */
    fun focus(forward: Boolean?) {
        view?.focus(
            when (forward) {
                true -> WebFocusDirection.Next
                false -> WebFocusDirection.Previous
                null -> WebFocusDirection.Programmatic
            },
        )
    }

    /** The node left the tree: the view is detached, then destroyed, and every open request ends. */
    fun dispose() {
        takeDown()
        settings = null
    }

    private fun takeDown() {
        generation++
        val view = view
        this.view = null
        setShowing(false)
        if (view != null) {
            attach(0L)
            view.destroy()
        }
        for (request in pending.values) request.reply.fail()
        pending.clear()
        if (counted) {
            counted = false
            WebViewPlatform.live--
        }
    }

    private fun setShowing(value: Boolean) {
        if (showing == value) return
        showing = value
        onShowingChanged?.invoke(value)
    }

    private inner class Listener(private val made: Int, private val origins: WebViewOrigins) : WebViewListener {
        private val current: Boolean get() = made == generation

        override fun onReady(view: WebView) {
            if (!current) return
            attach(view.handle)
            setShowing(true)
        }

        override fun onFailed(reason: String) {
            if (!current) return
            view = null
            if (counted) {
                counted = false
                WebViewPlatform.live--
            }
            unavailable(reason)
        }

        override fun onNavigationStarting(url: String, isMainFrame: Boolean, userInitiated: Boolean): NavigationDecision {
            if (!current || !isMainFrame) return NavigationDecision.Allow
            return when (events.navigationStarting(url, userInitiated)) {
                WebNavigationVerdict.Consumed -> NavigationDecision.Deny
                WebNavigationVerdict.Allowed -> NavigationDecision.Allow
                WebNavigationVerdict.NoHandler ->
                    if (isOwnNavigation(url, origins)) NavigationDecision.Allow else NavigationDecision.Deny
            }
        }

        override fun onNewWindowRequested(url: String) {
            if (current) events.newWindowRequested(url)
        }

        override fun onLoadFinished(url: String, success: Boolean) {
            if (!current) return
            if (success) setShowing(true)
            events.loadFinished(url, success)
        }

        override fun onTitleChanged(title: String) {
            if (current) events.titleChanged(title)
        }

        override fun onMessage(json: String) {
            if (current) events.message(json)
        }

        override fun onFocusLeaving(direction: WebFocusDirection) {
            if (current) events.focusLeaving(direction != WebFocusDirection.Previous)
        }

        override fun onProcessGone(reason: String) {
            if (!current) return
            setShowing(false)
            events.processGone(reason)
        }
    }

    companion object {
        /** How long a custom-scheme request waits for the Host before it is closed with a 404. */
        const val RESOURCE_TIMEOUT_MILLIS = 30_000L
    }
}

/**
 * Whether a page may go to [url] with no handler to ask: the application's own origins, and
 * the pages a view starts on before anything loads. A `file:` URL never is, as no folder is
 * opened to the page.
 */
internal fun isOwnNavigation(url: String, origins: WebViewOrigins): Boolean {
    val lower = url.lowercase()
    if (lower.startsWith("file:")) return false
    if (lower == "about:blank" || lower.startsWith("about:blank#") || lower.startsWith("about:srcdoc")) return true
    return origins.isOwn(url)
}

/**
 * A `WebView` node: a native view slot whose view the renderer makes from [settings]. Until the
 * view is ready, when it cannot be made, and after its content process ended, [fallback] (the
 * node's children) is drawn in its place. [controller] receives the node's commands.
 */
@Composable
internal fun HostWebView(
    nodeId: Int,
    modifier: Modifier,
    settings: WebViewSettings,
    visible: Boolean,
    events: WebViewNodeEvents,
    onController: (WebViewNodeController?) -> Unit,
    fallback: @Composable () -> Unit,
) {
    val views = LocalNativeViews.current
    val window = LocalNativeViewWindow.current
    // The platform's hosts keep one per window; asking is what makes it, at the first node.
    val webViews = remember(window) { WindowWebViews(window) }
    var showing by remember { mutableStateOf(false) }
    val controller = remember(nodeId, webViews) {
        WebViewNodeController(
            host = { webViews.host() },
            attach = { handle -> views?.attach(nodeId, handle) },
            events = events,
            profileRoot = WebViewPlatform.hosts?.profileRoot,
            release = WebViewPlatform.release,
            clockMillis = { System.nanoTime() / 1_000_000 },
        ).also { it.onShowingChanged = { value -> showing = value } }
    }
    DisposableEffect(views, nodeId) {
        views?.enter(nodeId)
        onController(controller)
        onDispose {
            onController(null)
            controller.dispose()
            views?.leave(nodeId)
        }
    }
    DisposableEffect(controller, settings) {
        controller.update(settings)
        onDispose { }
    }
    DisposableEffect(views, nodeId, visible, showing) {
        views?.setWantsVisible(nodeId, visible && showing)
        onDispose { }
    }
    LaunchedEffect(controller) {
        while (true) {
            delay(1_000)
            controller.expire()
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
