package dev.darkpyonix.composerust.test

import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.keyDown
import androidx.compose.ui.test.keyUp
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.runComposeUiTest
import dev.darkpyonix.composerust.foundation.BoxTextInput
import dev.darkpyonix.composerust.foundation.boxTextInputHook
import dev.darkpyonix.composerust.foundation.installBoxTextInputSession
import dev.darkpyonix.composerust.foundation.platformBoxTextInput
import dev.darkpyonix.composerust.protocol.HostEvent
import dev.darkpyonix.composerust.protocol.Modifier as ProtocolModifier
import dev.darkpyonix.composerust.protocol.Mutation
import dev.darkpyonix.composerust.protocol.Protocol
import dev.darkpyonix.composerust.protocol.PropertyKind
import dev.darkpyonix.composerust.protocol.PropertyValue
import dev.darkpyonix.composerust.protocol.WidgetKind
import dev.darkpyonix.composerust.runtime.ComposeRustContent
import dev.darkpyonix.composerust.runtime.ComposeRustHost
import dev.darkpyonix.composerust.runtime.rememberComposeRustHost
import dev.darkpyonix.composerust.tooling.FakeHostConnection
import dev.darkpyonix.composerust.tooling.HostResponse
import dev.darkpyonix.composerust.ui.node.TableError
import dev.darkpyonix.composerust.ui.node.nodeTestTag
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private const val ROOT = 1
private const val TERMINAL = 2
private const val OTHER = 3
private const val TEXT_INPUT_HANDLER = 61L
private const val KEY_HANDLER = 62L
private const val OTHER_KEY_HANDLER = 63L

/**
 * The record the Rust side decodes in `fr65_text_input_round_trips` too: node 5, handler 40,
 * phase 1 and the text "한글", byte for byte.
 */
private val SHARED_RECORD = byteArrayOf(
    89, 0, 28, 0,
    5, 0, 0, 0,
    40, 0, 0, 0, 0, 0, 0, 0,
    1, 0, 0, 0,
    28, 0, 0, 0,
    6, 0, 0, 0,
    0xED.toByte(), 0x95.toByte(), 0x9C.toByte(), 0xEA.toByte(), 0xB8.toByte(), 0x80.toByte(),
)

/**
 * A column holding a box that draws its own text and takes input method text, with a key
 * handler of its own, and beside it a second box that listens for keys, so focus has
 * somewhere to go.
 */
private fun screen(terminal: WidgetKind = WidgetKind.Box) = listOf(
    Mutation.Create(ROOT, WidgetKind.Column),
    Mutation.SetModifier(ROOT, 0, ProtocolModifier.Size(300f, 300f)),
    Mutation.Create(TERMINAL, terminal),
    Mutation.SetModifier(TERMINAL, 0, ProtocolModifier.Size(200f, 100f)),
    Mutation.SetProp(TERMINAL, PropertyKind.OnTextInput, PropertyValue.Integer(TEXT_INPUT_HANDLER)),
    Mutation.SetProp(TERMINAL, PropertyKind.OnKeyDown, PropertyValue.Integer(KEY_HANDLER)),
    Mutation.Insert(ROOT, TERMINAL, 0),
    Mutation.Create(OTHER, WidgetKind.Box),
    Mutation.SetModifier(OTHER, 0, ProtocolModifier.Size(50f, 50f)),
    Mutation.SetProp(OTHER, PropertyKind.OnKeyDown, PropertyValue.Integer(OTHER_KEY_HANDLER)),
    Mutation.Insert(ROOT, OTHER, 1),
)

private val FakeHostConnection.textInputs: List<HostEvent.TextInput>
    get() = events.filterIsInstance<HostEvent.TextInput>()

private fun input(phase: Int, text: String) = HostEvent.TextInput(TERMINAL, TEXT_INPUT_HANDLER, phase, text)

/** What an input method gives a focused node that is not a text field, and when. */
@OptIn(ExperimentalTestApi::class)
class BoxTextInputTest {
    /**
     * Shows [connection]'s tree with the desktop's input session installed, and returns the
     * text input of the node that has one, the way the session drives it.
     */
    private fun ComposeUiTest.show(connection: FakeHostConnection): () -> BoxTextInput {
        var captured: BoxTextInput? = null
        boxTextInputHook = { captured = it }
        setContent { ComposeRustContent(rememberComposeRustHost(connection)) }
        waitForIdle()
        return { requireNotNull(captured) { "no node took text input" } }
    }

    private fun <T> withSession(block: () -> T): T {
        val previous = platformBoxTextInput
        installBoxTextInputSession()
        try {
            return block()
        } finally {
            platformBoxTextInput = previous
            boxTextInputHook = null
        }
    }

    private fun ComposeUiTest.focus(nodeId: Int) {
        onNodeWithTag(nodeTestTag(nodeId)).requestFocus()
        waitForIdle()
    }

