package dev.darkpyonix.composerust.test

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performMultiModalInput
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.test.withKeyDown
import androidx.compose.ui.unit.Density
import dev.darkpyonix.composerust.design.HostPlatform
import dev.darkpyonix.composerust.foundation.code.CODE_EDITOR_FIELD_TAG
import dev.darkpyonix.composerust.foundation.code.CodeEditorPath
import dev.darkpyonix.composerust.foundation.code.defaultCodeEditorPath
import dev.darkpyonix.composerust.foundation.code.installDrawnCodeEditor
import dev.darkpyonix.composerust.protocol.CodeEditorRecords
import dev.darkpyonix.composerust.protocol.ColorScheme
import dev.darkpyonix.composerust.protocol.DecorationKind
import dev.darkpyonix.composerust.protocol.DesignSystem
import dev.darkpyonix.composerust.protocol.HostEvent
import dev.darkpyonix.composerust.protocol.HoverPhase
import dev.darkpyonix.composerust.protocol.MeasureRecords
import dev.darkpyonix.composerust.protocol.Modifier as ProtocolModifier
import dev.darkpyonix.composerust.protocol.Mutation
import dev.darkpyonix.composerust.protocol.PropertyKind
import dev.darkpyonix.composerust.protocol.PropertyValue
import dev.darkpyonix.composerust.protocol.RevealAlign
import dev.darkpyonix.composerust.protocol.Theme
import dev.darkpyonix.composerust.protocol.WidgetKind
import dev.darkpyonix.composerust.runtime.ComposeRustContent
import dev.darkpyonix.composerust.runtime.ComposeRustHost
import dev.darkpyonix.composerust.runtime.RendererMeasure
import dev.darkpyonix.composerust.runtime.hostPlatformOverride
import dev.darkpyonix.composerust.runtime.rememberComposeRustHost
import dev.darkpyonix.composerust.tooling.FakeHostConnection
import dev.darkpyonix.composerust.tooling.HostResponse
import dev.darkpyonix.composerust.tooling.designShowcaseRecords
import dev.darkpyonix.composerust.ui.node.nodeTestTag
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private const val EDITOR = 1
private const val ON_CHANGE = 11L
private const val ON_REJECTED = 12L
private const val ON_HOVER = 13L
private const val ON_SAVE = 14L
private const val ON_DECORATION = 15L
private const val ON_SELECTION = 16L
private const val ON_FOCUS = 18L
private const val ON_VISIBLE_RANGE = 31L

/** A page the Host later adds a holder to: a split pane or a list, with the editor in it. */
private const val PAGE = 70
private const val BESIDE = 71
private const val HOLDER = 72
private const val SIDE = 73
private const val ADD = 74L

/** One decoration record, laid out as the Rust schema lays it out, with its text behind it. */
private fun decorations(vararg records: DecorationSpec): ByteArray {
    val textBytes = records.map { it.text.toByteArray(Charsets.UTF_8) }
    val recordsLength = records.size * 44
    val buffer = ByteBuffer.allocate(recordsLength + textBytes.sumOf { it.size }).order(ByteOrder.LITTLE_ENDIAN)
    var textOffset = recordsLength
    records.forEachIndexed { index, record ->
        buffer.putInt(0)
        buffer.putShort((record.kind.ordinal + 1).toShort())
        buffer.putShort(if (record.kind == DecorationKind.Underline) 1 else 0)
        buffer.putShort(0)
        buffer.putShort(0)
        buffer.putInt(record.startLine)
        buffer.putInt(record.startColumn)
        buffer.putInt(record.endLine)
        buffer.putInt(record.endColumn)
        buffer.putLong(record.id)
        buffer.putInt(textOffset)
        buffer.putInt(textBytes[index].size)
        textOffset += textBytes[index].size
    }
    textBytes.forEach(buffer::put)
    return buffer.array()
}

private class DecorationSpec(
    val kind: DecorationKind,
    val startLine: Int,
    val startColumn: Int,
    val endLine: Int,
    val endColumn: Int,
    val id: Long = 0,
    val text: String = "",
)

