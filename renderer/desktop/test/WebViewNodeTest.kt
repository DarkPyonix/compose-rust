package dev.darkpyonix.composerust.foundation

import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.thisisthepy.compose.window.NavigationDecision
import org.thisisthepy.compose.window.WebFocusDirection
import org.thisisthepy.compose.window.WebResourceReply
import org.thisisthepy.compose.window.WebResourceRequest
import org.thisisthepy.compose.window.WebView
import org.thisisthepy.compose.window.WebViewAvailability
import org.thisisthepy.compose.window.WebViewConfig
import org.thisisthepy.compose.window.WebViewHost
import org.thisisthepy.compose.window.WebViewListener
import org.thisisthepy.compose.window.WebViewState

/**
 * A view that records what it was asked to do. Like the toolkit's, it drops a load asked for before
 * it is ready.
 */
private class FakeWebView(override val handle: Long) : WebView {
    override var state = WebViewState.Creating
    val calls = ArrayList<String>()
    var destroyed = false
    var scriptResult: Result<String> = Result.success("2")

    override fun loadUrl(url: String) { if (state == WebViewState.Ready) calls += "loadUrl $url" }
    override fun loadHtml(html: String, baseUrl: String?) {
        if (state == WebViewState.Ready) calls += "loadHtml $html $baseUrl"
    }
    override fun reload() { calls += "reload" }
    override fun stop() { calls += "stop" }
    override fun goBack() { calls += "goBack" }
    override fun goForward() { calls += "goForward" }
    override fun evaluateJavaScript(script: String, onResult: (Result<String>) -> Unit) {
        calls += "evaluate $script"
        onResult(scriptResult)
    }
    override fun postMessage(json: String) { calls += "post $json" }
    override fun setZoom(factor: Double) { calls += "zoom $factor" }
    override fun focus(direction: WebFocusDirection) { calls += "focus $direction" }
    override fun destroy() {
        destroyed = true
        state = WebViewState.Gone
    }
}

/** A host that hands out [FakeWebView]s and keeps each config and listener. */
private class FakeWebViewHost(
    override var availability: WebViewAvailability = WebViewAvailability.Available,
) : WebViewHost {
    val configs = ArrayList<WebViewConfig>()
    val listeners = ArrayList<WebViewListener>()
    val views = ArrayList<FakeWebView>()

    override fun create(config: WebViewConfig, listener: WebViewListener): WebView {
        configs += config
        listeners += listener
        return FakeWebView(0x1000L + views.size).also { views += it }
    }

    /** The newest view becomes ready, as the toolkit reports it after `create` returned. */
    fun ready() {
        views.last().state = WebViewState.Ready
        listeners.last().onReady(views.last())
    }

    /** The newest view's page process ends: the toolkit calls the view gone, then reports it. */
    fun processGone(reason: String) {
        views.last().state = WebViewState.Gone
        listeners.last().onProcessGone(reason)
    }
}

private class Reply : WebResourceReply {
    var status: Int? = null
    var headers: Map<String, String>? = null
    var body: ByteArray? = null
    var failed = false

    override fun respond(status: Int, headers: Map<String, String>, body: ByteArray) {
        this.status = status
        this.headers = headers
        this.body = body
    }

    override fun fail() {
        failed = true
    }
}

/** Every report the node made, in order, as text. */
private class RecordedEvents(var verdict: WebNavigationVerdict = WebNavigationVerdict.NoHandler) : WebViewNodeEvents {
    val log = ArrayList<String>()
    val requests = ArrayList<Long>()
    val scripts = ArrayList<Pair<Long, Result<String>>>()

