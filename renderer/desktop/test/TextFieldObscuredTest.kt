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
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextInputSelection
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
import dev.darkpyonix.composerust.ui.platform.FrameRequestSource
import dev.darkpyonix.composerust.ui.platform.LocalFrameRequests
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.Transferable
import kotlin.test.Ignore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val ROOT = 1
private const val FIELD = 2
private const val CHANGE_HANDLER = 41L
private const val MASK = '•'

private val onMac = System.getProperty("os.name").orEmpty().startsWith("Mac")

/** What a copy or a cut put on the clipboard, whichever clipboard it went through. */
@OptIn(ExperimentalComposeUiApi::class)
private class ObscuredFieldClipboards {
    var copied: String? = null

    val clipboard = object : Clipboard {
        override suspend fun getClipEntry(): ClipEntry? = null

        override suspend fun setClipEntry(clipEntry: ClipEntry?) {
            copied = when (val native = clipEntry?.nativeClipEntry) {
                is String -> native
                is AnnotatedString -> native.text
                is Transferable -> native.getTransferData(DataFlavor.stringFlavor) as? String
                else -> return
            }
        }

        override val nativeClipboard: NativeClipboard =
            java.awt.datatransfer.Clipboard("text-field-obscured-test")
    }

    @Suppress("DEPRECATION")
    val manager = object : ClipboardManager {
        override fun setText(annotatedString: AnnotatedString) {
            copied = annotatedString.text
        }

        override fun getText(): AnnotatedString? = copied?.let(::AnnotatedString)
    }
}

private fun field(obscured: Boolean): List<Mutation> = buildList {
    add(Mutation.Create(ROOT, WidgetKind.Box))
    add(Mutation.Create(FIELD, WidgetKind.TextField))
    add(Mutation.SetModifier(FIELD, 0, ProtocolModifier.Size(200f, 40f)))
    if (obscured) add(Mutation.SetProp(FIELD, PropertyKind.TextFieldObscured, PropertyValue.Bool(true)))
    add(Mutation.SetProp(FIELD, PropertyKind.OnValueChange, PropertyValue.Integer(CHANGE_HANDLER)))
    add(Mutation.Insert(ROOT, FIELD, 0))
}

/**
 * A TextField with PropertyKind.TextFieldObscured = true draws a mask character for each
 * character, keeps its value out of the clipboard and the accessibility tree, and still
 * reports the typed value. Turning it off on the same node shows the same value.
 */
@OptIn(ExperimentalTestApi::class)
class TextFieldObscuredTest {
    private fun ComposeUiTest.show(
        connection: FakeHostConnection,
        clipboards: ObscuredFieldClipboards,
        frames: FrameRequestSource = FrameRequestSource(),
    ) {
        setContent {
            @Suppress("DEPRECATION")
            CompositionLocalProvider(
                LocalClipboard provides clipboards.clipboard,
                LocalClipboardManager provides clipboards.manager,
                LocalFrameRequests provides frames,
            ) {
                ComposeRustContent(rememberComposeRustHost(connection))
            }
        }
        waitForIdle()
    }

    private fun ComposeUiTest.typeAbc() {
        val node = onNodeWithTag(nodeTestTag(FIELD))
        node.performClick()
        waitForIdle()
        node.performTextInput("abc")
        waitForIdle()
    }

    private fun ComposeUiTest.selectAllAnd(key: Key) {
        val node = onNodeWithTag(nodeTestTag(FIELD))
        node.performTextInputSelection(TextRange(0, 3))
        waitForIdle()
        node.performKeyInput {
            withKeyDown(if (onMac) Key.MetaLeft else Key.CtrlLeft) { pressKey(key) }
        }
        waitForIdle()
    }

    private fun ComposeUiTest.shownText(): String {
        val config = onNodeWithTag(nodeTestTag(FIELD)).fetchSemanticsNode().config
        return assertNotNull(config.getOrNull(SemanticsProperties.EditableText)).text
    }

    private fun ComposeUiTest.isPassword(): Boolean =
        onNodeWithTag(nodeTestTag(FIELD)).fetchSemanticsNode().config.getOrNull(SemanticsProperties.Password) != null

    /** Three characters typed are three mask characters drawn, and TextChanged carries "abc". */
    @Test
    fun fr5_1_obscured_field_draws_masked_and_reports_plain() = runComposeUiTest {
        val connection = FakeHostConnection(field(obscured = true))
        show(connection, ObscuredFieldClipboards())
        typeAbc()

        assertEquals("$MASK$MASK$MASK", shownText())
        val changes = connection.events.filterIsInstance<HostEvent.TextChanged>()
        assertEquals("abc", changes.lastOrNull()?.text, "the Host is told the typed value: $changes")
    }

