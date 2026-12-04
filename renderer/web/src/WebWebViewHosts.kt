@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package dev.darkpyonix.composerust.ui.platform

import dev.darkpyonix.composerust.foundation.WebNavigationVerdict
import dev.darkpyonix.composerust.foundation.WebViewHosts
import dev.darkpyonix.composerust.foundation.WebViewNode
import dev.darkpyonix.composerust.foundation.WebViewNodeEvents
import dev.darkpyonix.composerust.foundation.WebViewPlatform
import dev.darkpyonix.composerust.foundation.WebViewSettings

// The web's `WebView`: an `<iframe>` the renderer makes in the page and places in the native
// view slot of [WebNativeViewWindow], like any element the Host registers there.
//
// The browser's same-origin rule splits what the renderer can do into two kinds of document.
// A document of the page's own origin (`html` through `srcdoc`, an app scheme URL the service
// worker serves, a `url` on the page's origin) is reachable: the renderer puts the bridge and
// the document start scripts in front of it, sees its navigations through the Navigation API,
// its title, its `window.open`, evaluates scripts in it and gives the application its
// shortcuts first. A document of another origin is not reachable at all: it gets no bridge and
// no scripts, its navigations are not seen, its load always reports success, its title is never
// read, a script sent to it fails with "cross-origin document", and it talks to the
// application only through `window.parent.postMessage({ darkpyonix: json }, '*')` from an
// origin the application allows. The sandbox (`allow-scripts allow-same-origin allow-forms`)
// keeps any document from moving the top page or opening a window.
//
// App schemes (`app://host/path`) are served under the page's own origin at
// `<page folder>/__compose_rust/<scheme>/<node>/host/path` by a service worker
// (`compose-rust-webview-sw.js`), which hands each request to this page over a
// `MessageChannel`. A `url` on the page's own origin is loaded through the same worker at
// `<page folder>/__compose_rust/-/<node>/path`, which fetches it and puts the bridge and the
// start scripts in front of the document's own scripts. `<node>` is a key of the node, so a
// request reaches the node whose frame made it and no other. That is the page talking to its
// own worker; the Host and the renderer still call each other directly. A page that cannot
// have a service worker (not HTTPS and not localhost, or the browser refuses one) cannot serve
// app schemes, and a node that names any reports `WebViewUnavailable("service worker
// unavailable")`: the only time a web node is unavailable. Such a page still loads a `url` of
// its own origin directly, and the bridge and start scripts arrive at the document's load.
//
// Nothing here ever reports a lost content process (the browser does not say), and
// `dev_tools`, `profile` and `user_agent_suffix` do nothing: the browser's developer tools and
// storage are the browser's, and a page cannot change its user agent. `file://` is always
// blocked, whatever `file_root` says.

/** The service worker that answers app scheme URLs for the page, or the page's lack of one. */
internal interface AppSchemeWorker {
    /** Calls [ready] once app scheme URLs reach the page, or [failed] if they never can. */
    fun start(ready: () -> Unit, failed: () -> Unit)

    /** The absolute URL app scheme URLs live under, ending in `/`. */
    val prefix: String
}

/** The page's own service worker, registered at the first node that names an app scheme. */
internal object BrowserAppSchemeWorker : AppSchemeWorker {
    private const val SCRIPT = "compose-rust-webview-sw.js"
    private const val IDLE = 0
    private const val PENDING = 1
    private const val READY = 2
    private const val FAILED = 3

    private var state = IDLE
    private val waiting = ArrayList<Pair<() -> Unit, () -> Unit>>()

    override val prefix: String by lazy { appSchemePrefix() }

    override fun start(ready: () -> Unit, failed: () -> Unit) {
        when (state) {
            READY -> ready()
            FAILED -> failed()
            else -> {
                waiting += ready to failed
                if (state == IDLE) {
                    state = PENDING
                    WebViewWorkerRouter.install()
                    registerAppSchemeWorker(SCRIPT, { settle(READY) }, { settle(FAILED) })
                }
            }
        }
    }

    private fun settle(to: Int) {
        if (state != PENDING) return
        state = to
        val callers = waiting.toList()
        waiting.clear()
        for ((ready, failed) in callers) if (to == READY) ready() else failed()
    }
}

/**
 * The webviews of one page: one `<iframe>` per `WebView` node, placed through [window].
 * [worker] serves app schemes and [now] is the clock the 30 second answer limit is measured on;
 * a test puts its own of both.
 */
internal class WebWebViewHosts(
    private val window: WebNativeViewWindow,
    private val worker: AppSchemeWorker = BrowserAppSchemeWorker,
    private val now: () -> Double = ::webNowMillis,
) : WebViewHosts {
    override fun node(parentHandle: Long, attach: (handle: Long) -> Unit, events: WebViewNodeEvents): WebViewNode =
        WebIframeNode(window, worker, now, attach, events)
}

/**
 * Routes the service worker's requests to the node they belong to. Every mapped URL carries the
 * key of the node whose `<iframe>` it is under, and the worker asks each window it serves for
 * that key: only the page holding the node claims it.
 */
internal object WebViewWorkerRouter {
    private val nodes = LinkedHashMap<String, WebIframeNode>()
    private val claims = HashMap<Int, WebIframeNode>()
    private var installed = false

    fun install() {
        if (installed) return
        installed = true
        installWorkerDispatcher(::claim, ::serve, ::cancel, ::drop)
    }

    fun add(node: WebIframeNode) {
        install()
        nodes[node.nodeKey] = node
    }