    override fun unavailable(reason: String) { log += "unavailable $reason" }
    override fun navigationStarting(url: String, userInitiated: Boolean): WebNavigationVerdict {
        log += "navigation $url $userInitiated"
        return verdict
    }
    override fun newWindowRequested(url: String, userInitiated: Boolean) { log += "newWindow $url" }
    override fun loadFinished(url: String, success: Boolean) { log += "loaded $url $success" }
    override fun titleChanged(title: String) { log += "title $title" }
    override fun message(json: String) { log += "message $json" }
    override fun resourceRequested(requestId: Long, url: String, method: String, headers: Map<String, String>, body: ByteArray?) {
        requests += requestId
        log += "resource $requestId $method $url $headers"
    }
    override fun resourceCancelled(requestId: Long) { log += "cancelled $requestId" }
    override fun scriptResult(requestId: Long, result: Result<String>) { scripts += requestId to result }
    override fun focusLeaving(forward: Boolean) { log += "focusLeaving $forward" }
    override fun processGone(reason: String) { log += "gone $reason" }
}

private class Node(
    val host: FakeWebViewHost = FakeWebViewHost(),
    val events: RecordedEvents = RecordedEvents(),
    profileRoot: String? = null,
) {
    var now = 0L
    val attached = ArrayList<Long>()
    val controller = WebViewNodeController(
        host = host,
        attach = { attached += it },
        events = events,
        profileRoot = profileRoot,
        clockMillis = { now },
    )
}

/** A window with a native view slot. */
private class SlotWindow(override val parentHandle: Long = 42L) : NativeViewWindow {
    override val parentKind = 1
    override val scale = 1f
    override fun attach(id: Int, handle: Long) = true
    override fun setFrame(id: Int, x: Int, y: Int, width: Int, height: Int) {}
    override fun setVisibleRegion(id: Int, clip: NativeRect?, holes: List<NativeHole>) {}
    override fun setVisible(id: Int, visible: Boolean) {}
    override fun focus(id: Int) {}
    override fun focusScene() {}
    override fun detach(id: Int) {}
    override var events: NativeViewWindowEvents? = null
}

/**
 * A `WebView` node's settings turned into the toolkit's webview, against a stand-in for the
 * toolkit's host: what the view is made with, when it shows, what the Host hears, and how the
 * window loop runs the webview's own loop.
 */
class WebViewNodeTest {
    @AfterTest
    fun noViewsLeft() {
        WebViewPlatform.live = 0
        WebViewPlatform.hosts = null
    }

    @Test
    fun fr92_unavailable_system_reports_once_and_draws_the_fallback() {
        val node = Node(FakeWebViewHost(WebViewAvailability.Unavailable("libwebkit2gtk-4.1")))
        node.controller.update(WebViewSettings(url = "https://example.com/"))
        node.controller.update(WebViewSettings(url = "https://example.com/other"))
        assertEquals(listOf("unavailable libwebkit2gtk-4.1"), node.events.log)
        assertFalse(node.controller.showing)
        assertTrue(node.host.configs.isEmpty(), "nothing is made on a system without a webview")
    }

    @Test
    fun fr92_failed_creation_reports_unavailable_once() {
        val node = Node()
        node.controller.update(WebViewSettings(url = "https://example.com/"))
        node.host.listeners.last().onFailed("the WebView2 runtime is not installed")
        node.host.listeners.last().onFailed("again")
        assertEquals(listOf("unavailable the WebView2 runtime is not installed"), node.events.log)
        assertFalse(node.controller.showing)
        assertTrue(node.attached.isEmpty())
        assertEquals(0, WebViewPlatform.live)
    }

    @Test
    fun fr92_ready_view_is_attached_to_the_slot_and_shows() {
        val node = Node()
        var shown = false
        node.controller.onShowingChanged = { shown = it }
        node.controller.update(WebViewSettings(url = "https://example.com/"))
        assertFalse(node.controller.showing, "the fallback draws until the toolkit says the view is ready")
        node.host.ready()
        assertEquals(listOf(0x1000L), node.attached)
        assertTrue(shown)
        node.controller.dispose()
        assertEquals(listOf(0x1000L, 0L), node.attached, "taken out of the slot before it is destroyed")
        assertTrue(node.host.views.single().destroyed)
    }