private fun editor(system: DesignSystem, text: String, vararg extra: Mutation): List<Mutation> = listOf(
    Mutation.SetTheme(Theme(system, DesignSystem.Material3, ColorScheme.Light, false)),
    Mutation.Create(EDITOR, WidgetKind.CodeEditor),
    Mutation.SetProp(EDITOR, PropertyKind.Text, PropertyValue.Text(text)),
    Mutation.SetProp(EDITOR, PropertyKind.OnValueChange, PropertyValue.Integer(ON_CHANGE)),
    Mutation.SetProp(EDITOR, PropertyKind.OnEditRejected, PropertyValue.Integer(ON_REJECTED)),
    Mutation.SetProp(EDITOR, PropertyKind.OnHover, PropertyValue.Integer(ON_HOVER)),
    Mutation.SetProp(EDITOR, PropertyKind.OnSave, PropertyValue.Integer(ON_SAVE)),
    Mutation.SetProp(EDITOR, PropertyKind.OnDecorationClick, PropertyValue.Integer(ON_DECORATION)),
    *extra,
)

/**
 * A code editor drawn and driven through the interpreter: the events the reader's actions
 * send, the edits the Host asks for, and the editor under each design system.
 */
@OptIn(ExperimentalTestApi::class)
class CodeEditorTest {
    @BeforeTest
    fun windowsShortcuts() {
        hostPlatformOverride = HostPlatform.Windows
    }

    @AfterTest
    fun clearPlatform() {
        hostPlatformOverride = null
        defaultCodeEditorPath = CodeEditorPath.Windowed
    }

