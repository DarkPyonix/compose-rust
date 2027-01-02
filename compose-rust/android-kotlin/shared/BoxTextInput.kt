package dev.darkpyonix.composerust.foundation

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.key.utf16CodePoint
import dev.darkpyonix.composerust.protocol.HostEvent
import dev.darkpyonix.composerust.protocol.PointerKind
import dev.darkpyonix.composerust.runtime.EventDispatcher
import androidx.compose.ui.input.key.KeyEvent as ComposeKeyEvent

/** A composition started. Its text is empty: the update that follows carries the first letters. */
internal const val TEXT_INPUT_COMPOSITION_START = 0

/** The composition changed; the text is all of it as it stands now. */
internal const val TEXT_INPUT_COMPOSITION_UPDATE = 1

/** The composition ended; the text is what was committed, empty when it was cancelled. */
internal const val TEXT_INPUT_COMPOSITION_END = 2

/** Text committed without a composition: a typed character, or text put in directly. */
internal const val TEXT_INPUT_COMMIT = 3

/**
 * What an input method gives a focused `Box`, `Column` or `Row` that draws its own text,
 * reported to the node's `OnTextInput` handler.
 *
 * The composition is kept here and only reported: the Host hears it start, change and end,
 * and nothing it does sends text back. This half knows no platform. What opens the input
 * session and hands its edits over is [platformBoxTextInput], which the platforms that
 * have one install.
 *
 * A key the node's `OnKeyDown` handler consumed is not text: what the platform still
 * delivers for that key (its character, or a composition the input method starts from it)
 * is dropped, once. Only a key that carries text is held this way, and only until the next
 * input method call, the key's release, or another key the handler left alone, so a
 * consumed arrow or shortcut never swallows text that arrives while it is held down.
 */
