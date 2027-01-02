package dev.darkpyonix.composerust.test

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.ClipboardManager
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.NativeClipboard
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.test.withKeyDown
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextRange
import dev.darkpyonix.composerust.protocol.HostEvent
import dev.darkpyonix.composerust.protocol.Modifier as ProtocolModifier
import dev.darkpyonix.composerust.protocol.Mutation
import dev.darkpyonix.composerust.protocol.PropertyKind
import dev.darkpyonix.composerust.protocol.PropertyValue
import dev.darkpyonix.composerust.protocol.WidgetKind
import dev.darkpyonix.composerust.runtime.ComposeRustContent
import dev.darkpyonix.composerust.runtime.rememberComposeRustHost
import dev.darkpyonix.composerust.tooling.FakeHostConnection
import dev.darkpyonix.composerust.ui.node.nodeTestTag
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.StringSelection
import java.awt.datatransfer.Transferable
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private val onMac = System.getProperty("os.name").orEmpty().startsWith("Mac")

/** A TextField with PropertyKind.ReadOnly = true rejects edits while staying focusable and read-only in semantics. */
@OptIn(ExperimentalTestApi::class, ExperimentalComposeUiApi::class)
class TextFieldReadOnlyTest {
    @Test
    fun fr5_read_only_textfield_rejects_edits_and_exposes_not_editable() = runComposeUiTest {
        val batch = listOf(
            Mutation.Create(1, WidgetKind.Box),
            Mutation.Create(2, WidgetKind.TextField),
            Mutation.SetModifier(2, 0, ProtocolModifier.Size(200f, 40f)),
            Mutation.SetProp(2, PropertyKind.Text, PropertyValue.Text("invite-token")),
            Mutation.SetProp(2, PropertyKind.ReadOnly, PropertyValue.Bool(true)),
            Mutation.SetProp(2, PropertyKind.OnValueChange, PropertyValue.Integer(1L)),
            Mutation.Insert(1, 2, 0),
        )
        val host = FakeHostConnection(batch)
        setContent { ComposeRustContent(rememberComposeRustHost(host)) }
        waitForIdle()

        val field = onNodeWithTag(nodeTestTag(2))
        field.assert(SemanticsMatcher.expectValue(SemanticsProperties.IsEditable, false))
        field.performClick()
        waitForIdle()
        field.assertIsFocused()

        // Attempting text input must not change the text or emit TextChanged.
        try {
            field.performTextInput("extra")
        } catch (_: AssertionError) {
            // Compose's performTextInput itself asserts IsEditable; either way no edit happens.
        }
        waitForIdle()
        field.assertTextEquals("invite-token")
        assertTrue(host.events.none { it is HostEvent.TextChanged })
    }

    /**
     * The keyboard still moves the caret and selects in a read-only field, and copy takes what
     * is selected. Cut and paste change nothing.
     */
    @Suppress("DEPRECATION")
    @Test
    fun fr5_read_only_textfield_keeps_the_caret_the_selection_and_copy() = runComposeUiTest {
        var clip: String? = "from elsewhere"
        val manager = object : ClipboardManager {
            override fun setText(annotatedString: AnnotatedString) {
                clip = annotatedString.text
            }

            override fun getText(): AnnotatedString? = clip?.let(::AnnotatedString)
        }
        val clipboard = object : Clipboard {
            override suspend fun getClipEntry(): ClipEntry? = clip?.let { ClipEntry(StringSelection(it)) }

            override suspend fun setClipEntry(clipEntry: ClipEntry?) {
                clip = when (val native = clipEntry?.nativeClipEntry) {
                    is AnnotatedString -> native.text
                    is Transferable -> native.getTransferData(DataFlavor.stringFlavor) as? String
                    else -> null
                }
            }

            override val nativeClipboard: NativeClipboard = java.awt.datatransfer.Clipboard("read-only-field-test")
        }
        val batch = listOf(
            Mutation.Create(1, WidgetKind.Box),
            Mutation.Create(2, WidgetKind.TextField),
            Mutation.SetModifier(2, 0, ProtocolModifier.Size(200f, 40f)),
            Mutation.SetProp(2, PropertyKind.Text, PropertyValue.Text("invite-token")),
            Mutation.SetProp(2, PropertyKind.ReadOnly, PropertyValue.Bool(true)),
            Mutation.SetProp(2, PropertyKind.OnValueChange, PropertyValue.Integer(1L)),
            Mutation.Insert(1, 2, 0),
        )
        val host = FakeHostConnection(batch)
        setContent {
            CompositionLocalProvider(LocalClipboard provides clipboard, LocalClipboardManager provides manager) {
                ComposeRustContent(rememberComposeRustHost(host))
            }
        }
        waitForIdle()
        val field = onNodeWithTag(nodeTestTag(2))
        fun selection() = field.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange]
        fun shortcut(key: Key) {
            field.performKeyInput { withKeyDown(if (onMac) Key.MetaLeft else Key.CtrlLeft) { pressKey(key) } }
            waitForIdle()
        }
        field.performClick()
        waitForIdle()

        // As many as there are letters, wherever the press left the caret.
        repeat("invite-token".length) { field.performKeyInput { pressKey(Key.DirectionLeft) } }
        waitForIdle()
        assertEquals(TextRange(0), selection(), "Left did not bring the caret to the start")
        field.performKeyInput { withKeyDown(Key.ShiftLeft) { repeat(6) { pressKey(Key.DirectionRight) } } }
        waitForIdle()
        assertEquals(TextRange(0, 6), selection(), "Shift and Right did not select")

        shortcut(Key.V)
        field.assertTextEquals("invite-token")
        assertEquals("from elsewhere", clip, "a paste wrote the clipboard")
        shortcut(Key.X)
        field.assertTextEquals("invite-token")
        assertEquals(TextRange(0, 6), selection(), "a refused edit moved the selection")
        shortcut(Key.C)
        assertEquals("invite", clip, "copy did not take the selection")
        field.assertTextEquals("invite-token")
        assertTrue(host.events.none { it is HostEvent.TextChanged })
    }
}