    fun remove(node: WebIframeNode) {
        if (nodes[node.nodeKey] === node) nodes.remove(node.nodeKey)
        claims.entries.removeAll { it.value === node }
    }

    private fun claim(ticket: Int, nodeKey: String): Int {
        val node = nodes[nodeKey] ?: return 0
        if (!node.claims()) return 0
        claims[ticket] = node
        return 1
    }

    private fun serve(ticket: Int) {
        val node = claims.remove(ticket)
        if (node == null) {
            workerReplyFail(ticket)
            return
        }
        node.workerRequest(ticket)
    }

    private fun cancel(ticket: Int) {
        for (node in nodes.values) node.workerCancelled(ticket)
    }

    private fun drop(ticket: Int) {
        claims.remove(ticket)
    }
}

/** One `WebView` node's `<iframe>`. Every call is on the page's thread. */
internal class WebIframeNode(
    private val window: WebNativeViewWindow,
    private val worker: AppSchemeWorker,
    private val now: () -> Double,
    private val attach: (handle: Long) -> Unit,
    private val events: WebViewNodeEvents,
) : WebViewNode {
    private class Pending(val ticket: Int, val started: Double, val document: Boolean, val url: String)

    /** The key this node's mapped URLs carry, so the worker's requests come to it and no other node. */
    val nodeKey: String = webRandomKey()

    private var settings: WebViewSettings? = null
    private var applied: WebViewSettings? = null
    private var frame: JsAny? = null
    private var handle = 0L
    private var unavailable = false
    private var waitingForWorker = false
    private var workerState = WORKER_UNKNOWN
    private var disposed = false
    private var loadedUrl = ""
    private var failedDocument: String? = null
    private val pending = LinkedHashMap<Long, Pending>()
    private val origins = LinkedHashSet<String>()

    override var showing: Boolean = false
        private set(value) {
            if (field == value) return
            field = value
            onShowingChanged?.invoke(value)
        }

    override var onShowingChanged: ((Boolean) -> Unit)? = null

    /** The node's wrapper element (sentinels and `<iframe>`), for a test to look into. */
    internal val element: JsAny? get() = frame

    override fun update(next: WebViewSettings) {
        if (disposed || unavailable) return
        settings = next
        if (waitingForWorker) return
        if (workerState == WORKER_UNKNOWN && needsWorker(next)) {
            // App schemes, and the start scripts of a document of the page's origin, go
            // through the service worker: it has to be there before anything loads.
            waitingForWorker = true
            worker.start(
                ready = { workerSettled(WORKER_READY) },
                failed = { workerSettled(WORKER_FAILED) },
            )
            return
        }
        applySettings(next)
    }

    private fun workerSettled(state: Int) {
        workerState = state
        waitingForWorker = false
        if (disposed || unavailable) return
        settings?.let { applySettings(it) }
    }

    private fun needsWorker(next: WebViewSettings): Boolean =
        next.schemes.isNotEmpty() || (next.html == null && next.url?.let { isPageOrigin(it) } == true)

    private fun applySettings(next: WebViewSettings) {
        if (next.schemes.isNotEmpty() && workerState == WORKER_FAILED) {
            teardown()
            unavailable = true
            showing = false
            events.unavailable("service worker unavailable")
            return
        }
        val previous = applied
        applied = next
        if (frame != null && previous != null) {
            if (sameFrame(previous, next)) {
                if (previous.url != next.url || previous.html != next.html || previous.baseUrl != next.baseUrl) load(next)
                return
            }
            teardown()
        }
        build(next)
    }

    /**
     * Whether [next] can stay in the same `<iframe>`. Only what the web reads when it makes one
     * counts: developer tools, the profile and the user agent suffix do nothing here, so a change
     * to them neither makes the frame again nor loses the page. The file root does nothing
     * either: no folder opens a file on the web.
     */
    private fun sameFrame(previous: WebViewSettings, next: WebViewSettings): Boolean =
        previous.documentStartScripts == next.documentStartScripts &&
            previous.schemes == next.schemes &&
            previous.allowedOrigins == next.allowedOrigins

    private fun build(next: WebViewSettings) {
        origins.clear()
        for (origin in next.allowedOrigins) originOf(origin)?.let { origins += it }
        val created = createWebFrame(::onFrame, prelude(next))
        frame = created
        WebViewWorkerRouter.add(this)
        WebViewPlatform.live += 1
        load(next)
        handle = window.adopt(created)
        attach(handle)
        showing = true
    }

    private fun teardown() {
        val old = frame ?: return
        cancelAll()
        frame = null
        disposeWebFrame(old)
        WebViewWorkerRouter.remove(this)
        WebViewPlatform.live -= 1
        attach(0L)
        window.release(handle)
        handle = 0L
        showing = false
    }

    private fun load(next: WebViewSettings) {
        val target = frame ?: return
        cancelAll()
        failedDocument = null
        val url = next.url
        val html = next.html
        val page = pageOrigin()
        if (html != null && url == null) {
            if (page.isNotEmpty()) origins += page
            loadedUrl = next.baseUrl ?: "about:srcdoc"
            webFrameSetSrcdoc(target, srcdoc(html, next.baseUrl, prelude(next)))
            return
        }
        if (url == null) return
        if (isFileUrl(url)) {
            // No folder makes a file reachable from a page, whatever the file root says: the
            // frame keeps what it had.
            loadedUrl = url
            events.loadFinished(url, false)
            return
        }
        val scheme = schemeOf(url)
        val src = when {
            scheme != null && scheme in next.schemes -> {
                if (page.isNotEmpty()) origins += page
                mapScheme(url)
            }
            isPageOrigin(url) && workerState == WORKER_READY -> {
                origins += page
                mapPageOrigin(url)
            }
            else -> {
                originOf(url)?.let { origins += it }
                url
            }
        }
        loadedUrl = url
        webFrameSetSrc(target, src)
    }

    /** The bridge and the document start scripts, as the HTML put in front of a same-origin document. */
    private fun prelude(next: WebViewSettings): String {
        val out = StringBuilder()
        out.append("<script>").append(BRIDGE_PRELUDE).append("</script>")
        for (script in next.documentStartScripts) {
            out.append("<script>").append(script.replace("</script", "<\\/script", ignoreCase = true)).append("</script>")
        }
        return out.toString()
    }

    // ----- what the frame reports -----

    private fun onFrame(kind: Int, a: String, b: String, n: Int): Int {
        if (disposed) return 0
        when (kind) {
            FRAME_LOAD -> {
                val sameOrigin = n == 1
                val url = if (sameOrigin && a.isNotEmpty() && a != "about:srcdoc") canonical(a) else loadedUrl
                // A document the Host failed or never answered shows the browser's error
                // page, which is of no origin the renderer can read; the request says so.
                val failed = failedDocument
                val success = failed == null || (failed != url && failed != loadedUrl)
                failedDocument = null
                events.loadFinished(url, success)
            }
            FRAME_NAVIGATE -> {
                val url = canonical(a)
                if (!allowNavigation(url, n == 1)) return 1
                // A document of the page's origin is loaded through the worker, so its start
                // scripts run first: the navigation is made again under the node's path.
                if (workerState == WORKER_READY && !a.startsWith(worker.prefix) && isPageOrigin(url)) {
                    val target = frame ?: return 1
                    loadedUrl = url
                    webFrameSetSrcLater(target, mapPageOrigin(url))
                    return 1
                }
                return 0
            }
            FRAME_NEW_WINDOW -> events.newWindowRequested(canonical(a), n == 1)
            FRAME_TITLE -> events.titleChanged(a)
            FRAME_MESSAGE -> events.message(a)
            FRAME_FOREIGN_MESSAGE -> if (b in origins) events.message(a)
            FRAME_FOCUS_LEAVING -> events.focusLeaving(n == 1)
            FRAME_SCRIPT_RESULT -> events.scriptResult(n.toLong(), Result.success(a))
            FRAME_SCRIPT_ERROR -> events.scriptResult(n.toLong(), Result.failure(WebScriptError(a)))
        }
        return 0
    }

    private fun allowNavigation(url: String, userInitiated: Boolean): Boolean {
        val verdict = events.navigationStarting(url, userInitiated)
        if (isFileUrl(url)) return false
        return when (verdict) {
            WebNavigationVerdict.Consumed -> false
            WebNavigationVerdict.Allowed -> true
            WebNavigationVerdict.NoHandler -> isOwn(url)
        }
    }

    private fun isOwn(url: String): Boolean {
        val lower = url.lowercase()
        if (lower.startsWith("about:")) return true
        val scheme = schemeOf(url)
        val current = applied ?: return false
        if (scheme != null && scheme in current.schemes) return true
        val origin = originOf(url) ?: return false
        return origin in origins
    }

    /** A URL the frame reported, with a worker path turned back into the URL it stands for. */
    private fun canonical(url: String): String {
        val prefix = worker.prefix
        if (!url.startsWith(prefix)) return url
        val parts = url.substring(prefix.length).split('/', limit = 3)
        if (parts.size < 3) return url
        return if (parts[0] == PAGE_ORIGIN_KIND) pageOrigin() + "/" + parts[2] else parts[0] + "://" + parts[2]
    }

    /** `app://host/path` as `<prefix>app/<node>/host/path`. */
    private fun mapScheme(url: String): String {
        val colon = url.indexOf("://")
        return worker.prefix + url.substring(0, colon) + "/" + nodeKey + "/" + url.substring(colon + 3)
    }

    /** `<origin>/path` as `<prefix>-/<node>/path`. */
    private fun mapPageOrigin(url: String): String {
        val rest = pathOf(url).removePrefix("/")
        return worker.prefix + PAGE_ORIGIN_KIND + "/" + nodeKey + "/" + rest
    }

    // ----- requests from the service worker -----

    /** Whether this node takes a request the worker made under its key. */
    fun claims(): Boolean = frame != null && !disposed

    fun workerRequest(ticket: Int) {
        val destination = workerRequestDestination(ticket)
        val document = destination == "document" || destination == "iframe"
        if (workerRequestKind(ticket) == PAGE_ORIGIN_KIND) {
            // The worker fetches a page of this origin itself; the node only adds what goes first.
            workerReplyProxy(ticket, if (document) applied?.let { prelude(it) } ?: "" else "")
            return
        }
        val id = nextRequestId++
        val url = workerRequestUrl(ticket)
        pending[id] = Pending(ticket, now(), document, url)
        val headers = LinkedHashMap<String, String>()
        val pairs = workerRequestHeaders(ticket).split('\u0000')
        var index = 0
        while (index + 1 < pairs.size) {
            headers[pairs[index]] = pairs[index + 1]
            index += 2
        }
        val body = workerRequestBody(ticket)?.let { bytesOfJs(it) }
        events.resourceRequested(id, url, workerRequestMethod(ticket), headers, body)
    }

    fun workerCancelled(ticket: Int) {
        val entry = pending.entries.firstOrNull { it.value.ticket == ticket } ?: return
        pending.remove(entry.key)
        workerForget(ticket)
        events.resourceCancelled(entry.key)
    }

    override fun answer(requestId: Long, status: Int, mime: String, headers: Map<String, String>, body: ByteArray) {
        val request = pending.remove(requestId) ?: return
        val html = mime.substringBefore(';').trim().equals("text/html", ignoreCase = true)
        val prelude = if (request.document && html) applied?.let { prelude(it) } ?: "" else ""
        val names = headers.entries.joinToString("\u0000") { it.key.replace("\u0000", "") + "\u0000" + it.value.replace("\u0000", "") }
        workerReplyAnswer(request.ticket, status, mime, names, jsBytesOfKotlin(body), prelude)
    }

    override fun fail(requestId: Long) {
        val request = pending.remove(requestId) ?: return
        if (request.document) failedDocument = request.url
        workerReplyFail(request.ticket)
    }

    override fun expire() {
        if (pending.isEmpty()) return
        val time = now()
        val late = pending.entries.filter { time - it.value.started >= ANSWER_LIMIT_MILLIS }
        for ((id, request) in late) {
            pending.remove(id)
            if (request.document) failedDocument = request.url
            workerReplyFail(request.ticket)
            events.resourceCancelled(id)
        }
    }

    /** Ends every open request: the page left the document that asked. */
    private fun cancelAll() {
        if (pending.isEmpty()) return
        val open = pending.toList()
        pending.clear()
        for ((id, request) in open) {
            workerReplyFail(request.ticket)
            events.resourceCancelled(id)
        }
    }

    // ----- commands -----

    override fun evaluate(requestId: Long, script: String) {
        val target = frame
        if (target == null || !webFrameSameOrigin(target)) {
            events.scriptResult(requestId, Result.failure(WebScriptError(CROSS_ORIGIN)))
            return
        }
        webFrameEvaluate(target, requestId.toInt(), script)
    }

    override fun postMessage(json: String) {
        val target = frame ?: return
        webFramePost(target, json, origins.filter { it != pageOrigin() }.joinToString("\n"))
    }

    override fun reload() {
        frame?.let { webFrameReload(it) }
    }

    override fun stop() {
        frame?.let { webFrameStop(it) }
    }

    override fun goBack() {
        frame?.let { webFrameHistory(it, -1) }
    }

    override fun goForward() {
        frame?.let { webFrameHistory(it, 1) }
    }

    override fun setZoom(factor: Double) {
        if (factor > 0.0) frame?.let { webFrameZoom(it, factor) }
    }

    override fun focus(forward: Boolean?) {
        val target = frame ?: return
        webFrameFocus(target, if (forward == null) 0 else if (forward) 1 else -1)
    }

    override fun dispose() {
        if (disposed) return
        teardown()
        disposed = true
    }

    companion object {
        private const val ANSWER_LIMIT_MILLIS = 30_000.0
        const val CROSS_ORIGIN = "cross-origin document"
        /** The first path segment of a mapped URL on the page's own origin; no scheme starts with `-`. */
        const val PAGE_ORIGIN_KIND = "-"
        private var nextRequestId = 1L

        private const val WORKER_UNKNOWN = 0
        private const val WORKER_READY = 1
        private const val WORKER_FAILED = 2

        const val FRAME_LOAD = 1
        const val FRAME_NAVIGATE = 2
        const val FRAME_NEW_WINDOW = 3
        const val FRAME_TITLE = 4
        const val FRAME_MESSAGE = 5
        const val FRAME_FOREIGN_MESSAGE = 6
        const val FRAME_FOCUS_LEAVING = 7
        const val FRAME_SCRIPT_RESULT = 8
        const val FRAME_SCRIPT_ERROR = 9
    }
}

