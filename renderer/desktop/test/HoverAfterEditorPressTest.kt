package dev.darkpyonix.composerust.test

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.Density
import dev.darkpyonix.composerust.foundation.code.CodeEditorPath
import dev.darkpyonix.composerust.foundation.code.defaultCodeEditorPath
import dev.darkpyonix.composerust.foundation.code.installDrawnCodeEditor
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
import dev.darkpyonix.composerust.runtime.rememberComposeRustHost
import dev.darkpyonix.composerust.tooling.FakeHostConnection
import dev.darkpyonix.composerust.tooling.HostResponse
import dev.darkpyonix.composerust.ui.node.nodeTestTag
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private const val PAGE = 1
private const val EDITOR = 2
private const val ROW = 3
private const val ON_PAGE = 71L
private const val ON_EDITOR = 72L

/**
 * A page that follows the pointer everywhere, with a code editor and a clickable row in it. The
 * row's look under the pointer is the Host's to decide, so the page has to go on hearing where
 * the pointer is after the editor was pressed and holds the focus.
 */
@OptIn(ExperimentalTestApi::class, ExperimentalComposeUiApi::class)
class HoverAfterEditorPressTest {
    private val pathBefore = defaultCodeEditorPath

    @AfterTest
    fun restore() {
        defaultCodeEditorPath = pathBefore
    }

    private fun page(): List<Mutation> = buildList {
        add(Mutation.SetTheme(Theme(DesignSystem.Material3, DesignSystem.Material3, ColorScheme.Light, false)))
        add(Mutation.Create(PAGE, WidgetKind.AbsoluteBox))
        add(Mutation.SetModifier(PAGE, 0, ProtocolModifier.RequiredSize(300f, 220f)))
        val everyMove = listOf(
            PointerKind.Move, PointerKind.Enter, PointerKind.Leave, PointerKind.Down, PointerKind.Up, PointerKind.Cancel,
        ).fold(0) { mask, kind -> mask or pointerKindBit(kind) }
        add(Mutation.SetProp(PAGE, PropertyKind.PointerKinds, PropertyValue.Integer(everyMove.toLong())))
        add(Mutation.SetProp(PAGE, PropertyKind.OnPointer, PropertyValue.Integer(ON_PAGE)))
        add(Mutation.Create(EDITOR, WidgetKind.CodeEditor))
        add(Mutation.SetModifier(EDITOR, 0, ProtocolModifier.Offset(0f, 0f)))
        add(Mutation.SetModifier(EDITOR, 1, ProtocolModifier.RequiredSize(300f, 160f)))
        add(Mutation.SetProp(EDITOR, PropertyKind.Text, PropertyValue.Text("let alpha = 1;\nlet beta = 2;\n")))
        val down = PropertyValue.Integer(pointerKindBit(PointerKind.Down).toLong())
        add(Mutation.SetProp(EDITOR, PropertyKind.PointerKinds, down))
        add(Mutation.SetProp(EDITOR, PropertyKind.OnCodePointer, PropertyValue.Integer(ON_EDITOR)))
        add(Mutation.Insert(PAGE, EDITOR, -1))
        add(Mutation.Create(ROW, WidgetKind.AbsoluteBox))
        add(Mutation.SetModifier(ROW, 0, ProtocolModifier.Offset(0f, 180f)))
        add(Mutation.SetModifier(ROW, 1, ProtocolModifier.RequiredSize(300f, 30f)))
        add(Mutation.SetModifier(ROW, 2, ProtocolModifier.Clickable(73L)))
        add(Mutation.Insert(PAGE, ROW, -1))
    }

    /** Presses the editor at [place], [consumed] by its own handler or not, then points at the row. */
    private fun pageHearsTheRow(place: Offset, consumed: Boolean, movedThere: Boolean = true) {
        installDrawnCodeEditor()
        for (path in listOf(CodeEditorPath.Windowed, CodeEditorPath.Drawn)) {
            defaultCodeEditorPath = path
            runComposeUiTest {
                val connection = FakeHostConnection(page())
                connection.respondWith { event ->
                    if (event is HostEvent.CodePointer && consumed) HostResponse(result = 1) else HostResponse()
                }
                setContent {
                    CompositionLocalProvider(LocalDensity provides Density(1f)) {
                        ComposeRustContent(rememberComposeRustHost(connection))
                    }
                }
                waitForIdle()
                fun heard() = connection.nodeEvents.filterIsInstance<HostEvent.Pointer>().filter { it.nodeId == PAGE }
                val box = onNodeWithTag(nodeTestTag(PAGE))
                // Twice, because the first press also moves the focus and the second does not.
                repeat(2) { round ->
                    val what = "$path, consumed $consumed, round $round"
                    box.performMouseInput {
                        // Without the move the press is the first the page hears of the place.
                        if (movedThere) moveTo(place) else updatePointerTo(place)
                        press()
                        release()
                    }
                    waitForIdle()
                    val presses = heard().filter { it.kind == PointerKind.Down }.size
                    assertEquals(if (consumed) 0 else round + 1, presses, "$what: presses the page heard")
                    assertTrue(
                        heard().filter { it.kind == PointerKind.Up }.size >= presses,
                        "$what: a press the page heard has a release: ${heard()}",
                    )
                    box.performMouseInput { moveTo(Offset(40f + round, 195f)) }
                    waitForIdle()
                    val last = heard().last()
                    assertEquals(PointerKind.Move, last.kind, "$what: ${heard()}")
                    assertEquals(40f + round to 195f, last.x to last.y, "$what: the place on the row")
                    assertEquals(0, last.buttons, "$what: nothing is held")
                }
            }
        }
    }

    @Test
    fun fr34_5_a_page_hears_the_pointer_on_a_row_after_a_press_in_an_editors_text() =
        pageHearsTheRow(Offset(120f, 30f), consumed = false)

    /** A program can click where the pointer never moved to. */
    @Test
    fun fr34_5_a_page_hears_the_pointer_on_a_row_after_a_press_with_no_move_before_it() {
        pageHearsTheRow(Offset(120f, 30f), consumed = false, movedThere = false)
        pageHearsTheRow(Offset(4f, 30f), consumed = true, movedThere = false)
    }

    /** A press the editor's handler used, as one in the margin that sets a breakpoint is. */
    @Test
    fun fr34_5_a_page_hears_the_pointer_on_a_row_after_a_press_an_editors_handler_used() =
        pageHearsTheRow(Offset(4f, 30f), consumed = true)
}