    @Test
    fun fr92_settings_reach_the_config() {
        val node = Node(profileRoot = "/home/u/.local/share/app/webview")
        node.controller.update(
            WebViewSettings(
                html = "<p>hi</p>",
                baseUrl = "app://local/",
                devTools = true,
                profile = "main",
                documentStartScripts = listOf("window.x = 1"),
                userAgentSuffix = "Ember/1",
                schemes = listOf("app"),
            ),
        )
        val config = node.host.configs.single()
        assertNull(config.url)
        assertEquals("<p>hi</p>", config.html)
        assertEquals("app://local/", config.baseUrl)
        assertTrue(config.devTools)
        assertEquals("/home/u/.local/share/app/webview/main", config.profileDirectory)
        assertEquals(listOf("window.x = 1"), config.documentStartScripts)
        assertEquals("Ember/1", config.userAgentSuffix)
        assertEquals(setOf("app"), config.schemes.keys)
    }

    @Test
    fun fr92_release_profile_sends_dev_tools_off() {
        // The Host's release profile sends false; the renderer cannot see the profile and
        // follows what it was sent, both ways.
        val off = Node()
        off.controller.update(WebViewSettings(url = "https://example.com/", devTools = false))
        assertFalse(off.host.configs.single().devTools)
        val on = Node()
        on.controller.update(WebViewSettings(url = "https://example.com/", devTools = true))
        assertTrue(on.host.configs.single().devTools)
    }

    @Test
    fun fr92_create_only_change_recreates_and_warns_once() {
        // The warning is the Host's; the renderer's part is making the view again for each
        // create-time property, and loading in place for content.
        val node = Node()
        val base = WebViewSettings(url = "https://example.com/")
        node.controller.update(base)
        node.host.ready()
        val changes = listOf(
            base.copy(devTools = true),
            base.copy(devTools = true, profile = "p"),
            base.copy(devTools = true, profile = "p", documentStartScripts = listOf("1")),
            base.copy(devTools = true, profile = "p", documentStartScripts = listOf("1"), userAgentSuffix = "U"),
            base.copy(devTools = true, profile = "p", documentStartScripts = listOf("1"), userAgentSuffix = "U", schemes = listOf("app")),
            base.copy(devTools = true, profile = "p", documentStartScripts = listOf("1"), userAgentSuffix = "U", schemes = listOf("app"), allowedOrigins = listOf("https://a.b")),
            base.copy(devTools = true, profile = "p", documentStartScripts = listOf("1"), userAgentSuffix = "U", schemes = listOf("app"), allowedOrigins = listOf("https://a.b"), fileRoot = "/srv"),
        )
        for (change in changes) node.controller.update(change)
        assertEquals(1 + changes.size, node.host.views.size)
        assertTrue(node.host.views.dropLast(1).all { it.destroyed })
        assertEquals(1, WebViewPlatform.live)
    }

    @Test
    fun fr92_navigation_policy_and_file_root() {
        val blocked = Node()
        blocked.controller.update(WebViewSettings(url = "https://example.com/"))
        val closed = blocked.host.listeners.single()
        assertEquals(NavigationDecision.Deny, closed.onNavigationStarting("file:///srv/site/a.html", true, true))
        assertEquals(NavigationDecision.Deny, closed.onNavigationStarting("file:///srv/site/a.html", false, false))

        val events = RecordedEvents(WebNavigationVerdict.Allowed)
        val open = Node(events = events)
        open.controller.update(WebViewSettings(url = "https://example.com/", fileRoot = "/srv/site"))
        val listener = open.host.listeners.single()
        assertEquals(NavigationDecision.Allow, listener.onNavigationStarting("file:///srv/site/a.html", true, true))
        assertEquals(NavigationDecision.Allow, listener.onNavigationStarting("file://localhost/srv/site/sub/b%20c.png", false, false))
        assertEquals(NavigationDecision.Deny, listener.onNavigationStarting("file:///srv/site/../secret", true, true), "a handler cannot open a folder outside the root")
        assertEquals(NavigationDecision.Deny, listener.onNavigationStarting("file:///srv/site%2F..%2F..%2Fetc", true, true))
        assertEquals(NavigationDecision.Deny, listener.onNavigationStarting("file:///srv/sitex/a", true, true))
        assertEquals(NavigationDecision.Deny, listener.onNavigationStarting("file://server/srv/site/a", true, true))

        assertTrue(isUnderFileRoot("file:///C:/app/www/index.html", "C:\\app\\www"))
        assertFalse(isUnderFileRoot("file:///C:/app/other.html", "C:\\app\\www"))
        assertFalse(isUnderFileRoot("file:///srv/site/a", null))
    }