internal class BoxTextInput(
    val nodeId: Int,
    private val handlerId: () -> Long?,
    private val dispatcher: EventDispatcher,
    /** Where the node draws its caret, `x, y, width, height` in dp, or null where unsaid. */
    private val caretDp: () -> FloatArray? = { null },
    /** The node's `OnKeyDown` and `OnKeyUp` handlers, where a deletion goes as keys. */
    private val keyDownHandler: () -> Long? = { null },
    private val keyUpHandler: () -> Long? = { null },
    /**
     * Whether an input method here may compose by putting letters in and replacing them, as the
     * Korean one on macOS does in an application it does not know yet.
     */
    private val lettersReplaced: Boolean = boxLettersReplaced,
    /** Told of this input while it is [holding] a letter, and of null once it is not. */
    private val onHolding: (BoxTextInput?) -> Unit = {},
) {
    /**
     * The handler the last report went to. A composition that is still open when the
     * handler is taken away ends there, since there is no other handler to tell.
     */
    private var lastHandler: Long? = null

    /** What is being composed, empty when nothing is. */
    var composing: String = ""
        private set

    /** Whether the Host has a composition open on this node: text an input method marked, or [holding]. */
    var isComposing: Boolean = false
        private set

    /**
     * Whether what is being composed is a letter the input method put in as finished text. It
     * may still replace it with the longer syllable, and the text is the application's by then,
     * which cannot take it back. So the Host hears it as a composition until something else
     * comes, and the input method is told it stands there finished.
     */
    var holding: Boolean = false
        private set

    /**
     * The end of what was typed here since the last key that was not text. An input method that
     * replaces letters asks where the caret went and what is before it, and types every letter
     * apart where nothing it put in is there. Empty where input methods only mark text.
     */
    var typedBefore: String = ""
        private set

    /** The input method marks what it composes here, so a letter it puts in is a finished one. */
    private var marksText = false

    /** A consumed key that carries text was pressed, and nothing has come from it yet. */
    private var keyTaken = false

    /** The caret last seen, to tell when it moved. */
    private var lastCaret: FloatArray? = null

    /** Told when the Host's caret changes, so a platform that reports it can say so again. */
    var onCaretChanged: (() -> Unit)? = null

    /**
     * Takes what is left of a consumed key: true when [keyTaken] was set, which drops the
     * input method call that asked. Cleared either way, since only one call comes from a key.
     */
    private fun takeConsumedKey(): Boolean {
        val taken = keyTaken
        keyTaken = false
        return taken
    }

    /** Text the reader is still composing. Empty ends the composition with nothing. */
    fun compose(text: String) {
        if (text.isNotEmpty()) marksText = true
        if (holding) {
            if (text.isEmpty()) return
            end(composing)
        }
        when {
            !isComposing && text.isEmpty() -> Unit
            // A composition the input method starts from a key the Host consumed.
            !isComposing && takeConsumedKey() -> Unit
            !isComposing -> {
                isComposing = true
                composing = text
                send(TEXT_INPUT_COMPOSITION_START, "")
                send(TEXT_INPUT_COMPOSITION_UPDATE, text)
            }
            text.isEmpty() -> end("")
            text != composing -> {
                composing = text
                send(TEXT_INPUT_COMPOSITION_UPDATE, text)
            }
        }
    }

    /** Text the reader has finished choosing, which ends a composition that is open. */
    fun commit(text: String) {
        if (holding) {
            if (text.isEmpty()) return
            end(composing)
        }
        when {
            isComposing -> end(text)
            text.isEmpty() -> Unit
            takeConsumedKey() -> Unit
            lettersReplaced && !marksText && text.length == 1 && isHangul(text[0]) -> hold(text)
            else -> {
                send(TEXT_INPUT_COMMIT, text)
                noteTyped(text)
            }
        }
    }

    /**
     * Finished text in place of the [before] units in front of the caret, which is how an input
     * method that marks nothing makes a letter into a syllable. In place of a letter that is
     * held this is the next step of its composition; the text before it is the application's,
     * and goes as a deletion does.
     */
    fun replace(before: Int, text: String) {
        if (!holding || before != composing.length) {
            // What was typed before something else happened is no longer there to be replaced.
            deleteSurrounding(if (lettersReplaced) minOf(before, typedBefore.length) else before, 0)
            commit(text)
            return
        }
        if (text.isEmpty() || !isHangul(text.last())) {
            end(text)
            return
        }
        // The last consonant of a syllable goes over to the next one: two syllables for one.
        if (text.length > 1) {
            end(text.dropLast(1))
            hold(text.takeLast(1))
        } else if (text != composing) {
            composing = text
            send(TEXT_INPUT_COMPOSITION_UPDATE, text)
        }
    }

    private fun hold(letter: String) {
        isComposing = true
        holding = true
        composing = letter
        onHolding(this)
        send(TEXT_INPUT_COMPOSITION_START, "")
        send(TEXT_INPUT_COMPOSITION_UPDATE, letter)
    }

    private fun noteTyped(text: String) {
        if (lettersReplaced) typedBefore = (typedBefore + text).takeLast(TYPED_BEFORE)
    }

    /**
     * A key on its way to the node's handlers. One that is no text (Enter, an arrow, Backspace
     * the input method left alone, a shortcut) ends a letter that is held, so the Host has the
     * letter before the key. A letter key does not: what it makes of the held one comes next.
     */
    fun keyComing(event: ComposeKeyEvent) {
        if (event.type != KeyEventType.KeyDown || carriesText(event) || event.key in MODIFIER_KEYS) return
        settle()
    }

    /** Finishes a letter that is held, before something that may use the text. */
    fun settle() {
        if (holding) end(composing)
        typedBefore = ""
    }

    /** Keeps what is being composed as it is, which ends the composition with it. */
    fun finishComposing() {
        if (isComposing) end(composing)
    }

    /** The node lost focus: a composition still open ends with what it had. */
    fun focusLost() {
        finishComposing()
        keyTaken = false
        typedBefore = ""
        marksText = false
    }

    /**
     * The node stopped taking text input, because `OnTextInput` was removed or the node
     * was: a composition still open ends with what it had, to the handler that heard it
     * start.
     */
    fun removed() {
        finishComposing()
        keyTaken = false
    }

    /**
     * Where the caret is in the root, in pixels, given the node's [bounds] in the root and
     * the [density]: the Host's caret where it said where, and otherwise the node's own
     * rectangle, so the candidate window opens beside the node.
     */
    fun caretRectInRoot(bounds: Rect, density: Float): Rect {
        val caret = caretDp() ?: return bounds
        val left = bounds.left + caret[0] * density
        val top = bounds.top + caret[1] * density
        return Rect(left, top, left + caret[2] * density, top + caret[3] * density)
    }

    /**
     * Notes a key press or release that passed the node's key handlers, and whether the
     * Host consumed the press. Only a consumed press that carries text holds back what the
     * input method makes of it; an arrow or a shortcut holds back nothing.
     */
    fun key(event: ComposeKeyEvent, consumedByHost: Boolean) {
        when (event.type) {
            KeyEventType.KeyDown -> keyTaken = consumedByHost && carriesText(event)
            KeyEventType.KeyUp -> keyTaken = false
            else -> Unit
        }
    }

    /**
     * Notes the Host's caret as the node is composed. When it differs from the last one,
     * [onCaretChanged] is told.
     */
    fun caretSeen(caret: FloatArray?) {
        val previous = lastCaret
        val same = if (previous == null || caret == null) previous == caret else previous.contentEquals(caret)
        if (same) return
        lastCaret = caret
        onCaretChanged?.invoke()
    }

    /**
     * A character a key typed, which some platforms deliver as a key event of its own
     * rather than through the input session. Returns whether it was taken.
     */
    fun typed(event: ComposeKeyEvent): Boolean {
        if (event.type != KeyEventType.Unknown) return false
        if (holding && typedText(event.utf16CodePoint) != null) end(composing)
        // The input method is composing: the key is its own.
        if (isComposing) return false
        if (takeConsumedKey()) return true
        // A shortcut is not text. AltGr reaches some platforms as Ctrl and Alt together,
        // and what it types is.
        if (event.isMetaPressed || (event.isCtrlPressed && !event.isAltPressed)) return false
        val text = typedText(event.utf16CodePoint) ?: return false
        send(TEXT_INPUT_COMMIT, text)
        noteTyped(text)
        return true
    }

    /**
     * An input method's deletion around the caret. Inside a composition it is the input
     * method's own and goes nowhere. Outside one the text around the caret is the
     * application's, so each code point goes to the node's key handlers as a Backspace
     * (before the caret) or a Delete (after it), pressed and released, as a hardware key
     * would.
     */
    fun deleteSurrounding(before: Int, after: Int) {
        if (before <= 0 && after <= 0) return
        if (holding) {
            // The held letter is not the application's yet: taking it out ends its composition.
            if (before > 0) end("") else end(composing)
            if (before > 1 || after > 0) deleteSurrounding(before - 1, after)
            return
        }
        if (isComposing) return
        typedBefore = typedBefore.dropLast(before.coerceAtLeast(0))
        repeat(before.coerceAtLeast(0)) { pressKey(Key.Backspace) }
        repeat(after.coerceAtLeast(0)) { pressKey(Key.Delete) }
    }

    private fun pressKey(key: Key) {
        val protocol = protocolKey(key)
        val name = keyName(key, shift = false)
        keyDownHandler()?.let { handler ->
            dispatcher.dispatch(
                HostEvent.KeyDown(
                    nodeId = nodeId, handlerId = handler, key = protocol,
                    shiftKey = false, ctrlKey = false, altKey = false, metaKey = false,
                    repeat = false, code = name.code, text = name.text,
                ),
            )
        }
        keyUpHandler()?.let { handler ->
            dispatcher.dispatch(
                HostEvent.KeyUp(
                    nodeId = nodeId, handlerId = handler, key = protocol,
                    shiftKey = false, ctrlKey = false, altKey = false, metaKey = false,
                    repeat = false, code = name.code, text = name.text,
                ),
            )
        }
    }

    private fun end(text: String) {
        isComposing = false
        if (holding) onHolding(null)
        holding = false
        composing = ""
        send(TEXT_INPUT_COMPOSITION_END, text)
        noteTyped(text)
    }

    private fun send(phase: Int, text: String) {
        val handler = handlerId() ?: lastHandler ?: return
        lastHandler = handler
        dispatcher.dispatch(HostEvent.TextInput(nodeId, handler, phase, text))
    }
}

