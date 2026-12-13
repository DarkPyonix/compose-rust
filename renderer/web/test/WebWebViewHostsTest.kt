@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class, kotlinx.coroutines.DelicateCoroutinesApi::class)

package dev.darkpyonix.composerust.ui.platform

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.remember
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.window.ComposeViewport
import dev.darkpyonix.composerust.foundation.NativeHole
import dev.darkpyonix.composerust.foundation.NativeRect
import dev.darkpyonix.composerust.foundation.NativeViewWindowEvents
import dev.darkpyonix.composerust.foundation.WebNavigationVerdict
import dev.darkpyonix.composerust.foundation.WebViewNode
import dev.darkpyonix.composerust.foundation.WebViewNodeEvents
import dev.darkpyonix.composerust.foundation.WebViewSettings
import dev.darkpyonix.composerust.protocol.HostEvent
import dev.darkpyonix.composerust.tooling.HostResponse
import dev.darkpyonix.composerust.protocol.Modifier as ProtocolModifier
import dev.darkpyonix.composerust.protocol.Mutation
import dev.darkpyonix.composerust.protocol.PropertyKind
import dev.darkpyonix.composerust.protocol.PropertyValue
import dev.darkpyonix.composerust.protocol.WidgetKind
import dev.darkpyonix.composerust.runtime.ComposeRustContent
import dev.darkpyonix.composerust.runtime.rememberComposeRustHost
import dev.darkpyonix.composerust.tooling.FakeHostConnection
import kotlin.js.Promise
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.promise
import kotlinx.coroutines.withTimeout

/**
 * The web's `WebView`, in the browser the test runs in: a real `<iframe>` in the page, placed
 * through [WebNativeViewWindow]. A `data:` document stands for a document of another origin
 * (its origin is opaque, so the page cannot reach into it) and a `srcdoc` one for a document of
 * the page's own origin.
 *
 * The service worker tests register the real worker: `testResources` (the tree the toolchain
 * serves beside the test page) carries `compose-rust-webview-sw.js` and a page of the test
 * page's own origin. The routing and 30 second tests drive the page's half of the worker's
 * `MessageChannel` directly, because they need a clock and answers the test controls.
 */
@OptIn(ExperimentalComposeUiApi::class)
class WebWebViewHostsTest {
    private class FakeWorker(private val available: Boolean) : AppSchemeWorker {
        var started = 0
        override val prefix: String = "http://page.test/__compose_rust/"
        override fun start(ready: () -> Unit, failed: () -> Unit) {
            started += 1
            if (available) ready() else failed()
        }
    }

    /** Everything one node reported, in order, as short lines a test can compare. */
    private class Recorder(private val mirror: ArrayList<String>? = null) : WebViewNodeEvents {
        val log = ArrayList<String>()

        // ArrayList is final in Kotlin/Wasm, so the mirror is fed here and not by a subclass.
        private fun note(line: String) {
            mirror?.add(line)
            log.add(line)
        }
        var verdict = WebNavigationVerdict.NoHandler
        val requests = ArrayList<Long>()

        fun count(prefix: String) = log.count { it.startsWith(prefix) }
        fun first(prefix: String) = log.firstOrNull { it.startsWith(prefix) }

        override fun unavailable(reason: String) { note("unavailable $reason") }
        override fun navigationStarting(url: String, userInitiated: Boolean): WebNavigationVerdict {
            note("navigation $url")
            return verdict
        }
        override fun newWindowRequested(url: String, userInitiated: Boolean) { note("newWindow $url") }
        override fun loadFinished(url: String, success: Boolean) { note("load $success $url") }
        override fun titleChanged(title: String) { note("title $title") }
        override fun message(json: String) { note("message $json") }
        override fun resourceRequested(
            requestId: Long,
            url: String,
            method: String,
            headers: Map<String, String>,
            body: ByteArray?,
        ) {
            requests += requestId
            note("request $method $url")
        }
        override fun resourceCancelled(requestId: Long) { note("cancelled $requestId") }
        override fun scriptResult(requestId: Long, result: Result<String>) {
            note(result.fold({ "result $requestId $it" }, { "error $requestId ${it.message}" }))
        }
        override fun focusLeaving(forward: Boolean) { note("leaving ${if (forward) "forward" else "backward"}") }
        override fun processGone(reason: String) { note("gone $reason") }
    }