    /**
     * A split pane and a lazy list compose what they hold while they are being measured,
     * so an editor first put on screen inside one is attached in the middle of a measure
     * pass. What it has to say then (here that it lost the focus it had when it was last
     * on screen) reaches the Host once that pass is over: this Host answers every editor
     * event by measuring a node, which cannot be done inside one. The lines on screen are
     * still reported.
     */
    @Test
    fun fr38_a_code_editor_mounted_inside_a_measure_pass_reports_after_it() {
        installDrawnCodeEditor()
        for (path in listOf(CodeEditorPath.Windowed, CodeEditorPath.Drawn)) {
            for (holder in listOf(WidgetKind.SplitPane, WidgetKind.LazyColumn)) {
                defaultCodeEditorPath = path
                // The test scene that queues a coroutine, as every window does. The one the
                // other tests use runs a launched coroutine inside the call that launched
                // it, so "after the pass" would be tested as "inside it": the Host would be
                // called while the holder's composition is still being applied, whatever
                // the editor did.
                androidx.compose.ui.test.v2.runComposeUiTest {
                    val case = "$path in $holder"
                    val connection = FakeHostConnection(
                        listOf(
                            Mutation.Create(PAGE, WidgetKind.Column),
                            Mutation.SetModifier(PAGE, 0, ProtocolModifier.FillMaxWidth),
                            Mutation.SetModifier(PAGE, 1, ProtocolModifier.FillMaxHeight),
                            Mutation.Create(BESIDE, WidgetKind.Text),
                            Mutation.SetProp(BESIDE, PropertyKind.Text, PropertyValue.Text("beside the editor")),
                            Mutation.Insert(PAGE, BESIDE, 0),
                        ),
                    )
                    val answers = mutableListOf<MeasuredResult>()
                    connection.respondWith { event ->
                        if (event is HostEvent.Clicked && event.handlerId == ADD) {
                            return@respondWith HostResponse(
                                listOf(
                                    Mutation.Create(HOLDER, holder),
                                    Mutation.SetModifier(HOLDER, 0, ProtocolModifier.FillMaxWidth),
                                    Mutation.SetModifier(HOLDER, 1, ProtocolModifier.FillMaxHeight),
                                    Mutation.Create(SIDE, WidgetKind.Text),
                                    Mutation.SetProp(SIDE, PropertyKind.Text, PropertyValue.Text("the side")),
                                    Mutation.Create(EDITOR, WidgetKind.CodeEditor),
                                    Mutation.SetProp(EDITOR, PropertyKind.Text, PropertyValue.Text("one\ntwo\nthree\n")),
                                    Mutation.SetProp(EDITOR, PropertyKind.OnEditorFocusChange, PropertyValue.Integer(ON_FOCUS)),
                                    Mutation.SetProp(EDITOR, PropertyKind.OnVisibleRangeChange, PropertyValue.Integer(ON_VISIBLE_RANGE)),
                                    Mutation.Insert(HOLDER, SIDE, 0),
                                    Mutation.Insert(HOLDER, EDITOR, 1),
                                    Mutation.Insert(PAGE, HOLDER, 1),
                                ),
                            )
                        }
                        if (event.nodeId == EDITOR) {
                            val requests = MeasureRequests().node(BESIDE, maxWidth = 300f)
                            val results = resultBuffer(requests.count)
                            RendererMeasure.measure(requests.encode(), requests.count, results)
                            answers += results.results(requests.count)
                        }
                        HostResponse()
                    }
                    val host = startHost(connection, Density(1f))
                    runOnIdle {
                        host.dispatch(HostEvent.Clicked(BESIDE, ADD))
                        // The editor had the focus when it was last on screen, so being
                        // attached again is news: it has it no longer.
                        host.table.node(EDITOR)!!.code!!.focusChanged(true)
                    }
                    waitForIdle()

                    val errors = connection.events.filterIsInstance<HostEvent.ProtocolError>()
                    assertTrue(errors.isEmpty(), "$case: the Host's measure call failed: ${errors.map { it.message }}")
                    assertEquals(
                        listOf(true, false),
                        connection.events.filterIsInstance<HostEvent.EditorFocusChanged>().map { it.focused },
                        "$case: what the editor had to say when it was attached",
                    )
                    assertTrue(
                        connection.events.any { it is HostEvent.VisibleRangeChanged && it.nodeId == EDITOR },
                        "$case: the lines on screen were not reported: ${connection.events}",
                    )
                    assertTrue(answers.isNotEmpty(), "$case: the Host was never asked to answer an editor event")
                    answers.forEachIndexed { index, measured ->
                        assertEquals(MeasureRecords.STATUS_OK, measured.status, "$case: answer $index")
                        assertTrue(measured.width > 0f, "$case: answer $index measured the text as nothing")
                    }
                }
            }
        }
    }

    /** Criterion 8: every one of the seven systems draws the editor, decorations and all. */
    @Test
    fun fr38_every_design_system_draws_an_editor() {
        val lists = decorations(
            DecorationSpec(DecorationKind.Underline, 0, 3, 0, 7),
            DecorationSpec(DecorationKind.CodeLens, 0, 0, 0, 0, id = 1, text = "Run"),
            DecorationSpec(DecorationKind.GhostText, 1, 0, 1, 0, id = 2, text = "// next"),
        )
        DesignSystem.entries.forEach { system ->
            runComposeUiTest {
                val connection = FakeHostConnection(
                    editor(
                        system,
                        "fn main() {\n\tlet a = 1;\n}\n",
                        Mutation.SetProp(EDITOR, PropertyKind.Decorations, PropertyValue.Bytes(lists)),
                    ),
                )
                setContent { ComposeRustContent(rememberComposeRustHost(connection)) }
                waitForIdle()
                onNodeWithTag(nodeTestTag(EDITOR)).assertIsDisplayed()
                onNodeWithTag(CODE_EDITOR_FIELD_TAG, useUnmergedTree = true).assertIsDisplayed()
                assertTrue(connection.events.none { it is HostEvent.ProtocolError }, "$system")
            }
        }
    }

