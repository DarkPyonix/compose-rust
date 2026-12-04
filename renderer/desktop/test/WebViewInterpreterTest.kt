package dev.darkpyonix.composerust.ui.node

import dev.darkpyonix.composerust.foundation.WebNavigationVerdict
import dev.darkpyonix.composerust.foundation.WebViewNode
import dev.darkpyonix.composerust.foundation.WebViewSettings
import dev.darkpyonix.composerust.protocol.AssetKind
import dev.darkpyonix.composerust.protocol.HostEvent
import dev.darkpyonix.composerust.protocol.Mutation
import dev.darkpyonix.composerust.protocol.PropertyKind
import dev.darkpyonix.composerust.protocol.PropertyValue
import dev.darkpyonix.composerust.protocol.Protocol
import dev.darkpyonix.composerust.protocol.WebViewWire
import dev.darkpyonix.composerust.protocol.WidgetKind
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A view that records the commands it was given. */
private class RecordingWebView : WebViewNode {
    val calls = ArrayList<String>()
    val bodies = ArrayList<ByteArray>()
    override val showing: Boolean get() = true
    override var onShowingChanged: ((Boolean) -> Unit)? = null
    override fun update(next: WebViewSettings) { calls += "update" }
    override fun answer(requestId: Long, status: Int, mime: String, headers: Map<String, String>, body: ByteArray) {
        calls += "answer $requestId $status $mime $headers"
        bodies += body
    }
    override fun fail(requestId: Long) { calls += "fail $requestId" }
    override fun expire() {}
    override fun evaluate(requestId: Long, script: String) { calls += "evaluate $requestId $script" }
    override fun postMessage(json: String) { calls += "post $json" }
    override fun reload() { calls += "reload" }
    override fun stop() { calls += "stop" }
    override fun goBack() { calls += "goBack" }
    override fun goForward() { calls += "goForward" }
    override fun setZoom(factor: Double) { calls += "zoom $factor" }
    override fun focus(forward: Boolean?) { calls += "focus $forward" }
    override fun dispose() {}
}

private const val TEXT = 1
private const val WEB = 2

/** The string list wire: a count, then each entry's length and UTF-8, padded to four. */
private fun stringList(vararg entries: String): ByteArray {
    val buffer = ByteBuffer.allocate(4 + entries.sumOf { 4 + (it.encodeToByteArray().size + 3) / 4 * 4 }).order(ByteOrder.LITTLE_ENDIAN)
    buffer.putInt(entries.size)
    for (entry in entries) {
        val bytes = entry.encodeToByteArray()
        buffer.putInt(bytes.size)
        buffer.put(bytes)
        repeat((4 - bytes.size % 4) % 4) { buffer.put(0) }
    }
    return buffer.array()
}

/**
 * The interpreter's side of a `WebView` node: its properties, the commands 44 to 48, content
 * sent as an asset, what it reports, and the events the page's reports become.
 */
class WebViewInterpreterTest {
    private val table = NodeTable().apply {
        apply(Mutation.Create(TEXT, WidgetKind.Text))
        apply(Mutation.Create(WEB, WidgetKind.WebView))
    }
    private val view = RecordingWebView()

    private fun codes(): List<Int> = table.drainErrors().map { it.code }

