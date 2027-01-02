package dev.darkpyonix.composerust.test

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.Density
import dev.darkpyonix.composerust.foundation.code.CODE_EDITOR_FIELD_TAG
import dev.darkpyonix.composerust.foundation.code.CodeEditorPath
import dev.darkpyonix.composerust.foundation.code.CodePosition
import dev.darkpyonix.composerust.foundation.code.defaultCodeEditorPath
import dev.darkpyonix.composerust.foundation.code.installDrawnCodeEditor
import dev.darkpyonix.composerust.protocol.ColorScheme
import dev.darkpyonix.composerust.protocol.DesignSystem
import dev.darkpyonix.composerust.protocol.HostEvent
import dev.darkpyonix.composerust.protocol.Modifier as ProtocolModifier
import dev.darkpyonix.composerust.protocol.Mutation
import dev.darkpyonix.composerust.protocol.PropertyKind
import dev.darkpyonix.composerust.protocol.PropertyValue
import dev.darkpyonix.composerust.protocol.RevealAlign
import dev.darkpyonix.composerust.protocol.Theme
import dev.darkpyonix.composerust.protocol.WidgetKind
import dev.darkpyonix.composerust.runtime.ComposeRustContent
import dev.darkpyonix.composerust.runtime.ComposeRustHost
import dev.darkpyonix.composerust.runtime.rememberComposeRustHost
import dev.darkpyonix.composerust.tooling.FakeHostConnection
import dev.darkpyonix.composerust.ui.node.nodeTestTag
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private const val EDITOR = 2
private const val ON_CARET = 71L
private const val ON_SCROLLED = 72L

/** Rows are 20 pixels at a density of 1, and the view is ten and a half of them high. */
private const val ROW = 20f
private const val VIEW_HEIGHT = 210f
private const val SHOWN = 10

/** The caret is drawn inside its row, so it may start or end this far from the row's edge. */
private const val EDGE = 3f

/** Three times the lines the view shows. */
private val DOCUMENT = (0 until 3 * SHOWN).joinToString("\n") { "line $it" }

private fun theme() = Mutation.SetTheme(Theme(DesignSystem.Material3, DesignSystem.Material3, ColorScheme.Light, false))

/** The content padding as the Rust side writes it: top, then bottom, each an f32 of dp. */
private fun padding(top: Float, bottom: Float): ByteArray =
    ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putFloat(top).putFloat(bottom).array()

/**
 * A caret moved by the keyboard stays in view: the view scrolls the least that shows the
 * whole caret line, past the bottom and past the top, and not at all while the caret moves
 * inside it. Runs on the field path and on the drawn path.
 */
@OptIn(ExperimentalTestApi::class)
class CodeEditorCaretFollowTest {
    @AfterTest
    fun windowedPath() {
        defaultCodeEditorPath = CodeEditorPath.Windowed
    }

