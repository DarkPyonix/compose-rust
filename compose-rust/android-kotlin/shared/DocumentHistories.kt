package dev.darkpyonix.composerust.foundation.code

/** A document's text with its undo and redo steps and its selection, while no editor shows it. */
class DocumentHistory internal constructor(
    val text: String,
    internal val undo: List<UndoEntry>,
    internal val redo: List<UndoEntry>,
    internal val selection: CodeSelection,
    internal val secondary: List<CodeSelection>,
) {
    /** The text it holds in bytes, at two for each UTF-16 unit, with what its steps put in and took out. */
    internal val bytes: Long = 2L * (text.length + undo.sumOf { it.units } + redo.sumOf { it.units })
}

/**
 * The undo histories of the documents the application named, so that a history belongs to its
 * document and not to the editor that happened to show it.
 *
 * A name has at most one holder, the last editor given it. When the holder is given another name,
 * is removed, or loses the name to another editor, what it had is kept here. An editor given that
 * name takes it back if its text is the kept text to the character. Otherwise the steps would name
 * places in a text that is gone, so they are dropped.
 *
 * A batch says an editor's name and its text in either order, and may make the new editor before
 * or after it removes the old one. So a history whose text has not come yet waits for the end of
 * the batch ([afterBatch]) before it is dropped.
 */
class DocumentHistories(
    private val maxDocuments: Int = MAX_DOCUMENTS,
    private val maxBytes: Long = MAX_BYTES,
) {
    private val holders = HashMap<String, CodeEditorModel>()

    /** The documents no editor shows, the one hidden longest ago first. */
    private val hidden = LinkedHashMap<String, DocumentHistory>()

    // The rest is about the batch being applied and is empty between batches.

    /** Names given in this batch whose kept text has not been matched yet. */
    private val opening = HashSet<String>()

    /** What an editor showed before this batch gave it other text. */
    private val replaced = HashMap<CodeEditorModel, DocumentHistory>()

    /** The editors this batch gave other text, which are at the start of a document already. */
    private val given = HashSet<CodeEditorModel>()

    private var pending = false

    /** The names whose history is kept with no editor showing the document, longest hidden first. */
    val hiddenDocuments: List<String> get() = hidden.keys.toList()

    /** The Host set [editor]'s text. */
    fun setText(editor: CodeEditorModel, text: String) {
        val name = editor.documentKey
        // The name may still change later in this batch, and then what the editor had is the old
        // document's. Kept once: a second text in one batch replaces one nobody has seen. A name
        // still waiting for its text has none of its own yet: what the editor shows is from before
        // it was given the name.
        val before = if (
            holds(editor) && name !in opening && editor !in replaced && !editor.document.contentEquals(text)
        ) {
            editor.history()
        } else {
            null
        }
        if (editor.setHostText(text)) {
            pending = true
            given += editor
            if (before != null) replaced[editor] = before
        }
        if (name != null && name in opening) takeBack(name, editor)
    }

    /** The Host named the document [editor] shows, or took the name away with null. */
    fun setKey(editor: CodeEditorModel, key: String?) {
        if (editor.documentKey == key) return
        pending = true
        release(editor)
        // Another name is another document, also where the two read the same, as two empty files.
        if (editor !in given) editor.startOver()
        editor.documentKey = key
        if (key == null) return
        holders[key]?.let { other ->
            hide(key, other)
            other.forgetHistory()
        }
        holders[key] = editor
        opening += key
        takeBack(key, editor)
    }

    /** [editor] is going away. */
    fun remove(editor: CodeEditorModel) {
        release(editor)
        replaced.remove(editor)
        given.remove(editor)
    }

    /** The whole batch is in: a history that found no text to belong to is dropped. */
    fun afterBatch() {
        if (!pending) return
        pending = false
        for (name in opening) hidden.remove(name)
        opening.clear()
        replaced.clear()
        given.clear()
        var total = hidden.values.sumOf { it.bytes }
        val oldest = hidden.entries.iterator()
        while (oldest.hasNext() && (hidden.size > maxDocuments || total > maxBytes)) {
            total -= oldest.next().value.bytes
            oldest.remove()
        }
    }

    private fun holds(editor: CodeEditorModel): Boolean =
        editor.documentKey?.let { holders[it] === editor } ?: false

    /** Keeps what [editor] had, if it is the one that has its document's history. */
    private fun release(editor: CodeEditorModel) {
        if (!holds(editor)) return
        val name = editor.documentKey ?: return
        hide(name, editor)
        holders.remove(name)
        // What is kept now is this editor's own, not an older one still waiting for its text.
        opening.remove(name)
    }

    private fun hide(name: String, editor: CodeEditorModel) {
        pending = true
        // Taken out first, so the name goes to the end as the one hidden last.
        hidden.remove(name)
        hidden[name] = replaced.remove(editor) ?: editor.history()
    }

    private fun takeBack(name: String, editor: CodeEditorModel) {
        val kept = hidden[name] ?: return
        if (!editor.document.contentEquals(kept.text)) return
        hidden.remove(name)
        opening.remove(name)
        editor.takeHistory(kept)
    }

    companion object {
        const val MAX_DOCUMENTS = 64
        const val MAX_BYTES = 16L * 1024 * 1024
    }
}