    @Test
    fun fr92_web_command_errors_are_protocol_errors() {
        table.node(WEB)!!.webView = view
        codes()
        table.apply(Mutation.WebViewAction(TEXT, WebViewWire.OP_RELOAD, 0f))
        table.apply(Mutation.WebViewAction(WEB, 9, 0f))
        table.apply(Mutation.WebViewAction(WEB, WebViewWire.OP_SET_ZOOM, Float.NaN))
        table.apply(Mutation.WebPostMessage(TEXT, "{}"))
        table.apply(Mutation.WebPostMessage(WEB, "", "a WebPostMessage record has a length that does not add up"))
        table.apply(Mutation.WebPostMessage(WEB, "", assetId = 404))
        table.apply(Mutation.WebEvaluateJavascript(TEXT, 1, "1+1"))
        table.apply(Mutation.WebAnswerResource(TEXT, 1, 200, 0, "text/plain", "", ByteArray(0), 0))
        table.apply(Mutation.WebFailResource(TEXT, 1))
        // The rest of the batch still applies.
        table.apply(Mutation.WebViewAction(WEB, WebViewWire.OP_GO_BACK, 0f))
        table.apply(Mutation.SetProp(TEXT, PropertyKind.Text, PropertyValue.Text("still here")))
        assertEquals(List(9) { TableError.INVALID_WEB_COMMAND }, codes())
        assertEquals(listOf("goBack"), view.calls)
        assertEquals("still here", table.node(TEXT)!!.text(PropertyKind.Text))

        // A Web property on another widget is an unsupported property, as any other is.
        table.apply(Mutation.SetProp(TEXT, PropertyKind.WebUrl, PropertyValue.Text("https://example.com/")))
        assertEquals(listOf(TableError.UNSUPPORTED_PROPERTY), codes())
    }

    @Test
    fun fr92_commands_reach_the_view_and_wait_for_one_that_is_not_made_yet() {
        table.apply(Mutation.WebPostMessage(WEB, "{\"early\":1}"))
        table.apply(Mutation.WebViewAction(WEB, WebViewWire.OP_SET_ZOOM, 1.5f))
        assertTrue(view.calls.isEmpty())
        table.node(WEB)!!.webView = view
        table.apply(Mutation.WebEvaluateJavascript(WEB, 0xFFFF_FFF0.toInt(), "1+1"))
        table.apply(Mutation.WebViewAction(WEB, WebViewWire.OP_STOP, 0f))
        table.apply(Mutation.WebFailResource(WEB, 3))
        table.apply(Mutation.FocusNativeView(WEB, true))
        assertEquals(
            listOf("post {\"early\":1}", "zoom 1.5", "evaluate 4294967280 1+1", "stop", "fail 3"),
            view.calls,
        )
        assertTrue(codes().none { it == TableError.NOT_NATIVE_VIEW }, "a WebView takes focus like a platform view")
    }

    @Test
    fun fr92_a_post_message_over_the_record_limit_goes_by_asset() {
        table.node(WEB)!!.webView = view
        val json = "{\"x\":\"" + "a".repeat(70_000) + "\"}"
        table.apply(Mutation.RegisterAsset(40, AssetKind.Bytes.ordinal + 1, json.encodeToByteArray()))
        table.apply(Mutation.WebPostMessage(WEB, "", assetId = 40))
        table.apply(Mutation.ReleaseAsset(40))
        assertEquals(listOf("post $json"), view.calls)
        assertTrue(codes().isEmpty())
        assertNull(table.assets.asset(40), "the asset is not held past the command")
    }

    @Test
    fun fr92_a_script_over_the_record_limit_goes_by_asset() {
        table.node(WEB)!!.webView = view
        val script = "/*" + "s".repeat(70_000) + "*/ 1+1"
        table.apply(Mutation.RegisterAsset(41, AssetKind.Bytes.ordinal + 1, script.encodeToByteArray()))
        table.apply(Mutation.WebEvaluateJavascript(WEB, 5, "", assetId = 41))
        table.apply(Mutation.ReleaseAsset(41))
        assertEquals(listOf("evaluate 5 $script"), view.calls)
        assertTrue(codes().isEmpty())
    }

    @Test
    fun fr92_a_body_over_the_record_limit_goes_by_asset() {
        table.node(WEB)!!.webView = view
        val body = ByteArray(100_000) { (it % 251).toByte() }
        table.apply(Mutation.RegisterAsset(42, AssetKind.Bytes.ordinal + 1, body))
        table.apply(
            Mutation.WebAnswerResource(
                WEB, 7, 200, WebViewWire.ANSWER_ASSET, "application/octet-stream",
                "Cache-Control\u0000no-store\u0000X-A\u0000b\u0000", ByteArray(0), 42,
            ),
        )
        table.apply(Mutation.ReleaseAsset(42))
        assertEquals(listOf("answer 7 200 application/octet-stream {Cache-Control=no-store, X-A=b}"), view.calls)
        assertContentEquals(body, view.bodies.single())

        // An asset nobody registered ends the request as a network error, and is reported.
        table.apply(Mutation.WebAnswerResource(WEB, 8, 200, WebViewWire.ANSWER_ASSET, "", "", ByteArray(0), 43))
        assertEquals("fail 8", view.calls.last())
        assertEquals(listOf(TableError.INVALID_WEB_COMMAND), codes())
    }