/** A script that failed in the page, or could not run there; [message] is what the Host sees. */
internal class WebScriptError(message: String) : Exception(message)

/**
 * The first script of every same-origin document: asks the `<iframe>` around it to install
 * the bridge in this window, before any of the document's own scripts run.
 */
private const val BRIDGE_PRELUDE =
    "(function(){try{var f=window.frameElement;var h=f&&f.parentNode&&f.parentNode.__composeRustInstall;" +
        "if(typeof h==='function')h(window,true);}catch(e){}})();"

/** Whether [url] is an http(s) URL on the page's own origin. */
private fun isPageOrigin(url: String): Boolean {
    val page = pageOrigin()
    return page.isNotEmpty() && originOf(url) == page
}

private fun pathOf(url: String): String = js(
    """(() => { try { const u = new URL(url, document.baseURI); return u.pathname + u.search; } catch (e) { return '/'; } })()"""
)

private fun webRandomKey(): String = js(
    """(() => {
        const bytes = new Uint8Array(12);
        if (globalThis.crypto && crypto.getRandomValues) crypto.getRandomValues(bytes);
        else for (let i = 0; i < bytes.length; i++) bytes[i] = Math.floor(Math.random() * 256);
        return Array.from(bytes, (b) => b.toString(16).padStart(2, '0')).join('');
    })()"""
)