    /** The copy and cut shortcuts leave the clipboard as it was and the value in the field. */
    @Test
    fun fr5_1_obscured_field_disables_copy_and_cut() = runComposeUiTest {
        val clipboards = ObscuredFieldClipboards()
        val connection = FakeHostConnection(field(obscured = true))
        show(connection, clipboards)
        typeAbc()

        selectAllAnd(Key.C)
        assertNull(clipboards.copied, "copy put a masked field's value on the clipboard")
        selectAllAnd(Key.X)
        assertNull(clipboards.copied, "cut put a masked field's value on the clipboard")
        assertEquals("$MASK$MASK$MASK", shownText(), "cut took the text out of the field")
    }

    /** The same steps on a plain field do copy, so the test above is not passing by accident. */
    @Test
    fun fr5_1_plain_field_still_copies() = runComposeUiTest {
        val clipboards = ObscuredFieldClipboards()
        show(FakeHostConnection(field(obscured = false)), clipboards)
        typeAbc()

        selectAllAnd(Key.C)
        assertEquals("abc", clipboards.copied)
        assertFalse(isPassword())
    }

    /** Assistive technology hears a password field and is not given the value. */
    @Test
    fun fr5_1_obscured_field_is_password_to_accessibility() = runComposeUiTest {
        show(FakeHostConnection(field(obscured = true)), ObscuredFieldClipboards())
        typeAbc()

        assertTrue(isPassword(), "the field is not marked as a password")
        assertFalse(shownText().contains("abc"), "the value reached the accessibility tree")
    }

    /** Turning masking off shows the same value on the same field, and on again masks it. */
    @Test
    fun fr5_1_obscured_toggle_keeps_the_value() = runComposeUiTest {
        val frames = FrameRequestSource()
        val connection = FakeHostConnection(field(obscured = true))
        show(connection, ObscuredFieldClipboards(), frames)
        typeAbc()
        assertEquals("$MASK$MASK$MASK", shownText())

        connection.scheduleFrame(listOf(Mutation.SetProp(FIELD, PropertyKind.TextFieldObscured, PropertyValue.None)))
        frames.request()
        waitForIdle()
        assertEquals("abc", shownText(), "unmasking lost or changed the value")
        assertFalse(isPassword())

        connection.scheduleFrame(listOf(Mutation.SetProp(FIELD, PropertyKind.TextFieldObscured, PropertyValue.Bool(true))))
        frames.request()
        waitForIdle()
        assertEquals("$MASK$MASK$MASK", shownText())
        assertTrue(isPassword())
    }

    /** A masked field asked for many lines is one line, and Enter in it submits. */
    @Test
    fun fr5_1_obscured_field_is_one_line() = runComposeUiTest {
        val connection = FakeHostConnection(
            field(obscured = true).toMutableList().apply {
                add(size - 1, Mutation.SetProp(FIELD, PropertyKind.Multiline, PropertyValue.Bool(true)))
            },
        )
        show(connection, ObscuredFieldClipboards())
        typeAbc()
        onNodeWithTag(nodeTestTag(FIELD)).performKeyInput { pressKey(Key.Enter) }
        waitForIdle()

        assertEquals("$MASK$MASK$MASK", shownText(), "Enter put a line break into a masked field")
        assertTrue(onNodeWithTag(nodeTestTag(FIELD)).fetchSemanticsNode().config.contains(SemanticsProperties.Password))
    }

    /**
     * The Win32 edit menu should grey Cut and Copy for a masked field with a selection. That
     * menu is window code and lives in the Compose fork, so this waits for the fork to give
     * the menu a masked flag; until then a masked field's selection still reaches the menu.
     */
    @Ignore("waits for the fork's masked flag on the Win32 edit menu")
    @Test
    fun fr5_1_obscured_field_greys_cut_and_copy_in_the_windows_menu() {
        val told = mutableListOf<dev.darkpyonix.composerust.ui.platform.FocusedTextField?>()
        val gate = dev.darkpyonix.composerust.ui.platform.SystemEditMenuGate(systemMenu = true) { told += it }
        gate.update(focused = true, hasSelection = true, hasText = true)
        assertFalse(told.last()!!.hasSelection, "a masked field's selection was offered to Cut and Copy")
    }
}