    private class Harness(
        val window: WebNativeViewWindow,
        val node: WebViewNode,
        val events: Recorder,
        val worker: AppSchemeWorker,
        val clock: DoubleArray,
    ) {
        val element: JsAny get() = (node as WebIframeNode).element ?: fail("the node made no frame")
    }

    private fun harness(
        id: Int,
        workerAvailable: Boolean = true,
        shared: ArrayList<String>? = null,
        realWorker: Boolean = false,
    ): Harness {
        val window = WebNativeViewWindow()
        val events = Recorder(shared)
        if (shared != null) {
            window.events = object : NativeViewWindowEvents {
                override fun focusChanged(id: Int, focused: Boolean) { shared += "focus $focused" }
                override fun scaleChanged(scale: Float) {}
            }
        }
        val worker: AppSchemeWorker = if (realWorker) BrowserAppSchemeWorker else FakeWorker(workerAvailable)
        val clock = doubleArrayOf(1_000.0)
        val hosts = WebWebViewHosts(window, worker) { clock[0] }
        val node = hosts.node(window.parentHandle, { handle ->
            if (handle == 0L) {
                window.detach(id)
            } else {
                assertTrue(window.attach(id, handle))
                window.setFrameAndVisibleRegion(id, NativeRect(0, 0, 320, 200), null, emptyList())
                window.setVisible(id, true)
            }
        }, events)
        return Harness(window, node, events, worker, clock)
    }

    private suspend fun waitUntil(what: String, timeoutMillis: Int = 1500, condition: () -> Boolean) {
        var waited = 0
        while (!condition()) {
            if (waited >= timeoutMillis) fail("timed out waiting for $what")
            delay(10)
            waited += 10
        }
    }

    private fun dataPage(body: String) = "data:text/html," + encodeUriComponent(body)

    // ----- the native view slot of the page -----

    @Test
    fun fr92_web_iframe_follows_the_web_slot(): Promise<JsAny?> = GlobalScope.promise<JsAny?> {
        val h = harness(9201)
        h.node.update(WebViewSettings(html = "<p>here</p>"))
        assertTrue(h.node.showing)
        val iframe = frameOf(h.element)
        assertTrue(isIframe(iframe), "a WebView on the web is an <iframe>")
        assertEquals("allow-scripts allow-same-origin allow-forms", sandboxOf(iframe))

        h.window.setFrameAndVisibleRegion(9201, NativeRect(30, 40, 300, 150), null, emptyList())
        assertEquals("30px,40px,300px,150px", slotBox(9201))
        h.window.setFrameAndVisibleRegion(9201, NativeRect(60, 10, 300, 150), NativeRect(0, 0, 200, 100), emptyList())
        assertEquals("60px,10px,140px,90px", slotBox(9201))
        assertEquals("", slotClipPath(9201))
        h.window.setVisibleRegion(9201, NativeRect(0, 0, 400, 400), listOf(NativeHole(NativeRect(80, 20, 40, 30), 8)))
        assertTrue(slotClipPath(9201).contains("evenodd"), "a hole is an evenodd clip-path: ${slotClipPath(9201)}")

        h.node.dispose()
        assertFalse(h.node.showing)
        null
    }

    // ----- same-origin documents -----

    @Test
    fun fr92_web_same_origin_document_runs_the_shared_cases(): Promise<JsAny?> = GlobalScope.promise<JsAny?> {
        val h = harness(9202)
        h.node.update(
            WebViewSettings(
                html = "<!doctype html><title>Start</title><script>" +
                    "window.darkpyonix.addEventListener('message', (e) => window.darkpyonix.postMessage({ back: e.data }));" +
                    "window.darkpyonix.postMessage({ a: 1 });" +
                    "</script>",
                documentStartScripts = listOf("window.__started = 'yes';"),
            ),
        )
        waitUntil("the load") { h.events.count("load ") == 1 }
        assertEquals("load true about:srcdoc", h.events.first("load "))
        assertEquals("message {\"a\":1}", h.events.first("message "))
        assertEquals("title Start", h.events.first("title "))
        assertEquals("yes", frameEval(frameOf(h.element), "String(window.__started)"))
        assertEquals("CSS1Compat", frameEval(frameOf(h.element), "document.compatMode"), "the prelude keeps the doctype first")

        h.node.evaluate(7, "1+1")
        waitUntil("the script result") { h.events.first("result 7") != null }
        assertEquals("result 7 2", h.events.first("result 7"))

        h.node.postMessage("{\"b\":2}")
        waitUntil("the echo") { h.events.count("message ") == 2 }
        assertEquals("message {\"back\":{\"b\":2}}", h.events.log.last { it.startsWith("message ") })

        h.node.dispose()
        null
    }