    /** What the reader commits reaches the Host as one change carrying the new version. */
    @Test
    fun fr38_a_committed_edit_reaches_the_host_once_with_its_version() = runComposeUiTest {
        val connection = FakeHostConnection(editor(DesignSystem.Material3, "abc"))
        setContent { ComposeRustContent(rememberComposeRustHost(connection)) }
        val field = onNodeWithTag(CODE_EDITOR_FIELD_TAG, useUnmergedTree = true)
        field.requestFocus()
        field.performTextInput("😀")
        waitForIdle()
        val changes = connection.nodeEvents.filterIsInstance<HostEvent.CodeChanged>()
        assertEquals(1, changes.size)
        assertEquals(1, changes.single().version)
        assertEquals("😀", changes.single().text)
    }

    /** Criterion 6: the save shortcut sends the version the reader is looking at. */
    @Test
    fun fr38_the_save_shortcut_sends_the_current_version() = runComposeUiTest {
        val connection = FakeHostConnection(editor(DesignSystem.Fluent, "abc"))
        setContent { ComposeRustContent(rememberComposeRustHost(connection)) }
        val field = onNodeWithTag(CODE_EDITOR_FIELD_TAG, useUnmergedTree = true)
        field.requestFocus()
        field.performTextInput("x")
        waitForIdle()
        field.performKeyInput { withKeyDown(Key.CtrlLeft) { pressKey(Key.S) } }
        waitForIdle()
        assertEquals(
            listOf(HostEvent.CodeSaveRequested(EDITOR, ON_SAVE, 1)),
            connection.nodeEvents.filterIsInstance<HostEvent.CodeSaveRequested>(),
        )
    }

    /**
     * Criterion 5, the suggestion: Tab accepts it, which sends the change first and the
     * decoration's id after it, and nothing else.
     */
    @Test
    fun fr38_tab_accepts_a_suggestion_change_first_then_activation() = runComposeUiTest {
        val lists = decorations(DecorationSpec(DecorationKind.GhostText, 0, 0, 0, 0, id = 77, text = "let "))
        val connection = FakeHostConnection(
            editor(
                DesignSystem.Material3,
                "x = 1;\n",
                Mutation.SetProp(EDITOR, PropertyKind.Decorations, PropertyValue.Bytes(lists)),
            ),
        )
        setContent { ComposeRustContent(rememberComposeRustHost(connection)) }
        val field = onNodeWithTag(CODE_EDITOR_FIELD_TAG, useUnmergedTree = true)
        field.requestFocus()
        field.performKeyInput { pressKey(Key.Tab) }
        waitForIdle()
        assertEquals(
            listOf(
                HostEvent.CodeChanged(EDITOR, ON_CHANGE, 1, 0, 0, 0, 0, "let "),
                HostEvent.DecorationActivated(EDITOR, ON_DECORATION, 77L),
            ),
            connection.nodeEvents.filter { it is HostEvent.CodeChanged || it is HostEvent.DecorationActivated },
        )
    }

    /** Criterion 5, the lens: pressing the row above its line sends its id once. */
    @Test
    fun fr38_pressing_a_lens_sends_its_id() = runComposeUiTest {
        val lists = decorations(DecorationSpec(DecorationKind.CodeLens, 0, 0, 0, 0, id = 41, text = "Run test"))
        val connection = FakeHostConnection(
            editor(
                DesignSystem.Material3,
                "fn main() {}\n",
                Mutation.SetProp(EDITOR, PropertyKind.Decorations, PropertyValue.Bytes(lists)),
            ),
        )
        setContent { ComposeRustContent(rememberComposeRustHost(connection)) }
        waitForIdle()
        // The lens is the field's first row.
        onNodeWithTag(CODE_EDITOR_FIELD_TAG, useUnmergedTree = true).performMouseInput { click(Offset(8f, 4f)) }
        waitForIdle()
        assertEquals(
            listOf(HostEvent.DecorationActivated(EDITOR, ON_DECORATION, 41L)),
            connection.nodeEvents.filterIsInstance<HostEvent.DecorationActivated>(),
        )
    }

