@file:OptIn(
    androidx.compose.ui.ExperimentalComposeUiApi::class,
    androidx.compose.ui.test.ExperimentalTestApi::class,
)

package dev.darkpyonix.composerust.test

import androidx.compose.foundation.LocalContextMenuRepresentation
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalLocalization
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.rightClick
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.test.withKeyDown
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import dev.darkpyonix.composerust.foundation.pastedText
import dev.darkpyonix.composerust.protocol.HostEvent
import dev.darkpyonix.composerust.protocol.Mutation
import dev.darkpyonix.composerust.protocol.PropertyKind
import dev.darkpyonix.composerust.protocol.PropertyValue
import dev.darkpyonix.composerust.protocol.WidgetKind
import dev.darkpyonix.composerust.runtime.ComposeRustContent
import dev.darkpyonix.composerust.runtime.rememberComposeRustHost
import dev.darkpyonix.composerust.tooling.FakeHostConnection
import dev.darkpyonix.composerust.tooling.HostResponse
import dev.darkpyonix.composerust.ui.node.nodeTestTag
import dev.darkpyonix.composerust.ui.platform.ClipboardReadStatus
import dev.darkpyonix.composerust.ui.platform.NativeContextMenuRepresentation
import dev.darkpyonix.composerust.ui.platform.PasteboardClipboard
import dev.darkpyonix.composerust.ui.platform.WindowClipboardImpl
import dev.darkpyonix.composerust.ui.platform.WindowClipboardManager
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val FIELD = 1
private const val PASTE_HANDLER = 61L
private const val CHANGE_HANDLER = 62L
private const val COPIED = "붙여 넣기\n🙂"

private val onMac = System.getProperty("os.name").orEmpty().startsWith("Mac")

/**
 * A field with an `on_paste` handler asks it before every paste and inserts nothing when
 * the handler refuses, whichever way the paste was asked for. A field without one pastes
 * as it always did.
 *
 * The clipboard is a pasteboard held in the test, given to the window as the native one is,
 * so nothing here touches the machine's clipboard.
 */
class PasteRequestedTest {

    private fun field(withPasteHandler: Boolean, start: String = "") = buildList<Mutation> {
        add(Mutation.Create(FIELD, WidgetKind.TextField))
        add(Mutation.SetProp(FIELD, PropertyKind.Multiline, PropertyValue.Bool(true)))
        add(Mutation.SetProp(FIELD, PropertyKind.OnValueChange, PropertyValue.Integer(CHANGE_HANDLER)))
        if (start.isNotEmpty()) add(Mutation.SetProp(FIELD, PropertyKind.Text, PropertyValue.Text(start)))
        if (withPasteHandler) {
            add(Mutation.SetProp(FIELD, PropertyKind.OnPaste, PropertyValue.Integer(PASTE_HANDLER)))
        }
        add(Mutation.Insert(0, FIELD, 0))
    }

    /** Puts the field on screen over a pasteboard holding [copied], with the context menu given. */
    @Suppress("DEPRECATION")
    private fun ComposeUiTest.show(
        connection: FakeHostConnection,
        copied: String = COPIED,
        menu: NativeContextMenuRepresentation? = null,
        pasteLabel: (String) -> Unit = {},
    ) {
        var backing: String? = copied
        val pasteboard = PasteboardClipboard(readText = { backing }, writeText = { backing = it })
        val clipboard = WindowClipboardImpl(pasteboard)
        val clipboardManager = WindowClipboardManager(pasteboard)
        setContent {
            pasteLabel(LocalLocalization.current.paste)
            CompositionLocalProvider(
                LocalClipboard provides clipboard,
                LocalClipboardManager provides clipboardManager,
            ) {
                if (menu == null) {
                    ComposeRustContent(rememberComposeRustHost(connection))
                } else {
                    CompositionLocalProvider(LocalContextMenuRepresentation provides menu) {
                        ComposeRustContent(rememberComposeRustHost(connection))
                    }
                }
            }
        }
        onNodeWithTag(nodeTestTag(FIELD)).requestFocus()
        waitForIdle()
    }

    private fun ComposeUiTest.pasteShortcut() {
        onNodeWithTag(nodeTestTag(FIELD)).performKeyInput {
            withKeyDown(if (onMac) Key.MetaLeft else Key.CtrlLeft) { pressKey(Key.V) }
        }
        waitForIdle()
    }

    /**
     * The shortcut reads the clipboard and sends one `PasteRequested` with its text before
     * the field takes it: the field's own report of the new text comes after the question,
     * and with a handler that lets it through the text is inserted.
     */
    @Test
    fun fr78_paste_requested_before_insert() = runComposeUiTest {
        val connection = FakeHostConnection(field(withPasteHandler = true))
        // What the field held when the Host was asked, seen from the Host's side: nothing has
        // reported a change yet.
        var changesBeforeAsking = -1
        connection.respondWith { event ->
            if (event is HostEvent.PasteRequested) {
                changesBeforeAsking = connection.events.count { it is HostEvent.TextChanged }
            }
            HostResponse(result = 0)
        }
        show(connection)

        pasteShortcut()

        val bytes = COPIED.encodeToByteArray().size
        assertEquals(
            listOf(HostEvent.PasteRequested(FIELD, PASTE_HANDLER, ClipboardReadStatus.TEXT, bytes, COPIED)),
            connection.nodeEvents.filterIsInstance<HostEvent.PasteRequested>(),
        )
        assertEquals(0, changesBeforeAsking, "the Host is asked before the field changes")
        onNodeWithTag(nodeTestTag(FIELD)).assertTextEquals(COPIED)
        val pasted = connection.nodeEvents.indexOfFirst { it is HostEvent.PasteRequested }
        val changed = connection.nodeEvents.indexOfFirst { it is HostEvent.TextChanged }
        assertTrue(changed > pasted, "the change is reported after the question: ${connection.nodeEvents}")
    }

