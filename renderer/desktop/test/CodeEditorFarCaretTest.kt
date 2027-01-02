package dev.darkpyonix.composerust.test

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.InterceptPlatformTextInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.PlatformTextInputMethodRequest
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.click
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.input.BackspaceCommand
import androidx.compose.ui.text.input.CommitTextCommand
import androidx.compose.ui.text.input.DeleteSurroundingTextCommand
import androidx.compose.ui.text.input.EditCommand
import androidx.compose.ui.text.input.FinishComposingTextCommand
import androidx.compose.ui.text.input.SetComposingTextCommand
import androidx.compose.ui.unit.Density
import dev.darkpyonix.composerust.foundation.code.CODE_EDITOR_FIELD_TAG
import dev.darkpyonix.composerust.foundation.code.CodeEditorModel
import dev.darkpyonix.composerust.foundation.code.CodePosition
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
import dev.darkpyonix.composerust.protocol.WordWrapMode
import dev.darkpyonix.composerust.runtime.ComposeRustContent
import dev.darkpyonix.composerust.runtime.ComposeRustHost
import dev.darkpyonix.composerust.runtime.rememberComposeRustHost
import dev.darkpyonix.composerust.tooling.FakeHostConnection
import dev.darkpyonix.composerust.ui.node.nodeTestTag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

private const val EDITOR = 2
private const val ON_SCROLLED = 72L
private const val ROW = 20
private const val VIEW_HEIGHT = 210
private const val LINES = 600

/**
 * What an input method does with no key event while the view is scrolled far from the caret: it
 * happens at the caret, and the caret comes into view with it.
 */
@OptIn(ExperimentalTestApi::class, ExperimentalComposeUiApi::class)
class CodeEditorFarCaretTest {
    private val lines = List(LINES) { "line $it" }

    private inner class Editor(val ui: ComposeUiTest, vararg extra: Mutation) {
        val connection = FakeHostConnection(
            listOf(
                Mutation.SetTheme(Theme(DesignSystem.Material3, DesignSystem.Material3, ColorScheme.Light, false)),
                Mutation.Create(EDITOR, WidgetKind.CodeEditor),
                Mutation.SetModifier(EDITOR, 0, ProtocolModifier.Size(320f, VIEW_HEIGHT.toFloat())),
                Mutation.SetProp(EDITOR, PropertyKind.Text, PropertyValue.Text(lines.joinToString("\n"))),
                Mutation.SetProp(EDITOR, PropertyKind.FontSize, PropertyValue.Float(13f)),
                Mutation.SetProp(EDITOR, PropertyKind.LineHeight, PropertyValue.Float(ROW.toFloat())),
                Mutation.SetProp(EDITOR, PropertyKind.OnCodeScrolled, PropertyValue.Integer(ON_SCROLLED)),
            ) + extra,
        )
        private lateinit var host: ComposeRustHost
        private var request: PlatformTextInputMethodRequest? = null

        init {
            ui.setContent {
                CompositionLocalProvider(LocalDensity provides Density(1f)) {
                    InterceptPlatformTextInput(
                        interceptor = { asked, next ->
                            request = asked
                            next.startInputMethod(asked)
                        },
                    ) {
                        host = rememberComposeRustHost(connection)
                        ComposeRustContent(host)
                    }
                }
            }
            ui.waitForIdle()
            ui.onNodeWithTag(CODE_EDITOR_FIELD_TAG, useUnmergedTree = true).requestFocus()
            ui.waitForIdle()
        }

        val model: CodeEditorModel get() = host.table.node(EDITOR)!!.code!!

        fun send(mutation: Mutation) {
            connection.scheduleFrame(listOf(mutation))
            host.renderFrame(0L)
            ui.waitForIdle()
        }

        /** Selects from one place to another, and then scrolls so that [top] is the first line shown. */
        fun selectAndLeave(startLine: Int, startColumn: Int, endLine: Int, endColumn: Int, top: Int) {
            send(Mutation.SetSelection(EDITOR, model.document.version, startLine, startColumn, endLine, endColumn))
            send(Mutation.RevealRange(EDITOR, model.document.version, top, 0, top, 0, RevealAlign.Top))
            assertEquals(CodePosition(endLine, endColumn), model.selection.caret)
            assertTrue(!shows(endLine), "line $endLine is still in view")
        }

        /** What an input method sends in one step. */
        fun ime(vararg commands: EditCommand) {
            val session = assertNotNull(request, "the editor never asked for the keyboard")
            ui.runOnIdle { session.onEditCommand(commands.toList()) }
            ui.waitForIdle()
        }

        fun compose(text: String) = ime(SetComposingTextCommand(AnnotatedString(text), 1))
        fun commit(text: String) = ime(CommitTextCommand(AnnotatedString(text), 1))

        fun text(): List<String> = (0 until model.document.lineCount).map { model.document.line(it).toString() }

        /** What the field shows, in sight or just out of it. */
        fun shown(): String = ui.onNodeWithTag(CODE_EDITOR_FIELD_TAG, useUnmergedTree = true)
            .fetchSemanticsNode().config[SemanticsProperties.EditableText].text

        /** Whether the whole of [line] is inside the view, where no line wraps. */
        fun shows(line: Int): Boolean {
            val top = connection.nodeEvents.filterIsInstance<HostEvent.CodeScrolled>().lastOrNull()?.value ?: 0.0
            return line * ROW >= top && (line + 1) * ROW <= top + VIEW_HEIGHT
        }

        fun clickRow(row: Int) {
            ui.onNodeWithTag(nodeTestTag(EDITOR)).performMouseInput { click(Offset(width / 2f, row * ROW + ROW / 2f)) }
            ui.waitForIdle()
        }
    }