    @Test
    fun fr92_profile_without_a_name_or_root_is_temporary_and_a_name_cannot_leave_the_root() {
        assertNull(webViewProfileDirectory(null, "main"))
        assertNull(webViewProfileDirectory("/data", null))
        assertEquals("/data/______etc", webViewProfileDirectory("/data/", "../../etc"))
        assertEquals("/data/profile", webViewProfileDirectory("/data", "///"))
        val escaped = webViewProfileDirectory("/data", "../../etc")!!
        assertTrue(escaped.startsWith("/data/") && !escaped.substringAfter("/data/").contains('/'))
        assertEquals("C:\\data\\main", webViewProfileDirectory("C:\\data", "main"))
    }

    @Test
    fun fr92_content_change_loads_and_any_other_change_makes_the_view_again() {
        val node = Node()
        node.controller.update(WebViewSettings(url = "https://example.com/"))
        node.host.ready()
        node.controller.update(WebViewSettings(url = "https://example.com/b"))
        assertEquals(listOf("loadUrl https://example.com/b"), node.host.views.single().calls)
        node.controller.update(WebViewSettings(html = "<b>x</b>", baseUrl = "app://h/"))
        assertEquals("loadHtml <b>x</b> app://h/", node.host.views.single().calls.last())
        node.controller.update(WebViewSettings(html = "<b>x</b>", baseUrl = "app://h/", userAgentSuffix = "X"))
        assertEquals(2, node.host.views.size)
        assertTrue(node.host.views.first().destroyed)
        assertEquals(1, WebViewPlatform.live)
        // The first view's late report is the old view's, and changes nothing.
        node.host.listeners.first().onReady(node.host.views.first())
        assertEquals(listOf(0x1000L, 0L), node.attached)
    }

    @Test
    fun fr92_an_address_set_while_the_view_is_made_opens_when_it_is_ready() {
        val node = Node()
        node.controller.update(WebViewSettings(url = "https://example.com/"))
        node.controller.update(WebViewSettings(url = "https://example.com/b"))
        node.controller.update(WebViewSettings(url = "https://example.com/c"))
        assertEquals(1, node.host.views.size, "a new address needs no new view")
        node.host.ready()
        assertEquals(listOf("loadUrl https://example.com/c"), node.host.views.single().calls, "only the last address opens")
        assertEquals(
            NavigationDecision.Allow,
            node.host.listeners.single().onNavigationStarting("https://example.com/c", isMainFrame = true, userInitiated = false),
        )
    }

    @Test
    fun fr92_a_view_ready_with_the_address_it_was_made_with_loads_nothing_again() {
        val node = Node()
        node.controller.update(WebViewSettings(url = "https://example.com/"))
        node.controller.update(WebViewSettings(url = "https://example.com/b"))
        node.controller.update(WebViewSettings(url = "https://example.com/"))
        node.host.ready()
        assertEquals(emptyList(), node.host.views.single().calls)
    }