    @Test
    fun fr92_web_cross_origin_document_rules(): Promise<JsAny?> = GlobalScope.promise<JsAny?> {
        val h = harness(9203)
        h.node.update(WebViewSettings(url = dataPage("<p>other</p>"), allowedOrigins = listOf("https://allowed.example")))
        waitUntil("the load") { h.events.count("load ") == 1 }

        h.node.evaluate(3, "1+1")
        assertEquals("error 3 cross-origin document", h.events.first("error 3"))

        val iframe = frameOf(h.element)
        postFromFrame(iframe, "https://allowed.example", "{\"ok\":true}")
        postFromFrame(iframe, "https://elsewhere.example", "{\"ok\":false}")
        postFromFrameRaw(iframe, "https://allowed.example", false)
        assertEquals(listOf("message {\"ok\":true}"), h.events.log.filter { it.startsWith("message ") })

        h.node.dispose()
        null
    }

    @Test
    fun fr92_web_app_scheme_through_the_service_worker(): Promise<JsAny?> = GlobalScope.promise<JsAny?> {
        if (!serviceWorkersAvailable()) fail("this page cannot register a service worker; the test requires a secure context in Chromium")
        val h = harness(9204, realWorker = true)
        h.node.update(
            WebViewSettings(
                url = "app://main/index.html",
                schemes = listOf("app"),
                documentStartScripts = listOf("window.__first = !document.getElementById('x');"),
            ),
        )
        waitUntil("the page's request", timeoutMillis = 8000) { h.events.requests.isNotEmpty() }
        assertEquals("request GET app://main/index.html", h.events.first("request "))
        h.node.answer(
            h.events.requests[0],
            200,
            "text/html",
            mapOf("x-served-by" to "host"),
            (
                "<!doctype html><p id=x>from the app</p><script>" +
                    "fetch('data.txt').then((r) => r.text()).then((t) => " +
                    "window.darkpyonix.postMessage(document.getElementById('x').textContent + '|' + window.__first + '|' + t));" +
                    "</script>"
                ).encodeToByteArray(),
        )
        // The page's relative request stays under the node's key and comes back to it.
        waitUntil("the subresource request", timeoutMillis = 4000) { h.events.requests.size == 2 }
        assertEquals("request GET app://main/data.txt", h.events.log.last { it.startsWith("request ") })
        h.node.answer(h.events.requests[1], 200, "text/plain", emptyMap(), "payload".encodeToByteArray())
        waitUntil("the page's message", timeoutMillis = 4000) { h.events.count("message ") == 1 }
        assertEquals("message \"from the app|true|payload\"", h.events.first("message "))
        assertEquals("from the app", frameEval(frameOf(h.element), "document.getElementById('x').textContent"))
        assertEquals("load true app://main/index.html", h.events.first("load "))
        h.node.dispose()
        null
    }

    @Test
    fun fr92_web_same_origin_url_runs_start_scripts_first(): Promise<JsAny?> = GlobalScope.promise<JsAny?> {
        if (!serviceWorkersAvailable()) fail("this page cannot register a service worker; the test requires a secure context in Chromium")
        val page = resolveUrl("webview-same-origin.html")
        val h = harness(9207, realWorker = true)
        h.node.update(WebViewSettings(url = page, documentStartScripts = listOf("window.__started = 'first';")))
        waitUntil("the load", timeoutMillis = 8000) { h.events.count("load ") == 1 }
        assertEquals("load true $page", h.events.first("load "))
        assertTrue(frameSrc(frameOf(h.element)).contains("/__compose_rust/-/"), frameSrc(frameOf(h.element)))
        // What the page's own first script saw: the bridge and the start script already there.
        assertEquals("object,first", frameEval(frameOf(h.element), "window.__seen"))
        assertEquals("title Same origin", h.events.first("title "))
        h.node.dispose()
        null
    }