    /** The Kotlin encoder writes the same bytes the Rust decoder reads. */
    @Test
    fun fr65_text_input_round_trips() {
        val out = ByteBuffer.allocate(64).order(ByteOrder.LITTLE_ENDIAN)
        val length = Protocol.encodeEvent(HostEvent.TextInput(5, 40L, 1, "한글"), out)
        assertEquals(SHARED_RECORD.size, length)
        assertEquals(SHARED_RECORD.toList(), out.array().copyOf(length).toList())
    }

    /**
     * A composition reports its start, each change and its end, in that order, to the
     * node's handler. Text with no composition is phase 3, a cancelled composition ends
     * with empty text, and losing focus ends an open composition with what it had.
     */
    @Test
    fun fr65_box_text_input_reports_composition_phases() = withSession {
        runComposeUiTest {
            val connection = FakeHostConnection(screen())
            val input = show(connection)
            focus(TERMINAL)

            runOnIdle {
                input().compose("ㅎ")
                input().compose("하")
                input().compose("한")
                input().commit("한")
                input().commit("a")
                input().compose("ㄱ")
                input().compose("")
                input().compose("ㄷ")
            }
            waitForIdle()
            focus(OTHER)

            assertEquals(
                listOf(
                    input(0, "ㅎ"),
                    input(1, "하"),
                    input(1, "한"),
                    input(2, "한"),
                    input(3, "a"),
                    input(0, "ㄱ"),
                    input(2, ""),
                    input(0, "ㄷ"),
                    input(2, "ㄷ"),
                ),
                connection.textInputs,
            )
        }
    }

    /**
     * A key the Host consumed types nothing even if the platform still hands over its
     * character, a key it left alone does, and while a composition is open no key reaches
     * the Host at all.
     */
    @Test
    fun fr65_box_text_input_skips_keys_the_host_consumed() = withSession {
        runComposeUiTest {
            val connection = FakeHostConnection(screen())
            connection.respondWith { event ->
                HostResponse(result = if (event is HostEvent.KeyDown && event.text == "a") 1 else 0)
            }
            val input = show(connection)
            focus(TERMINAL)

            onNodeWithTag(nodeTestTag(TERMINAL)).performKeyInput { keyDown(Key.A) }
            runOnIdle { input().commit("a") }
            onNodeWithTag(nodeTestTag(TERMINAL)).performKeyInput { keyUp(Key.A) }
            onNodeWithTag(nodeTestTag(TERMINAL)).performKeyInput { keyDown(Key.B) }
            runOnIdle { input().commit("b") }
            onNodeWithTag(nodeTestTag(TERMINAL)).performKeyInput { keyUp(Key.B) }
            waitForIdle()
            assertEquals(listOf(input(3, "b")), connection.textInputs)

            val keysBefore = connection.events.filterIsInstance<HostEvent.KeyDown>().size
            runOnIdle { input().compose("ㅎ") }
            onNodeWithTag(nodeTestTag(TERMINAL)).performKeyInput { pressKey(Key.G) }
            waitForIdle()
            assertEquals(
                keysBefore,
                connection.events.filterIsInstance<HostEvent.KeyDown>().size,
                "a key reached the Host during a composition",
            )
        }
    }

    /**
     * A key the Host consumed cannot start a composition either: the input method's first
     * call for it is dropped, and the next key the Host leaves alone composes as usual.
     */
    @Test
    fun fr65_box_text_input_consumed_key_does_not_start_a_composition() = withSession {
        runComposeUiTest {
            val connection = FakeHostConnection(screen())
            connection.respondWith { event ->
                HostResponse(result = if (event is HostEvent.KeyDown && event.text == "g") 1 else 0)
            }
            val input = show(connection)
            focus(TERMINAL)

            onNodeWithTag(nodeTestTag(TERMINAL)).performKeyInput { keyDown(Key.G) }
            runOnIdle { input().compose("ㅎ") }
            onNodeWithTag(nodeTestTag(TERMINAL)).performKeyInput { keyUp(Key.G) }
            waitForIdle()
            assertEquals(emptyList(), connection.textInputs)

            onNodeWithTag(nodeTestTag(TERMINAL)).performKeyInput { keyDown(Key.R) }
            runOnIdle { input().compose("ㄱ") }
            onNodeWithTag(nodeTestTag(TERMINAL)).performKeyInput { keyUp(Key.R) }
            waitForIdle()
            assertEquals(listOf(input(0, "ㄱ")), connection.textInputs)
        }
    }

    /**
     * A consumed key that carries no text (an arrow) holds nothing back: text the input
     * method commits while it is still held down arrives.
     */
    @Test
    fun fr65_box_text_input_consumed_arrow_keeps_input_method_text() = withSession {
        runComposeUiTest {
            val connection = FakeHostConnection(screen())
            connection.respondWith { event -> HostResponse(result = if (event is HostEvent.KeyDown) 1 else 0) }
            val input = show(connection)
            focus(TERMINAL)

            onNodeWithTag(nodeTestTag(TERMINAL)).performKeyInput { keyDown(Key.DirectionLeft) }
            runOnIdle { input().commit("한") }
            onNodeWithTag(nodeTestTag(TERMINAL)).performKeyInput { keyUp(Key.DirectionLeft) }
            waitForIdle()
            assertEquals(listOf(input(3, "한")), connection.textInputs)
        }
    }