    @Test
    fun fr92_the_address_the_application_set_loads_with_no_handler() {
        // WebKit asks about the load the application itself started. A data: page has no
        // origin to be the application's, so the address itself is what is allowed, and the
        // system may hand it back with its characters escaped.
        val node = Node()
        node.controller.update(WebViewSettings(url = "data:text/html,<title>dx</title><p>hi"))
        val listener = node.host.listeners.single()
        fun decide(url: String) = listener.onNavigationStarting(url, isMainFrame = true, userInitiated = false)
        assertEquals(NavigationDecision.Allow, decide("data:text/html,<title>dx</title><p>hi"))
        assertEquals(NavigationDecision.Allow, decide("data:text/html,%3Ctitle%3Edx%3C/title%3E%3Cp%3Ehi"))
        assertEquals(NavigationDecision.Deny, decide("data:text/html,<p>another page"))
        assertEquals(NavigationDecision.Deny, decide("https://elsewhere.net/"))

        // A new address on the same view: its origin is the application's now, and the old one is not.
        val moved = Node()
        moved.controller.update(WebViewSettings(url = "https://example.com/"))
        moved.controller.update(WebViewSettings(url = "https://example.org/start"))
        val same = moved.host.listeners.single()
        assertEquals(NavigationDecision.Allow, same.onNavigationStarting("https://example.org/next", true, true))
        assertEquals(NavigationDecision.Deny, same.onNavigationStarting("https://example.com/", true, true))
    }

    @Test
    fun fr92_navigation_without_a_handler_stays_on_the_applications_origins() {
        val node = Node()
        node.controller.update(
            WebViewSettings(url = "https://example.com/", schemes = listOf("app"), allowedOrigins = listOf("https://login.example.org")),
        )
        val listener = node.host.listeners.single()
        fun decide(url: String) = listener.onNavigationStarting(url, isMainFrame = true, userInitiated = true)
        assertEquals(NavigationDecision.Allow, decide("https://example.com/next"))
        assertEquals(NavigationDecision.Allow, decide("app://local/index.html"))
        assertEquals(NavigationDecision.Allow, decide("https://login.example.org/sign-in"))
        assertEquals(NavigationDecision.Deny, decide("https://elsewhere.net/"))
        assertEquals(NavigationDecision.Deny, decide("file:///etc/passwd"))
        assertEquals(
            NavigationDecision.Allow,
            listener.onNavigationStarting("https://ads.net/frame", isMainFrame = false, userInitiated = false),
            "only the main frame's navigation is the Host's to decide",
        )
        assertEquals(5, node.events.log.count { it.startsWith("navigation ") })
    }

    @Test
    fun fr92_a_consumed_navigation_is_stopped_and_an_allowed_one_goes_anywhere() {
        val events = RecordedEvents(WebNavigationVerdict.Consumed)
        val node = Node(events = events)
        node.controller.update(WebViewSettings(url = "https://example.com/"))
        val listener = node.host.listeners.single()
        assertEquals(NavigationDecision.Deny, listener.onNavigationStarting("https://example.com/x", true, false))
        events.verdict = WebNavigationVerdict.Allowed
        assertEquals(NavigationDecision.Allow, listener.onNavigationStarting("https://elsewhere.net/", true, true))
    }

    @Test
    fun fr92_page_reports_reach_the_host() {
        val node = Node()
        node.controller.update(WebViewSettings(url = "https://example.com/"))
        val listener = node.host.listeners.single()
        node.host.ready()
        listener.onNewWindowRequested("https://popup.net/")
        listener.onLoadFinished("https://example.com/", true)
        listener.onTitleChanged("Hello")
        listener.onMessage("{\"a\":1}")
        listener.onFocusLeaving(WebFocusDirection.Next)
        listener.onFocusLeaving(WebFocusDirection.Previous)
        assertEquals(
            listOf(
                "newWindow https://popup.net/",
                "loaded https://example.com/ true",
                "title Hello",
                "message {\"a\":1}",
                "focusLeaving true",
                "focusLeaving false",
            ),
            node.events.log,
        )
    }

    @Test
    fun fr92_commands_reach_the_view() {
        val node = Node()
        node.controller.update(WebViewSettings(url = "https://example.com/"))
        node.host.ready()
        node.controller.postMessage("{}")
        node.controller.reload()
        node.controller.stop()
        node.controller.goBack()
        node.controller.goForward()
        node.controller.setZoom(1.5)
        node.controller.focus(forward = false)
        node.controller.evaluate(7, "1+1")
        assertEquals(
            listOf("post {}", "reload", "stop", "goBack", "goForward", "zoom 1.5", "focus Previous", "evaluate 1+1"),
            node.host.views.single().calls,
        )
        assertEquals(7L, node.events.scripts.single().first)
        assertEquals("2", node.events.scripts.single().second.getOrThrow())
    }