    @Test
    fun fr92_web_app_scheme_requests_reach_only_their_node(): Promise<JsAny?> = GlobalScope.promise<JsAny?> {
        val a = harness(9208)
        val b = harness(9209)
        a.node.update(WebViewSettings(url = "app://main/index.html", schemes = listOf("app")))
        b.node.update(WebViewSettings(url = "app://main/index.html", schemes = listOf("app")))
        assertEquals(1, (a.worker as FakeWorker).started)
        val keyA = (a.node as WebIframeNode).nodeKey
        val keyB = (b.node as WebIframeNode).nodeKey
        assertTrue(keyA != keyB)
        assertEquals("http://page.test/__compose_rust/app/$keyB/main/index.html", frameSrc(frameOf(b.element)))

        // The same URL under b's key is b's, and only b's.
        val channel = workerAsk("app://main/index.html", "app", keyB)
        waitUntil("the claim") { workerReply(channel) != "" }
        assertEquals("score 1", workerReply(channel))
        workerServe(channel, "GET", "iframe")
        waitUntil("the request") { b.events.requests.isNotEmpty() }
        assertEquals(0, a.events.count("request "))
        b.node.answer(b.events.requests[0], 200, "text/html", mapOf("x-a" to "1"), "<p>from the app</p>".encodeToByteArray())
        waitUntil("the answer") { workerReply(channel).startsWith("answer") }
        val answer = workerReply(channel)
        assertTrue(answer.startsWith("answer 200 text/html x-a=1 <p>from the app</p>"), answer)
        assertTrue(answer.contains("__composeRustInstall"), "a document answer carries the bridge prelude")

        // A key no node has is nobody's.
        val foreign = workerAsk("app://main/x", "app", "no-such-node")
        waitUntil("the refusal") { workerReply(foreign) != "" }
        assertEquals("score 0", workerReply(foreign))

        // Failed, and unanswered past 30 seconds: both a network error, the second cancelled.
        val failed = workerAsk("app://main/a.js", "app", keyA)
        waitUntil("the claim") { workerReply(failed) != "" }
        workerServe(failed, "GET", "script")
        waitUntil("the request") { a.events.requests.size == 1 }
        a.node.fail(a.events.requests[0])
        waitUntil("the failure") { workerReply(failed) == "fail" }

        val late = workerAsk("app://main/b.js", "app", keyA)
        waitUntil("the claim") { workerReply(late) != "" }
        workerServe(late, "GET", "script")
        waitUntil("the request") { a.events.requests.size == 2 }
        a.clock[0] += 30_000.0
        a.node.expire()
        waitUntil("the timeout") { workerReply(late) == "fail" }
        assertEquals("cancelled ${a.events.requests[1]}", a.events.first("cancelled "))
        assertEquals(0, b.events.count("cancelled "))

        a.node.dispose()
        b.node.dispose()
        null
    }

    @Test
    fun fr92_web_app_shortcut_in_a_same_origin_frame_reaches_compose(): Promise<JsAny?> = GlobalScope.promise<JsAny?> {
        createKeyViewport()
        val connection = FakeHostConnection(
            listOf(
                Mutation.Create(KEY_ROOT, WidgetKind.Box),
                Mutation.SetModifier(KEY_ROOT, 0, ProtocolModifier.FillMaxWidth),
                Mutation.SetModifier(KEY_ROOT, 1, ProtocolModifier.FillMaxHeight),
                Mutation.SetProp(KEY_ROOT, PropertyKind.OnKeyDown, PropertyValue.Integer(KEY_HANDLER)),
                Mutation.RequestFocus(KEY_ROOT),
            ),
        )
        connection.respondWith { event -> HostResponse(result = if (event is HostEvent.KeyDown) 1 else 0) }
        try {
            ComposeViewport(KEY_VIEWPORT) {
                ComposeRustContent(rememberComposeRustHost(remember { connection }), Modifier.fillMaxSize())
            }
            withTimeout(10_000) {
                while (!connection.initialized || !keyCanvasReady()) delay(20)
            }
            delay(250)
            val h = harness(9210)
            h.node.update(WebViewSettings(html = "<input id=a>"))
            waitUntil("the load") { h.events.count("load ") == 1 }
            val prevented = frameEval(
                frameOf(h.element),
                "(() => { const e = new KeyboardEvent('keydown', { key: 'w', code: 'KeyW', ctrlKey: true, bubbles: true, cancelable: true });" +
                    " document.getElementById('a').dispatchEvent(e); return e.defaultPrevented; })()",
            )
            withTimeout(5_000) {
                while (connection.events.none { it is HostEvent.KeyDown }) delay(20)
            }
            val key = connection.events.filterIsInstance<HostEvent.KeyDown>().first()
            assertEquals(KEY_HANDLER, key.handlerId)
            assertTrue(key.ctrlKey, "the shortcut kept its Ctrl")
            assertEquals("true", prevented, "the application consumed the shortcut, so the page did not get it")
            h.node.dispose()
        } finally {
            removeKeyViewport()
        }
        null
    }