/** How much of what was typed an input method can read back, in UTF-16 units. */
private const val TYPED_BEFORE = 64

/**
 * Whether [event] is something the reader or the system did that an application may answer by
 * using the text typed so far: running it, saving it, moving away from it. What only reports how
 * things stand (a size, a scroll, the pointer passing over) is not, and comes while a syllable is
 * still being made.
 */
internal fun mayUseTypedText(event: HostEvent): Boolean = when (event) {
    is HostEvent.Pointer -> event.kind == PointerKind.Down || event.kind == PointerKind.ContextMenu
    is HostEvent.CodePointer -> event.kind == PointerKind.Down || event.kind == PointerKind.ContextMenu
    is HostEvent.KeyDown -> event.ctrlKey || event.metaKey
    is HostEvent.WindowFocusChanged -> !event.focused
    is HostEvent.NativeViewFocus -> event.focused
    is HostEvent.Clicked, is HostEvent.ValueChanged, is HostEvent.TextSubmitted, is HostEvent.TextChanged,
    is HostEvent.RichTextChanged, is HostEvent.PasteRequested, is HostEvent.BackRequested,
    is HostEvent.CodeChanged, is HostEvent.CodeSaveRequested, is HostEvent.DecorationActivated,
    is HostEvent.FocusGained, is HostEvent.FocusLost, is HostEvent.EditorFocusChanged,
    is HostEvent.FilesDropped, is HostEvent.FileDialogResult, is HostEvent.NotificationActivated,
    is HostEvent.WebMessage, is HostEvent.WebNavigationStarting,
    is HostEvent.WindowCloseRequested, is HostEvent.WindowClosed, is HostEvent.LifecycleStop -> true
    else -> false
}

