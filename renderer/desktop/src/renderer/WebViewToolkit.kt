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
import org.thisisthepy.compose.window.WebViewState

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
internal abstract class ToolkitWebViewHosts : WebViewHosts {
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

    /** The nodes made over each window's host, so the window can take them down with it. */
    private val nodes = LinkedHashMap<Long, MutableList<WebViewNodeController>>()

    /**
     * Ends what a platform host holds once its window is gone: its context, its loop. Called
     * by [releaseWindow] after every view of the window was destroyed. Does nothing by default.
     */
    protected open fun closeHost(host: WebViewHost) {}

    /**
     * The window whose native view slot has [parentHandle] is gone (an Android Activity that
     * is destroyed, a closed desktop window): every view made in it is destroyed, its open
     * requests end, and its host is dropped, so nothing keeps the window or its context alive.
     * A node of a later window with the same handle makes a new host.
     */
    fun releaseWindow(parentHandle: Long) {
        nodes.remove(parentHandle)?.toList()?.forEach { it.dispose() }
        val host = made.remove(parentHandle)?.getOrNull() ?: return
        closeHost(host)
    }

    /** The window's host, made once, or why it could not be. */
    fun hostFor(parentHandle: Long): Result<WebViewHost> = made.getOrPut(parentHandle) {
        try {
            Result.success(makeHost(parentHandle))
        } catch (error: Throwable) {
            Result.failure(error)
        }
    }

    override fun node(parentHandle: Long, attach: (handle: Long) -> Unit, events: WebViewNodeEvents): WebViewNode {
        lateinit var controller: WebViewNodeController
        controller = WebViewNodeController(
            host = { hostFor(parentHandle) },
            attach = attach,
            events = events,
            profileDirectory = ::profileDirectory,
            clockMillis = ::monotonicMillis,
            slotHandle = ::slotHandle,
            releaseSlotHandle = ::releaseSlotHandle,
            onDisposed = { nodes[parentHandle]?.remove(controller) },
        )
        nodes.getOrPut(parentHandle) { ArrayList() } += controller
        return controller
    }
}

/**
 * One `WebView` node's view: made from its settings, attached to the slot when ready, loaded
 * again when its content changes, made again when anything else does, and taken down with the
 * node. Every call is on the window's thread.
 *
 * [attach] puts a ready view's handle into the node's slot (0 takes it out); [events] hears
 * what the page does.
 */