    @Test
    fun fr92_web_focus_leaves_through_the_sentinels(): Promise<JsAny?> = GlobalScope.promise<JsAny?> {
        val shared = ArrayList<String>()
        val h = harness(9205, shared = shared)
        h.node.update(WebViewSettings(html = "<input id=a><input id=b>"))
        waitUntil("the load") { h.events.count("load ") == 1 }
        h.node.focus(true)
        assertEquals("a", frameEval(frameOf(h.element), "document.activeElement && document.activeElement.id"))
        focusSentinel(h.element, after = true)
        waitUntil("the scene's focus") { shared.lastOrNull() == "focus false" }
        assertEquals(listOf("focus true", "leaving forward", "focus false"), shared.filter { !it.startsWith("load ") })

        shared.clear()
        h.node.focus(false)
        assertEquals("b", frameEval(frameOf(h.element), "document.activeElement && document.activeElement.id"))
        focusSentinel(h.element, after = false)
        waitUntil("the scene's focus") { shared.lastOrNull() == "focus false" }
        assertEquals(listOf("focus true", "leaving backward", "focus false"), shared)

        h.node.dispose()
        null
    }

    @Test
    fun fr92_web_without_service_worker_is_unavailable(): Promise<JsAny?> = GlobalScope.promise<JsAny?> {
        val h = harness(9206, workerAvailable = false)
        h.node.update(WebViewSettings(url = "app://main/", schemes = listOf("app")))
        h.node.update(WebViewSettings(url = "app://main/other", schemes = listOf("app")))
        assertEquals(listOf("unavailable service worker unavailable"), h.events.log)
        assertFalse(h.node.showing)
        h.node.dispose()
        null
    }

    // ----- the web's limits -----

    @Test
    fun fr92_web_cross_origin_navigation_is_not_intercepted(): Promise<JsAny?> = GlobalScope.promise<JsAny?> {
        val h = harness(9211)
        h.events.verdict = WebNavigationVerdict.Consumed
        h.node.update(
            WebViewSettings(
                url = dataPage(
                    "<a id=next href=\"data:text/html,second\">next</a>" +
                        "<script>setTimeout(() => document.getElementById('next').click(), 20)</script>",
                ),
            ),
        )
        waitUntil("both loads") { h.events.count("load ") == 2 }
        assertEquals(0, h.events.count("navigation "))
        h.node.dispose()
        null
    }

    @Test
    fun fr92_web_cross_origin_load_always_reports_success(): Promise<JsAny?> = GlobalScope.promise<JsAny?> {
        val h = harness(9212)
        h.node.update(WebViewSettings(url = "http://127.0.0.1:9/no/such/page"))
        waitUntil("the load") { h.events.count("load ") == 1 }
        assertEquals("load true http://127.0.0.1:9/no/such/page", h.events.first("load "))
        h.node.dispose()
        null
    }

    @Test
    fun fr92_web_cross_origin_evaluate_javascript_fails(): Promise<JsAny?> = GlobalScope.promise<JsAny?> {
        val h = harness(9213)
        h.node.update(WebViewSettings(url = dataPage("<p>other</p>")))
        waitUntil("the load") { h.events.count("load ") == 1 }
        h.node.evaluate(11, "document.title")
        assertEquals(listOf("error 11 cross-origin document"), h.events.log.filter { it.startsWith("error ") || it.startsWith("result ") })
        h.node.dispose()
        null
    }

    @Test
    fun fr92_web_cross_origin_gets_no_bridge_or_scripts(): Promise<JsAny?> = GlobalScope.promise<JsAny?> {
        startProbe()
        val h = harness(9214)
        h.node.update(
            WebViewSettings(
                url = dataPage(
                    "<script>" +
                        "parent.postMessage({ probe: typeof window.darkpyonix + ',' + typeof window.__started }, '*');" +
                        "parent.postMessage({ darkpyonix: '\"foreign\"' }, '*');" +
                        "window.addEventListener('message', () => parent.postMessage({ probe: 'echo' }, '*'));" +
                        "</script>",
                ),
                documentStartScripts = listOf("window.__started = 1;"),
                allowedOrigins = listOf("https://allowed.example"),
            ),
        )
        waitUntil("the probe") { probes().isNotEmpty() }
        assertEquals("undefined,undefined", probes())
        h.node.postMessage("{\"to\":\"page\"}")
        delay(200)
        assertEquals("undefined,undefined", probes(), "post_message reached a document of another origin")
        assertEquals(0, h.events.count("message "))
        stopProbe()
        h.node.dispose()
        null
    }