    /**
     * Criterion 5, the hover: a pointer at rest over an anchor sends its id once after the
     * design system's delay, and leaving sends one departure.
     */
    @Test
    fun fr38_a_resting_pointer_sends_one_rest_and_leaving_sends_one_leave() = runComposeUiTest {
        val lists = decorations(DecorationSpec(DecorationKind.HoverAnchor, 0, 0, 0, 12, id = 42))
        val connection = FakeHostConnection(
            editor(
                DesignSystem.Material3,
                "fn main() {}\n",
                Mutation.SetProp(EDITOR, PropertyKind.Decorations, PropertyValue.Bytes(lists)),
            ),
        )
        setContent { ComposeRustContent(rememberComposeRustHost(connection)) }
        waitForIdle()
        val field = onNodeWithTag(CODE_EDITOR_FIELD_TAG, useUnmergedTree = true)
        field.performMouseInput { moveTo(Offset(12f, 6f)) }
        // The delay finishes on the test clock, and the report is a side effect of the
        // recomposition after it, which needs a frame of its own.
        mainClock.advanceTimeBy(2_000)
        mainClock.advanceTimeByFrame()
        waitForIdle()
        field.performMouseInput { moveTo(Offset(12f, 6f)) }
        mainClock.advanceTimeBy(2_000)
        mainClock.advanceTimeByFrame()
        field.performMouseInput { exit() }
        mainClock.advanceTimeBy(100)
        mainClock.advanceTimeByFrame()
        waitForIdle()
        val hovers = connection.nodeEvents.filterIsInstance<HostEvent.CodeHovered>()
        assertEquals(listOf(HoverPhase.Rest, HoverPhase.Leave), hovers.map { it.phase })
        assertEquals(listOf(42L, 42L), hovers.map { it.decoration })
    }

    /** An editor with one hover anchor over the first twelve columns of the first line. */
    private fun hoverEditor(): FakeHostConnection {
        val lists = decorations(DecorationSpec(DecorationKind.HoverAnchor, 0, 0, 0, 12, id = 42))
        return FakeHostConnection(
            editor(
                DesignSystem.Material3,
                "fn main() {}\n",
                Mutation.SetProp(EDITOR, PropertyKind.Decorations, PropertyValue.Bytes(lists)),
            ),
        )
    }

    /** A rest with Alt held carries Alt, in the bits a key event uses. */
    @Test
    fun fr38_hover_reports_held_modifiers() = runComposeUiTest {
        val connection = hoverEditor()
        setContent { ComposeRustContent(rememberComposeRustHost(connection)) }
        waitForIdle()
        val field = onNodeWithTag(CODE_EDITOR_FIELD_TAG, useUnmergedTree = true)
        field.requestFocus()
        // The key and the move as one input, so the move carries the key held, the way the
        // platform's pointer events do.
        field.performMultiModalInput {
            key { keyDown(Key.AltLeft) }
            mouse { moveTo(Offset(12f, 6f)) }
        }
        mainClock.advanceTimeBy(2_000)
        mainClock.advanceTimeByFrame()
        waitForIdle()
        field.performKeyInput { keyUp(Key.AltLeft) }
        waitForIdle()
        val hovers = connection.nodeEvents.filterIsInstance<HostEvent.CodeHovered>()
        val first = hovers.first()
        assertEquals(HoverPhase.Rest, first.phase)
        assertEquals(42L, first.decoration)
        assertEquals(4, first.modifiers, "Alt is bit 4, as in a key event")
    }

    /**
     * Pressing and letting go of Alt while the pointer rests, without moving it, sends the
     * rest again each time with the keys now held, and nothing else.
     */
    @Test
    fun fr38_hover_resends_rest_when_modifiers_change() = runComposeUiTest {
        val connection = hoverEditor()
        setContent { ComposeRustContent(rememberComposeRustHost(connection)) }
        waitForIdle()
        val field = onNodeWithTag(CODE_EDITOR_FIELD_TAG, useUnmergedTree = true)
        field.requestFocus()
        field.performMouseInput { moveTo(Offset(12f, 6f)) }
        mainClock.advanceTimeBy(2_000)
        mainClock.advanceTimeByFrame()
        waitForIdle()
        field.performKeyInput { keyDown(Key.AltLeft) }
        mainClock.advanceTimeByFrame()
        waitForIdle()
        field.performKeyInput { keyUp(Key.AltLeft) }
        mainClock.advanceTimeByFrame()
        waitForIdle()
        val hovers = connection.nodeEvents.filterIsInstance<HostEvent.CodeHovered>()
        assertEquals(listOf(HoverPhase.Rest, HoverPhase.Rest, HoverPhase.Rest), hovers.map { it.phase })
        assertEquals(listOf(0, 4, 0), hovers.map { it.modifiers })
        assertEquals(listOf(42L, 42L, 42L), hovers.map { it.decoration })
        assertEquals(1, hovers.map { it.xDp to it.yDp }.distinct().size, "the pointer did not move")
    }