private fun isFileUrl(url: String): Boolean = url.trimStart().lowercase().startsWith("file:")

/** The scheme of an app scheme URL (`app://...`), or null for the web's own and special schemes. */
private fun schemeOf(url: String): String? {
    val colon = url.indexOf("://")
    if (colon <= 0) return null
    val scheme = url.substring(0, colon).lowercase()
    if (scheme == "http" || scheme == "https" || scheme == "file" || scheme == "data" || scheme == "blob") return null
    if (!scheme.all { it.isLetterOrDigit() || it == '+' || it == '-' || it == '.' }) return null
    return scheme
}

/** The `srcdoc` of [html]: a `<base>` for [baseUrl], then [prelude], after any doctype so the document keeps its mode. */
internal fun srcdoc(html: String, baseUrl: String?, prelude: String): String {
    val head = StringBuilder()
    if (!baseUrl.isNullOrEmpty()) {
        head.append("<base href=\"").append(baseUrl.replace("&", "&amp;").replace("\"", "&quot;")).append("\">")
    }
    head.append(prelude)
    val trimmed = html.trimStart()
    if (trimmed.length >= 9 && trimmed.substring(0, 9).equals("<!doctype", ignoreCase = true)) {
        val end = trimmed.indexOf('>')
        if (end > 0) return trimmed.substring(0, end + 1) + head + trimmed.substring(end + 1)
    }
    return head.toString() + html
}