    @Test
    fun fr92_web_cross_origin_title_is_not_reported(): Promise<JsAny?> = GlobalScope.promise<JsAny?> {
        val h = harness(9215)
        h.node.update(
            WebViewSettings(
                url = dataPage("<title>First</title><script>setTimeout(() => { document.title = 'Second'; }, 10)</script>"),
            ),
        )
        waitUntil("the load") { h.events.count("load ") == 1 }
        delay(150)
        assertEquals(0, h.events.count("title "))
        h.node.dispose()
        null
    }

    @Test
    fun fr92_web_cross_origin_new_window_is_blocked_silently(): Promise<JsAny?> = GlobalScope.promise<JsAny?> {
        val h = harness(9216)
        h.node.update(
            WebViewSettings(
                url = dataPage(
                    "<a id=out target=_blank href=\"https://example.com/\">out</a><script>" +
                        "try { window.open('https://example.com/'); } catch (e) {}" +
                        "document.getElementById('out').click();" +
                        "</script>",
                ),
            ),
        )
        waitUntil("the load") { h.events.count("load ") == 1 }
        delay(150)
        assertEquals(0, h.events.count("newWindow "))
        assertEquals(1, h.events.count("load "), "the frame stayed where it was")
        h.node.dispose()
        null
    }

    @Test
    fun fr92_web_cross_origin_focus_keeps_app_shortcuts(): Promise<JsAny?> = GlobalScope.promise<JsAny?> {
        installCanvasKeyCounter()
        try {
            // A document of the page's origin gives the application its shortcut first...
            val same = harness(9217)
            same.node.update(
                WebViewSettings(
                    html = "<script>window.addEventListener('load', () => window.dispatchEvent(" +
                        "new KeyboardEvent('keydown', { key: 'w', ctrlKey: true, bubbles: true })))</script>",
                ),
            )
            waitUntil("the shortcut through the same-origin document") { canvasKeyCount() == 1 }
            same.node.dispose()

            // ...a document of another origin keeps its keys.
            val other = harness(9218)
            other.node.update(
                WebViewSettings(
                    url = dataPage(
                        "<script>window.dispatchEvent(new KeyboardEvent('keydown', { key: 'w', ctrlKey: true, bubbles: true }));" +
                            "document.dispatchEvent(new KeyboardEvent('keydown', { key: 'q', metaKey: true, bubbles: true }));</script>",
                    ),
                ),
            )
            waitUntil("the load") { other.events.count("load ") == 1 }
            delay(100)
            assertEquals(1, canvasKeyCount(), "a key in a document of another origin reached the application")
            other.node.dispose()
        } finally {
            removeCanvasKeyCounter()
        }
        null
    }

    @Test
    fun fr92_web_never_reports_process_gone(): Promise<JsAny?> = GlobalScope.promise<JsAny?> {
        val h = harness(9219)
        h.node.update(
            WebViewSettings(html = "<script>const end = Date.now() + 150; while (Date.now() < end) {}</script>"),
        )
        waitUntil("the load") { h.events.count("load ") == 1 }
        // The browser drops the frame under the node.
        dropFrame(h.element)
        delay(150)
        h.node.reload()
        h.node.expire()
        delay(100)
        assertEquals(0, h.events.count("gone "))
        assertEquals(0, h.events.count("unavailable "))
        h.node.dispose()
        null
    }

    @Test
    fun fr92_web_ignores_dev_tools_profile_and_user_agent(): Promise<JsAny?> = GlobalScope.promise<JsAny?> {
        val h = harness(9220)
        val base = WebViewSettings(html = "<p>state</p>")
        h.node.update(base)
        waitUntil("the load") { h.events.count("load ") == 1 }
        val before = h.element
        frameEval(frameOf(before), "(window.__kept = 42, '')")

        h.node.update(base.copy(devTools = true))
        h.node.update(base.copy(devTools = true, profile = "work"))
        h.node.update(base.copy(devTools = true, profile = "work", userAgentSuffix = "Ember/1"))
        delay(100)

        assertTrue(sameObject(before, h.element), "the frame was made again")
        assertEquals("42", frameEval(frameOf(h.element), "String(window.__kept)"))
        assertEquals(1, h.events.count("load "))
        assertEquals(0, h.events.count("unavailable "))
        h.node.dispose()
        null
    }