    /**
     * Alt goes down over a resting pointer, and then the editor is laid out again. Compose
     * sends the last pointer event once more, from before the key. Alt is still held, so
     * nothing new is said until it is let go.
     */
    @Test
    fun fr38_hover_keeps_a_held_key_when_the_layout_changes() = runComposeUiTest {
        val connection = hoverEditor()
        lateinit var host: ComposeRustHost
        setContent {
            host = rememberComposeRustHost(connection)
            ComposeRustContent(host)
        }
        waitForIdle()
        val field = onNodeWithTag(CODE_EDITOR_FIELD_TAG, useUnmergedTree = true)
        field.requestFocus()
        field.performMouseInput { moveTo(Offset(12f, 6f)) }
        mainClock.advanceTimeBy(2_000)
        mainClock.advanceTimeByFrame()
        waitForIdle()
        field.performKeyInput { keyDown(Key.AltLeft) }
        mainClock.advanceTimeByFrame()
        waitForIdle()
        fun held() = connection.nodeEvents.filterIsInstance<HostEvent.CodeHovered>().map { it.phase to it.modifiers }
        val pressed = listOf(HoverPhase.Rest to 0, HoverPhase.Rest to 4)
        assertEquals(pressed, held(), "Alt went down")

        connection.scheduleFrame(listOf(Mutation.SetProp(EDITOR, PropertyKind.LineHeight, PropertyValue.Float(26f))))
        host.renderFrame(0L)
        mainClock.advanceTimeBy(2_000)
        waitForIdle()
        assertEquals(pressed, held(), "the layout changed and Alt did not")

        // The same event again on its own, as Compose sends it: the same place, no keys.
        field.performMouseInput { moveTo(Offset(12f, 6f)) }
        mainClock.advanceTimeBy(2_000)
        waitForIdle()
        assertEquals(pressed, held(), "an event at the same place let go of Alt")

        field.performKeyInput { keyUp(Key.AltLeft) }
        mainClock.advanceTimeByFrame()
        waitForIdle()
        assertEquals(pressed + (HoverPhase.Rest to 0), held(), "Alt was let go")
    }

    /**
     * A rest carries where the pointer is in the window in dp: the field's place in the
     * window plus the place inside it, over the density. A departure carries a place too.
     */
    @Test
    fun fr38_hover_carries_window_position() = runComposeUiTest {
        val connection = hoverEditor()
        setContent { ComposeRustContent(rememberComposeRustHost(connection)) }
        waitForIdle()
        val field = onNodeWithTag(CODE_EDITOR_FIELD_TAG, useUnmergedTree = true)
        val origin = field.fetchSemanticsNode().positionInWindow
        val inField = Offset(12f, 6f)
        field.performMouseInput { moveTo(inField) }
        mainClock.advanceTimeBy(2_000)
        mainClock.advanceTimeByFrame()
        waitForIdle()
        field.performMouseInput { exit() }
        mainClock.advanceTimeBy(100)
        mainClock.advanceTimeByFrame()
        waitForIdle()
        val hovers = connection.nodeEvents.filterIsInstance<HostEvent.CodeHovered>()
        assertEquals(listOf(HoverPhase.Rest, HoverPhase.Leave), hovers.map { it.phase })
        val rest = hovers[0]
        assertEquals((origin.x + inField.x) / density.density, rest.xDp, 0.01f)
        assertEquals((origin.y + inField.y) / density.density, rest.yDp, 0.01f)
        val leave = hovers[1]
        assertTrue(leave.xDp.isFinite() && leave.yDp.isFinite(), "a departure carries where the pointer went")
    }