    @Test
    fun fr92_large_answer_headers_go_by_asset() {
        table.node(WEB)!!.webView = view
        val cookie = "c".repeat(70_000)
        val head = "text/plain\u0000Set-Cookie\u0000$cookie\u0000".encodeToByteArray()
        table.apply(Mutation.RegisterAsset(50, AssetKind.Bytes.ordinal + 1, head))
        table.apply(
            Mutation.WebAnswerResource(
                WEB, 3, 200, WebViewWire.ANSWER_HEAD_ASSET, "", "", "hi".encodeToByteArray(), 0,
                headAssetId = 50,
            ),
        )
        assertEquals(listOf("answer 3 200 text/plain {Set-Cookie=$cookie}"), view.calls)
        assertContentEquals("hi".encodeToByteArray(), view.bodies.last())

        // Both bits: the body is an asset as well.
        val body = ByteArray(100_000) { (it % 251).toByte() }
        table.apply(Mutation.RegisterAsset(51, AssetKind.Bytes.ordinal + 1, body))
        table.apply(
            Mutation.WebAnswerResource(
                WEB, 4, 200, WebViewWire.ANSWER_ASSET or WebViewWire.ANSWER_HEAD_ASSET, "", "", ByteArray(0), 51,
                headAssetId = 50,
            ),
        )
        table.apply(Mutation.ReleaseAsset(50))
        table.apply(Mutation.ReleaseAsset(51))
        assertEquals("answer 4 200 text/plain {Set-Cookie=$cookie}", view.calls.last())
        assertContentEquals(body, view.bodies.last())
        assertTrue(codes().isEmpty())

        // An asset with no zero byte after the MIME type, or none at all, ends the request.
        table.apply(Mutation.RegisterAsset(52, AssetKind.Bytes.ordinal + 1, "text/plain".encodeToByteArray()))
        table.apply(Mutation.WebAnswerResource(WEB, 5, 200, WebViewWire.ANSWER_HEAD_ASSET, "", "", ByteArray(0), 0, headAssetId = 52))
        assertEquals("fail 5", view.calls.last())
        table.apply(Mutation.WebAnswerResource(WEB, 6, 200, WebViewWire.ANSWER_HEAD_ASSET, "", "", ByteArray(0), 0, headAssetId = 53))
        assertEquals("fail 6", view.calls.last())
        assertEquals(listOf(TableError.INVALID_WEB_COMMAND, TableError.INVALID_WEB_COMMAND), codes())

        // On the wire: bit 1, no MIME type, and the asset id in the headers' four bytes.
        val record = ByteBuffer.allocate(36).order(ByteOrder.LITTLE_ENDIAN)
        record.putShort(47).putShort(36).putInt(WEB).putInt(7).putShort(200.toShort())
            .putShort(WebViewWire.ANSWER_HEAD_ASSET.toShort()).putInt(0).putInt(4).putInt(2)
            .putInt(50).put("ok".encodeToByteArray()).putShort(0)
        val batch = ByteBuffer.allocate(12 + 36).order(ByteOrder.LITTLE_ENDIAN)
        batch.putShort(0).putShort(12).putInt(12 + 36).putInt(1).put(record.array())
        val decoded = ArrayList<Mutation>()
        Protocol.decode(ByteBuffer.wrap(batch.array()).order(ByteOrder.LITTLE_ENDIAN)) { decoded += it }
        val answer = decoded.single() as Mutation.WebAnswerResource
        assertNull(answer.malformed)
        assertEquals(50, answer.headAssetId)
        assertEquals("", answer.mime)
        assertContentEquals("ok".encodeToByteArray(), answer.body)
    }