    @Test
    fun fr92_script_before_the_page_is_ready_fails_with_its_request_id() {
        val node = Node()
        node.controller.update(WebViewSettings(url = "https://example.com/"))
        node.controller.evaluate(3, "1+1")
        assertEquals(3L, node.events.scripts.single().first)
        assertTrue(node.events.scripts.single().second.isFailure)
    }

    @Test
    fun fr92_scheme_request_carries_its_headers_and_the_answer_reaches_the_page() {
        val node = Node()
        node.controller.update(WebViewSettings(url = "app://local/", schemes = listOf("app")))
        val reply = Reply()
        val request = WebResourceRequest("app://local/data.json", "POST", mapOf("X-Token" to "t"), byteArrayOf(1))
        node.host.configs.single().schemes.getValue("app").handle(request, reply)
        val id = node.events.requests.single()
        assertEquals("resource $id POST app://local/data.json {X-Token=t}", node.events.log.single())
        node.controller.answer(id, 200, "application/json", mapOf("Cache-Control" to "no-store"), byteArrayOf(9))
        assertEquals(200, reply.status)
        assertEquals(mapOf("Content-Type" to "application/json", "Cache-Control" to "no-store"), reply.headers)
        assertContentEquals(byteArrayOf(9), reply.body)
        node.controller.answer(id, 500, "text/plain", emptyMap(), byteArrayOf())
        assertEquals(200, reply.status, "a request is answered once")
    }

    @Test
    fun fr92_unanswered_requests_end_as_network_errors() {
        val node = Node()
        node.controller.update(WebViewSettings(url = "app://local/", schemes = listOf("app")))
        val handler = node.host.configs.single().schemes.getValue("app")
        val failed = Reply()
        val cancelled = Reply()
        val forgotten = Reply()
        handler.handle(WebResourceRequest("app://local/a", "GET", emptyMap(), null), failed)
        val cancelledRequest = WebResourceRequest("app://local/b", "GET", emptyMap(), null)
        handler.handle(cancelledRequest, cancelled)
        node.now = 1_000
        handler.handle(WebResourceRequest("app://local/c", "GET", emptyMap(), null), forgotten)
        val (a, b, _) = node.events.requests

        node.controller.fail(a)
        assertTrue(failed.failed)

        cancelledRequest.onCancelled!!.invoke()
        assertTrue("cancelled $b" in node.events.log)
        node.controller.answer(b, 200, "text/plain", emptyMap(), byteArrayOf(1))
        assertNull(cancelled.status, "an answer after the page gave up is dropped")

        node.now = WebViewNodeController.RESOURCE_TIMEOUT_MILLIS + 999
        node.controller.expire()
        assertFalse(forgotten.failed, "not yet thirty seconds")
        node.now = WebViewNodeController.RESOURCE_TIMEOUT_MILLIS + 1_000
        node.controller.expire()
        assertTrue(forgotten.failed, "a request nobody answered ends as a network error")
        assertNull(forgotten.status)
        val c = node.events.requests[2]
        assertEquals("cancelled $c", node.events.log.last(), "the Host hears the request is closed")
        node.controller.answer(c, 200, "text/plain", emptyMap(), byteArrayOf(1))
        assertNull(forgotten.status, "a late answer is dropped")
    }

    @Test
    fun fr92_open_requests_fail_when_the_node_goes() {
        val node = Node()
        node.controller.update(WebViewSettings(url = "app://local/", schemes = listOf("app")))
        val reply = Reply()
        node.host.configs.single().schemes.getValue("app").handle(WebResourceRequest("app://local/a", "GET", emptyMap(), null), reply)
        node.controller.dispose()
        assertTrue(reply.failed)
    }

