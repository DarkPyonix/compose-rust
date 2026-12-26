package dev.darkpyonix.composerust.foundation

import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.NativeClipboard
import androidx.compose.ui.text.input.TextFieldValue
import dev.darkpyonix.composerust.protocol.HostEvent
import dev.darkpyonix.composerust.runtime.EventDispatcher
import dev.darkpyonix.composerust.ui.platform.ClipboardReadStatus
import dev.darkpyonix.composerust.ui.platform.readyClipEntry
import kotlin.coroutines.cancellation.CancellationException

/**
 * Asks a text field's `OnPaste` handler about a paste before the field inserts it.
 *
 * Compose's text field pastes the same way whatever asked it to: the shortcut, the context
 * menu, the text toolbar, an accessibility action, or any other key the platform maps to a
 * paste such as Shift Insert. Each of them reads the field's clipboard, the one
 * `LocalClipboard` gives it, and hands the field the value with the text put in place of
 * the selection. So this sits in those two places. [clipboard] wraps the clipboard the
 * field sees and notes that a read happened, and [allows] looks at the value that follows:
 * when it is the clipboard's text put in place of the selection, it is the paste, and the
 * Host is asked before the value is taken.
 *
 * The field also reads the clipboard to learn whether to offer Paste at all, and that read
 * is followed by no paste. What keeps such a read from turning the next typed letter into
 * a paste is that the mark it leaves is cleared by every key, by every change of value,
 * and by any value whose new text is not the clipboard's.
 *
 * So the mark is made only once the text is in hand, and the field is given that text ready
 * to use. Text can take a while to come: another application hands it over, or a browser
 * asks the user first. A mark made before it came was cleared by the paste shortcut's own
 * keys going up, and the text then went in without the Host being asked.
 *
 * A browser's own paste reads no clipboard: the page's event carries the text, and the field
 * takes it from there. There the platform says what is coming through [ArrivingPaste].
 *
 * Nothing is read or sent for a field without the handler: the field is given its own
 * clipboard unwrapped. A composition from an input method never comes through here, because
 * a composing value is never taken for a paste.
 */
internal class PasteGuard {
    private var armed = false

    /** The clipboard's plain text as it was read, or null where only the entry holds it. */
    private var armedText: String? = null

    /**
     * [delegate], with each read noted. [readText] gives the clipboard's plain text, and
     * takes as long as the platform does. Where it gives none, the field is handed the
     * clipboard's own entry, and a paste of that is recognised by its shape alone.
     */
    fun clipboard(delegate: Clipboard, readText: suspend () -> String?): Clipboard = object : Clipboard {
        override suspend fun getClipEntry(): ClipEntry? {
            val text = try {
                readText()?.takeIf { it.isNotEmpty() }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
            val entry = if (text != null) readyClipEntry(text) else delegate.getClipEntry()
            // Nothing below waits, and the field takes a ready entry's text without waiting,
            // so the value that follows this is the paste.
            armed = entry != null
            armedText = text
            return entry
        }

        override suspend fun setClipEntry(clipEntry: ClipEntry?) = delegate.setClipEntry(clipEntry)

        // Handed through untouched. On the web the type behind it is one Compose still marks
        // experimental, and a Clipboard has to offer it.
        @OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
        override val nativeClipboard: NativeClipboard get() = delegate.nativeClipboard
    }

    /** Notes that the platform is about to paste [text] into the field, with no read before it. */
    fun arriving(text: String) {
        armed = text.isNotEmpty()
        armedText = text.takeIf { armed }
    }

    /** Forgets a read that no paste followed. Called for every key the field hears. */
    fun disarm() {
        armed = false
        armedText = null
    }

    /**
     * Whether the field takes [next] in place of [current]. A value that is not a paste is
     * always taken. A paste is put to [handler] first, and is taken unless the handler
     * consumed it.
     */
    fun allows(
        current: TextFieldValue,
        next: TextFieldValue,
        nodeId: Int,
        handler: Long,
        dispatcher: EventDispatcher,
    ): Boolean {
        if (!armed) return true
        val expected = armedText
        disarm()
        val pasted = pastedText(current, next) ?: return true
        if (expected != null && normalized(expected) != normalized(pasted)) return true
        val bytes = pasted.encodeToByteArray().size
        // Over the limit nothing of it is carried, as for a clipboard read: the handler
        // learns how long it was and can refuse it without seeing part of it.
        val event = if (bytes > ClipboardReadStatus.MAX_TEXT_BYTES) {
            HostEvent.PasteRequested(nodeId, handler, ClipboardReadStatus.TOO_LONG, bytes, "")
        } else {
            HostEvent.PasteRequested(nodeId, handler, ClipboardReadStatus.TEXT, bytes, pasted)
        }
        return !dispatcher.dispatch(event)
    }
}

/**
 * Where a platform that pastes text without the field reading a clipboard says so, before the
 * field has the text. It goes to the focused field that has a paste handler, and to nobody
 * when there is none.
 */
internal object ArrivingPaste {
    private var focused: PasteGuard? = null

    fun focus(guard: PasteGuard) {
        focused = guard
    }

    /** [guard]'s field is no longer the focused one. Another that has taken its place stays. */
    fun leave(guard: PasteGuard) {
        if (focused === guard) focused = null
    }

    fun announce(text: String) {
        focused?.arriving(text)
    }
}

/**
 * The text [next] puts in place of [current]'s selection, with the caret after it, or null
 * when [next] is not that shape: the shape Compose's paste gives, and the one test the
 * value has to pass before it is taken for one.
 */
internal fun pastedText(current: TextFieldValue, next: TextFieldValue): String? {
    if (next.composition != null || !next.selection.collapsed) return null
    val text = current.text
    val start = current.selection.min.coerceIn(0, text.length)
    val end = current.selection.max.coerceIn(start, text.length)
    val before = text.substring(0, start)
    val after = text.substring(end)
    val result = next.text
    if (result.length <= before.length + after.length) return null
    if (!result.startsWith(before) || !result.endsWith(after)) return null
    val inserted = result.substring(before.length, result.length - after.length)
    if (next.selection.start != start + inserted.length) return null
    return inserted
}

/** Line ends as a field holds them, so a clipboard that keeps CR LF still matches. */
private fun normalized(text: String): String = text.replace("\r\n", "\n")
