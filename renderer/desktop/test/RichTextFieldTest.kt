package dev.darkpyonix.composerust.test

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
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
import dev.darkpyonix.composerust.ui.node.nodeTestTag
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private const val FIELD = 1
private const val FORMAT_HANDLER = 31L
private const val DOCUMENT_HANDLER = 32L
private const val COMPOSITION_HANDLER = 33L

private fun richField(text: String) = listOf(
    Mutation.Create(FIELD, WidgetKind.TextField),
    Mutation.SetProp(FIELD, PropertyKind.Multiline, PropertyValue.Bool(true)),
    Mutation.SetProp(FIELD, PropertyKind.Text, PropertyValue.Text(text)),
    Mutation.SetProp(FIELD, PropertyKind.RichText, PropertyValue.Bool(true)),
    Mutation.SetProp(FIELD, PropertyKind.OnTextFormat, PropertyValue.Integer(FORMAT_HANDLER)),
    Mutation.SetProp(FIELD, PropertyKind.OnRichTextChanged, PropertyValue.Integer(DOCUMENT_HANDLER)),
    Mutation.SetProp(FIELD, PropertyKind.OnCompositionChange, PropertyValue.Integer(COMPOSITION_HANDLER)),
)

/**
 * Answers the click a test sends with [command], and nothing else: the field's own reports
 * of its formatting and its document are events too, and answering those with the command
 * would send it again for every report it causes.
 */
private fun FakeHostConnection.answerClick(command: Mutation) {
    respondWith { event -> if (event is HostEvent.Clicked) HostResponse(listOf(command)) else HostResponse() }
}

/** The bold UTF-16 units of the last document the field sent. */
private fun FakeHostConnection.lastBold(): List<Int> {
    val document = events.filterIsInstance<HostEvent.RichTextChanged>().last()
    val model = RichTextModel()
    model.load(RichTextModel.decode(document.text, document.characters, document.paragraphs).getOrThrow())
    return model.text.indices.filter { (model.styleAt(it).flags and RICH_BOLD) != 0 }
}

/** The bold answer of the last formatting the field reported: 0 none, 1 all, 2 mixed. */
private fun FakeHostConnection.lastBoldAtSelection(): Int =
    events.filterIsInstance<HostEvent.TextFormatAtSelection>().last().flags and 3

/**
 * A rich text field on screen: the Host's commands land on the selection, the field tells
 * the Host its formatting and its document, and an input method's composition is never cut
 * by a command.
 */
@OptIn(ExperimentalTestApi::class)
class RichTextFieldTest {

    @AfterTest
    fun clearHook() {
        hostTextFieldValueHook = null
    }

    @Test
    fun fr26_1_bold_on_a_selection_reaches_the_host_and_typing_after_it_continues_it() = runComposeUiTest {
        var editor: ((TextFieldValue) -> Unit)? = null
        hostTextFieldValueHook = { update -> editor = update }
        val connection = FakeHostConnection(richField("hello world"))
        connection.answerClick(Mutation.FormatText(FIELD, FormatOp.Bold, 2, null))
        lateinit var host: ComposeRustHost
        setContent { host = rememberComposeRustHost(connection); ComposeRustContent(host) }
        waitForIdle()
        val update = requireNotNull(editor) { "the field did not install its value hook" }

        runOnIdle { update(TextFieldValue("hello world", selection = TextRange(0, 5))) }
        waitForIdle()
        assertEquals(0, connection.lastBoldAtSelection())
        host.dispatch(HostEvent.Clicked(FIELD, 0))
        waitForIdle()

        assertEquals((0 until 5).toList(), connection.lastBold(), "events were ${connection.events}")
        assertEquals(1, connection.lastBoldAtSelection())

        runOnIdle { update(TextFieldValue("helloX world", selection = TextRange(6))) }
        waitForIdle()
        assertEquals((0 until 6).toList(), connection.lastBold())
        onNodeWithTag(nodeTestTag(FIELD)).assertTextEquals("helloX world")
    }