    /**
     * An edit the Host asks for lands in the field and comes back as a change, and the Host
     * writing that change back as the editor's text resets nothing.
     */
    @Test
    fun fr38_a_host_edit_shows_and_the_written_back_text_resets_nothing() = runComposeUiTest {
        val connection = FakeHostConnection(
            editor(DesignSystem.Material3, "let  a = 1;\n", Mutation.EditCode(EDITOR, 5, 0, 0, 3, 0, 5, " ")),
        )
        lateinit var host: ComposeRustHost
        connection.respondWith { event ->
            if (event is HostEvent.CodeChanged) {
                HostResponse(listOf(Mutation.SetProp(EDITOR, PropertyKind.Text, PropertyValue.Text("let a = 1;\n"))))
            } else {
                HostResponse()
            }
        }
        setContent { host = rememberComposeRustHost(connection); ComposeRustContent(host) }
        waitForIdle()
        assertEquals(
            listOf(HostEvent.CodeChanged(EDITOR, ON_CHANGE, 1, 0, 3, 0, 5, " ")),
            connection.nodeEvents.filterIsInstance<HostEvent.CodeChanged>(),
        )
        val document = host.table.node(EDITOR)!!.code!!.document
        assertEquals("let a = 1;\n", document.text())
        assertEquals(1, document.version)
    }

    /**
     * A hundred thousand lines open, and the field holds only the lines around the screen,
     * which is what keeps typing and scrolling from paying for the whole file.
     */
    @Test
    fun fr38_a_hundred_thousand_lines_open_and_only_the_window_is_laid_out() = runComposeUiTest {
        val text = buildString { repeat(100_000) { append("let line_").append(it).append(" = ").append(it).append(";\n") } }
        val connection = FakeHostConnection(editor(DesignSystem.Material3, text))
        setContent {
            ComposeRustContent(rememberComposeRustHost(connection))
        }
        waitForIdle()
        val shown = onNodeWithTag(CODE_EDITOR_FIELD_TAG, useUnmergedTree = true)
            .fetchSemanticsNode()
            .config[SemanticsProperties.EditableText]
            .text
        assertTrue(shown.count { it == '\n' } < 2_000, "the field holds ${shown.count { it == '\n' }} lines")
        assertTrue(shown.startsWith("let line_0 = 0;"))
    }

    /** Criterion 8: the showcase carries an editor with all four decorations, and it decodes. */
    @Test
    fun fr38_the_design_showcase_has_an_editor_with_every_decoration() {
        val records = designShowcaseRecords(Theme(DesignSystem.Material3, DesignSystem.Material3, ColorScheme.Light, false))
        val editor = records.filterIsInstance<Mutation.Create>().single { it.widget == WidgetKind.CodeEditor }.nodeId
        val bytes = records.filterIsInstance<Mutation.SetProp>()
            .single { it.nodeId == editor && it.property == PropertyKind.Decorations }
            .value as PropertyValue.Bytes
        val errors = mutableListOf<String>()
        val kinds = CodeEditorRecords.decodeDecorations(bytes.value, errors::add).map { it.kind }.toSet()
        assertEquals(DecorationKind.entries.toSet(), kinds)
        assertEquals(emptyList<String>(), errors)
    }

    /** Criterion 12, from the field: focusing it sends one event, and the Host hears nothing else about it. */
    @Test
    fun fr38_the_field_reports_focus_to_the_host() = runComposeUiTest {
        val connection = FakeHostConnection(
            editor(
                DesignSystem.Material3,
                "abc",
                Mutation.SetProp(EDITOR, PropertyKind.OnEditorFocusChange, PropertyValue.Integer(ON_FOCUS)),
            ),
        )
        setContent { ComposeRustContent(rememberComposeRustHost(connection)) }
        val field = onNodeWithTag(CODE_EDITOR_FIELD_TAG, useUnmergedTree = true)
        field.requestFocus()
        waitForIdle()
        assertEquals(
            listOf(HostEvent.EditorFocusChanged(EDITOR, ON_FOCUS, true)),
            connection.nodeEvents.filterIsInstance<HostEvent.EditorFocusChanged>(),
        )
    }