    /**
     * Column and Row take the property as Box does. Any other widget refuses it with an
     * error and no input is attached, and a box without it gets none either.
     */
    @Test
    fun fr65_on_text_input_is_only_for_box_column_and_row() = withSession {
        for (kind in listOf(WidgetKind.Column, WidgetKind.Row)) {
            runComposeUiTest {
                val connection = FakeHostConnection(screen(kind))
                val input = show(connection)
                assertEquals(TERMINAL, input().nodeId)
                assertTrue(connection.events.none { it is HostEvent.ProtocolError }, "events were ${connection.events}")
            }
        }
        runComposeUiTest {
            var attached = false
            boxTextInputHook = { attached = true }
            val connection = FakeHostConnection(
                listOf(
                    Mutation.Create(ROOT, WidgetKind.Column),
                    Mutation.Create(TERMINAL, WidgetKind.Text),
                    Mutation.SetProp(TERMINAL, PropertyKind.Text, PropertyValue.Text("x")),
                    Mutation.SetProp(TERMINAL, PropertyKind.OnTextInput, PropertyValue.Integer(TEXT_INPUT_HANDLER)),
                    Mutation.Insert(ROOT, TERMINAL, 0),
                    Mutation.Create(OTHER, WidgetKind.Box),
                    Mutation.SetProp(OTHER, PropertyKind.OnKeyDown, PropertyValue.Integer(OTHER_KEY_HANDLER)),
                    Mutation.Insert(ROOT, OTHER, 1),
                ),
            )
            setContent { ComposeRustContent(rememberComposeRustHost(connection)) }
            waitForIdle()
            val errors = connection.events.filterIsInstance<HostEvent.ProtocolError>()
            assertEquals(listOf(TableError.UNSUPPORTED_PROPERTY), errors.map { it.code })
            assertTrue(!attached, "a node took text input without being able to")
        }
    }

    /**
     * Taking `OnTextInput` away while a composition is open ends it with phase 2, to the
     * handler that heard it start.
     */
    @Test
    fun fr65_removing_on_text_input_ends_the_composition() = withSession {
        runComposeUiTest {
            val connection = FakeHostConnection(screen())
            lateinit var host: ComposeRustHost
            var captured: BoxTextInput? = null
            boxTextInputHook = { captured = it }
            setContent {
                host = rememberComposeRustHost(connection)
                ComposeRustContent(host)
            }
            waitForIdle()
            focus(TERMINAL)
            runOnIdle { requireNotNull(captured).compose("ㅎ") }
            runOnIdle {
                connection.scheduleFrame(
                    listOf(Mutation.SetProp(TERMINAL, PropertyKind.OnTextInput, PropertyValue.None)),
                )
                host.renderFrame(0L)
            }
            waitForIdle()
            assertEquals(listOf(input(0, "ㅎ"), input(2, "ㅎ")), connection.textInputs)
        }
    }

    /**
     * The caret the Host sets is where the candidate window goes, moved into the root by
     * the node's place and the density. Without one, or with a blob that is not four
     * floats, the caret is the node's leading edge.
     */
    @Test
    fun fr65_text_input_caret_places_the_candidate_window() = withSession {
        val bounds = Rect(10f, 20f, 210f, 120f)
        fun caretBlob(vararg values: Float): ByteArray {
            val buffer = ByteBuffer.allocate(values.size * 4).order(ByteOrder.LITTLE_ENDIAN)
            values.forEach { buffer.putFloat(it) }
            return buffer.array()
        }
        runComposeUiTest {
            val connection = FakeHostConnection(
                screen() + Mutation.SetProp(
                    TERMINAL,
                    PropertyKind.TextInputCaret,
                    PropertyValue.Bytes(caretBlob(12f, 4.5f, 1f, 18f)),
                ),
            )
            val input = show(connection)
            assertTrue(connection.events.none { it is HostEvent.ProtocolError }, "events were ${connection.events}")
            assertEquals(Rect(34f, 29f, 36f, 65f), input().caretRectInRoot(bounds, 2f))
        }
        runComposeUiTest {
            val input = show(FakeHostConnection(screen()))
            assertEquals(Rect(10f, 20f, 11f, 120f), input().caretRectInRoot(bounds, 2f))
        }
        runComposeUiTest {
            val input = show(
                FakeHostConnection(
                    screen() + Mutation.SetProp(
                        TERMINAL,
                        PropertyKind.TextInputCaret,
                        PropertyValue.Bytes(caretBlob(12f, 4.5f, 1f)),
                    ),
                ),
            )
            assertEquals(Rect(10f, 20f, 11f, 120f), input().caretRectInRoot(bounds, 2f))
        }
    }
}