    @Test
    fun fr92_process_gone_draws_the_fallback_until_a_page_loads_again() {
        val node = Node()
        node.controller.update(WebViewSettings(url = "https://example.com/"))
        node.host.ready()
        node.host.processGone("crashed")
        assertFalse(node.controller.showing)
        assertEquals("gone crashed", node.events.log.last())

        // The view never answers again, so the page comes back in a new one.
        node.controller.reload()
        assertTrue(node.host.views.first().destroyed)
        assertEquals(listOf("https://example.com/", "https://example.com/"), node.host.configs.map { it.url })
        assertFalse(node.controller.showing, "the new view is not ready yet")
        node.host.ready()
        assertTrue(node.controller.showing)
        assertEquals(node.host.views.last().handle, node.attached.last())
    }

    @Test
    fun fr92_a_new_address_after_the_process_is_gone_opens_in_a_new_view() {
        val node = Node()
        node.controller.update(WebViewSettings(url = "https://example.com/"))
        node.host.ready()
        node.host.processGone("crashed")

        node.controller.update(WebViewSettings(url = "https://example.com/"))
        assertEquals(1, node.host.views.size, "nothing changed, so the fallback stays")

        node.controller.update(WebViewSettings(url = "https://example.com/next"))
        assertTrue(node.host.views.first().destroyed)
        assertEquals("https://example.com/next", node.host.configs.last().url)
        node.host.ready()
        assertTrue(node.controller.showing)
    }

    @Test
    fun fr92_linux_loop_runs_the_webview_only_while_one_lives() {
        var pumps = 0
        WebViewPlatform.hosts = object : ToolkitWebViewHosts() {
            override fun makeHost(parentHandle: Long): WebViewHost = FakeWebViewHost()
            override val profileRoot: String? = null
            override fun pump() { pumps++ }
            override fun poll(): WebViewPoll = WebViewPoll(intArrayOf(9), 5)
        }
        fun waitMillis(frame: Int): Int {
            var waited = -1L
            WebViewLoop.wait(frame) { millis, _ -> waited = millis }
            return waited.toInt()
        }
        assertEquals(16, waitMillis(16), "no view: the loop waits as it did")
        WebViewLoop.pump()
        assertEquals(0, pumps, "no view: GTK is not touched")

        val node = webViewNode(SlotWindow(), {}, RecordedEvents())
        node.update(WebViewSettings(url = "https://example.com/"))
        assertEquals(5, waitMillis(16))
        WebViewLoop.pump()
        assertEquals(1, pumps)

        node.dispose()
        assertEquals(16, waitMillis(16), "the last view gone: the loop waits as it did")
        WebViewLoop.pump()
        assertEquals(1, pumps)
    }

    @Test
    fun fr92_window_host_is_made_at_the_first_node_and_not_before() {
        var made = 0
        val hosts = object : ToolkitWebViewHosts() {
            override fun makeHost(parentHandle: Long): WebViewHost {
                made++
                return FakeWebViewHost()
            }
            override val profileRoot: String? = null
        }
        WebViewPlatform.hosts = hosts
        val first = webViewNode(SlotWindow(), {}, RecordedEvents())
        val second = webViewNode(SlotWindow(), {}, RecordedEvents())
        assertEquals(0, made, "a node that has not been composed opens nothing")
        first.update(WebViewSettings(url = "https://example.com/"))
        second.update(WebViewSettings(url = "https://example.com/"))
        assertEquals(1, made, "one host per window")
    }

    @Test
    fun fr92_renderer_without_web_content_reports_why_and_draws_the_fallback() {
        WebViewPlatform.hosts = null
        val events = RecordedEvents()
        val node = webViewNode(SlotWindow(), {}, events)
        assertTrue(node is UnavailableWebViewNode)
        node.update(WebViewSettings(url = "https://example.com/"))
        node.update(WebViewSettings(url = "https://example.com/b"))
        node.evaluate(4, "1+1")
        assertEquals(listOf("unavailable this renderer was built without web content"), events.log)
        assertFalse(node.showing)
        assertTrue(events.scripts.single().second.isFailure)
    }