private fun bytesOfJs(array: JsAny): ByteArray {
    val length = jsByteLength(array)
    return ByteArray(length) { index -> jsByteAt(array, index).toByte() }
}

private fun jsBytesOfKotlin(data: ByteArray): JsAny {
    val array = jsNewBytes(data.size)
    for (index in data.indices) jsSetByte(array, index, data[index].toInt() and 0xff)
    return array
}

internal fun webNowMillis(): Double = js("Date.now()")

private fun jsByteLength(array: JsAny): Int = js("array.length")

private fun jsByteAt(array: JsAny, index: Int): Int = js("array[index]")

private fun jsNewBytes(length: Int): JsAny = js("new Uint8Array(length)")

private fun jsSetByte(array: JsAny, index: Int, value: Int): Unit = js("{ array[index] = value; }")

private fun pageOrigin(): String = js(
    """(typeof location !== 'undefined' && location.origin && location.origin !== 'null') ? location.origin : ''"""
)

private fun originOf(url: String): String? = jsOriginOf(url).takeIf { it.isNotEmpty() }

private fun jsOriginOf(url: String): String = js(
    """(() => {
        try {
            const u = new URL(url, (typeof document !== 'undefined') ? document.baseURI : undefined);
            if (u.protocol !== 'http:' && u.protocol !== 'https:') return '';
            return u.origin;
        } catch (e) { return ''; }
    })()"""
)

private fun appSchemePrefix(): String = js(
    """(() => {
        try {
            const base = (typeof document !== 'undefined') ? document.baseURI : location.href;
            return new URL('__compose_rust/', new URL('./', base)).href;
        } catch (e) { return '/__compose_rust/'; }
    })()"""
)

private fun registerAppSchemeWorker(script: String, ready: () -> Unit, failed: () -> Unit): Unit = js(
    """{
        const fail = () => setTimeout(() => failed(), 0);
        try {
            const sw = (typeof navigator !== 'undefined') ? navigator.serviceWorker : undefined;
            if (!sw || !globalThis.isSecureContext || typeof sw.register !== 'function') {
                fail();
            } else {
                const scope = new URL('./', document.baseURI).href;
                sw.register(new URL(script, document.baseURI).href, { scope })
                    .then(() => sw.ready)
                    .then(() => {
                        if (sw.controller) { ready(); return; }
                        // A page loaded before its worker was registered is taken over by the
                        // worker's clients.claim(); wait for that, but not forever.
                        let done = false;
                        const go = () => { if (!done) { done = true; ready(); } };
                        sw.addEventListener('controllerchange', go, { once: true });
                        setTimeout(go, 3000);
                    }, () => failed());
            }
        } catch (e) {
            fail();
        }
    }"""
)

private fun installWorkerDispatcher(
    claim: (Int, String) -> Int,
    serve: (Int) -> Unit,
    cancel: (Int) -> Unit,
    drop: (Int) -> Unit,
): Unit = js(
    """{
        const g = globalThis;
        const table = g.__composeRustWebViewRequests || (g.__composeRustWebViewRequests = new Map());
        let next = 1;
        g.__composeRustWebViewWorker = (data, port) => {
            if (!data || data.t !== 'compose-rust-claim' || !port) return;
            const ticket = next++;
            table.set(ticket, { port, url: String(data.url || ''), kind: String(data.kind || ''), serve: null });
            const score = claim(ticket, String(data.node || ''));
            if (score <= 0) {
                table.delete(ticket);
                port.postMessage({ score: 0 });
                return;
            }
            port.onmessage = (event) => {
                const message = event.data || {};
                const entry = table.get(ticket);
                if (message.t === 'serve' && entry) {
                    entry.serve = message;
                    serve(ticket);
                } else if (message.t === 'cancel') {
                    cancel(ticket);
                    table.delete(ticket);
                } else if (message.t === 'release') {
                    drop(ticket);
                    table.delete(ticket);
                }
            };
            port.postMessage({ score });
        };
        const sw = (typeof navigator !== 'undefined') ? navigator.serviceWorker : undefined;
        if (sw && typeof sw.addEventListener === 'function') {
            sw.addEventListener('message', (event) => g.__composeRustWebViewWorker(event.data, event.ports && event.ports[0]));
            try { sw.startMessages(); } catch (e) {}
        }
    }"""
)