    private fun changed(line: Int, text: String) = lines.toMutableList().also { it[line] = text }

    /** From a caret above the view and from one below it. */
    private val farPlaces = listOf(3 to 400, 500 to 20)

    @Test
    fun fr38_a_deletion_without_a_key_takes_what_is_before_a_caret_scrolled_far_away() {
        for ((caret, top) in farPlaces) runComposeUiTest {
            val editor = Editor(this)
            val column = lines[caret].length
            editor.selectAndLeave(caret, column, caret, column, top)
            editor.ime(DeleteSurroundingTextCommand(1, 0))
            assertEquals(changed(caret, lines[caret].dropLast(1)), editor.text())
            assertEquals(CodePosition(caret, column - 1), editor.model.selection.caret)
            assertTrue(editor.shows(caret), "the view did not come back to line $caret")
            // The next one goes on from there.
            editor.ime(BackspaceCommand())
            assertEquals(changed(caret, lines[caret].dropLast(2)), editor.text())
        }
    }

    /** Over a line break too, so the lines held are counted right afterwards. */
    @Test
    fun fr38_a_deletion_far_away_joins_lines_and_typing_goes_on_there() {
        for ((caret, top) in farPlaces) runComposeUiTest {
            val editor = Editor(this)
            editor.selectAndLeave(caret, 0, caret, 0, top)
            editor.ime(BackspaceCommand())
            val joined = lines.toMutableList().also {
                it[caret - 1] = it[caret - 1] + it[caret]
                it.removeAt(caret)
            }
            assertEquals(joined, editor.text())
            editor.commit("x")
            joined[caret - 1] = lines[caret - 1] + "x" + lines[caret]
            assertEquals(joined, editor.text())
            assertTrue(editor.shows(caret - 1), "the view did not come back to line ${caret - 1}")
        }
    }

    @Test
    fun fr38_a_deletion_without_a_key_takes_a_selection_scrolled_far_away() {
        for ((caret, top) in farPlaces) runComposeUiTest {
            val editor = Editor(this)
            editor.selectAndLeave(caret - 1, 2, caret, 4, top)
            editor.ime(BackspaceCommand())
            val left = lines.toMutableList().also {
                it[caret - 1] = lines[caret - 1].take(2) + lines[caret].drop(4)
                it.removeAt(caret)
            }
            assertEquals(left, editor.text())
            assertEquals(CodePosition(caret - 1, 2), editor.model.selection.caret)
            assertTrue(editor.shows(caret - 1), "the view did not come back")
        }
    }

    /** A selection whose two ends are too far apart for the field to hold. */
    @Test
    fun fr38_an_edit_without_a_key_takes_a_selection_longer_than_the_field_holds() {
        val edits = listOf<Pair<EditCommand, String>>(
            BackspaceCommand() to "",
            CommitTextCommand(AnnotatedString("new"), 1) to "new",
        )
        for ((command, put) in edits) runComposeUiTest {
            val editor = Editor(this)
            editor.selectAndLeave(3, 2, 300, 4, top = 500)
            editor.ime(command)
            val left = lines.take(3) + (lines[3].take(2) + put + lines[300].drop(4)) + lines.drop(301)
            assertEquals(left, editor.text())
            assertEquals(CodePosition(3, 2 + put.length), editor.model.selection.caret)
            assertTrue(editor.shows(3), "the view did not come back")
        }
    }

