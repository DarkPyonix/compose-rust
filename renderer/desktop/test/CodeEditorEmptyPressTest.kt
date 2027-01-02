package dev.darkpyonix.composerust.test

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.click
import androidx.compose.ui.test.moveTo
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.Density
import dev.darkpyonix.composerust.foundation.code.CodeEditorModel
import dev.darkpyonix.composerust.foundation.code.CodeEditorPath
import dev.darkpyonix.composerust.foundation.code.CodePosition
import dev.darkpyonix.composerust.foundation.code.CodeSelection
import dev.darkpyonix.composerust.foundation.code.defaultCodeEditorPath
import dev.darkpyonix.composerust.foundation.code.installDrawnCodeEditor
import dev.darkpyonix.composerust.protocol.ColorScheme
import dev.darkpyonix.composerust.protocol.DesignSystem
import dev.darkpyonix.composerust.protocol.HostEvent
import dev.darkpyonix.composerust.protocol.Modifier as ProtocolModifier
import dev.darkpyonix.composerust.protocol.Mutation
import dev.darkpyonix.composerust.protocol.PropertyKind
import dev.darkpyonix.composerust.protocol.PropertyValue
import dev.darkpyonix.composerust.protocol.Theme
import dev.darkpyonix.composerust.protocol.WidgetKind
import dev.darkpyonix.composerust.runtime.ComposeRustContent
import dev.darkpyonix.composerust.runtime.ComposeRustHost
import dev.darkpyonix.composerust.runtime.rememberComposeRustHost
import dev.darkpyonix.composerust.tooling.FakeHostConnection
import dev.darkpyonix.composerust.ui.node.nodeTestTag
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private const val EDITOR = 2
private const val ROW = 20f

/** Where the text begins, in from the left edge: right of the gutter in every case here. */
private const val IN_TEXT = 200f

/**
 * A document shorter than its editor. The space under the last line is the editor's: a press
 * there focuses it and puts the caret at the end of the document, and a drag from there selects.
 */
@OptIn(ExperimentalTestApi::class)
class CodeEditorEmptyPressTest {
    @AfterTest
    fun windowedPath() {
        defaultCodeEditorPath = CodeEditorPath.Windowed
    }

    private fun withEditor(
        path: CodeEditorPath,
        vararg more: Mutation,
        body: ComposeUiTest.(CodeEditorModel, SemanticsNodeInteraction) -> Unit,
    ) {
        if (path == CodeEditorPath.Drawn) installDrawnCodeEditor()
        defaultCodeEditorPath = path
        runComposeUiTest {
            val connection = FakeHostConnection(
                listOf(
                    Mutation.SetTheme(Theme(DesignSystem.Material3, DesignSystem.Material3, ColorScheme.Light, false)),
                    Mutation.Create(EDITOR, WidgetKind.CodeEditor),
                    Mutation.SetModifier(EDITOR, 0, ProtocolModifier.Size(400f, 200f)),
                    Mutation.SetProp(EDITOR, PropertyKind.Text, PropertyValue.Text("one\ntwo\nthree")),
                    Mutation.SetProp(EDITOR, PropertyKind.FontSize, PropertyValue.Float(13f)),
                    Mutation.SetProp(EDITOR, PropertyKind.LineHeight, PropertyValue.Float(ROW)),
                    *more,
                ),
            )
            lateinit var host: ComposeRustHost
            setContent {
                CompositionLocalProvider(LocalDensity provides Density(1f)) {
                    host = rememberComposeRustHost(connection)
                    ComposeRustContent(host)
                }
            }
            waitForIdle()
            assertEquals(emptyList(), connection.events.filterIsInstance<HostEvent.ProtocolError>(), "$path")
            body(host.table.node(EDITOR)!!.code!!, onNodeWithTag(nodeTestTag(EDITOR)))
        }
    }

    private fun each(vararg more: Mutation, body: ComposeUiTest.(CodeEditorModel, SemanticsNodeInteraction) -> Unit) {
        for (path in listOf(CodeEditorPath.Windowed, CodeEditorPath.Drawn)) withEditor(path, *more, body = body)
    }

    /** Room above the first line, two rows tall: two floats in the wire's byte order. */
    private val roomAbove = Mutation.SetProp(
        EDITOR,
        PropertyKind.ContentPaddingDp,
        PropertyValue.Bytes(ByteArray(8) { at -> if (at < 4) ((2 * ROW).toRawBits() shr (8 * at)).toByte() else 0 }),
    )

    private val end = CodePosition(2, 5)

    @Test
    fun fr38_a_press_under_the_last_line_focuses_the_editor_at_the_end() = each { model, editor ->
        editor.performMouseInput { click(Offset(IN_TEXT, 8 * ROW)) }
        waitForIdle()
        assertTrue(model.focused)
        assertEquals(CodeSelection(end, end), model.selection)
    }

    @Test
    fun fr38_a_press_under_the_last_line_keeps_the_focus() = each { model, editor ->
        editor.performMouseInput { click(Offset(IN_TEXT, ROW / 2)) }
        waitForIdle()
        assertTrue(model.focused)
        assertEquals(0, model.selection.caret.line)
        editor.performMouseInput { click(Offset(IN_TEXT, 8 * ROW)) }
        waitForIdle()
        assertTrue(model.focused)
        assertEquals(end, model.selection.caret)
    }

    /** Right of the first line's end, so a caret put by the pointer's place along the line would not be at the start. */
    @Test
    fun fr38_a_press_above_the_first_line_focuses_the_editor_at_the_start() = each(roomAbove) { model, editor ->
        editor.performMouseInput { click(Offset(IN_TEXT, 8 * ROW)) }
        waitForIdle()
        assertEquals(end, model.selection.caret)
        editor.performMouseInput { click(Offset(IN_TEXT, ROW)) }
        waitForIdle()
        assertTrue(model.focused)
        assertEquals(CodeSelection(CodePosition.Zero, CodePosition.Zero), model.selection)
    }

    @Test
    fun fr38_a_drag_from_under_the_last_line_selects() = each { model, editor ->
        editor.performMouseInput {
            moveTo(Offset(IN_TEXT, 8 * ROW))
            press()
            moveTo(Offset(IN_TEXT, 4 * ROW))
            moveTo(Offset(IN_TEXT, ROW / 2))
            release()
        }
        waitForIdle()
        assertEquals(end, model.selection.anchor)
        assertEquals(CodePosition(0, 3), model.selection.caret)
    }

    @Test
    fun fr38_a_tap_under_the_last_line_puts_the_caret_at_the_end() {
        withEditor(CodeEditorPath.Windowed) { model, editor ->
            editor.performTouchInput { click(Offset(IN_TEXT, 8 * ROW)) }
            waitForIdle()
            assertTrue(model.focused)
            assertEquals(end, model.selection.caret)
        }
    }
}
