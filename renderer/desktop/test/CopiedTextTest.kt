package dev.darkpyonix.composerust.test

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.NativeClipboard
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.test.withKeyDown
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import dev.darkpyonix.composerust.protocol.Modifier as ProtocolModifier
import dev.darkpyonix.composerust.protocol.Mutation
import dev.darkpyonix.composerust.protocol.OverflowWrap
import dev.darkpyonix.composerust.protocol.PropertyKind
import dev.darkpyonix.composerust.protocol.PropertyValue
import dev.darkpyonix.composerust.protocol.WidgetKind
import dev.darkpyonix.composerust.protocol.WordBreak
import dev.darkpyonix.composerust.runtime.ComposeRustContent
import dev.darkpyonix.composerust.runtime.rememberComposeRustHost
import dev.darkpyonix.composerust.tooling.FakeHostConnection
import dev.darkpyonix.composerust.ui.node.nodeTestTag
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.Transferable
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

private const val REGION = 1
private const val FIRST = 2
private const val SECOND = 3

private const val WORD_JOINER = '\u2060'
private const val ZERO_WIDTH_SPACE = '\u200B'
private const val LINE_SEPARATOR = '\u2028'

/**
 * A copy of drawn text is the string the Host sent. The invisible characters that keep or
 * break words are in the text that is laid out, and a word pasted with them into a search
 * field does not match the same word typed.
 */
@OptIn(ExperimentalTestApi::class, ExperimentalComposeUiApi::class)
class CopiedTextTest {

    /** Keeps what it was given, so that the clipboard of whoever runs the test is left alone. */
    private class Kept : Clipboard {
        var text: String? = null

        override suspend fun getClipEntry(): ClipEntry? = null

        override suspend fun setClipEntry(clipEntry: ClipEntry?) {
            text = when (val native = clipEntry?.nativeClipEntry) {
                is String -> native
                is AnnotatedString -> native.text
                is Transferable -> native.getTransferData(DataFlavor.stringFlavor) as? String
                else -> null
            }
        }

        override val nativeClipboard: NativeClipboard = java.awt.datatransfer.Clipboard("copied-text-test")
    }

    private fun text(id: Int, index: Int, value: String, vararg more: Pair<PropertyKind, Enum<*>>) = buildList {
        add(Mutation.Create(id, WidgetKind.Text))
        add(Mutation.SetProp(id, PropertyKind.Text, PropertyValue.Text(value)))
        for ((property, choice) in more) {
            add(Mutation.SetProp(id, property, PropertyValue.Integer(choice.ordinal + 1L)))
        }
        add(Mutation.Insert(REGION, id, index))
    }

    private fun ComposeUiTest.laidOut(id: Int): String {
        val layouts = mutableListOf<TextLayoutResult>()
        val config = onNodeWithTag(nodeTestTag(id), useUnmergedTree = true).fetchSemanticsNode().config
        assertNotNull(config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action).invoke(layouts)
        return layouts.single().layoutInput.text.text
    }

    /** What is on the clipboard once everything from [FIRST] to [last] is dragged over and copied. */
    private fun copied(
        texts: List<Mutation>,
        last: Int = FIRST,
        check: ComposeUiTest.() -> Unit,
    ): String? {
        val clipboard = Kept()
        runComposeUiTest {
            val region = listOf(
                Mutation.Create(REGION, WidgetKind.SelectionContainer),
                Mutation.SetModifier(REGION, 0, ProtocolModifier.Width(400f)),
            )
            setContent {
                CompositionLocalProvider(LocalClipboard provides clipboard) {
                    ComposeRustContent(rememberComposeRustHost(FakeHostConnection(region + texts)))
                }
            }
            waitForIdle()
            check()
            val start = onNodeWithTag(nodeTestTag(FIRST), useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
            val end = onNodeWithTag(nodeTestTag(last), useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
            onRoot().performMouseInput {
                moveTo(Offset(start.left + 1f, start.top + 1f))
                press()
                moveTo(Offset((start.left + end.right) / 2f, (start.top + end.bottom) / 2f))
                moveTo(Offset(end.right - 1f, end.bottom - 1f))
                release()
            }
            waitForIdle()
            val onMac = System.getProperty("os.name").orEmpty().startsWith("Mac")
            onRoot().performKeyInput {
                withKeyDown(if (onMac) Key.MetaLeft else Key.CtrlLeft) { pressKey(Key.C) }
            }
            waitForIdle()
        }
        return clipboard.text
    }

    @Test
    fun fr33_a_copied_korean_word_is_the_one_the_host_sent() {
        val source = "명령마다 확인"
        val copy = copied(text(FIRST, 0, source, PropertyKind.WordBreak to WordBreak.KeepAll)) {
            assertTrue(WORD_JOINER in laidOut(FIRST), "nothing was put in, so this proves nothing")
        }
        assertEquals(source, copy)
    }

    @Test
    fun fr33_a_copied_word_that_may_break_anywhere_is_the_one_the_host_sent() {
        val source = "abcdef ghij"
        val copy = copied(text(FIRST, 0, source, PropertyKind.WordBreak to WordBreak.BreakAll)) {
            assertTrue(ZERO_WIDTH_SPACE in laidOut(FIRST), "nothing was put in, so this proves nothing")
        }
        assertEquals(source, copy)
    }

    /** A word wider than its line is kept whole by ending the lines around it. */
    @Test
    fun fr33_copied_text_has_no_line_ends_the_host_did_not_send() {
        val source = "a " + "b".repeat(40) + " c"
        val copy = copied(
            text(FIRST, 0, source, PropertyKind.OverflowWrap to OverflowWrap.Normal) +
                Mutation.SetModifier(FIRST, 0, ProtocolModifier.Width(100f)),
        ) {
            assertTrue(LINE_SEPARATOR in laidOut(FIRST), "no line was ended, so this proves nothing")
        }
        assertEquals(source, copy)
    }

    /** A word no layout can hold may break after any letter. The drag takes what the window shows of it. */
    @Test
    fun fr33_a_copied_word_too_wide_to_lay_out_is_the_one_the_host_sent() {
        val source = "aGVsbG8w".repeat(5_000)
        val copy = assertNotNull(
            copied(text(FIRST, 0, source, PropertyKind.WordBreak to WordBreak.KeepAll)) {
                assertTrue(ZERO_WIDTH_SPACE in laidOut(FIRST), "nothing was put in, so this proves nothing")
            },
        )
        assertTrue(copy.length > 500, "only ${copy.length} letters were selected")
        assertEquals(source.take(copy.length), copy)
    }

    /** What the Host itself sent is its text, whatever it is. */
    @Test
    fun fr33_a_joiner_the_host_sent_is_copied() {
        val source = "가나${WORD_JOINER}다라"
        val copy = copied(text(FIRST, 0, source, PropertyKind.WordBreak to WordBreak.KeepAll)) {
            assertTrue(laidOut(FIRST).count { it == WORD_JOINER } > 1, "nothing was put in, so this proves nothing")
        }
        assertEquals(source, copy)
    }

    /** Each text is a line of its own, as where nothing was put in. */
    @Test
    fun fr33_texts_copied_together_are_a_line_each() {
        val texts = text(FIRST, 0, "명령마다 확인", PropertyKind.WordBreak to WordBreak.KeepAll) +
            text(SECOND, 1, "plain words", PropertyKind.WordBreak to WordBreak.KeepAll)
        assertEquals("명령마다 확인\nplain words", copied(texts, last = SECOND) {})
    }
}