    @Test
    fun fr92_an_event_over_the_buffer_ceiling_is_refused_cleanly() {
        val node = table.node(WEB)!!
        node.webView = view
        for ((index, kind) in listOf(
            PropertyKind.OnWebMessage, PropertyKind.OnWebResourceRequested, PropertyKind.OnWebScriptResult,
        ).withIndex()) {
            table.apply(Mutation.SetProp(WEB, kind, PropertyValue.Integer(200L + index)))
        }
        val sent = ArrayList<HostEvent>()
        val sink = WebViewEventSink(node) { event -> sent += event; false }
        // Lowered so the test need not build a 64 MiB event.
        sink.maxEventBytes = 1_000

        // At the ceiling exactly, each still goes.
        sink.message("x".repeat(1_000 - 32))
        sink.resourceRequested(1, "u", "GET", emptyMap(), ByteArray(1_000 - 40 - 4))
        // One byte over, none of them does.
        sink.message("x".repeat(1_000 - 31))
        sink.scriptResult(2, Result.success("y".repeat(5_000)))
        sink.resourceRequested(3, "u", "GET", emptyMap(), ByteArray(1_000 - 40 - 3))
        sink.flush()

        assertEquals(
            listOf("HostEvent.WebMessage", "HostEvent.WebResourceRequested", "HostEvent.ProtocolError", "HostEvent.ProtocolError"),
            sent.map { "HostEvent." + it::class.simpleName },
        )
        val errors = sent.filterIsInstance<HostEvent.ProtocolError>()
        assertEquals(listOf(TableError.INVALID_WEB_COMMAND, TableError.INVALID_WEB_COMMAND), errors.map { it.code })
        assertTrue(errors[0].message.contains("1001 bytes"), errors[0].message)
        assertTrue(errors[1].message.contains("${32 + 5_000} bytes"), errors[1].message)
        // The request too large to send ends as a network error, and is not also reported.
        assertEquals(listOf("fail 3"), view.calls)
    }

    @Test
    fun fr92_settings_come_from_the_properties() {
        fun set(kind: PropertyKind, value: PropertyValue) = table.apply(Mutation.SetProp(WEB, kind, value))
        set(PropertyKind.WebUrl, PropertyValue.Text("app://local/index.html"))
        set(PropertyKind.WebDevTools, PropertyValue.Bool(true))
        set(PropertyKind.WebProfile, PropertyValue.Text(""))
        set(PropertyKind.WebSchemes, PropertyValue.Bytes(stringList("app", "ember")))
        set(PropertyKind.WebAllowedOrigins, PropertyValue.Bytes(stringList("https://login.example.org")))
        set(PropertyKind.WebDocumentStartScripts, PropertyValue.Bytes(stringList("window.a = 1", "가나다")))
        set(PropertyKind.WebFileRoot, PropertyValue.Text("/srv/site"))
        assertTrue(codes().isEmpty())
        assertEquals(
            WebViewSettings(
                url = "app://local/index.html",
                devTools = true,
                profile = null,
                documentStartScripts = listOf("window.a = 1", "가나다"),
                schemes = listOf("app", "ember"),
                allowedOrigins = listOf("https://login.example.org"),
                fileRoot = "/srv/site",
            ),
            table.node(WEB)!!.webViewSettings(),
        )

        // A list that cannot be read and a folder that is not absolute are reported and left out.
        set(PropertyKind.WebSchemes, PropertyValue.Bytes(byteArrayOf(5, 0, 0, 0)))
        set(PropertyKind.WebFileRoot, PropertyValue.Text("site"))
        assertEquals(listOf(TableError.UNSUPPORTED_PROPERTY, TableError.UNSUPPORTED_PROPERTY), codes())
        val settings = table.node(WEB)!!.webViewSettings()
        assertEquals(emptyList(), settings.schemes)
        assertNull(settings.fileRoot)
        assertTrue(isAbsoluteFolder("C:\\data") && isAbsoluteFolder("\\\\server\\share") && !isAbsoluteFolder("C:data"))
    }