private fun workerRequestUrl(ticket: Int): String = js(
    """(() => { const e = globalThis.__composeRustWebViewRequests.get(ticket); return e ? e.url : ''; })()"""
)

private fun workerRequestKind(ticket: Int): String = js(
    """(() => { const e = globalThis.__composeRustWebViewRequests.get(ticket); return e ? e.kind : ''; })()"""
)

private fun workerRequestMethod(ticket: Int): String = js(
    """(() => { const e = globalThis.__composeRustWebViewRequests.get(ticket); return (e && e.serve && e.serve.method) ? String(e.serve.method) : 'GET'; })()"""
)

private fun workerRequestDestination(ticket: Int): String = js(
    """(() => { const e = globalThis.__composeRustWebViewRequests.get(ticket); return (e && e.serve && e.serve.destination) ? String(e.serve.destination) : ''; })()"""
)

private fun workerRequestHeaders(ticket: Int): String = js(
    """(() => {
        const e = globalThis.__composeRustWebViewRequests.get(ticket);
        const list = (e && e.serve && e.serve.headers) || [];
        const out = [];
        for (const pair of list) { out.push(String(pair[0]).split('\u0000').join(''), String(pair[1]).split('\u0000').join('')); }
        return out.join('\u0000');
    })()"""
)

private fun workerRequestBody(ticket: Int): JsAny? = js(
    """(() => {
        const e = globalThis.__composeRustWebViewRequests.get(ticket);
        const b = e && e.serve && e.serve.body;
        if (!b) return null;
        return (b instanceof Uint8Array) ? b : new Uint8Array(b);
    })()"""
)

private fun workerReplyAnswer(ticket: Int, status: Int, mime: String, headers: String, body: JsAny, prelude: String): Unit = js(
    """{
        const table = globalThis.__composeRustWebViewRequests;
        const e = table && table.get(ticket);
        if (e) {
            table.delete(ticket);
            const flat = headers ? headers.split('\u0000') : [];
            const pairs = [];
            for (let i = 0; i + 1 < flat.length; i += 2) pairs.push([flat[i], flat[i + 1]]);
            try { e.port.postMessage({ t: 'answer', status, mime, headers: pairs, body, prelude }); } catch (err) {}
        }
    }"""
)

private fun workerReplyProxy(ticket: Int, prelude: String): Unit = js(
    """{
        const table = globalThis.__composeRustWebViewRequests;
        const e = table && table.get(ticket);
        if (e) {
            table.delete(ticket);
            try { e.port.postMessage({ t: 'proxy', prelude }); } catch (err) {}
        }
    }"""
)

private fun workerReplyFail(ticket: Int): Unit = js(
    """{
        const table = globalThis.__composeRustWebViewRequests;
        const e = table && table.get(ticket);
        if (e) {
            table.delete(ticket);
            try { e.port.postMessage({ t: 'fail' }); } catch (err) {}
        }
    }"""
)

private fun workerForget(ticket: Int): Unit = js(
    """{ const table = globalThis.__composeRustWebViewRequests; if (table) table.delete(ticket); }"""
)

/**
 * Makes one node's element: an invisible focus sentinel, the `<iframe>`, and another sentinel.
 * [report] hears the frame (see the FRAME_ kinds); [prelude] is what a same-origin document
 * that was not given it in front (a `url` on the page's origin) gets when it loads.
 */