internal class WebViewNodeController internal constructor(
    private val host: () -> Result<WebViewHost>,
    private val attach: (handle: Long) -> Unit,
    private val events: WebViewNodeEvents,
    private val profileDirectory: (String?) -> String?,
    private val clockMillis: () -> Long,
    private val slotHandle: (WebView) -> Long,
    private val releaseSlotHandle: (Long) -> Unit,
    private val onDisposed: () -> Unit = {},
) : WebViewNode {
    /** A controller over [host], for a renderer that has its host already (and for tests). */
    constructor(
        host: WebViewHost,
        attach: (handle: Long) -> Unit,
        events: WebViewNodeEvents,
        profileRoot: String? = null,
        clockMillis: () -> Long = ::monotonicMillis,
    ) : this(
        { Result.success(host) }, attach, events, { webViewProfileDirectory(profileRoot, it) }, clockMillis,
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
            !next.sameViewAs(current) -> makeAgain(next)
            !next.sameContentAs(current) -> when (view.state) {
                // A view being made drops a load, so [Listener.onReady] does this one.
                WebViewState.Creating -> Unit
                WebViewState.Ready -> load(view, next)
                WebViewState.Gone -> makeAgain(next)
            }
        }
    }

    /** A new view in place of the one there is: what a view is made with changed, or its page's process ended. */
    private fun makeAgain(settings: WebViewSettings) {
        takeDown()
        make(settings)
    }

    /** The origins the content now set may go to with no handler; the view's listener reads them. */
    private var origins = WebViewOrigins(emptySet())

    /** The settings whose content the view was last asked to show, by making it or by a load. */
    private var asked: WebViewSettings? = null

    private fun load(view: WebView, settings: WebViewSettings) {
        asked = settings
        // The content changed: what is the application's own is read from the new content.
        origins = ownOrigins(settings)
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
        origins = ownOrigins(settings)
        asked = settings
        view = try {
            host.create(config, Listener(made, settings.fileRoot))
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
        // The Host decides: a release profile sends false. The renderer cannot see the
        // application's build profile, so it takes the value as it comes.
        devTools = settings.devTools,
        userAgentSuffix = settings.userAgentSuffix,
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

    /**
     * The Host's answer to request [requestId]. Dropped when the page gave up on it or it was
     * answered. [mime] becomes the `Content-Type` unless [headers] name one themselves.
     */
    override fun answer(requestId: Long, status: Int, mime: String, headers: Map<String, String>, body: ByteArray) {
        val request = pending.remove(requestId) ?: return
        val all = LinkedHashMap<String, String>()
        if (mime.isNotEmpty() && headers.keys.none { it.equals("Content-Type", ignoreCase = true) }) {
            all["Content-Type"] = mime
        }
        all.putAll(headers)
        request.reply.respond(status, all, body)
    }

    /** The Host failed request [requestId]: the page sees a network error. */
    override fun fail(requestId: Long) {
        pending.remove(requestId)?.reply?.fail()
    }

    /**
     * Ends every request nobody answered in time as a network error, the same end as a failed
     * one, so a page never waits on a Host that lost track of one. The Host hears that the
     * request is closed, and an answer it sends after is dropped. Called by the node on a timer.
     */
    override fun expire() {
        if (pending.isEmpty()) return
        val now = clockMillis()
        val due = pending.filterValues { it.deadline <= now }.keys
        for (id in due) {
            val request = pending.remove(id) ?: continue
            request.reply.fail()
            events.resourceCancelled(id)
        }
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
        val settings = settings ?: return
        // A view whose page's process ended never answers again, so the page opens in a new one.
        if (view.state == WebViewState.Gone) makeAgain(settings) else view.reload()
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
        onDisposed()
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

    private inner class Listener(
        private val made: Int,
        private val fileRoot: String?,
    ) : WebViewListener {
        private val current: Boolean get() = made == generation

        override fun onReady(view: WebView) {
            if (!current) return
            attachedHandle = slotHandle(view)
            attach(attachedHandle)
            setShowing(true)
            val wanted = settings ?: return
            if (asked?.sameContentAs(wanted) != true) load(view, wanted)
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
            if (!current) return NavigationDecision.Allow
            // A `file:` URL opens only under the file root, whoever asks and whatever a
            // handler says: no other folder is the page's to read.
            val file = isFileUrl(url)
            if (!isMainFrame) {
                return if (file && !isUnderFileRoot(url, fileRoot)) NavigationDecision.Deny else NavigationDecision.Allow
            }
            val verdict = events.navigationStarting(url, userInitiated)
            if (file && !isUnderFileRoot(url, fileRoot)) return NavigationDecision.Deny
            return when (verdict) {
                WebNavigationVerdict.Consumed -> NavigationDecision.Deny
                WebNavigationVerdict.Allowed -> NavigationDecision.Allow
                WebNavigationVerdict.NoHandler ->
                    if (file || isOwnNavigation(url, origins, settings?.url)) NavigationDecision.Allow else NavigationDecision.Deny
            }
        }

        override fun onNewWindowRequested(url: String) {
            // The toolkit's hosts do not say who asked for the window.
            if (current) events.newWindowRequested(url, userInitiated = false)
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
        /** How long a custom-scheme request waits for the Host before it ends as a network error. */
        const val RESOURCE_TIMEOUT_MILLIS = 30_000L
    }
}

/**
 * Whether a page may go to [url] with no handler to ask: the application's own origins, the
 * address the application set as the node's content ([configured]), and the pages a view
 * starts on before anything loads. A `file:` URL is not decided here: it opens only under the
 * node's file root ([isUnderFileRoot]).
 *
 * The configured address is named apart from the origins because not every address has an
 * origin: a `data:` page has none, and WebKit asks about the load the application itself
 * started as it asks about any other. The system may have escaped characters the application
 * wrote plainly, so the two are compared with their escapes decoded.
 */
internal fun isOwnNavigation(url: String, origins: WebViewOrigins, configured: String? = null): Boolean {
    val lower = url.lowercase()
    if (lower.startsWith("file:")) return false
    if (lower == "about:blank" || lower.startsWith("about:blank#") || lower.startsWith("about:srcdoc")) return true
    if (configured != null && !isFileUrl(configured) && sameAddress(url, configured)) return true
    return origins.isOwn(url)
}

private fun sameAddress(a: String, b: String): Boolean = (percentDecode(a) ?: a) == (percentDecode(b) ?: b)

private val clockStart = TimeSource.Monotonic.markNow()

/** Milliseconds on a clock that only moves forward, for request deadlines. */
internal fun monotonicMillis(): Long = clockStart.elapsedNow().inWholeMilliseconds

/** Whether [url] is a `file:` URL. */
internal fun isFileUrl(url: String): Boolean = url.length >= 5 && url.regionMatches(0, "file:", 0, 5, ignoreCase = true)

/**
 * Whether the `file:` URL [url] names a file inside the folder [root]. Null or empty [root]
 * opens nothing. The URL's path is percent-decoded and its `.` and `..` steps are resolved
 * before it is compared, so a path cannot climb out of the root; a URL naming another machine
 * (`file://server/share`) is never inside it.
 */
internal fun isUnderFileRoot(url: String, root: String?): Boolean {
    if (root.isNullOrEmpty() || !isFileUrl(url)) return false
    var rest = url.substring(5).substringBefore('#').substringBefore('?')
    if (rest.startsWith("//")) {
        rest = rest.substring(2)
        val slash = rest.indexOf('/')
        val host = if (slash < 0) rest else rest.substring(0, slash)
        if (host.isNotEmpty() && !host.equals("localhost", ignoreCase = true)) return false
        rest = if (slash < 0) "/" else rest.substring(slash)
    }
    val decoded = percentDecode(rest) ?: return false
    // `/C:/dir` is a Windows path whose drive the URL put after a slash.
    val windowsUrl = decoded.length >= 3 && decoded[0] == '/' && decoded[1].isLetter() && decoded[2] == ':'
    val path = normalisedPath(if (windowsUrl) decoded.substring(1) else decoded) ?: return false
    val folder = normalisedPath(root) ?: return false
    val windows = folder.length >= 2 && folder[1] == ':'
    val prefix = if (folder.endsWith('/')) folder else "$folder/"
    return if (windows) {
        path.startsWith(prefix, ignoreCase = true) || path.equals(folder, ignoreCase = true)
    } else {
        path.startsWith(prefix) || path == folder
    }
}

/** [path] with `\` as `/`, its `.` and `..` steps resolved; null where `..` climbs past the top. */
private fun normalisedPath(path: String): String? {
    val forward = path.replace('\\', '/')
    val drive = if (forward.length >= 2 && forward[1] == ':' && forward[0].isLetter()) forward.substring(0, 2) else ""
    val body = forward.substring(drive.length)
    if (!body.startsWith("/")) return null
    val steps = ArrayList<String>()
    for (step in body.split('/')) {
        when (step) {
            "", "." -> Unit
            ".." -> if (steps.isEmpty()) return null else steps.removeAt(steps.size - 1)
            else -> steps += step
        }
    }
    return drive + "/" + steps.joinToString("/")
}

/** [text] with its `%XX` escapes decoded as UTF-8; null where an escape is broken or the bytes are not UTF-8. */
private fun percentDecode(text: String): String? {
    if ('%' !in text) return text
    val bytes = ArrayList<Byte>(text.length)
    var index = 0
    while (index < text.length) {
        val c = text[index]
        if (c == '%') {
            if (index + 2 >= text.length) return null
            val value = text.substring(index + 1, index + 3).toIntOrNull(16) ?: return null
            bytes += value.toByte()
            index += 3
        } else {
            var end = index
            while (end < text.length && text[end] != '%') end++
            for (b in text.substring(index, end).encodeToByteArray()) bytes += b
            index = end
        }
    }
    return try {
        bytes.toByteArray().decodeToString(throwOnInvalidSequence = true)
    } catch (error: Exception) {
        null
    }
}
