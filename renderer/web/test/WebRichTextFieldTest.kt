@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class, kotlinx.coroutines.DelicateCoroutinesApi::class)

package dev.darkpyonix.composerust.test

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.window.ComposeViewport
import dev.darkpyonix.composerust.foundation.RICH_BOLD
import dev.darkpyonix.composerust.foundation.RichTextModel
import dev.darkpyonix.composerust.foundation.hostTextFieldValueHook
import dev.darkpyonix.composerust.protocol.FormatOp
import dev.darkpyonix.composerust.protocol.HostEvent
import dev.darkpyonix.composerust.protocol.Mutation
import dev.darkpyonix.composerust.protocol.PropertyKind
import dev.darkpyonix.composerust.protocol.PropertyValue
import dev.darkpyonix.composerust.protocol.WidgetKind
import dev.darkpyonix.composerust.runtime.ComposeRustContent
import dev.darkpyonix.composerust.runtime.ComposeRustHost
import dev.darkpyonix.composerust.runtime.rememberComposeRustHost
import dev.darkpyonix.composerust.tooling.FakeHostConnection
import dev.darkpyonix.composerust.tooling.HostResponse
import dev.darkpyonix.composerust.ui.platform.FrameRequestSource
import dev.darkpyonix.composerust.ui.platform.LocalFrameRequests
import kotlin.js.Promise
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.promise
import kotlinx.coroutines.withTimeout

private const val FIELD = 1
private const val TEXT = "굵게 보통"

private fun richField(): List<Mutation> = listOf(
    Mutation.Create(FIELD, WidgetKind.TextField),
    Mutation.SetProp(FIELD, PropertyKind.Multiline, PropertyValue.Bool(true)),
    Mutation.SetProp(FIELD, PropertyKind.Text, PropertyValue.Text(TEXT)),
    Mutation.SetProp(FIELD, PropertyKind.RichText, PropertyValue.Bool(true)),
    Mutation.SetProp(FIELD, PropertyKind.OnRichTextChanged, PropertyValue.Integer(32L)),
)

/** The bold UTF-16 units of the last document the field sent, or null before it sent one. */
private fun FakeHostConnection.lastBold(): List<Int>? {
    val document = events.filterIsInstance<HostEvent.RichTextChanged>().lastOrNull() ?: return null
    val model = RichTextModel()
    model.load(RichTextModel.decode(document.text, document.characters, document.paragraphs).getOrThrow())
    return model.text.indices.filter { (model.styleAt(it).flags and RICH_BOLD) != 0 }
}

/** A rich text field in a page: the Host's command lands on the selection, and the Host reads it back. */
@OptIn(ExperimentalComposeUiApi::class)
class WebRichTextFieldTest {
    @Test
    fun fr26_1_web_bold_on_a_selection_reaches_the_host(): Promise<JsAny?> = GlobalScope.promise<JsAny?> {
        createViewport()
        var editor: ((TextFieldValue) -> Unit)? = null
        var host: ComposeRustHost? = null
        hostTextFieldValueHook = { update -> editor = update }
        val connection = FakeHostConnection(richField())
        connection.respondWith { event ->
            if (event is HostEvent.Clicked) {
                HostResponse(listOf(Mutation.FormatText(FIELD, FormatOp.Bold, 1, null)))
            } else {
                HostResponse()
            }
        }
        val frames = FrameRequestSource()
        try {
            ComposeViewport(CONTAINER) {
                CompositionLocalProvider(LocalFrameRequests provides frames) {
                    val remembered = rememberComposeRustHost(connection)
                    host = remembered
                    ComposeRustContent(remembered, Modifier.fillMaxSize())
                }
            }
            withTimeout(10_000) {
                while (!connection.initialized || editor == null) delay(20)
            }
            editor!!(TextFieldValue(TEXT, selection = TextRange(0, 2)))
            // The selection reaches the field with a later frame. Asked again until it has: bold
            // is set, not turned over, and with nothing selected it changes no letter.
            withTimeout(5_000) {
                while (connection.lastBold().isNullOrEmpty()) {
                    host!!.dispatch(HostEvent.Clicked(FIELD, 0))
                    delay(20)
                }
            }
            assertEquals(listOf(0, 1), connection.lastBold(), "events were ${connection.events}")
        } finally {
            hostTextFieldValueHook = null
            removeViewport()
        }
        null
    }
}

private const val CONTAINER = "web-rich-text-test"

private fun createViewport(): Unit = js("""{
    const old = document.getElementById('web-rich-text-test');
    if (old) old.remove();
    const container = document.createElement('div');
    container.id = 'web-rich-text-test';
    container.style.width = '800px';
    container.style.height = '600px';
    document.body.appendChild(container);
}""")

private fun removeViewport(): Unit = js("document.getElementById('web-rich-text-test')?.remove()")