    @Test
    fun fr92_web_blocks_file_urls_regardless_of_file_root(): Promise<JsAny?> = GlobalScope.promise<JsAny?> {
        val h = harness(9221)
        h.events.verdict = WebNavigationVerdict.Allowed
        h.node.update(
            WebViewSettings(
                html = "<script>window.__kept = 1; fetch('file:///etc/hosts').then(" +
                    "() => window.darkpyonix.postMessage('read'), () => window.darkpyonix.postMessage('blocked'));</script>",
                fileRoot = "/etc",
            ),
        )
        waitUntil("the fetch") { h.events.count("message ") == 1 }
        assertEquals("message \"blocked\"", h.events.first("message "))

        // A navigation to a file under the file root is refused even when the handler lets it through.
        frameEval(frameOf(h.element), "(location.href = 'file:///etc/hosts', '')")
        delay(150)
        assertEquals("1", frameEval(frameOf(h.element), "String(window.__kept)"))

        // So is a file as the node's url: nothing loads.
        val src = frameSrc(frameOf(h.element))
        h.node.update(WebViewSettings(html = null, url = "file:///etc/hosts", fileRoot = "/etc"))
        assertEquals("load false file:///etc/hosts", h.events.log.last { it.startsWith("load ") })
        assertEquals(src, frameSrc(frameOf(h.element)))
        h.node.dispose()
        null
    }

    @Test
    fun fr92_web_reports_unavailable_only_without_service_worker(): Promise<JsAny?> = GlobalScope.promise<JsAny?> {
        val settings = listOf(
            WebViewSettings(url = "app://main/", schemes = listOf("app")),
            WebViewSettings(url = "app://main/", schemes = listOf("app", "ember"), devTools = true, profile = "p"),
            WebViewSettings(html = "<p>x</p>", schemes = listOf("app"), allowedOrigins = listOf("https://a.example")),
            WebViewSettings(url = dataPage("<p>x</p>"), userAgentSuffix = "X", documentStartScripts = listOf("1")),
            WebViewSettings(),
        )
        for ((index, each) in settings.withIndex()) {
            val h = harness(9230 + index)
            h.node.update(each)
            h.node.update(each.copy(schemes = each.schemes + "more"))
            h.node.evaluate(1, "1")
            h.node.expire()
            assertEquals(0, h.events.count("unavailable "), "settings $index made the node unavailable")
            h.node.dispose()
        }
        null
    }

    @Test
    fun fr92_web_clip_path_cuts_rounded_holes() {
        val path = WebNativeViewWindow.clipPath(
            NativeRect(10, 10, 100, 50),
            listOf(NativeHole(NativeRect(20, 20, 40, 20), 4), NativeHole(NativeRect(500, 500, 10, 10), 0)),
            2.0,
        )
        assertEquals(
            "path(evenodd, \"M0 0H50V25H0ZM7 5H23A2 2 0 0 1 25 7V13A2 2 0 0 1 23 15H7A2 2 0 0 1 5 13V7A2 2 0 0 1 7 5Z\")",
            path,
        )
        assertEquals("", WebNativeViewWindow.clipPath(NativeRect(0, 0, 10, 10), emptyList(), 1.0))
    }

    @Test
    fun fr92_web_srcdoc_keeps_the_doctype_first() {
        assertEquals("<!DOCTYPE html><base href=\"https://a/\">P<p>", srcdoc("  <!DOCTYPE html><p>", "https://a/", "P"))
        assertEquals("P<p>", srcdoc("<p>", null, "P"))
    }
}

private fun encodeUriComponent(text: String): String = js("encodeURIComponent(text)")

private fun frameOf(wrapper: JsAny): JsAny = js("wrapper.__crw.iframe")

private fun isIframe(element: JsAny): Boolean = js("element.tagName === 'IFRAME'")

private fun sandboxOf(iframe: JsAny): String = js("String(iframe.getAttribute('sandbox'))")

private fun frameSrc(iframe: JsAny): String = js("String(iframe.getAttribute('src') || '')")

private fun sameObject(a: JsAny, b: JsAny): Boolean = js("a === b")

private fun frameEval(iframe: JsAny, code: String): String = js("String(iframe.contentWindow.eval(code))")

private fun dropFrame(wrapper: JsAny): Unit = js("{ const f = wrapper.__crw.iframe; if (f.parentNode) f.parentNode.removeChild(f); }")

private fun focusSentinel(wrapper: JsAny, after: Boolean): Unit = js(
    "{ const nodes = wrapper.children; (after ? nodes[nodes.length - 1] : nodes[0]).focus(); }"
)