    /**
     * The first letter shows where it will go as it is composed, among the lines around it, and
     * the syllable stays one composition until it is done.
     */
    @Test
    fun fr38_text_composed_at_a_caret_scrolled_far_away_is_in_view_from_its_first_letter() {
        for ((caret, top) in farPlaces) runComposeUiTest {
            val editor = Editor(this)
            val column = lines[caret].length
            editor.selectAndLeave(caret, column, caret, column, top)
            for (composing in listOf("ㅎ", "하", "한")) {
                editor.compose(composing)
                assertTrue(editor.shows(caret), "$composing is not in view")
                val shown = editor.shown()
                assertTrue("${lines[caret - 1]}\n${lines[caret]}$composing\n${lines[caret + 1]}\n" in shown, "$composing in $shown")
                assertEquals(lines, editor.text(), "$composing went into the document before it was done")
            }
            // A keyboard ends one syllable and starts the next in one step.
            editor.ime(CommitTextCommand(AnnotatedString("한"), 1), SetComposingTextCommand(AnnotatedString("ㄱ"), 1))
            editor.compose("글")
            assertTrue(editor.shows(caret), "the second syllable is not in view")
            editor.ime(FinishComposingTextCommand())
            assertEquals(changed(caret, lines[caret] + "한글"), editor.text())
            assertEquals(CodePosition(caret, column + 2), editor.model.selection.caret)
        }
    }

    /** The reader can look at the other lines again while they compose, and comes back with the next letter. */
    @Test
    fun fr38_scrolling_away_while_composing_shows_the_lines_there() = runComposeUiTest {
        val editor = Editor(this)
        editor.selectAndLeave(3, 0, 3, 0, top = 400)
        editor.compose("ㅎ")
        editor.send(Mutation.RevealRange(EDITOR, editor.model.document.version, 400, 0, 400, 0, RevealAlign.Top))
        assertTrue("line 400\nline 401\n" in editor.shown(), "the lines scrolled to are not shown")
        editor.compose("하")
        assertTrue(editor.shows(3), "the view did not come back")
        editor.commit("하")
        assertEquals(changed(3, "하line 3"), editor.text())
    }

    /**
     * Of the lines held for the caret only its own is shown, beyond the lines in view, and those
     * are where the editor's rows say, however many rows the caret's line takes.
     */
    @Test
    fun fr38_lines_held_for_a_caret_far_away_do_not_move_the_lines_in_view() {
        val wrap = Mutation.SetProp(EDITOR, PropertyKind.WordWrap, PropertyValue.Integer(wordWrapValue(WordWrapMode.Column, 3)))
        for (extra in listOf(emptyArray<Mutation>(), arrayOf<Mutation>(wrap))) for ((caret, top) in farPlaces) runComposeUiTest {
            val editor = Editor(this, *extra)
            editor.selectAndLeaveWrapped(caret, top)
            if (extra.isEmpty()) {
                val shown = editor.shown()
                assertTrue("${lines[top]}\n${lines[top + 1]}\n" in shown, "the lines in view are not in $shown")
                assertTrue(lines[caret] in shown.split("\n"), "the caret's own line is not in $shown")
                assertTrue(lines[caret + 1] !in shown.split("\n"), "the line after the caret's is in $shown")
            }
            editor.clickRow(0)
            assertEquals(top, editor.model.selection.caret.line, "the first row in view is not line $top")
            // The caret is in the lines in view now, and typing goes on there.
            editor.commit("x")
            assertEquals(lines[caret], editor.text()[caret])
            assertEquals(lines[top].length + 1, editor.text()[top].length)
        }
    }

    private fun Editor.selectAndLeaveWrapped(caret: Int, top: Int) {
        send(Mutation.SetSelection(EDITOR, model.document.version, caret, 2, caret, 2))
        send(Mutation.RevealRange(EDITOR, model.document.version, top, 0, top, 0, RevealAlign.Top))
    }
}
