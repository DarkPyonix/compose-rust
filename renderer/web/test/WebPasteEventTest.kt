@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class, kotlinx.coroutines.DelicateCoroutinesApi::class)

package dev.darkpyonix.composerust.test

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.window.ComposeViewport
import dev.darkpyonix.composerust.protocol.HostEvent
import dev.darkpyonix.composerust.protocol.Mutation
import dev.darkpyonix.composerust.protocol.PropertyKind
import dev.darkpyonix.composerust.protocol.PropertyValue
import dev.darkpyonix.composerust.protocol.WidgetKind
import dev.darkpyonix.composerust.runtime.ComposeRustContent
import dev.darkpyonix.composerust.runtime.rememberComposeRustHost
import dev.darkpyonix.composerust.tooling.FakeHostConnection
import dev.darkpyonix.composerust.tooling.HostResponse
import dev.darkpyonix.composerust.ui.platform.ClipboardReadStatus
import dev.darkpyonix.composerust.ui.platform.FrameRequestSource
import dev.darkpyonix.composerust.ui.platform.LocalFrameRequests
import dev.darkpyonix.composerust.ui.platform.installWebPasteEvents
import kotlin.js.Promise
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.promise
import kotlinx.coroutines.withTimeout

private const val CONTAINER = "web-paste-test"
private const val FIELD = 1
private const val CHANGE_HANDLER = 11L
private const val PASTE_HANDLER = 12L
private const val COPIED = "붙여 넣기 🙂"

/**
 * The browser's own paste, sent as the `paste` event a shortcut gives the focused element. It
 * carries its text and the field reads no clipboard for it, and a field with a paste handler
 * asks the handler all the same.
 */
class WebPasteEventTest {
    /** The Host is asked once, with the text, before the field changes. */
    @Test
    fun fr78_a_browser_paste_is_asked_about_before_insert(): Promise<JsAny?> = pasteInto(refuse = false) { connection ->
        withTimeout(5_000) { while (connection.nodeEvents.none { it is HostEvent.TextChanged }) delay(20) }
        assertEquals(listOf(asked()), connection.nodeEvents.filterIsInstance<HostEvent.PasteRequested>())
        val order = connection.nodeEvents.filter { it is HostEvent.PasteRequested || it is HostEvent.TextChanged }
        assertTrue(order.first() is HostEvent.PasteRequested, "the Host was asked first: $order")
    }

    /** A refused paste leaves the field as it was. */
    @Test
    fun fr78_a_refused_browser_paste_changes_nothing(): Promise<JsAny?> = pasteInto(refuse = true) { connection ->
        delay(300)
        assertEquals(listOf(asked()), connection.nodeEvents.filterIsInstance<HostEvent.PasteRequested>())
        assertTrue(connection.nodeEvents.none { it is HostEvent.TextChanged }, "${connection.nodeEvents}")
    }

    private fun asked() = HostEvent.PasteRequested(
        FIELD, PASTE_HANDLER, ClipboardReadStatus.TEXT, COPIED.encodeToByteArray().size, COPIED,
    )
}

/** Focuses a field with a paste handler, sends the event to the element with the focus, and runs [check]. */
@OptIn(ExperimentalComposeUiApi::class)
private fun pasteInto(refuse: Boolean, check: suspend (FakeHostConnection) -> Unit): Promise<JsAny?> =
    GlobalScope.promise<JsAny?> {
        createViewport()
        if (!listening) {
            installWebPasteEvents()
            listening = true
        }
        val connection = FakeHostConnection(
            listOf(
                Mutation.Create(FIELD, WidgetKind.TextField),
                Mutation.SetProp(FIELD, PropertyKind.OnValueChange, PropertyValue.Integer(CHANGE_HANDLER)),
                Mutation.SetProp(FIELD, PropertyKind.OnPaste, PropertyValue.Integer(PASTE_HANDLER)),
                Mutation.Insert(0, FIELD, 0),
            ),
        )
        connection.respondWith { event ->
            HostResponse(result = if (refuse && event is HostEvent.PasteRequested) 1 else 0)
        }
        val frames = FrameRequestSource()
        try {
            ComposeViewport(CONTAINER) {
                CompositionLocalProvider(LocalFrameRequests provides frames) {
                    ComposeRustContent(rememberComposeRustHost(remember { connection }), Modifier.fillMaxSize())
                }
            }
            withTimeout(10_000) { while (!connection.initialized) delay(20) }
            connection.scheduleFrame(listOf(Mutation.RequestFocus(FIELD)))
            frames.request()
            // The element the browser types into, which Compose adds for a focused field.
            withTimeout(5_000) { while (!hasInput()) delay(20) }
            // The field's own listeners go on in an effect after that.
            delay(200)
            sendPaste(COPIED)
            check(connection)
        } finally {
            removeViewport()
        }
        null
    }

/** The page's listener stays for the life of the page, so one is enough for every test. */
private var listening = false

private fun createViewport(): Unit = js("""{
    const old = document.getElementById('web-paste-test');
    if (old) old.remove();
    const container = document.createElement('div');
    container.id = 'web-paste-test';
    container.style.width = '400px';
    container.style.height = '300px';
    document.body.appendChild(container);
}""")

private fun hasInput(): Boolean = js("""(() => {
    const shadow = document.getElementById('web-paste-test')?.firstElementChild?.firstElementChild?.shadowRoot;
    const active = shadow && shadow.activeElement;
    return !!active && (active.tagName === 'TEXTAREA' || active.tagName === 'INPUT');
})()""")

/** A trusted paste cannot be made by a script; this one has the same shape and path. */
private fun sendPaste(text: String): Unit = js("""{
    const shadow = document.getElementById('web-paste-test').firstElementChild.firstElementChild.shadowRoot;
    const data = new DataTransfer();
    data.setData('text/plain', text);
    shadow.activeElement.dispatchEvent(
        new ClipboardEvent('paste', { clipboardData: data, bubbles: true, cancelable: true, composed: true }));
}""")

private fun removeViewport(): Unit = js("document.getElementById('web-paste-test')?.remove()")
