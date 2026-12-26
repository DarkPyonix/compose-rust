package dev.darkpyonix.composerust.test

import dev.darkpyonix.composerust.foundation.code.CodeEditorModel
import dev.darkpyonix.composerust.protocol.Mutation
import dev.darkpyonix.composerust.protocol.PropertyKind
import dev.darkpyonix.composerust.protocol.PropertyValue
import dev.darkpyonix.composerust.protocol.WidgetKind
import dev.darkpyonix.composerust.ui.node.NodeTable
import dev.darkpyonix.composerust.ui.node.TableError
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.test.Test
import kotlin.test.assertEquals

private const val EDITOR = 2

/** The colour role Primary as a paint: its kind in the high half, its tag in the low one. */
private const val PAINT = (1L shl 32) or 1L

private fun records(size: Int, fill: ByteBuffer.() -> Unit): ByteArray =
    ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN).apply(fill).array()

/**
 * A batch may set an editor's text, its document's name and the lists that name the
 * document's lines in any order, and the editor ends up the same.
 */
class CodeEditorListOrderTest {
    private val document = (0 until 12).joinToString("\n") { "l$it" }

    private fun set(kind: PropertyKind, value: PropertyValue) = Mutation.SetProp(EDITOR, kind, value)

    private val text = set(PropertyKind.Text, PropertyValue.Text(document))
    private val key = set(PropertyKind.DocumentKey, PropertyValue.Text("a"))

    /** Each list names line 8, which an editor with no text yet does not have. */
    private val lists = listOf(
        set(PropertyKind.ViewZones, PropertyValue.Bytes(viewZones(-1 to 1f, 8 to 2f))),
        // An underline: version, kind, severity, colour, reserved, the range, the id, no text.
        set(
            PropertyKind.Decorations,
            PropertyValue.Bytes(
                records(44) {
                    putInt(0).putShort(1).putShort(1).putShort(0).putShort(0)
                    putInt(8).putInt(0).putInt(8).putInt(2)
                    putLong(0L).putInt(44).putInt(0)
                },
            ),
        ),
        // Version, line, a dot, its colour, id, glyph, reserved.
        set(
            PropertyKind.GutterDecorations,
            PropertyValue.Bytes(
                records(28) { putInt(0).putInt(8).putShort(1).putShort(0).putLong(0L).putInt(0).putInt(0) },
            ),
        ),
        // Version, first line, last line, collapsed.
        set(PropertyKind.Folds, PropertyValue.Bytes(records(16) { putInt(0).putInt(8).putInt(10).putInt(1) })),
        // Version, the range, a colour role as the paint, the style.
        set(
            PropertyKind.SyntaxSpans,
            PropertyValue.Bytes(
                records(32) { putInt(0).putInt(8).putInt(0).putInt(8).putInt(2).putLong(PAINT).putInt(0) },
            ),
        ),
    )

    private fun NodeTable.model(): CodeEditorModel = node(EDITOR)!!.code!!

    private fun assertLists(model: CodeEditorModel, order: String) {
        assertEquals(listOf(-1, 8), model.viewZones.map { it.afterLine }, "$order: view zones")
        assertEquals(listOf(8), model.decorations.map { it.start.line }, "$order: decorations")
        assertEquals(listOf(8), model.gutterMarks.map { it.line }, "$order: gutter marks")
        assertEquals(listOf(8), model.folds.map { it.startLine }, "$order: folds")
        assertEquals(listOf(8), model.spans.map { it.start.line }, "$order: syntax spans")
    }

    @Test
    fun fr38_lists_are_kept_whichever_of_text_and_lists_comes_first() {
        val orders = mapOf(
            "text first" to listOf(text) + lists,
            "lists first" to lists + text,
            "text, lists, name" to listOf(text) + lists + key,
            "lists, name, text" to lists + key + text,
            "name, lists, text" to listOf(key) + lists + text,
        )
        for ((order, mutations) in orders) {
            val table = NodeTable()
            table.apply(Mutation.Create(EDITOR, WidgetKind.CodeEditor))
            mutations.forEach(table::apply)
            assertEquals(emptyList(), table.drainErrors(), order)
            assertLists(table.model(), order)

            // Another document in the same editor, with the lists said again before its text.
            lists.forEach(table::apply)
            table.apply(set(PropertyKind.Text, PropertyValue.Text("$document\nmore")))
            assertEquals(emptyList(), table.drainErrors(), "$order, another document")
            assertLists(table.model(), "$order, another document")
        }
    }

    /** A command acts on what the batch set before it, and a list is reported on once. */
    @Test
    fun fr38_a_command_finds_the_lists_set_before_it() {
        val table = NodeTable()
        table.apply(Mutation.Create(EDITOR, WidgetKind.CodeEditor))
        table.apply(text)
        lists.forEach(table::apply)
        table.apply(Mutation.EditCode(EDITOR, 1, 0, 0, 0, 0, 0, "new\n"))
        assertEquals(emptyList(), table.drainErrors())
        assertEquals(listOf(-1, 9), table.model().viewZones.map { it.afterLine })
        assertEquals(listOf(9), table.model().folds.map { it.startLine })

        table.apply(set(PropertyKind.ViewZones, PropertyValue.Bytes(viewZones(99 to 1f))))
        assertEquals(listOf(TableError.INVALID_CODE_EDIT), table.drainErrors().map { it.code })
        assertEquals(emptyList(), table.drainErrors())

        // An editor that goes in the same batch takes its lists with it.
        lists.forEach(table::apply)
        table.apply(Mutation.Remove(EDITOR))
        assertEquals(emptyList(), table.drainErrors())
    }
}