    @Test
    fun fr92_window_without_a_slot_reports_why() {
        WebViewPlatform.hosts = object : ToolkitWebViewHosts() {
            override fun makeHost(parentHandle: Long): WebViewHost = FakeWebViewHost()
            override val profileRoot: String? = null
        }
        val events = RecordedEvents()
        webViewNode(null, {}, events).update(WebViewSettings(url = "https://example.com/"))
        assertEquals(listOf("unavailable this window has no native view slot"), events.log)
    }

    @Test
    fun fr92_slot_handle_is_the_platforms_and_is_released_with_the_view() {
        val released = ArrayList<Long>()
        val host = FakeWebViewHost()
        WebViewPlatform.hosts = object : ToolkitWebViewHosts() {
            override fun makeHost(parentHandle: Long): WebViewHost = host
            override val profileRoot: String? = null
            override fun profileDirectory(profile: String?): String? = profile
            override fun slotHandle(view: WebView): Long = 77L
            override fun releaseSlotHandle(handle: Long) { released += handle }
        }
        val attached = ArrayList<Long>()
        val node = webViewNode(SlotWindow(), { attached += it }, RecordedEvents())
        node.update(WebViewSettings(url = "https://example.com/", profile = "main"))
        assertEquals("main", host.configs.single().profileDirectory, "Android names its profile")
        host.ready()
        node.dispose()
        assertEquals(listOf(77L, 0L), attached)
        assertEquals(listOf(77L), released)
    }

    @Test
    fun fr92_released_window_destroys_its_views_and_drops_its_host() {
        val made = ArrayList<FakeWebViewHost>()
        val closed = ArrayList<WebViewHost>()
        val hosts = object : ToolkitWebViewHosts() {
            override fun makeHost(parentHandle: Long): WebViewHost = FakeWebViewHost().also { made += it }
            override val profileRoot: String? = null
            override fun closeHost(host: WebViewHost) { closed += host }
        }
        WebViewPlatform.hosts = hosts
        val window = SlotWindow(7L)
        val other = SlotWindow(8L)
        val a = webViewNode(window, {}, RecordedEvents())
        val b = webViewNode(other, {}, RecordedEvents())
        a.update(WebViewSettings(url = "https://example.com/"))
        b.update(WebViewSettings(url = "https://example.com/"))
        made[0].ready()
        assertEquals(2, WebViewPlatform.live)

        hosts.releaseWindow(7L)
        assertTrue(made[0].views.single().destroyed)
        assertFalse(made[1].views.single().destroyed, "another window keeps its views")
        assertEquals(listOf<WebViewHost>(made[0]), closed)
        assertEquals(1, WebViewPlatform.live)
        a.dispose()
        assertEquals(1, WebViewPlatform.live, "disposing a released node again changes nothing")

        // A new window with the same handle (a recreated Activity) gets a new host.
        webViewNode(SlotWindow(7L), {}, RecordedEvents()).update(WebViewSettings(url = "https://example.com/"))
        assertEquals(3, made.size)
        hosts.releaseWindow(99L)
    }

    @Test
    fun fr92_profile_root_follows_each_systems_data_folder() {
        val env = mapOf("HOME" to "/home/u", "LOCALAPPDATA" to "C:\\Users\\u\\AppData\\Local")
        assertEquals("/home/u/.local/share/ember/webview", webViewProfileRoot(WebViewDataLayout.Linux, "ember", env::get))
        assertEquals(
            "/x/ember/webview",
            webViewProfileRoot(WebViewDataLayout.Linux, "ember", (env + ("XDG_DATA_HOME" to "/x"))::get),
        )
        assertEquals("/home/u/Library/Application Support/ember/webview", webViewProfileRoot(WebViewDataLayout.MacOs, "ember", env::get))
        assertEquals("C:\\Users\\u\\AppData\\Local\\ember\\webview", webViewProfileRoot(WebViewDataLayout.Windows, "ember", env::get))
        assertNull(webViewProfileRoot(WebViewDataLayout.Windows, "ember", emptyMap<String, String>()::get))
    }
}
