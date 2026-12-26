package dev.darkpyonix.composerust.test

import dev.darkpyonix.composerust.foundation.code.CodeEditorModel
import dev.darkpyonix.composerust.foundation.code.CodePosition
import dev.darkpyonix.composerust.foundation.code.CodeSelection
import dev.darkpyonix.composerust.foundation.code.DocumentHistories
import dev.darkpyonix.composerust.foundation.code.EditOrigin
import dev.darkpyonix.composerust.protocol.HostEvent
import dev.darkpyonix.composerust.protocol.Mutation
import dev.darkpyonix.composerust.protocol.PropertyKind
import dev.darkpyonix.composerust.protocol.PropertyValue
import dev.darkpyonix.composerust.protocol.WidgetKind
import dev.darkpyonix.composerust.ui.node.NodeTable
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** An undo history that belongs to the document the application named, not to the editor. */
class CodeEditorDocumentKeyTest {

    /** Applies [mutations] as one batch and returns the events it caused, with no errors allowed. */
    private fun NodeTable.batch(vararg mutations: Mutation): List<HostEvent> {
        for (mutation in mutations) apply(mutation)
        val events = drainEvents()
        assertEquals(emptyList(), drainErrors())
        return events
    }

    private fun create(id: Int) = Mutation.Create(id, WidgetKind.CodeEditor)
    private fun text(id: Int, value: String) = Mutation.SetProp(id, PropertyKind.Text, PropertyValue.Text(value))
    private fun key(id: Int, value: String) = Mutation.SetProp(id, PropertyKind.DocumentKey, PropertyValue.Text(value))

    private fun NodeTable.editor(id: Int): CodeEditorModel = checkNotNull(node(id)?.code)

    /** Types [text] at the end of the document. */
    private fun CodeEditorModel.type(text: String) {
        val end = document.end
        edit(end, end, text, EditOrigin.Typing)
    }

    private fun CodeEditorModel.text() = document.text()

    @Test
    fun fr38_a_documents_history_follows_it_to_another_editor() {
        val table = NodeTable()
        table.batch(create(1), key(1, "a"), text(1, "one"))
        table.editor(1).type("!")
        table.editor(1).selection = CodeSelection.at(CodePosition(0, 2))
        // The Host shows it in another window with the text it was told, then takes the first away.
        table.batch(create(2), key(2, "a"), text(2, "one!"), Mutation.Remove(1))
        val moved = table.editor(2)
        assertEquals(CodeSelection.at(CodePosition(0, 2)), moved.selection)
        assertEquals(0, moved.document.version, "taking a history back changes no text")
        assertTrue(moved.undo())
        assertEquals("one", moved.text())
        assertTrue(moved.redo())
        assertEquals("one!", moved.text())
        assertEquals(2, moved.document.version)

        // What is typed after the move is a step of its own, however soon it comes.
        moved.type("?")
        assertTrue(moved.undo())
        assertEquals("one!", moved.text())
    }

    @Test
    fun fr38_taking_a_history_back_reports_no_change() {
        val table = NodeTable()
        val onChange = PropertyValue.Integer(11L)
        table.batch(create(1), key(1, "a"), text(1, "one"))
        table.editor(1).type("!")
        val events = table.batch(
            Mutation.Remove(1),
            create(2),
            Mutation.SetProp(2, PropertyKind.OnValueChange, onChange),
            key(2, "a"),
            text(2, "one!"),
        )
        assertEquals(emptyList(), events.filterIsInstance<HostEvent.CodeChanged>())
        assertTrue(table.editor(2).canUndo)
    }

    @Test
    fun fr38_a_document_shown_again_keeps_its_own_history() {
        val table = NodeTable()
        table.batch(create(1), key(1, "a"), text(1, "aaa"))
        val editor = table.editor(1)
        editor.type("1")
        table.batch(key(1, "b"), text(1, "bbb"))
        assertFalse(editor.undo(), "b has no edits, and a's are not b's")
        assertEquals("bbb", editor.text())
        editor.type("2")
        table.batch(key(1, "a"), text(1, "aaa1"))
        assertTrue(editor.undo())
        assertEquals("aaa", editor.text())
        assertFalse(editor.undo())
        table.batch(key(1, "b"), text(1, "bbb2"))
        assertTrue(editor.undo())
        assertEquals("bbb", editor.text())
    }

    /** Two files that read the same are two documents: the Host sends no text when it does not change. */
    @Test
    fun fr38_another_name_is_another_document_with_the_same_text() {
        val table = NodeTable()
        table.batch(create(1), key(1, "a"), text(1, ""))
        val editor = table.editor(1)
        editor.type("x")
        editor.undo()
        table.batch(key(1, "b"))
        assertFalse(editor.canUndo || editor.canRedo, "b shows a's text and has none of its steps")
        assertEquals(0, editor.document.version)
        table.batch(key(1, "a"))
        assertTrue(editor.redo())
        assertEquals("x", editor.text())
    }

    @Test
    fun fr38_a_text_changed_in_between_drops_the_history() {
        val table = NodeTable()
        table.batch(create(1), key(1, "a"), text(1, "one"))
        table.editor(1).type("!")
        table.batch(Mutation.Remove(1))
        table.batch(create(2), key(2, "a"), text(2, "other"))
        assertFalse(table.editor(2).undo())
        assertEquals("other", table.editor(2).text())
        // It is gone, not waiting for the old text to come back.
        table.batch(text(2, "one!"))
        assertFalse(table.editor(2).canUndo)
        assertEquals(emptyList(), table.documentHistories.hiddenDocuments)
    }

