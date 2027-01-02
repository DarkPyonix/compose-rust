@file:OptIn(
    androidx.compose.foundation.ExperimentalFoundationApi::class,
    androidx.compose.ui.ExperimentalComposeUiApi::class,
    androidx.compose.ui.InternalComposeUiApi::class,
    androidx.compose.ui.test.ExperimentalTestApi::class,
)

package dev.darkpyonix.composerust.test

import androidx.compose.foundation.ContextMenuItem
import androidx.compose.foundation.ContextMenuRepresentation
import androidx.compose.foundation.ContextMenuState
import androidx.compose.foundation.LocalContextMenuRepresentation
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.ClipboardManager
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.click
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.rightClick
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.Density
import dev.darkpyonix.composerust.foundation.LocalOsMenuPresenter
import dev.darkpyonix.composerust.foundation.OsMenuEntry
import dev.darkpyonix.composerust.foundation.code.CodeEditorModel
import dev.darkpyonix.composerust.foundation.code.CodeEditorPath
import dev.darkpyonix.composerust.foundation.code.CodePosition
import dev.darkpyonix.composerust.foundation.code.CodeSelection
import dev.darkpyonix.composerust.foundation.code.EditorMenuAction
import dev.darkpyonix.composerust.foundation.code.defaultCodeEditorPath
import dev.darkpyonix.composerust.foundation.code.installDrawnCodeEditor
import dev.darkpyonix.composerust.foundation.code.platformEditorMenu
import dev.darkpyonix.composerust.foundation.pointerKindBit
import dev.darkpyonix.composerust.protocol.ColorScheme
import dev.darkpyonix.composerust.protocol.DesignSystem
import dev.darkpyonix.composerust.protocol.HostEvent
import dev.darkpyonix.composerust.protocol.Modifier as ProtocolModifier
import dev.darkpyonix.composerust.protocol.Mutation
import dev.darkpyonix.composerust.protocol.PointerKind
import dev.darkpyonix.composerust.protocol.PropertyKind
import dev.darkpyonix.composerust.protocol.PropertyValue
import dev.darkpyonix.composerust.protocol.Theme
import dev.darkpyonix.composerust.protocol.WidgetKind
import dev.darkpyonix.composerust.runtime.ComposeRustContent
import dev.darkpyonix.composerust.runtime.ComposeRustHost
import dev.darkpyonix.composerust.runtime.rememberComposeRustHost
import dev.darkpyonix.composerust.tooling.FakeHostConnection
import dev.darkpyonix.composerust.tooling.HostResponse
import dev.darkpyonix.composerust.ui.node.nodeTestTag
import dev.darkpyonix.composerust.ui.platform.PresentedEditorMenu
import dev.darkpyonix.composerust.ui.platform.installDesktopEditorMenu
import dev.darkpyonix.composerust.ui.platform.label
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private const val EDITOR = 1
private const val AREA = 2
private const val OUTSIDE = 3
private const val ON_POINTER = 40L
private const val ROW = 20f

/** A place over the first characters of a line, past the gutter. */
private const val IN_TEXT = 70f

/** Many more lines than the editor's field holds around the screen. */
private val LONG = (1..2_000).joinToString("\n") { "line $it" }

/**
 * The menu the secondary button opens in a code editor: one menu, whose entries act on the
 * document rather than on the lines the editor holds around the screen. The menu is put up by
 * a fake that writes down what it was asked to show.
 */
class CodeEditorMenuTest {

    private class TextClipboard : ClipboardManager {
        var held: AnnotatedString? = null
        override fun getText(): AnnotatedString? = held
        override fun setText(annotatedString: AnnotatedString) {
            held = annotatedString
        }
    }

    private lateinit var menus: FakeOsMenuPresenter
    private lateinit var clipboard: TextClipboard

    /** What a text field or a selection area around the editor asked the system to show. */
    private val composeMenus = mutableListOf<List<TextMenuEntry>>()

    @BeforeTest
    fun install() {
        platformEditorMenu = { PresentedEditorMenu(it) }
        installDrawnCodeEditor()
    }

    @AfterTest
    fun reset() {
        platformEditorMenu = null
        defaultCodeEditorPath = CodeEditorPath.Windowed
    }