private fun createWebFrame(reportFn: (Int, String, String, Int) -> Int, prelude: String): JsAny = js(
    """(() => {
        const wrapper = document.createElement('div');
        wrapper.style.position = 'absolute';
        const sentinel = () => {
            const s = document.createElement('div');
            s.tabIndex = 0;
            s.setAttribute('aria-hidden', 'true');
            s.style.position = 'absolute';
            s.style.left = '0';
            s.style.top = '0';
            s.style.width = '1px';
            s.style.height = '1px';
            s.style.opacity = '0';
            s.style.overflow = 'hidden';
            s.style.pointerEvents = 'none';
            return s;
        };
        const before = sentinel();
        const after = sentinel();
        const iframe = document.createElement('iframe');
        iframe.setAttribute('sandbox', 'allow-scripts allow-same-origin allow-forms');
        iframe.style.position = 'absolute';
        iframe.style.left = '0';
        iframe.style.top = '0';
        iframe.style.width = '100%';
        iframe.style.height = '100%';
        iframe.style.border = '0';
        iframe.style.transformOrigin = '0 0';
        wrapper.appendChild(before);
        wrapper.appendChild(iframe);
        wrapper.appendChild(after);

        const st = { iframe, report: reportFn, win: null, listeners: [], selfNav: false, inside: false, lastTitle: null, zoom: 1, src: '' };
        wrapper.__crw = st;
        // Through st, so a disposed frame reports nothing.
        const report = (kind, a, b, n) => st.report(kind, a, b, n);

        const sameDoc = () => { try { return iframe.contentDocument ? iframe.contentWindow : null; } catch (e) { return null; } };
        // Compose draws into a canvas inside its viewport's shadow root.
        const canvas = () => {
            const direct = document.querySelector('canvas');
            if (direct) return direct;
            for (const el of document.querySelectorAll('*')) {
                const c = el.shadowRoot && el.shadowRoot.querySelector('canvas');
                if (c) return c;
            }
            return null;
        };

        // The bridge and the hooks, in one same-origin window. The prelude calls this before the
        // document's own scripts; a document that came without it gets it at its load.
        const install = (win, fromPrelude) => {
            if (!win || win.__composeRustHooked) return;
            win.__composeRustHooked = true;
            win.__composeRustPrelude = !!fromPrelude;
            st.win = win;
            st.listeners = [];
            const listeners = st.listeners;
            win.darkpyonix = Object.freeze({
                postMessage(value) {
                    let json;
                    try { json = JSON.stringify(value); } catch (e) { return; }
                    if (json === undefined) json = 'null';
                    report(5, json, '', 0);
                },
                addEventListener(type, listener) {
                    if (type === 'message' && typeof listener === 'function') listeners.push(listener);
                },
                removeEventListener(type, listener) {
                    const at = listeners.indexOf(listener);
                    if (at >= 0) listeners.splice(at, 1);
                },
            });
            const doc = win.document;
            const title = () => {
                const t = doc.title || '';
                if (t !== st.lastTitle) {
                    st.lastTitle = t;
                    if (t) report(4, t, '', 0);
                }
            };
            try {
                new win.MutationObserver(title).observe(doc, { subtree: true, childList: true, characterData: true });
            } catch (e) {}
            if (win.navigation && typeof win.navigation.addEventListener === 'function') {
                win.navigation.addEventListener('navigate', (event) => {
                    if (st.selfNav) { st.selfNav = false; return; }
                    if (!event.cancelable || event.hashChange || event.downloadRequest) return;
                    const deny = report(2, String(event.destination.url), '', event.userInitiated ? 1 : 0);
                    if (deny) event.preventDefault();
                });
            }
            const resolve = (u) => { try { return new URL(String(u), win.location.href).href; } catch (e) { return String(u); } };
            win.open = (u) => { report(3, u ? resolve(u) : 'about:blank', '', 1); return null; };
            doc.addEventListener('click', (event) => {
                const a = event.target && event.target.closest ? event.target.closest('a[target]') : null;
                if (!a || !a.href) return;
                const t = String(a.target).toLowerCase();
                if (t === '' || t === '_self' || t === '_parent' || t === '_top') return;
                event.preventDefault();
                report(3, a.href, '', event.isTrusted ? 1 : 0);
            }, true);
            // A file never loads, from any folder.
            const fetchOf = win.fetch;
            if (typeof fetchOf === 'function') {
                win.fetch = function (input, init) {
                    try {
                        const u = new URL(typeof input === 'string' ? input : (input && input.url) || String(input), win.location.href);
                        if (u.protocol === 'file:') return Promise.reject(new TypeError('file URLs are blocked in a WebView'));
                    } catch (e) {}
                    return fetchOf.call(this, input, init);
                };
            }
            // The application's shortcuts reach it before the page.
            win.addEventListener('keydown', (event) => {
                if (!(event.ctrlKey || event.metaKey)) return;
                const c = canvas();
                if (!c) return;
                const copy = new KeyboardEvent('keydown', {
                    key: event.key, code: event.code, location: event.location, repeat: event.repeat,
                    ctrlKey: event.ctrlKey, metaKey: event.metaKey, altKey: event.altKey, shiftKey: event.shiftKey,
                    bubbles: true, cancelable: true, composed: true,
                });
                if (!c.dispatchEvent(copy)) {
                    event.preventDefault();
                    event.stopImmediatePropagation();
                }
            }, true);
            win.addEventListener('focusin', () => { st.inside = true; });
        };
        wrapper.__composeRustInstall = install;

        iframe.addEventListener('load', () => {
            st.selfNav = false;
            const win = sameDoc();
            if (win) {
                if (!win.__composeRustHooked) {
                    install(win, false);
                    // A same-origin document that came without the prelude runs the start scripts now.
                    try {
                        const holder = win.document.createElement('div');
                        holder.innerHTML = prelude;
                        for (const old of holder.querySelectorAll('script')) {
                            if (old.textContent.indexOf('__composeRustInstall') >= 0) continue;
                            try { win.eval(old.textContent); } catch (e) {}
                        }
                    } catch (e) {}
                }
                const t = win.document.title || '';
                if (t !== st.lastTitle) { st.lastTitle = t; if (t) report(4, t, '', 0); }
                report(1, String(win.location.href), '', 1);
            } else {
                st.win = null;
                report(1, '', '', 0);
            }
        });
        iframe.addEventListener('focus', () => { st.inside = true; });

        // Only a document of an allowed origin talks without the bridge.
        st.onMessage = (event) => {
            if (event.source !== iframe.contentWindow) return;
            const data = event.data;
            if (!data || typeof data !== 'object' || !('darkpyonix' in data)) return;
            let json = data.darkpyonix;
            if (typeof json !== 'string') {
                try { json = JSON.stringify(json); } catch (e) { return; }
                if (json === undefined) return;
            }
            report(6, json, String(event.origin), 0);
        };
        window.addEventListener('message', st.onMessage);

        const leave = (forward) => {
            if (st.inside) {
                st.inside = false;
                report(7, '', '', forward ? 1 : 0);
                const c = canvas();
                if (c && typeof c.focus === 'function') c.focus({ preventScroll: true });
                else if (document.activeElement && document.activeElement.blur) document.activeElement.blur();
            } else {
                wrapper.__composeRustFocus(forward ? 1 : -1);
            }
        };
        before.addEventListener('focus', () => leave(false));
        after.addEventListener('focus', () => leave(true));

        wrapper.__composeRustFocus = (direction) => {
            st.inside = true;
            iframe.focus();
            const win = sameDoc();
            if (!win || !direction) return;
            try {
                const all = Array.from(win.document.querySelectorAll(
                    'a[href], area[href], button, input, select, textarea, iframe, [tabindex], [contenteditable=""], [contenteditable="true"]'
                )).filter((e) => !e.disabled && e.tabIndex >= 0);
                const pick = direction > 0 ? all[0] : all[all.length - 1];
                if (pick) pick.focus(); else win.focus();
            } catch (e) {}
        };
        return wrapper;
    })()"""
)