private fun slotBox(id: Int): String = js(
    """(() => {
        const c = globalThis.__composeRustNativeSlots.get(id).container;
        return [c.style.left, c.style.top, c.style.width, c.style.height].join(',');
    })()"""
)

private fun slotClipPath(id: Int): String = js(
    "String(globalThis.__composeRustNativeSlots.get(id).container.style.clipPath || '')"
)

private fun postFromFrame(iframe: JsAny, origin: String, json: String): Unit = js(
    "{ window.dispatchEvent(new MessageEvent('message', { data: { darkpyonix: json }, origin, source: iframe.contentWindow })); }"
)

/** A message that is not the application's shape, or not from this frame. */
private fun postFromFrameRaw(iframe: JsAny, origin: String, fromFrame: Boolean): Unit = js(
    """{
        window.dispatchEvent(new MessageEvent('message', { data: { other: 1 }, origin, source: iframe.contentWindow }));
        window.dispatchEvent(new MessageEvent('message', { data: { darkpyonix: '1' }, origin, source: fromFrame ? iframe.contentWindow : window }));
    }"""
)

private fun startProbe(): Unit = js(
    """{
        globalThis.__probes = [];
        globalThis.__probeListener = (e) => { if (e.data && e.data.probe) globalThis.__probes.push(e.data.probe); };
        window.addEventListener('message', globalThis.__probeListener);
    }"""
)

private fun probes(): String = js("globalThis.__probes.join('|')")

private fun stopProbe(): Unit = js("{ window.removeEventListener('message', globalThis.__probeListener); }")

private fun installCanvasKeyCounter(): Unit = js(
    """{
        const c = document.createElement('canvas');
        c.id = 'compose-rust-test-canvas';
        c.tabIndex = 0;
        globalThis.__canvasKeys = 0;
        c.addEventListener('keydown', (e) => { globalThis.__canvasKeys += 1; e.preventDefault(); });
        document.body.insertBefore(c, document.body.firstChild);
    }"""
)

private fun canvasKeyCount(): Int = js("globalThis.__canvasKeys | 0")

private fun removeCanvasKeyCounter(): Unit = js(
    "{ const c = document.getElementById('compose-rust-test-canvas'); if (c) c.remove(); }"
)

/** Asks the page, as the service worker does, for node [node]'s request [url]; returns the worker's end of the channel. */
private fun workerAsk(url: String, kind: String, node: String): JsAny = js(
    """(() => {
        const channel = new MessageChannel();
        const state = { port: channel.port1, reply: '' };
        channel.port1.onmessage = (event) => {
            const m = event.data || {};
            if ('score' in m) state.reply = 'score ' + m.score;
            else if (m.t === 'answer') state.reply = 'answer ' + m.status + ' ' + m.mime + ' ' +
                (m.headers || []).map((p) => p[0] + '=' + p[1]).join(',') + ' ' +
                new TextDecoder().decode(m.body) + ' ' + (m.prelude || '');
            else if (m.t === 'fail') state.reply = 'fail';
        };
        globalThis.__composeRustWebViewWorker({ t: 'compose-rust-claim', url, kind, node }, channel.port2);
        return state;
    })()"""
)

private fun workerReply(state: JsAny): String = js("state.reply")

private fun workerServe(state: JsAny, method: String, destination: String): Unit = js(
    "{ state.reply = ''; state.port.postMessage({ t: 'serve', method, headers: [['accept', '*/*']], body: null, destination }); }"
)

private fun serviceWorkersAvailable(): Boolean = js(
    "!!(globalThis.isSecureContext && typeof navigator !== 'undefined' && navigator.serviceWorker)"
)

private fun resolveUrl(path: String): String = js("new URL(path, document.baseURI).href")

private const val KEY_VIEWPORT = "web-webview-key-test"
private const val KEY_ROOT = 1
private const val KEY_HANDLER = 77L

private fun createKeyViewport(): Unit = js("""{
    const old = document.getElementById('web-webview-key-test');
    if (old) old.remove();
    const container = document.createElement('div');
    container.id = 'web-webview-key-test';
    container.style.width = '400px';
    container.style.height = '300px';
    document.body.appendChild(container);
}""")

private fun keyCanvasReady(): Boolean = js("""(() => {
    const root = document.getElementById('web-webview-key-test');
    return !!root?.firstElementChild?.firstElementChild?.shadowRoot?.querySelector('canvas');
})()""")

private fun removeKeyViewport(): Unit = js("document.getElementById('web-webview-key-test')?.remove()")