    private fun each(
        text: String,
        vararg more: Mutation,
        inArea: Boolean = false,
        consumesMenu: Boolean = false,
        representation: ContextMenuRepresentation = ScriptedTextMenu { composeMenus += it; -1 },
        body: ComposeUiTest.(CodeEditorModel, SemanticsNodeInteraction, FakeHostConnection) -> Unit,
    ) {
        for (path in listOf(CodeEditorPath.Windowed, CodeEditorPath.Drawn)) {
            defaultCodeEditorPath = path
            menus = FakeOsMenuPresenter()
            clipboard = TextClipboard()
            composeMenus.clear()
            runComposeUiTest {
                val around = if (!inArea) emptyList() else listOf(
                    Mutation.Create(AREA, WidgetKind.SelectionContainer),
                    Mutation.Create(OUTSIDE, WidgetKind.Text),
                    Mutation.SetProp(OUTSIDE, PropertyKind.Text, PropertyValue.Text("page")),
                )
                val inside = if (!inArea) emptyList() else listOf(
                    Mutation.Insert(AREA, EDITOR, 0),
                    Mutation.Insert(AREA, OUTSIDE, 1),
                )
                val connection = FakeHostConnection(
                    listOf(Mutation.SetTheme(Theme(DesignSystem.Material3, DesignSystem.Material3, ColorScheme.Light, false))) +
                        around +
                        listOf(
                            Mutation.Create(EDITOR, WidgetKind.CodeEditor),
                            Mutation.SetModifier(EDITOR, 0, ProtocolModifier.Size(400f, 200f)),
                            Mutation.SetProp(EDITOR, PropertyKind.Text, PropertyValue.Text(text)),
                            Mutation.SetProp(EDITOR, PropertyKind.FontSize, PropertyValue.Float(13f)),
                            Mutation.SetProp(EDITOR, PropertyKind.LineHeight, PropertyValue.Float(ROW)),
                        ) + more + inside,
                )
                if (consumesMenu) {
                    connection.respondWith { event ->
                        HostResponse(result = if (event is HostEvent.CodePointer && event.kind == PointerKind.ContextMenu) 1 else 0)
                    }
                }
                lateinit var host: ComposeRustHost
                setContent {
                    CompositionLocalProvider(
                        LocalDensity provides Density(1f),
                        LocalOsMenuPresenter provides menus,
                        LocalContextMenuRepresentation provides representation,
                        LocalClipboardManager provides clipboard,
                    ) {
                        host = rememberComposeRustHost(connection)
                        ComposeRustContent(host)
                    }
                }
                waitForIdle()
                assertEquals(emptyList(), connection.events.filterIsInstance<HostEvent.ProtocolError>(), "$path")
                body(host.table.node(EDITOR)!!.code!!, onNodeWithTag(nodeTestTag(EDITOR)), connection)
            }
        }
    }

    private fun ComposeUiTest.rightClick(editor: SemanticsNodeInteraction, at: Offset) {
        editor.performMouseInput { rightClick(at) }
        waitForIdle()
    }

    private fun ComposeUiTest.choose(action: EditorMenuAction) {
        menus.choose(action.ordinal)
        waitForIdle()
    }

    private fun enabled(): Set<EditorMenuAction> {
        val items = menus.last.request.entries.map { it as OsMenuEntry.Item }
        assertEquals(EditorMenuAction.entries.map { it.label }, items.map { it.label })
        return EditorMenuAction.entries.filter { items[it.ordinal].enabled }.toSet()
    }

    private val inFirstLine = Offset(IN_TEXT, ROW / 2)

    @Test
    fun fr38_the_editors_menu_copies_the_whole_document() = each(LONG) { model, editor, _ ->
        rightClick(editor, inFirstLine)
        choose(EditorMenuAction.SelectAll)
        assertEquals(CodeSelection(CodePosition.Zero, model.document.end), model.selection)
        rightClick(editor, inFirstLine)
        choose(EditorMenuAction.Copy)
        assertEquals(LONG, clipboard.held?.text)
        assertEquals(2, menus.shown.size)
        assertEquals(emptyList(), composeMenus, "the field's own menu stays shut")
    }

    @Test
    fun fr38_the_editors_menu_cuts_and_pastes_in_the_document() = each(LONG) { model, editor, _ ->
        rightClick(editor, inFirstLine)
        choose(EditorMenuAction.SelectAll)
        rightClick(editor, inFirstLine)
        choose(EditorMenuAction.Cut)
        assertEquals("", model.document.text())
        assertEquals(LONG, clipboard.held?.text)
        rightClick(editor, inFirstLine)
        choose(EditorMenuAction.Paste)
        assertEquals(LONG, model.document.text())
        assertEquals(CodeSelection.at(model.document.end), model.selection)
        // Each is one step of the history.
        assertTrue(model.undo())
        assertEquals("", model.document.text())
        assertTrue(model.undo())
        assertEquals(LONG, model.document.text())
    }

    @Test
    fun fr38_an_editor_in_a_selection_area_asks_for_one_menu() = each("one\ntwo", inArea = true) { model, editor, _ ->
        rightClick(editor, inFirstLine)
        assertEquals(1, menus.shown.size)
        assertEquals(emptyList(), composeMenus, "neither the field's menu nor the area's comes up")
        assertTrue(model.focused)
        choose(EditorMenuAction.SelectAll)
        assertEquals(model.document.end, model.selection.end)
    }

