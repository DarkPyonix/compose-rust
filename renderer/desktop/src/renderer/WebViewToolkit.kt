package dev.darkpyonix.composerust.foundation

import kotlin.time.TimeSource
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

// The `WebView` node over the toolkit's webview host (org.thisisthepy.compose.window): a node's
// settings become a `WebViewConfig`, the view is attached to the node's native view slot once
// the toolkit says it is ready, and what the page does becomes reports for the Host.
//
// Only a renderer built with web content carries this file: the build copies it into the
// module beside the platform's hosts (scripts/webview-variant.sh). The desktop module keeps it
// in its sources for its tests; nothing reaches it there unless the hosts are installed.

/**
 * The [WebViewHosts] of a platform over the toolkit's [WebViewHost]: one host per window, made
 * at the window's first `WebView` node, and a [WebViewNodeController] for each node.
 */
abstract class ToolkitWebViewHosts : WebViewHosts {
    private val made = LinkedHashMap<Long, Result<WebViewHost>>()

    /** Makes the host of the window whose native view slot has [parentHandle]; opens the system's webview library. */
    protected abstract fun makeHost(parentHandle: Long): WebViewHost

    /** Where named profiles keep their cookies and storage, one folder each. Null keeps none. */
    abstract val profileRoot: String?

    /**
     * What the toolkit is given for a node's named [profile]: a folder under [profileRoot] on
     * the desktop and on iOS, null (the view's own store) for none.
     */
    open fun profileDirectory(profile: String?): String? = webViewProfileDirectory(profileRoot, profile)

    /** The hosts made so far, for a platform whose loop pumps them. */
    protected val hosts: List<WebViewHost> get() = made.values.mapNotNull { it.getOrNull() }

    /**
     * The handle the native view slot takes for a ready [view]. The view's own handle where the
     * slot takes the platform's view handle (an `NSView*`, an `HWND`, an X window); Android
     * registers the `View` with its slot first.
     */
    open fun slotHandle(view: WebView): Long = view.handle

    /** The slot no longer needs [handle]. */
    open fun releaseSlotHandle(handle: Long) {}

    /** The window's host, made once, or why it could not be. */
    fun hostFor(parentHandle: Long): Result<WebViewHost> = made.getOrPut(parentHandle) {
        try {
            Result.success(makeHost(parentHandle))
        } catch (error: Throwable) {
            Result.failure(error)
        }
    }

    override fun node(parentHandle: Long, attach: (handle: Long) -> Unit, events: WebViewNodeEvents): WebViewNode =
        WebViewNodeController(
            host = { hostFor(parentHandle) },
            attach = attach,
            events = events,
            profileDirectory = ::profileDirectory,
            release = WebViewPlatform.release,
            clockMillis = ::monotonicMillis,
            slotHandle = ::slotHandle,
            releaseSlotHandle = ::releaseSlotHandle,
        )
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
    private val profileDirectory: (String?) -> String?,
    private val release: Boolean,
    private val clockMillis: () -> Long,
    private val slotHandle: (WebView) -> Long,
    private val releaseSlotHandle: (Long) -> Unit,
) : WebViewNode {
    /** A controller over [host], for a renderer that has its host already (and for tests). */
    constructor(
        host: WebViewHost,
        attach: (handle: Long) -> Unit,
        events: WebViewNodeEvents,
        profileRoot: String? = null,
        release: Boolean = true,
        clockMillis: () -> Long = ::monotonicMillis,
    ) : this(
        { Result.success(host) }, attach, events, { webViewProfileDirectory(profileRoot, it) }, release, clockMillis,
        { it.handle }, {},
    )

    private var settings: WebViewSettings? = null
    private var view: WebView? = null
    private var generation = 0
    private var reportedUnavailable = false
    private var counted = false

    override var showing: Boolean = false
        private set

    override var onShowingChanged: ((Boolean) -> Unit)? = null

    /** The slot handle the ready view was attached with, released when it is taken down. */
    private var attachedHandle = 0L

    private class Pending(val reply: WebResourceReply, val deadline: Long)

    private val pending = LinkedHashMap<Long, Pending>()
    private var nextRequest = 1L

    /** The node's settings now: makes the view the first time, loads or makes it again after. */
    override fun update(next: WebViewSettings) {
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
        profileDirectory = profileDirectory(settings.profile),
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
    override fun answer(requestId: Long, status: Int, mime: String, body: ByteArray) {
        val request = pending.remove(requestId) ?: return
        request.reply.respond(status, if (mime.isEmpty()) emptyMap() else mapOf("Content-Type" to mime), body)
    }

    /** The Host failed request [requestId]: the page sees a network error. */
    override fun fail(requestId: Long) {
        pending.remove(requestId)?.reply?.fail()
    }

    /**
     * Closes every request nobody answered in time with a 404, so a page never waits on a Host
     * that lost track of one. Called by the node on a timer.
     */
    override fun expire() {
        if (pending.isEmpty()) return
        val now = clockMillis()
        val due = pending.filterValues { it.deadline <= now }.keys
        for (id in due) pending.remove(id)?.reply?.respond(404, emptyMap(), ByteArray(0))
    }

    override fun evaluate(requestId: Long, script: String) {
        val view = view
        if (view == null || !showing) {
            events.scriptResult(requestId, Result.failure(IllegalStateException("the page is not loaded")))
            return
        }
        view.evaluateJavaScript(script) { result -> events.scriptResult(requestId, result) }
    }

    override fun postMessage(json: String) {
        view?.postMessage(json)
    }

    override fun reload() {
        val view = view ?: return
        view.reload()
    }

    override fun stop() {
        view?.stop()
    }

    override fun goBack() {
        view?.goBack()
    }

    override fun goForward() {
        view?.goForward()
    }

    override fun setZoom(factor: Double) {
        view?.setZoom(factor)
    }

    /** Keyboard focus into the page: its first element when [forward], its last when not, or wherever it was. */
    override fun focus(forward: Boolean?) {
        view?.focus(
            when (forward) {
                true -> WebFocusDirection.Next
                false -> WebFocusDirection.Previous
                null -> WebFocusDirection.Programmatic
            },
        )
    }

    /** The node left the tree: the view is detached, then destroyed, and every open request ends. */
    override fun dispose() {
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
            if (attachedHandle != 0L) releaseSlotHandle(attachedHandle)
            attachedHandle = 0L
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
            attachedHandle = slotHandle(view)
            attach(attachedHandle)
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

private val clockStart = TimeSource.Monotonic.markNow()

/** Milliseconds on a clock that only moves forward, for request deadlines. */
internal fun monotonicMillis(): Long = clockStart.elapsedNow().inWholeMilliseconds