    @Test
    fun fr92_page_reports_become_events_for_the_nodes_handlers() {
        val node = table.node(WEB)!!
        node.webView = view
        for ((index, kind) in listOf(
            PropertyKind.OnWebViewUnavailable, PropertyKind.OnWebNavigationStarting, PropertyKind.OnWebLoadFinished,
            PropertyKind.OnWebMessage, PropertyKind.OnWebResourceRequested, PropertyKind.OnWebScriptResult,
            PropertyKind.OnWebFocusLeaving,
        ).withIndex()) {
            table.apply(Mutation.SetProp(WEB, kind, PropertyValue.Integer(100L + index)))
        }
        val sent = ArrayList<HostEvent>()
        var consume = true
        val sink = WebViewEventSink(node) { event -> sent += event; consume }

        sink.unavailable("no runtime")
        sink.loadFinished("data:text/html,hi", true)
        sink.message("{\"a\":1}")
        sink.scriptResult(9, Result.failure(IllegalStateException("boom")))
        sink.focusLeaving(forward = false)
        sink.titleChanged("no handler, no event")
        assertTrue(sent.isEmpty(), "reports wait for the frame")
        assertEquals(WebNavigationVerdict.Consumed, sink.navigationStarting("https://elsewhere.net/", true))
        consume = false
        assertEquals(WebNavigationVerdict.Allowed, sink.navigationStarting("https://example.com/", false))
        sink.resourceRequested(12, "app://local/a", "GET", mapOf("Accept" to "*/*"), null)
        sink.flush()

        assertEquals(
            listOf(
                HostEvent.WebViewUnavailable(WEB, 100, 0, 0, "no runtime"),
                HostEvent.WebLoadFinished(WEB, 102, 0, WebViewWire.FLAG_SUCCESS, "data:text/html,hi"),
                HostEvent.WebMessage(WEB, 103, 0, 0, "{\"a\":1}"),
                HostEvent.WebScriptResult(WEB, 105, 9, WebViewWire.FLAG_ERROR, "boom"),
                HostEvent.WebFocusLeaving(WEB, 106, 0, WebViewWire.FOCUS_BACKWARD, ""),
                HostEvent.WebNavigationStarting(WEB, 101, 0, WebViewWire.FLAG_USER_INITIATED, "https://elsewhere.net/"),
                HostEvent.WebNavigationStarting(WEB, 101, 0, 0, "https://example.com/"),
                HostEvent.WebResourceRequested(WEB, 104, 12, "GET", "app://local/a", "Accept\u0000*/*\u0000", ByteArray(0)),
            ),
            sent,
        )

        // No handler: the policy is the renderer's, and a request nobody answers ends now.
        table.apply(Mutation.SetProp(WEB, PropertyKind.OnWebNavigationStarting, PropertyValue.None))
        table.apply(Mutation.SetProp(WEB, PropertyKind.OnWebResourceRequested, PropertyValue.None))
        assertEquals(WebNavigationVerdict.NoHandler, sink.navigationStarting("https://x/", true))
        sink.resourceRequested(13, "app://local/b", "GET", emptyMap(), null)
        assertEquals("fail 13", view.calls.last())
    }

    @Test
    fun fr92_a_page_message_over_the_record_limit_arrives_whole() {
        val text = "가".repeat(30_000) // 90,000 bytes of UTF-8
        val bytes = text.encodeToByteArray()
        val out = ByteBuffer.allocate(200_000).order(ByteOrder.LITTLE_ENDIAN)
        val written = Protocol.encodeEvent(HostEvent.WebMessage(WEB, 7, 0, 0, text), out)
        assertEquals(32 + bytes.size, written, "the record ends at 32 bytes and the text follows it, unpadded")
        assertEquals(32, out.getShort(2).toInt() and 0xFFFF)
        assertEquals(WebViewWire.CONTENT_ASSET, out.getShort(24).toInt())
        assertEquals(bytes.size, out.getInt(28))
        assertContentEquals(bytes, ByteArray(bytes.size) { out.get(32 + it) })

        val small = ByteBuffer.allocate(256).order(ByteOrder.LITTLE_ENDIAN)
        val length = Protocol.encodeEvent(HostEvent.WebMessage(WEB, 7, 0, 0, "{}"), small)
        assertEquals(36, length, "text within the limit stays in the record")
        assertEquals(0, small.getShort(24).toInt())
    }
}