    private fun ComposeUiTest.show(connection: FakeHostConnection): () -> ComposeRustHost {
        lateinit var host: ComposeRustHost
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f)) {
                host = rememberComposeRustHost(connection)
                ComposeRustContent(host)
            }
        }
        waitForIdle()
        return { host }
    }

    private fun editor(vararg extra: Mutation): List<Mutation> = listOf(
        theme(),
        Mutation.Create(EDITOR, WidgetKind.CodeEditor),
        Mutation.SetModifier(EDITOR, 0, ProtocolModifier.Size(320f, VIEW_HEIGHT)),
        Mutation.SetProp(EDITOR, PropertyKind.Text, PropertyValue.Text(DOCUMENT)),
        Mutation.SetProp(EDITOR, PropertyKind.FontSize, PropertyValue.Float(13f)),
        Mutation.SetProp(EDITOR, PropertyKind.LineHeight, PropertyValue.Float(ROW)),
        Mutation.SetProp(EDITOR, PropertyKind.OnCaretRect, PropertyValue.Integer(ON_CARET)),
        Mutation.SetProp(EDITOR, PropertyKind.OnCodeScrolled, PropertyValue.Integer(ON_SCROLLED)),
    ) + extra

    /**
     * Presses Down from the first line to well past the last line the view shows, then Up
     * back to the first, and checks after every press that the caret is wholly inside the
     * editor. A press that leaves the caret inside the view does not scroll it.
     */
    private fun followsTheCaret(path: CodeEditorPath, vararg extra: Mutation) {
        defaultCodeEditorPath = path
        runComposeUiTest {
            val connection = FakeHostConnection(editor(*extra))
            val host = show(connection)
            assertEquals(emptyList(), connection.events.filterIsInstance<HostEvent.ProtocolError>(), "$path")
            val model = host().table.node(EDITOR)!!.code!!
            val box = onNodeWithTag(nodeTestTag(EDITOR)).getUnclippedBoundsInRoot()
            val boxTop = box.top.value
            val boxBottom = box.bottom.value

            val target: SemanticsNodeInteraction = if (path == CodeEditorPath.Drawn) {
                onNodeWithTag(nodeTestTag(EDITOR)).also { it.performMouseInput { click(Offset(width - 4f, 4f)) } }
            } else {
                onNodeWithTag(CODE_EDITOR_FIELD_TAG, useUnmergedTree = true).also { it.requestFocus() }
            }
            waitForIdle()
            connection.scheduleFrame(listOf(Mutation.SetSelection(EDITOR, 0, 0, 0, 0, 0)))
            host().renderFrame(0L)
            waitForIdle()
            assertEquals(CodePosition(0, 0), model.selection.caret, "$path")

            fun caret() = connection.nodeEvents.filterIsInstance<HostEvent.CaretRect>().last()
            fun scrolls() = connection.nodeEvents.filterIsInstance<HostEvent.CodeScrolled>()
            fun press(key: Key, line: Int) {
                target.performKeyInput { pressKey(key) }
                waitForIdle()
                assertEquals(line, model.selection.caret.line, "$path: the caret is not on line $line")
                val rect = caret()
                assertEquals(line, rect.line, "$path: the caret on line $line was not reported")
                assertTrue(
                    rect.y >= boxTop - 0.5f,
                    "$path: line $line starts at ${rect.y}, above the editor's top at $boxTop",
                )
                assertTrue(
                    rect.y + rect.height <= boxBottom + 0.5f,
                    "$path: line $line ends at ${rect.y + rect.height}, below the editor's bottom at $boxBottom",
                )
            }

            // Inside the view the caret moves and the view stays.
            for (line in 1 until SHOWN - 2) press(Key.DirectionDown, line)
            assertEquals(emptyList(), scrolls(), "$path: a move inside the view scrolled it")

            // Past the bottom, and on to twice the lines the view shows. Each step scrolls the
            // least that shows the line, which leaves it on the view's bottom edge.
            for (line in SHOWN - 2..2 * SHOWN) {
                val before = scrolls().size
                press(Key.DirectionDown, line)
                if (scrolls().size > before) {
                    val end = caret().let { it.y + it.height }
                    assertEquals(boxBottom, end, EDGE, "$path: line $line is not on the bottom edge it was scrolled to")
                }
            }
            assertTrue(scrolls().isNotEmpty(), "$path: the view never followed the caret down")

            // One line up is still inside the view: it does not scroll.
            val before = scrolls().size
            press(Key.DirectionUp, 2 * SHOWN - 1)
            assertEquals(before, scrolls().size, "$path: a move up inside the view scrolled it")

            // Up past the top, back to the first line.
            var atTop = 0
            for (line in 2 * SHOWN - 2 downTo 0) {
                val seen = scrolls().size
                press(Key.DirectionUp, line)
                if (scrolls().size > seen) {
                    atTop++
                    assertEquals(boxTop, caret().y, EDGE, "$path: line $line is not on the top edge it was scrolled to")
                }
            }
            assertTrue(atTop > 0, "$path: the view never followed the caret up")
        }
    }

    /**
     * New lines sent as text alone, as a soft keyboard sends them, until the caret is past the
     * last line the view showed. The caret's line stays in view, with no key ever pressed.
     */
    @Test
    fun fr38_text_without_a_key_keeps_the_whole_caret_line_in_view() {
        defaultCodeEditorPath = CodeEditorPath.Windowed
        runComposeUiTest {
            val connection = FakeHostConnection(editor())
            val host = show(connection)
            val model = host().table.node(EDITOR)!!.code!!
            val box = onNodeWithTag(nodeTestTag(EDITOR)).getUnclippedBoundsInRoot()
            val field = onNodeWithTag(CODE_EDITOR_FIELD_TAG, useUnmergedTree = true)
            field.requestFocus()
            waitForIdle()
            connection.scheduleFrame(listOf(Mutation.SetSelection(EDITOR, 0, 0, 0, 0, 0)))
            host().renderFrame(0L)
            waitForIdle()
            for (line in 1..2 * SHOWN) {
                field.performTextInput("\n")
                waitForIdle()
                assertEquals(line, model.selection.caret.line, "the caret is not on line $line")
                val rect = connection.nodeEvents.filterIsInstance<HostEvent.CaretRect>().last()
                assertEquals(line, rect.line, "the caret on line $line was not reported")
                assertTrue(
                    rect.y >= box.top.value - 0.5f && rect.y + rect.height <= box.bottom.value + 0.5f,
                    "line $line is at ${rect.y} to ${rect.y + rect.height}, outside the editor's ${box.top} to ${box.bottom}",
                )
            }
        }
    }

    /**
     * The view is scrolled so far from the caret that the field holds none of its lines, and
     * text comes with no key event. It goes in at the caret, over what was selected, and the
     * view comes back to it.
     */
    @Test
    fun fr38_text_without_a_key_goes_in_at_a_caret_scrolled_far_away() {
        defaultCodeEditorPath = CodeEditorPath.Windowed
        val lines = List(600) { "  line $it" }
        runComposeUiTest {
            val connection = FakeHostConnection(
                editor(Mutation.SetProp(EDITOR, PropertyKind.Text, PropertyValue.Text(lines.joinToString("\n")))),
            )
            val host = show(connection)
            val model = host().table.node(EDITOR)!!.code!!
            val box = onNodeWithTag(nodeTestTag(EDITOR)).getUnclippedBoundsInRoot()
            val field = onNodeWithTag(CODE_EDITOR_FIELD_TAG, useUnmergedTree = true)
            field.requestFocus()
            waitForIdle()
            fun send(mutation: Mutation) {
                connection.scheduleFrame(listOf(mutation))
                host().renderFrame(0L)
                waitForIdle()
            }
            fun text() = (0 until model.document.lineCount).map { model.document.line(it).toString() }
            fun farAway() {
                send(Mutation.RevealRange(EDITOR, model.document.version, 500, 0, 500, 0, RevealAlign.Top))
                val shown = field.fetchSemanticsNode().config[SemanticsProperties.EditableText].text
                // The caret's line is out of sight, and the lines beside it are not shown at all.
                assertTrue("line 500\n" in shown && "line 20\n" !in shown, "the field still shows the caret's lines")
            }

            // Over the word "line" on line 1.
            send(Mutation.SetSelection(EDITOR, model.document.version, 1, 2, 1, 6))
            farAway()
            field.performTextInput("row")
            waitForIdle()
            val replaced = lines.toMutableList().also { it[1] = "  row 1" }
            assertEquals(replaced, text(), "the text did not replace the selection")
            assertEquals(CodePosition(1, 5), model.selection.caret)
            val rect = connection.nodeEvents.filterIsInstance<HostEvent.CaretRect>().last()
            assertEquals(1, rect.line, "the view did not come back to the caret")
            assertTrue(rect.y >= box.top.value - 0.5f && rect.y + rect.height <= box.bottom.value + 0.5f, "$rect is outside $box")

            // A new line keeps the indentation of the line it splits, and the field goes on.
            farAway()
            field.performTextInput("\n")
            waitForIdle()
            field.performTextInput("x")
            waitForIdle()
            val split = replaced.toMutableList().also {
                it[1] = "  row"
                it.add(2, "  x 1")
            }
            assertEquals(split, text(), "the new line is not at the caret")
        }
    }

    @Test
    fun fr38_caret_move_keeps_the_whole_caret_line_in_view() {
        installDrawnCodeEditor()
        for (path in listOf(CodeEditorPath.Windowed, CodeEditorPath.Drawn)) followsTheCaret(path)
    }

    @Test
    fun fr38_caret_move_keeps_the_whole_caret_line_in_view_with_content_padding() {
        installDrawnCodeEditor()
        for (path in listOf(CodeEditorPath.Windowed, CodeEditorPath.Drawn)) {
            followsTheCaret(
                path,
                Mutation.SetProp(EDITOR, PropertyKind.ContentPaddingDp, PropertyValue.Bytes(padding(16f, 24f))),
            )
        }
    }
}