    @Test
    fun fr38_a_secondary_press_keeps_the_selection_it_lands_in() = each("one\ntwo\nthree") { model, editor, _ ->
        rightClick(editor, inFirstLine)
        choose(EditorMenuAction.SelectAll)
        val all = CodeSelection(CodePosition.Zero, CodePosition(2, 5))
        assertEquals(all, model.selection)
        rightClick(editor, Offset(IN_TEXT, ROW * 1.5f))
        assertEquals(all, model.selection)
        menus.dismiss()
        waitForIdle()
        // A primary press leaves a caret, and a menu asked for on another line moves it there.
        editor.performMouseInput { click(inFirstLine) }
        waitForIdle()
        assertEquals(0, model.selection.caret.line)
        rightClick(editor, Offset(IN_TEXT, ROW * 2.5f))
        assertTrue(model.selection.collapsed)
        assertEquals(2, model.selection.caret.line)
        assertTrue(model.focused)
    }

    @Test
    fun fr38_the_editors_menu_enables_what_a_field_does() = each("one") { _, editor, _ ->
        rightClick(editor, inFirstLine)
        assertEquals(setOf(EditorMenuAction.SelectAll), enabled())
        clipboard.held = AnnotatedString("held")
        menus.dismiss()
        waitForIdle()
        rightClick(editor, inFirstLine)
        assertEquals(setOf(EditorMenuAction.Paste, EditorMenuAction.SelectAll), enabled())
        choose(EditorMenuAction.SelectAll)
        rightClick(editor, inFirstLine)
        assertEquals(setOf(EditorMenuAction.Cut, EditorMenuAction.Copy, EditorMenuAction.Paste), enabled())
    }

    @Test
    fun fr38_a_consumed_context_menu_shows_none() = each(
        "one\ntwo\nthree",
        Mutation.SetProp(EDITOR, PropertyKind.OnCodePointer, PropertyValue.Integer(ON_POINTER)),
        Mutation.SetProp(
            EDITOR,
            PropertyKind.PointerKinds,
            PropertyValue.Integer(pointerKindBit(PointerKind.ContextMenu).toLong()),
        ),
        consumesMenu = true,
    ) { model, editor, connection ->
        val before = model.selection
        rightClick(editor, Offset(IN_TEXT, ROW * 2.5f))
        assertEquals(1, connection.nodeEvents.filterIsInstance<HostEvent.CodePointer>().size)
        assertEquals(before, model.selection)
        assertTrue(menus.shown.isEmpty() && composeMenus.isEmpty())
    }

    @Test
    fun fr38_the_gutter_has_no_text_menu() = each("one\ntwo") { model, editor, _ ->
        val before = model.selection
        rightClick(editor, Offset(4f, ROW * 1.5f))
        assertTrue(menus.shown.isEmpty() && composeMenus.isEmpty())
        assertEquals(before, model.selection)
    }

    @Test
    fun fr38_the_menu_key_opens_the_menu_at_the_caret() = each("one\ntwo\nthree") { model, editor, _ ->
        editor.performMouseInput { click(Offset(IN_TEXT, ROW * 1.5f)) }
        waitForIdle()
        val caret = model.selection
        editor.performKeyInput { pressKey(Key.Menu) }
        waitForIdle()
        val anchor = menus.last.request.anchor
        assertEquals(1, menus.shown.size)
        assertEquals(caret, model.selection)
        assertTrue(anchor.y in ROW.toInt()..(2 * ROW).toInt(), "beside the second line: $anchor")
        assertFalse(anchor.x == 0, "at the caret and not at the window's corner: $anchor")
    }

    /** In the JVM development shell, whose Compose has a place for an application's own menu. */
    @Test
    fun fr38_the_applications_menu_replaces_the_editors() {
        installDesktopEditorMenu()
        val asked = mutableListOf<List<String>>()
        val application = object : ContextMenuRepresentation {
            @Composable
            override fun Representation(state: ContextMenuState, items: () -> List<ContextMenuItem>) {
                val status = state.status
                if (status !is ContextMenuState.Status.Open) return
                LaunchedEffect(status) {
                    val offered = items()
                    asked += offered.map { it.label }
                    state.status = ContextMenuState.Status.Closed
                    offered.last().onClick()
                }
            }
        }
        each(LONG, representation = application) { model, editor, _ ->
            asked.clear()
            rightClick(editor, inFirstLine)
            assertEquals(1, asked.size, "one press, one menu")
            assertTrue(menus.shown.isEmpty())
            assertEquals(model.document.end, model.selection.end, "Select All reaches the end of the document")
        }
    }
}