    @Test
    fun fr38_the_order_of_key_and_text_does_not_matter() {
        val moves: List<List<Mutation>> = listOf(
            listOf(create(2), key(2, "a"), text(2, "one!"), Mutation.Remove(1)),
            listOf(create(2), text(2, "one!"), key(2, "a"), Mutation.Remove(1)),
            listOf(Mutation.Remove(1), create(2), key(2, "a"), text(2, "one!")),
            listOf(Mutation.Remove(1), create(2), text(2, "one!"), key(2, "a")),
        )
        for (move in moves) {
            val table = NodeTable()
            table.batch(create(1), key(1, "a"), text(1, "one"))
            table.editor(1).type("!")
            table.batch(*move.toTypedArray())
            assertTrue(table.editor(2).undo(), "$move")
            assertEquals("one", table.editor(2).text())
        }
        // The same for one editor that goes from one document to another and back.
        for (textFirst in listOf(false, true)) {
            val table = NodeTable()
            fun show(name: String, value: String) =
                if (textFirst) table.batch(text(1, value), key(1, name)) else table.batch(key(1, name), text(1, value))
            table.batch(create(1))
            show("a", "aaa")
            table.editor(1).type("1")
            show("b", "bbb")
            assertFalse(table.editor(1).canUndo, "textFirst=$textFirst")
            show("a", "aaa1")
            assertTrue(table.editor(1).undo(), "textFirst=$textFirst")
            assertEquals("aaa", table.editor(1).text())
        }
    }

    @Test
    fun fr38_two_editors_can_swap_their_documents_in_one_batch() {
        for (textFirst in listOf(false, true)) {
            val table = NodeTable()
            table.batch(create(1), key(1, "a"), text(1, "aaa"), create(2), key(2, "b"), text(2, "bbb"))
            table.editor(1).type("1")
            table.editor(2).type("2")
            if (textFirst) {
                table.batch(text(1, "bbb2"), text(2, "aaa1"), key(1, "b"), key(2, "a"))
            } else {
                table.batch(key(1, "b"), key(2, "a"), text(1, "bbb2"), text(2, "aaa1"))
            }
            assertTrue(table.editor(1).undo(), "textFirst=$textFirst")
            assertEquals("bbb", table.editor(1).text())
            assertTrue(table.editor(2).undo(), "textFirst=$textFirst")
            assertEquals("aaa", table.editor(2).text())
        }
    }

    @Test
    fun fr38_the_last_editor_to_name_a_document_has_its_history() {
        val table = NodeTable()
        table.batch(create(1), key(1, "a"), text(1, "one"))
        table.editor(1).type("!")
        table.batch(create(2), key(2, "a"), text(2, "one!"))
        assertFalse(table.editor(1).undo())
        assertEquals("one!", table.editor(1).text(), "the first keeps its text")
        assertTrue(table.editor(2).canUndo)
        // The first going away takes nothing with it and puts nothing in the second's place.
        table.batch(Mutation.Remove(1))
        assertEquals(emptyList(), table.documentHistories.hiddenDocuments)
        assertTrue(table.editor(2).undo())
        assertEquals("one", table.editor(2).text())
    }

    @Test
    fun fr38_the_oldest_hidden_history_goes_first() {
        fun hide(histories: DocumentHistories, name: String, value: String) {
            val editor = CodeEditorModel()
            histories.setKey(editor, name)
            histories.setText(editor, value)
            histories.remove(editor)
            histories.afterBatch()
        }
        val byCount = DocumentHistories(maxDocuments = 2)
        for (name in listOf("a", "b")) hide(byCount, name, name)
        hide(byCount, "a", "a")
        hide(byCount, "c", "c")
        assertEquals(listOf("a", "c"), byCount.hiddenDocuments, "b was hidden longest")

        val bySize = DocumentHistories(maxBytes = 10)
        hide(bySize, "a", "12")
        hide(bySize, "b", "123")
        assertEquals(listOf("a", "b"), bySize.hiddenDocuments, "ten bytes are not more than ten")
        hide(bySize, "c", "1")
        assertEquals(listOf("b", "c"), bySize.hiddenDocuments)
        hide(bySize, "d", "123456")
        assertEquals(emptyList(), bySize.hiddenDocuments, "a document larger than the whole limit is not kept")
    }

    @Test
    fun fr38_an_editor_without_a_document_key_keeps_todays_behaviour() {
        val table = NodeTable()
        table.batch(create(1), text(1, "one"))
        val editor = table.editor(1)
        editor.type("!")
        table.batch(text(1, "one!"))
        assertTrue(editor.canUndo, "the text it already has changes nothing")
        table.batch(text(1, "two"))
        assertFalse(editor.canUndo)
        table.batch(text(1, "one!"))
        assertFalse(editor.canUndo)
        // An empty name is no name.
        table.batch(key(1, ""))
        editor.type("?")
        table.batch(Mutation.Remove(1))
        assertEquals(emptyList(), table.documentHistories.hiddenDocuments)
    }

    /** The Host builds the application again from nothing and shows the same documents. */
    @Test
    fun fr38_a_history_outlives_the_tree() {
        val table = NodeTable()
        table.batch(create(1), key(1, "a"), text(1, "one"))
        table.editor(1).type("!")
        table.clear()
        table.batch(create(1), key(1, "a"), text(1, "one!"))
        assertTrue(table.editor(1).undo())
        assertEquals("one", table.editor(1).text())
    }

    @Test
    fun fr38_only_a_code_editor_takes_a_document_key() {
        assertTrue(NodeTable.supportsProperty(WidgetKind.CodeEditor, PropertyKind.DocumentKey))
        assertFalse(NodeTable.supportsProperty(WidgetKind.TextField, PropertyKind.DocumentKey))
    }
}