private fun webFrameSetSrcdoc(wrapper: JsAny, html: String): Unit = js(
    """{
        const st = wrapper.__crw;
        st.selfNav = true;
        st.src = 'about:srcdoc';
        st.iframe.removeAttribute('src');
        st.iframe.srcdoc = html;
    }"""
)

private fun webFrameSetSrc(wrapper: JsAny, src: String): Unit = js(
    """{
        const st = wrapper.__crw;
        st.selfNav = true;
        st.src = src;
        st.iframe.removeAttribute('srcdoc');
        st.iframe.src = src;
    }"""
)

private fun webFrameSetSrcLater(wrapper: JsAny, src: String): Unit = js(
    """{
        const st = wrapper.__crw;
        setTimeout(() => {
            st.selfNav = true;
            st.src = src;
            st.iframe.removeAttribute('srcdoc');
            st.iframe.src = src;
        }, 0);
    }"""
)

private fun webFrameSameOrigin(wrapper: JsAny): Boolean = js(
    """(() => { try { return !!wrapper.__crw.iframe.contentDocument; } catch (e) { return false; } })()"""
)

private fun webFrameDocumentUrl(wrapper: JsAny): String = js(
    """(() => { try { const d = wrapper.__crw.iframe.contentDocument; return d ? String(d.location.href) : ''; } catch (e) { return ''; } })()"""
)

private fun webFrameEvaluate(wrapper: JsAny, id: Int, script: String): Unit = js(
    """{
        const st = wrapper.__crw;
        let win = null;
        try { win = st.iframe.contentDocument ? st.iframe.contentWindow : null; } catch (e) { win = null; }
        if (!win) {
            st.report(9, 'cross-origin document', '', id);
        } else {
            const done = (value) => {
                let json;
                try { json = JSON.stringify(value); } catch (e) { st.report(9, String(e && e.message || e), '', id); return; }
                st.report(8, json === undefined ? 'null' : json, '', id);
            };
            const failed = (error) => st.report(9, String((error && error.message) || error), '', id);
            try {
                const value = win.eval(script);
                if (value && typeof value.then === 'function') value.then(done, failed);
                else done(value);
            } catch (error) {
                failed(error);
            }
        }
    }"""
)

private fun webFramePost(wrapper: JsAny, json: String, targets: String): Unit = js(
    """{
        const st = wrapper.__crw;
        let same = false;
        try { same = !!st.iframe.contentDocument; } catch (e) { same = false; }
        if (same) {
            if (st.win && st.win.__composeRustHooked) {
                let data;
                try { data = JSON.parse(json); } catch (e) { data = undefined; }
                if (data !== undefined) {
                    for (const listener of st.listeners.slice()) {
                        try { listener.call(st.win.darkpyonix, { type: 'message', data }); } catch (e) {}
                    }
                }
            }
        } else if (st.iframe.contentWindow && targets) {
            // The browser delivers only to a document of the named origin, so nothing reaches
            // a document of an origin the application did not allow.
            for (const origin of targets.split('\n')) {
                try { st.iframe.contentWindow.postMessage({ darkpyonix: json }, origin); } catch (e) {}
            }
        }
    }"""
)

private fun webFrameReload(wrapper: JsAny): Unit = js(
    """{
        const st = wrapper.__crw;
        try { st.iframe.contentWindow.location.reload(); }
        catch (e) {
            st.selfNav = true;
            if (st.iframe.hasAttribute('srcdoc')) st.iframe.srcdoc = st.iframe.srcdoc;
            else st.iframe.src = st.src;
        }
    }"""
)

private fun webFrameStop(wrapper: JsAny): Unit = js(
    """{ try { wrapper.__crw.iframe.contentWindow.stop(); } catch (e) {} }"""
)

private fun webFrameHistory(wrapper: JsAny, delta: Int): Unit = js(
    """{ try { wrapper.__crw.iframe.contentWindow.history.go(delta); } catch (e) {} }"""
)

private fun webFrameZoom(wrapper: JsAny, factor: Double): Unit = js(
    """{
        const iframe = wrapper.__crw.iframe;
        wrapper.__crw.zoom = factor;
        iframe.style.transform = factor === 1 ? '' : 'scale(' + factor + ')';
        iframe.style.width = (100 / factor) + '%';
        iframe.style.height = (100 / factor) + '%';
    }"""
)

private fun webFrameFocus(wrapper: JsAny, direction: Int): Unit = js(
    """{ if (typeof wrapper.__composeRustFocus === 'function') wrapper.__composeRustFocus(direction); }"""
)

private fun disposeWebFrame(wrapper: JsAny): Unit = js(
    """{
        const st = wrapper.__crw;
        if (st) {
            if (st.onMessage) window.removeEventListener('message', st.onMessage);
            st.report = () => 0;
            st.listeners = [];
            try { st.iframe.removeAttribute('srcdoc'); st.iframe.src = 'about:blank'; } catch (e) {}
        }
        if (wrapper.parentNode) wrapper.parentNode.removeChild(wrapper);
    }"""
)
