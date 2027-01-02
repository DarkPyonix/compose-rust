package dev.darkpyonix.composerust.test

import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.PlatformTextInputMethodRequest
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.CommitTextCommand
import androidx.compose.ui.text.input.DeleteSurroundingTextCommand
import androidx.compose.ui.text.input.DeleteSurroundingTextInCodePointsCommand
import androidx.compose.ui.text.input.SetComposingTextCommand
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.runComposeUiTest
import dev.darkpyonix.composerust.foundation.BoxTextInput
import dev.darkpyonix.composerust.foundation.boxLettersReplaced
import dev.darkpyonix.composerust.foundation.boxTextInputHook
import dev.darkpyonix.composerust.foundation.boxTextInputSessionObserver
import dev.darkpyonix.composerust.foundation.installBoxTextInputSession
import dev.darkpyonix.composerust.foundation.platformBoxTextInput
import dev.darkpyonix.composerust.protocol.HostEvent
import dev.darkpyonix.composerust.protocol.Key as ProtocolKey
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
private const val SIBLING = 4
private const val KEY_UP_HANDLER = 44L
private const val TEXT_INPUT_HANDLER = 61L
private const val KEY_HANDLER = 62L
private const val OTHER_KEY_HANDLER = 63L
private const val CLICK_HANDLER = 65L

/**
 * The record the Rust side decodes in `fr5_2_text_input_round_trips` too: node 5, handler 40,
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

/** The handlers the key presses went to, in order. */
private val FakeHostConnection.keyDowns: List<Long>
    get() = events.filterIsInstance<HostEvent.KeyDown>().map { it.handlerId }

private fun input(phase: Int, text: String) = HostEvent.TextInput(TERMINAL, TEXT_INPUT_HANDLER, phase, text)