    /** Criterion 9, from the field: a typed character is a change and then the caret's new place, at its version. */
    @Test
    fun fr38_typing_reports_the_change_and_then_the_selection() = runComposeUiTest {
        val connection = FakeHostConnection(
            editor(
                DesignSystem.Material3,
                "abc",
                Mutation.SetProp(EDITOR, PropertyKind.OnSelectionChange, PropertyValue.Integer(ON_SELECTION)),
            ),
        )
        setContent { ComposeRustContent(rememberComposeRustHost(connection)) }
        val field = onNodeWithTag(CODE_EDITOR_FIELD_TAG, useUnmergedTree = true)
        field.requestFocus()
        field.performTextInput("x")
        waitForIdle()
        assertEquals(
            listOf(
                HostEvent.CodeChanged(EDITOR, ON_CHANGE, 1, 0, 0, 0, 0, "x"),
                HostEvent.SelectionChanged(EDITOR, ON_SELECTION, 1, 0, 1, 0, 1),
            ),
            connection.nodeEvents.filter { it is HostEvent.CodeChanged || it is HostEvent.SelectionChanged },
        )
    }

    /** Criterion 10, drawn: a range the Host asks to see far down a long file is in the field after the scroll. */
    @Test
    fun fr38_reveal_range_scrolls_the_field_to_the_range() = runComposeUiTest {
        val text = buildString { repeat(100_000) { append("let line_").append(it).append(" = ").append(it).append(";\n") } }
        val connection = FakeHostConnection(
            editor(
                DesignSystem.Material3,
                text,
                Mutation.RevealRange(EDITOR, 0, 50_000, 0, 50_000, 3, RevealAlign.Top),
            ),
        )
        setContent { ComposeRustContent(rememberComposeRustHost(connection)) }
        waitForIdle()
        val shown = onNodeWithTag(CODE_EDITOR_FIELD_TAG, useUnmergedTree = true)
            .fetchSemanticsNode()
            .config[SemanticsProperties.EditableText]
            .text
        assertTrue(shown.contains("let line_50000 = 50000;"), "the field starts at ${shown.take(40)}")
        assertFalse(shown.startsWith("let line_0 = 0;"))
    }

    /** Criterion 16.5: a changed line is named in the editor's description, in words rather than colour. */
    @Test
    fun fr38_change_bar_adds_a_word_to_the_accessibility_description() = runComposeUiTest {
        hostPlatformOverride = HostPlatform.Windows
        val buffer = ByteBuffer.allocate(2 * 28).order(ByteOrder.LITTLE_ENDIAN)
        for ((line, color) in listOf(1 to 39, 3 to 41)) {
            buffer.putInt(0).putInt(line).putShort(2).putShort(color.toShort()).putLong(0L).putInt(0).putInt(0)
        }
        val connection = FakeHostConnection(
            editor(
                DesignSystem.Material3,
                "a\nb\nc\nd\n",
                Mutation.SetProp(EDITOR, PropertyKind.GutterDecorations, PropertyValue.Bytes(buffer.array())),
            ),
        )
        setContent { ComposeRustContent(rememberComposeRustHost(connection)) }
        waitForIdle()
        val described = onNodeWithTag(nodeTestTag(EDITOR), useUnmergedTree = true)
            .fetchSemanticsNode()
            .config[SemanticsProperties.StateDescription]
        assertTrue(described.contains("2") && described.contains("4"), described)
        assertTrue(described.contains("added") || described.contains("추가됨"), described)
        assertTrue(described.contains("modified") || described.contains("수정됨"), described)
    }
}