    @Test
    fun fr26_1_composition_survives_a_format_change() = runComposeUiTest {
        var editor: ((TextFieldValue) -> Unit)? = null
        hostTextFieldValueHook = { update -> editor = update }
        val connection = FakeHostConnection(richField("hello "))
        connection.answerClick(Mutation.FormatText(FIELD, FormatOp.Bold, 1, null))
        lateinit var host: ComposeRustHost
        setContent { host = rememberComposeRustHost(connection); ComposeRustContent(host) }
        waitForIdle()
        val update = requireNotNull(editor) { "the field did not install its value hook" }

        runOnIdle {
            update(TextFieldValue("hello ㅎ", selection = TextRange(7), composition = TextRange(6, 7)))
        }
        waitForIdle()
        // Bold arrives in the middle of the syllable.
        host.dispatch(HostEvent.Clicked(FIELD, 0))
        waitForIdle()

        // The syllable is still being assembled: nothing ended the composition, the text is
        // what the input method put there, and the command is still waiting.
        assertEquals(
            listOf(HostEvent.CompositionChanged(FIELD, COMPOSITION_HANDLER, true)),
            connection.events.filterIsInstance<HostEvent.CompositionChanged>(),
        )
        onNodeWithTag(nodeTestTag(FIELD)).assertTextEquals("hello ㅎ")
        assertEquals(0, connection.lastBoldAtSelection())

        runOnIdle {
            update(TextFieldValue("hello 하", selection = TextRange(7), composition = TextRange(6, 7)))
        }
        waitForIdle()
        runOnIdle { update(TextFieldValue("hello 한", selection = TextRange(7), composition = null)) }
        waitForIdle()

        // Committed, so the command is applied: at the caret it is for the next letter.
        assertEquals(1, connection.lastBoldAtSelection())
        assertTrue(connection.lastBold().isEmpty(), "the committed syllable keeps its own style")

        runOnIdle {
            update(TextFieldValue("hello 한ㄱ", selection = TextRange(8), composition = TextRange(7, 8)))
        }
        waitForIdle()
        runOnIdle { update(TextFieldValue("hello 한글", selection = TextRange(8), composition = null)) }
        waitForIdle()

        assertEquals(listOf(7), connection.lastBold(), "the next syllable is composed bold")
        assertEquals(
            listOf(
                HostEvent.CompositionChanged(FIELD, COMPOSITION_HANDLER, true),
                HostEvent.CompositionChanged(FIELD, COMPOSITION_HANDLER, false),
                HostEvent.CompositionChanged(FIELD, COMPOSITION_HANDLER, true),
                HostEvent.CompositionChanged(FIELD, COMPOSITION_HANDLER, false),
            ),
            connection.events.filterIsInstance<HostEvent.CompositionChanged>(),
        )
    }

    @Test
    fun fr26_1_a_loaded_document_is_shown_and_reported_back_as_it_was() = runComposeUiTest {
        val text = "굵게 보통"
        // "굵게" bold, six bytes; the first paragraph a Heading.
        val characters = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(0).putInt(6).putInt(RICH_BOLD).putLong(0L).putInt(0).array()
        val paragraphs = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(0).putShort(3).putShort(0).putShort(0).putShort(0).putInt(0).array()
        val connection = FakeHostConnection(richField(""))
        connection.answerClick(Mutation.SetRichText(FIELD, text, characters, paragraphs, -1, -1))
        lateinit var host: ComposeRustHost
        setContent { host = rememberComposeRustHost(connection); ComposeRustContent(host) }
        waitForIdle()
        host.dispatch(HostEvent.Clicked(FIELD, 0))
        waitForIdle()

        onNodeWithTag(nodeTestTag(FIELD)).assertTextEquals(text)
        val document = connection.events.filterIsInstance<HostEvent.RichTextChanged>().last()
        assertEquals(text, document.text)
        assertEquals(characters.toList(), document.characters.toList())
        assertEquals(paragraphs.toList(), document.paragraphs.toList())
    }

    @Test
    fun fr26_1_a_field_without_rich_text_sends_no_rich_events() = runComposeUiTest {
        var editor: ((TextFieldValue) -> Unit)? = null
        hostTextFieldValueHook = { update -> editor = update }
        val connection = FakeHostConnection(
            listOf(
                Mutation.Create(FIELD, WidgetKind.TextField),
                Mutation.SetProp(FIELD, PropertyKind.OnValueChange, PropertyValue.Integer(21L)),
            ),
        )
        setContent { ComposeRustContent(rememberComposeRustHost(connection)) }
        waitForIdle()
        runOnIdle { requireNotNull(editor)(TextFieldValue("typed", selection = TextRange(5))) }
        waitForIdle()
        assertTrue(connection.events.none { it is HostEvent.RichTextChanged || it is HostEvent.TextFormatAtSelection })
        assertEquals("typed", connection.events.filterIsInstance<HostEvent.TextChanged>().last().text)
    }
}