/** The keys that change others and type nothing of their own. */
private val MODIFIER_KEYS = setOf(
    Key.ShiftLeft, Key.ShiftRight, Key.CtrlLeft, Key.CtrlRight, Key.AltLeft, Key.AltRight,
    Key.MetaLeft, Key.MetaRight, Key.CapsLock, Key.Function,
)

/** A Korean letter, or a syllable of them: what an input method may still add a letter to. */
private fun isHangul(char: Char): Boolean = char in '\u3131'..'\u318E' || char in '\uAC00'..'\uD7A3'

/**
 * Whether the platform's input methods may compose in a node that draws its own text by
 * replacing letters. Set with the input session, by macOS alone: elsewhere they mark text.
 */
internal var boxLettersReplaced = false

/**
 * A `TextInputCaret` blob read as `x, y, width, height` in dp, or null for one that is not
 * four little-endian `f32`, which leaves the caret at its fallback.
 */
internal fun textInputCaret(bytes: ByteArray?): FloatArray? {
    if (bytes == null || bytes.size != 16) return null
    val values = FloatArray(4) { index ->
        val at = index * 4
        Float.fromBits(
            (bytes[at].toInt() and 0xFF) or
                ((bytes[at + 1].toInt() and 0xFF) shl 8) or
                ((bytes[at + 2].toInt() and 0xFF) shl 16) or
                ((bytes[at + 3].toInt() and 0xFF) shl 24),
        )
    }
    return if (values.all { it.isFinite() } && values[2] >= 0f && values[3] >= 0f) values else null
}

/**
 * Whether a key press types something: a key whose name is one printable character, with
 * no shortcut modifier held. AltGr reaches some platforms as Ctrl and Alt together, and
 * what it types is text.
 */
internal fun carriesText(event: ComposeKeyEvent): Boolean {
    if (event.isMetaPressed || (event.isCtrlPressed && !event.isAltPressed)) return false
    val name = keyName(event.key, event.isShiftPressed, event.utf16CodePoint).text
    val codePoint = when {
        name.length == 1 -> name[0].code
        name.length == 2 && name[0].isHighSurrogate() && name[1].isLowSurrogate() ->
            0x10000 + ((name[0].code - 0xD800) shl 10) + (name[1].code - 0xDC00)
        else -> return false
    }
    return typedText(codePoint) != null
}

/** The text one typed code point makes, or null for a control character or none at all. */
internal fun typedText(codePoint: Int): String? {
    if (codePoint < 0x20 || codePoint == 0x7F || codePoint in 0x80..0x9F) return null
    if (codePoint > 0x10FFFF || codePoint in 0xD800..0xDFFF) return null
    return if (codePoint < 0x10000) {
        codePoint.toChar().toString()
    } else {
        val offset = codePoint - 0x10000
        charArrayOf((0xD800 + (offset shr 10)).toChar(), (0xDC00 + (offset and 0x3FF)).toChar())
            .concatToString()
    }
}

/**
 * Opens the platform's text input session for [input] while the focus target after the
 * modifier this returns is focused, filled in by the platforms that have one.
 *
 * A hook rather than a call, because the session's request is a different type on each
 * platform: the desktop's carries the edit commands and the rectangles this node answers,
 * Android's makes an input connection. A platform that leaves the default adds nothing,
 * and the node still hears characters that arrive as key events.
 */
internal var platformBoxTextInput: @Composable (Modifier, BoxTextInput) -> Modifier = { modifier, _ -> modifier }

/**
 * Called with each node that takes text input as it is composed. Tests drive the input
 * through it the way an input session would; null in production.
 */
internal var boxTextInputHook: ((BoxTextInput) -> Unit)? = null