/** What an input method gives a focused node that is not a text field, and when. */
@OptIn(ExperimentalTestApi::class, ExperimentalComposeUiApi::class)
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
            boxTextInputSessionObserver = null
        }
    }

    private fun ComposeUiTest.focus(nodeId: Int) {
        onNodeWithTag(nodeTestTag(nodeId)).requestFocus()
        waitForIdle()
    }

    /** The Kotlin encoder writes the same bytes the Rust decoder reads. */
    @Test
    fun fr5_2_text_input_round_trips() {
        val out = ByteBuffer.allocate(64).order(ByteOrder.LITTLE_ENDIAN)
        val length = Protocol.encodeEvent(HostEvent.TextInput(5, 40L, 1, "한글"), out)
        assertEquals(SHARED_RECORD.size, length)
        assertEquals(SHARED_RECORD.toList(), out.array().copyOf(length).toList())
    }

    /**
     * Focus on a node with `OnTextInput` opens an input session for it, and focus moving
     * away closes that session.
     */
    @Test
    fun fr5_2_non_field_node_opens_input_session() = withSession {
        runComposeUiTest {
            val sessions = mutableListOf<PlatformTextInputMethodRequest?>()
            boxTextInputSessionObserver = { input, request ->
                if (input.nodeId == TERMINAL) sessions += request
            }
            show(FakeHostConnection(screen()))
            assertEquals(emptyList(), sessions, "a session opened without focus")

            focus(TERMINAL)
            assertEquals(1, sessions.size, "focus opened no session")
            assertTrue(sessions.single() != null)

            focus(OTHER)
            assertEquals(2, sessions.size, "losing focus closed no session")
            assertEquals(null, sessions.last())
        }
    }

    /**
     * A composition reports its start, each change and its end, in that order, to the
     * node's handler. The start carries no text; the first update carries the first letter. Text with no composition is phase 3, a cancelled composition ends
     * with empty text, and losing focus ends an open composition with what it had.
     */
    @Test
    fun fr5_2_composition_events_in_order() = withSession {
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
                    input(0, ""),
                    input(1, "ㅎ"),
                    input(1, "하"),
                    input(1, "한"),
                    input(2, "한"),
                    input(3, "a"),
                    input(0, ""),
                    input(1, "ㄱ"),
                    input(2, ""),
                    input(0, ""),
                    input(1, "ㄷ"),
                    input(2, "ㄷ"),
                ),
                connection.textInputs,
            )
        }
    }

    /** The one [withReplacedLetters] shows. */
    private lateinit var host: ComposeRustHost

    private fun withReplacedLetters(block: ComposeUiTest.(FakeHostConnection, () -> PlatformTextInputMethodRequest) -> Unit) {
        val previous = platformBoxTextInput
        installBoxTextInputSession(lettersReplaced = true)
        var request: PlatformTextInputMethodRequest? = null
        boxTextInputSessionObserver = { _, opened -> request = opened }
        try {
            runComposeUiTest {
                val connection = FakeHostConnection(screen())
                setContent { ComposeRustContent(rememberComposeRustHost(connection).also { host = it }) }
                waitForIdle()
                focus(TERMINAL)
                block(connection) { requireNotNull(request) { "no input session is open" } }
            }
        } finally {
            boxTextInputSessionObserver = null
            boxLettersReplaced = false
            platformBoxTextInput = previous
        }
    }

    /** What the macOS window sends for finished text in place of the [replacing] letters before the caret. */
    private fun PlatformTextInputMethodRequest.put(text: String, replacing: Int = 0) {
        val commit = CommitTextCommand(AnnotatedString(text), 1)
        onEditCommand(if (replacing > 0) listOf(DeleteSurroundingTextCommand(replacing, 0), commit) else listOf(commit))
    }

    /**
     * The Korean input method may compose in an application it does not know by putting a letter
     * in and replacing it, with nothing marked. The Host hears the composition it would hear for
     * marked text, and the input method finds its letter before the caret.
     */
    @Test
    fun fr5_2_letters_an_input_method_replaces_come_as_one_composition() = withReplacedLetters { connection, session ->
        runOnIdle {
            session().put("ㅎ")
            assertEquals("ㅎ", session().state.text.toString())
            assertEquals(TextRange(1), session().state.selection)
            assertEquals(null, session().state.composition, "the input method marked nothing")
            session().put("하", replacing = 1)
            session().put("한", replacing = 1)
            session().put("ㄱ")
            assertEquals("한ㄱ", session().state.text.toString())
            session().put("그", replacing = 1)
            session().put("글", replacing = 1)
            // The consonant goes over to the next syllable.
            session().put("그리", replacing = 1)
            session().put(" ")
        }
        waitForIdle()
        assertEquals(
            listOf(
                input(0, ""), input(1, "ㅎ"), input(1, "하"), input(1, "한"), input(2, "한"),
                input(0, ""), input(1, "ㄱ"), input(1, "그"), input(1, "글"), input(2, "그"),
                input(0, ""), input(1, "리"), input(2, "리"),
                input(3, " "),
            ),
            connection.textInputs,
        )
        assertEquals(emptyList(), connection.keyDowns, "a letter was taken back from the Host")
    }

    /** Enter, an arrow or Backspace comes after the letter that was held, and leaving the node ends it. */
    @Test
    fun fr5_2_a_held_letter_ends_before_the_key_that_follows_it() {
        for (key in listOf(Key.Enter, Key.DirectionLeft, Key.Backspace)) withReplacedLetters { connection, session ->
            runOnIdle { session().put("한") }
            onNodeWithTag(nodeTestTag(TERMINAL)).performKeyInput { pressKey(key) }
            waitForIdle()
            val told = connection.events.filter { it is HostEvent.TextInput || it is HostEvent.KeyDown }
            assertEquals(listOf(input(0, ""), input(1, "한"), input(2, "한")), told.dropLast(1))
            assertTrue(told.last() is HostEvent.KeyDown, "the events were $told")
            runOnIdle { assertEquals("", session().state.text.toString(), "the letter is behind the key now") }
        }
        withReplacedLetters { connection, session ->
            runOnIdle { session().put("한") }
            focus(OTHER)
            assertEquals(listOf(input(0, ""), input(1, "한"), input(2, "한")), connection.textInputs)
        }
    }

    /**
     * A press, a save or a closing window may use the text at once, so the held letter is
     * finished first. What only reports how things stand leaves the syllable open.
     */
    @Test
    fun fr5_2_a_held_letter_ends_before_anything_that_may_use_it() {
        val uses = listOf(
            HostEvent.Clicked(OTHER, CLICK_HANDLER),
            HostEvent.CodeSaveRequested(OTHER, CLICK_HANDLER, version = 1),
            HostEvent.FocusLost(TERMINAL, CLICK_HANDLER),
            HostEvent.WindowCloseRequested(ROOT, CLICK_HANDLER),
        )
        for (use in uses) withReplacedLetters { connection, session ->
            runOnIdle {
                session().put("하")
                session().put("한", replacing = 1)
                host.dispatch(HostEvent.MotionFinished(OTHER, CLICK_HANDLER, widthDp = 1f, heightDp = 1f))
                assertTrue(connection.textInputs.none { it.phase == 2 }, "a size that settled ended the syllable")
                host.dispatch(use)
                host.dispatch(use)
            }
            val told = connection.events.filter { it is HostEvent.TextInput || it == use }
            assertEquals(listOf(input(0, ""), input(1, "하"), input(1, "한"), input(2, "한"), use, use), told)
            // The letter is in use now: what the input method makes of it is new text, not a Backspace.
            runOnIdle { session().put("ㄱ", replacing = 1) }
            assertEquals(emptyList(), connection.keyDowns)
        }
    }

    /** The next letter's key, and Shift before it, belong to the syllable being made. */
    @Test
    fun fr5_2_a_letter_key_goes_on_with_a_held_letter() = withReplacedLetters { connection, session ->
        runOnIdle { session().put("ㅎ") }
        onNodeWithTag(nodeTestTag(TERMINAL)).performKeyInput {
            keyDown(Key.ShiftLeft)
            keyDown(Key.O)
        }
        runOnIdle { session().put("햬", replacing = 1) }
        waitForIdle()
        assertEquals(listOf(input(0, ""), input(1, "ㅎ"), input(1, "햬")), connection.textInputs)
        assertEquals(emptyList(), connection.keyDowns)
    }

    /** Backspace the input method answers by itself: the shorter syllable, and then nothing. */
    @Test
    fun fr5_2_a_held_letter_is_taken_back_without_a_key() = withReplacedLetters { connection, session ->
        runOnIdle {
            session().put("ㅎ")
            session().put("하", replacing = 1)
            session().put("ㅎ", replacing = 1)
            session().put("", replacing = 1)
        }
        waitForIdle()
        assertEquals(
            listOf(input(0, ""), input(1, "ㅎ"), input(1, "하"), input(1, "ㅎ"), input(2, "")),
            connection.textInputs,
        )
        assertEquals(emptyList(), connection.keyDowns)
    }

    /** Once an input method marks what it composes, a syllable it puts in is finished. */
    @Test
    fun fr5_2_nothing_is_held_where_the_input_method_marks_text() = withReplacedLetters { connection, session ->
        runOnIdle {
            session().onEditCommand(listOf(SetComposingTextCommand(AnnotatedString("ㅎ"), 1)))
            session().put("하")
            session().put("나")
            session().put("a")
        }
        waitForIdle()
        assertEquals(
            listOf(input(0, ""), input(1, "ㅎ"), input(2, "하"), input(3, "나"), input(3, "a")),
            connection.textInputs,
        )
    }

    /**
     * A key the Host consumed types nothing even if the platform still hands over its
     * character, a key it left alone does, and while a composition is open no key reaches
     * the Host at all.
     */
    @Test
    fun fr5_2_composed_keys_not_reported() = withSession {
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
    fun fr5_2_consumed_key_does_not_start_a_composition() = withSession {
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
            assertEquals(listOf(input(0, ""), input(1, "ㄱ")), connection.textInputs)
        }
    }

    /**
     * A consumed key that carries no text (an arrow) holds nothing back: text the input
     * method commits while it is still held down arrives.
     */
    @Test
    fun fr5_2_consumed_arrow_keeps_input_method_text() = withSession {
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
     * Column, Row and AbsoluteBox take the property as Box does. Any other widget refuses it with an
     * error and no input is attached, and a box without it gets none either.
     */
    @Test
    fun fr5_2_on_text_input_is_only_for_containers_that_take_focus() = withSession {
        for (kind in listOf(WidgetKind.Column, WidgetKind.Row, WidgetKind.AbsoluteBox)) {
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

    /** Shows [connection]'s tree and has the Host ask for the focus of [nodeId], as a press does. */
    private fun ComposeUiTest.requestFocusFromHost(connection: FakeHostConnection, nodeId: Int) {
        lateinit var host: ComposeRustHost
        setContent {
            host = rememberComposeRustHost(connection)
            ComposeRustContent(host)
        }
        waitForIdle()
        runOnIdle {
            connection.scheduleFrame(listOf(Mutation.RequestFocus(nodeId)))
            host.renderFrame(0L)
        }
        waitForIdle()
    }

    /**
     * An `AbsoluteBox`, which an element of an HTML page is drawn as, takes the focus the Host
     * asks for, opens an input session and hears its keys and what is composed in it.
     */
    @Test
    fun fr5_2_absolute_box_takes_the_focus_and_text_input() = withSession {
        runComposeUiTest {
            val sessions = mutableListOf<PlatformTextInputMethodRequest?>()
            boxTextInputSessionObserver = { input, request ->
                if (input.nodeId == TERMINAL) sessions += request
            }
            var captured: BoxTextInput? = null
            boxTextInputHook = { captured = it }
            val connection = FakeHostConnection(screen(WidgetKind.AbsoluteBox))
            requestFocusFromHost(connection, TERMINAL)
            assertEquals(1, sessions.size, "focus opened no session")
            assertTrue(sessions.single() != null)

            onNodeWithTag(nodeTestTag(TERMINAL)).performKeyInput { pressKey(Key.G) }
            runOnIdle {
                requireNotNull(captured).compose("한")
                requireNotNull(captured).commit("한")
            }
            waitForIdle()
            assertEquals(listOf(KEY_HANDLER), connection.keyDowns)
            assertEquals(listOf(input(0, ""), input(1, "한"), input(2, "한")), connection.textInputs)
        }
    }

    /** With a key handler alone it takes the focus and its keys too, and no input session. */
    @Test
    fun fr5_2_absolute_box_with_a_key_handler_takes_a_focus_request() = withSession {
        runComposeUiTest {
            var sessions = 0
            boxTextInputSessionObserver = { _, _ -> sessions += 1 }
            val tree = screen(WidgetKind.AbsoluteBox).filterNot {
                it is Mutation.SetProp && it.property == PropertyKind.OnTextInput
            }
            val connection = FakeHostConnection(tree)
            requestFocusFromHost(connection, TERMINAL)
            onNodeWithTag(nodeTestTag(TERMINAL)).performKeyInput { pressKey(Key.G) }
            waitForIdle()
            assertEquals(listOf(KEY_HANDLER), connection.keyDowns)
            assertEquals(0, sessions)
        }
    }

    /**
     * Taking `OnTextInput` away while a composition is open ends it with phase 2, to the
     * handler that heard it start.
     */
    @Test
    fun fr5_2_removing_on_text_input_ends_the_composition() = withSession {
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
            assertEquals(listOf(input(0, ""), input(1, "ㅎ"), input(2, "ㅎ")), connection.textInputs)
        }
    }

    /**
     * An input method that deletes around the caret with nothing composing deletes the
     * application's text, so it reaches the Host the way a hardware key would: one code
     * point before the caret is a Backspace pressed and released, and no text input.
     */
    @Test
    fun fr5_2_input_method_deletion_comes_as_a_key() = withSession {
        runComposeUiTest {
            var request: PlatformTextInputMethodRequest? = null
            boxTextInputSessionObserver = { _, opened -> if (opened != null) request = opened }
            val connection = FakeHostConnection(
                screen() + Mutation.SetProp(TERMINAL, PropertyKind.OnKeyUp, PropertyValue.Integer(KEY_UP_HANDLER)),
            )
            show(connection)
            focus(TERMINAL)
            val before = connection.events.size

            runOnIdle {
                requireNotNull(request) { "no session opened" }
                    .onEditCommand(listOf(DeleteSurroundingTextInCodePointsCommand(1, 0)))
            }
            waitForIdle()

            val sent = connection.events.drop(before)
            assertEquals(emptyList(), sent.filterIsInstance<HostEvent.TextInput>())
            val down = sent.filterIsInstance<HostEvent.KeyDown>()
            val up = sent.filterIsInstance<HostEvent.KeyUp>()
            assertEquals(listOf(ProtocolKey.Backspace), down.map { it.key })
            assertEquals(listOf(KEY_HANDLER), down.map { it.handlerId })
            assertEquals(listOf(ProtocolKey.Backspace), up.map { it.key })
            assertEquals(listOf(KEY_UP_HANDLER), up.map { it.handlerId })
            assertTrue(sent.indexOf(down.single()) < sent.indexOf(up.single()), "the key was released first")
        }
    }

    /**
     * A frame from the Host that changes the composing node's other properties and its
     * modifiers, and adds a sibling, neither ends nor restarts a composition in progress:
     * the same input carries on and the next letters are updates to it.
     */
    @Test
    fun fr5_2_composition_survives_recomposition() = withSession {
        runComposeUiTest {
            val connection = FakeHostConnection(screen())
            lateinit var host: ComposeRustHost
            val seen = mutableListOf<BoxTextInput>()
            val sessions = mutableListOf<PlatformTextInputMethodRequest?>()
            boxTextInputHook = { if (seen.lastOrNull() !== it) seen += it }
            boxTextInputSessionObserver = { input, request ->
                if (input.nodeId == TERMINAL) sessions += request
            }
            setContent {
                host = rememberComposeRustHost(connection)
                ComposeRustContent(host)
            }
            waitForIdle()
            focus(TERMINAL)
            runOnIdle { seen.last().compose("ㅎ") }
            runOnIdle {
                connection.scheduleFrame(
                    listOf(
                        Mutation.SetModifier(TERMINAL, 0, ProtocolModifier.Size(220f, 110f)),
                        Mutation.SetProp(TERMINAL, PropertyKind.OnKeyDown, PropertyValue.Integer(OTHER_KEY_HANDLER)),
                        Mutation.Create(SIBLING, WidgetKind.Box),
                        Mutation.Insert(ROOT, SIBLING, 2),
                    ),
                )
                host.renderFrame(0L)
            }
            waitForIdle()
            runOnIdle {
                seen.last().compose("하")
                seen.last().compose("한")
                seen.last().commit("한")
            }
            waitForIdle()

            assertEquals(1, seen.size, "the recomposition replaced the node's text input")
            assertEquals(1, sessions.size, "the recomposition closed or reopened the session")
            assertEquals(
                listOf(input(0, ""), input(1, "ㅎ"), input(1, "하"), input(1, "한"), input(2, "한")),
                connection.textInputs,
            )
        }
    }

    /**
     * The caret the Host sets is where the candidate window goes, moved into the root by
     * the node's place and the density, and the open session hands it to the platform.
     * Without one, or with a blob that is not four floats, the caret is the node's own
     * rectangle.
     */
    @Test
    fun fr5_2_caret_rect_reaches_session() = withSession {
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
            var request: PlatformTextInputMethodRequest? = null
            boxTextInputSessionObserver = { _, opened -> if (opened != null) request = opened }
            val input = show(connection)
            assertTrue(connection.events.none { it is HostEvent.ProtocolError }, "events were ${connection.events}")
            assertEquals(Rect(34f, 29f, 36f, 65f), input().caretRectInRoot(bounds, 2f))

            // Through the session: the node sits at the root's top left, so the caret in
            // root pixels is the Host's dp rect scaled by the test's density.
            focus(TERMINAL)
            val scale = density.density
            val reached = runOnIdle { requireNotNull(request) { "no session opened" }.focusedRectInRoot() }
            assertEquals(Rect(12f * scale, 4.5f * scale, 13f * scale, 22.5f * scale), reached)
        }
        runComposeUiTest {
            val input = show(FakeHostConnection(screen()))
            assertEquals(bounds, input().caretRectInRoot(bounds, 2f))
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
            assertEquals(bounds, input().caretRectInRoot(bounds, 2f))
        }
    }
}
