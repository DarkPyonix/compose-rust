package dev.darkpyonix.composerust.foundation

/**
 * The cases every system's webview has to pass the same way, run through a real `WebView`
 * node on the device: a `data:` page loads once, a script's value comes back, the bridge goes
 * both ways and drops a foreign frame, an application scheme is answered and reported in its
 * own form, and navigation follows the handler and the application's origins.
 *
 * Android runs it from the probe app on an emulator, iOS from its tests on the simulator. Both
 * give it [makeNode], which makes a node over the system's webview in a window, and
 * [waitUntil], which lets the system's loop run until a condition holds or time runs out.
 *
 * [pageOrigin] is the origin a page of `app://main/` has on this system: `app://main` where the
 * webview takes a scheme of its own, `https://main.app.localhost` on Android.
 */
class WebViewSharedCases(
    private val makeNode: (WebViewNodeEvents) -> WebViewNode,
    private val waitUntil: suspend (timeoutMillis: Long, condition: () -> Boolean) -> Boolean,
    private val pageOrigin: String,
    private val log: (String) -> Unit,
) {
    val failures = ArrayList<String>()

    private fun check(ok: Boolean, what: String) {
        if (ok) log("pass: $what") else {
            failures += what
            log("FAIL: $what")
        }
    }

    /** What one node reported, in order. */
    class Recorder : WebViewNodeEvents {
        val heard = ArrayList<String>()
        val loads = ArrayList<Pair<String, Boolean>>()
        val messages = ArrayList<String>()
        val requests = ArrayList<Pair<Long, String>>()
        val scripts = HashMap<Long, Result<String>>()
        val navigations = ArrayList<String>()
        val newWindows = ArrayList<String>()
        var unavailable: String? = null
        var unavailableCount = 0
        var gone: String? = null
        var verdict: (String) -> WebNavigationVerdict = { WebNavigationVerdict.NoHandler }
        var onRequest: (Long, String) -> Unit = { _, _ -> }

        override fun unavailable(reason: String) {
            unavailable = reason
            unavailableCount++
        }
        override fun navigationStarting(url: String, userInitiated: Boolean): WebNavigationVerdict {
            navigations += url
            return verdict(url)
        }
        override fun newWindowRequested(url: String, userInitiated: Boolean) { newWindows += url }
        override fun loadFinished(url: String, success: Boolean) { loads += url to success }
        override fun titleChanged(title: String) { heard += "title $title" }
        override fun message(json: String) { messages += json }
        override fun resourceRequested(requestId: Long, url: String, method: String, headers: Map<String, String>, body: ByteArray?) {
            requests += requestId to url
            onRequest(requestId, url)
        }
        override fun resourceCancelled(requestId: Long) { heard += "cancelled $requestId" }
        override fun scriptResult(requestId: Long, result: Result<String>) { scripts[requestId] = result }
        override fun focusLeaving(forward: Boolean) { heard += "focus leaving $forward" }
        override fun processGone(reason: String) { gone = reason }
    }

    suspend fun runAll() {
        dataPageReportsLoadFinished()
        evaluateJavaScriptReturnsTheResult()
        bridgeRoundTripsAndDropsForeignOrigins()
        appSchemeIsAnsweredAndReportedCanonically()
        navigationPolicy()
        log(if (failures.isEmpty()) "ok" else "${failures.size} failed")
    }

    private suspend fun withNode(settings: WebViewSettings, events: Recorder = Recorder(), body: suspend (WebViewNode, Recorder) -> Unit) {
        val node = makeNode(events)
        try {
            node.update(settings)
            body(node, events)
        } finally {
            node.dispose()
        }
    }

    suspend fun dataPageReportsLoadFinished() = withNode(WebViewSettings(url = "data:text/html,<title>dx</title><p>hi")) { node, events ->
        check(waitUntil(TIMEOUT) { events.loads.isNotEmpty() }, "a data: page reports WebLoadFinished (asked about ${events.navigations}, unavailable: ${events.unavailable})")
        waitUntil(QUIET) { false }
        check(events.loads.size == 1 && events.loads[0].second, "the data: page loads once, successfully (${events.loads})")
        check(node.showing, "the loaded page shows")
    }

    suspend fun evaluateJavaScriptReturnsTheResult() = withNode(WebViewSettings(url = "data:text/html,<p>x")) { node, events ->
        waitUntil(TIMEOUT) { events.loads.isNotEmpty() }
        node.evaluate(1, "1+1")
        check(waitUntil(TIMEOUT) { 1L in events.scripts }, "evaluate_javascript answers")
        check(events.scripts[1]?.getOrNull()?.trim() == "2", "1+1 is 2 (${events.scripts[1]})")
    }

    /** Serves `app://main/` and `app://other/` pages from [pages], and fails `/fail`. */
    private fun serve(node: () -> WebViewNode?, events: Recorder, pages: Map<String, String>) {
        events.onRequest = { id, url ->
            val page = pages[url]
            when {
                page != null -> node()?.answer(id, 200, "text/html", emptyMap(), page.encodeToByteArray())
                url.endsWith("/fail") -> node()?.fail(id)
                url.endsWith("/data") -> node()?.answer(id, 200, "text/plain", emptyMap(), "answered".encodeToByteArray())
                else -> node()?.answer(id, 404, "text/plain", emptyMap(), ByteArray(0))
            }
        }
    }

    suspend fun bridgeRoundTripsAndDropsForeignOrigins() {
        val events = Recorder()
        var current: WebViewNode? = null
        serve({ current }, events, mapOf(
            "app://main/index.html" to """
                <title>bridge</title>
                <script>
                window.darkpyonix.addEventListener('message', e => window.darkpyonix.postMessage({ echo: e.data }));
                window.darkpyonix.postMessage({ hello: location.origin });
                </script>
                <iframe src="app://other/frame.html"></iframe>
            """.trimIndent(),
            "app://other/frame.html" to "<script>window.darkpyonix && window.darkpyonix.postMessage({ foreign: true });</script>",
        ))
        withNode(WebViewSettings(url = "app://main/index.html", schemes = listOf("app")), events) { node, _ ->
            current = node
            check(waitUntil(TIMEOUT) { events.messages.any { "hello" in it } }, "the page's postMessage arrives as WebMessage (messages ${events.messages}, loads ${events.loads}, requests ${events.requests.map { it.second }}, asked about ${events.navigations})")
            check(events.messages.any { pageOrigin in it }, "the page runs at $pageOrigin (${events.messages})")
            node.postMessage("{\"ping\":1}")
            check(waitUntil(TIMEOUT) { events.messages.any { "echo" in it && "ping" in it } }, "post_message reaches the page's message event")
            waitUntil(QUIET) { false }
            check(events.messages.none { "foreign" in it }, "a message from a foreign-origin frame is dropped")
        }
    }

    suspend fun appSchemeIsAnsweredAndReportedCanonically() {
        val events = Recorder()
        var current: WebViewNode? = null
        serve({ current }, events, mapOf(
            "app://main/index.html" to """
                <script>
                const post = v => window.darkpyonix.postMessage(v);
                fetch('/data').then(r => r.text()).then(t => post({ data: t }), e => post({ dataError: String(e) }));
                fetch('/fail').then(r => post({ failStatus: r.status }), e => post({ failError: true }));
                </script>
            """.trimIndent(),
        ))
        withNode(WebViewSettings(url = "app://main/index.html", schemes = listOf("app")), events) { node, _ ->
            current = node
            check(waitUntil(TIMEOUT) { events.messages.any { "answered" in it } }, "an app:// answer's bytes reach the page")
            check(waitUntil(TIMEOUT) { events.messages.any { "failError" in it } }, "fail_resource ends the page's fetch as a network error")
            val urls = events.requests.map { it.second }
            check("app://main/data" in urls, "WebResourceRequested carries app://main/data ($urls)")
            check(urls.none { it.startsWith("https://") }, "no request is reported in the https form ($urls)")
            check(events.loads.any { it.first.startsWith("app://main/") && it.second }, "WebLoadFinished reports app://main/ (${events.loads})")
        }
    }

    suspend fun navigationPolicy() {
        val events = Recorder()
        var current: WebViewNode? = null
        serve({ current }, events, mapOf(
            "app://main/index.html" to "<title>start</title>",
            "app://main/next.html" to "<title>next</title>",
            "app://main/consumed.html" to "<title>consumed</title>",
        ))
        events.verdict = { url -> if (url.endsWith("/consumed.html")) WebNavigationVerdict.Consumed else WebNavigationVerdict.NoHandler }
        withNode(WebViewSettings(url = "app://main/index.html", schemes = listOf("app")), events) { node, _ ->
            current = node
            waitUntil(TIMEOUT) { events.loads.isNotEmpty() }
            suspend fun go(target: String) {
                node.evaluate(100, "location.href = '$target'; 0")
                waitUntil(QUIET) { false }
            }
            go("app://main/consumed.html")
            check(events.navigations.any { it.endsWith("/consumed.html") }, "a navigation is reported as WebNavigationStarting (${events.navigations})")
            check(events.loads.none { it.first.endsWith("/consumed.html") }, "a consumed navigation does not happen")
            go("https://example.com/")
            check(events.loads.none { it.first.startsWith("https://example.com") }, "with no handler, a foreign origin is refused")
            go("file:///etc/hosts")
            check(events.loads.none { it.first.startsWith("file:") }, "a file:// navigation is refused")
            go("app://main/next.html")
            check(waitUntil(TIMEOUT) { events.loads.any { it.first.endsWith("/next.html") } }, "with no handler, the application's own origin is allowed (loads ${events.loads}, asked about ${events.navigations}, requests ${events.requests.map { it.second }})")
            node.evaluate(101, "window.open('https://example.com/new'); 0")
            check(waitUntil(TIMEOUT) { events.newWindows.isNotEmpty() }, "window.open becomes one WebNewWindowRequested and opens nothing (new windows ${events.newWindows}, asked about ${events.navigations}, scripts ${events.scripts})")
        }
    }

    companion object {
        const val TIMEOUT = 20_000L
        const val QUIET = 1_500L
    }
}