    /** A handler that consumes the request leaves the field's text as it was, and no change is reported. */
    @Test
    fun fr78_refused_paste_leaves_field_unchanged() = runComposeUiTest {
        val connection = FakeHostConnection(field(withPasteHandler = true, start = "kept"))
        connection.respondWith { event -> HostResponse(result = if (event is HostEvent.PasteRequested) 1 else 0) }
        show(connection)

        pasteShortcut()

        assertEquals(
            1,
            connection.nodeEvents.count { it is HostEvent.PasteRequested },
            "the handler was not asked once; the field holds " +
                "${onNodeWithTag(nodeTestTag(FIELD)).fetchSemanticsNode().config.getOrNull(SemanticsProperties.EditableText)?.text} " +
                "and the Host heard ${connection.nodeEvents}",
        )
        onNodeWithTag(nodeTestTag(FIELD)).assertTextEquals("kept")
        assertTrue(
            connection.nodeEvents.none { it is HostEvent.TextChanged },
            "a refused paste reports no change: ${connection.nodeEvents}",
        )

        // A key typed afterwards is not taken for a paste, though the clipboard was read.
        onNodeWithTag(nodeTestTag(FIELD)).performKeyInput { pressKey(Key.A) }
        waitForIdle()
        assertEquals(1, connection.nodeEvents.count { it is HostEvent.PasteRequested })
    }

    /** Paste chosen from the context menu asks the same question and follows the same answer. */
    @Test
    fun fr78_context_menu_paste_asks_too() = runComposeUiTest {
        var label = ""
        val menu = NativeContextMenuRepresentation { entries -> entries.indexOfFirst { it.label == label } }
        val connection = FakeHostConnection(field(withPasteHandler = true, start = "kept"))
        connection.respondWith { event -> HostResponse(result = if (event is HostEvent.PasteRequested) 1 else 0) }
        show(connection, menu = menu, pasteLabel = { label = it })

        onNodeWithTag(nodeTestTag(FIELD)).performMouseInput { rightClick(center) }
        waitForIdle()

        val bytes = COPIED.encodeToByteArray().size
        assertEquals(
            listOf(HostEvent.PasteRequested(FIELD, PASTE_HANDLER, ClipboardReadStatus.TEXT, bytes, COPIED)),
            connection.nodeEvents.filterIsInstance<HostEvent.PasteRequested>(),
        )
        onNodeWithTag(nodeTestTag(FIELD)).assertTextEquals("kept")
    }

    /** A field without the handler pastes as it always did and asks nobody. */
    @Test
    fun fr78_field_without_on_paste_pastes_as_before() = runComposeUiTest {
        val connection = FakeHostConnection(field(withPasteHandler = false))
        show(connection)

        pasteShortcut()

        onNodeWithTag(nodeTestTag(FIELD)).assertTextEquals(COPIED)
        assertTrue(connection.events.none { it is HostEvent.PasteRequested })
    }

    /** Text over the clipboard limit is not carried: the handler is told it was too long, and how long. */
    @Test
    fun fr78_too_long_paste_reports_its_length() = runComposeUiTest {
        val long = "a".repeat(ClipboardReadStatus.MAX_TEXT_BYTES + 1)
        val connection = FakeHostConnection(field(withPasteHandler = true))
        connection.respondWith { event -> HostResponse(result = if (event is HostEvent.PasteRequested) 1 else 0) }
        show(connection, copied = long)

        pasteShortcut()

        assertEquals(
            listOf(HostEvent.PasteRequested(FIELD, PASTE_HANDLER, ClipboardReadStatus.TOO_LONG, long.length, "")),
            connection.nodeEvents.filterIsInstance<HostEvent.PasteRequested>(),
        )
        onNodeWithTag(nodeTestTag(FIELD)).assertTextEquals("")
    }

    /** Only the text put in place of the selection with the caret after it is a paste. */
    @Test
    fun fr78_only_a_replaced_selection_is_a_paste() {
        val current = TextFieldValue("one two", selection = TextRange(4, 7))
        assertEquals("six", pastedText(current, TextFieldValue("one six", selection = TextRange(7))))
        // The caret somewhere else.
        assertNull(pastedText(current, TextFieldValue("one six", selection = TextRange(4))))
        // A selection rather than a caret.
        assertNull(pastedText(current, TextFieldValue("one six", selection = TextRange(4, 7))))
        // Text taken away rather than put in.
        assertNull(pastedText(current, TextFieldValue("one ", selection = TextRange(4))))
        // A composition is never a paste.
        assertNull(
            pastedText(
                TextFieldValue("", selection = TextRange(0)),
                TextFieldValue("한", selection = TextRange(1), composition = TextRange(0, 1)),
            ),
        )
    }
}
