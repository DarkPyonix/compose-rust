package dev.darkpyonix.composerust.foundation

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.key.utf16CodePoint
import dev.darkpyonix.composerust.protocol.HostEvent
import dev.darkpyonix.composerust.runtime.EventDispatcher
import androidx.compose.ui.input.key.KeyEvent as ComposeKeyEvent

/** A composition started; the text is what is being composed at that moment. */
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
 * A key the node's `OnKeyDown` handler consumed is not text: a character the platform
 * still delivers for it is dropped, until the key is released or another key goes down
 * that the handler left alone.
 */
internal class BoxTextInput(
    val nodeId: Int,
    private val handlerId: () -> Long?,
    private val dispatcher: EventDispatcher,
    /** Where the node draws its caret, `x, y, width, height` in dp, or null where unsaid. */
    private val caretDp: () -> FloatArray? = { null },
) {
    /**
     * The handler the last report went to. A composition that is still open when the
     * handler is taken away ends there, since there is no other handler to tell.
     */
    private var lastHandler: Long? = null

    /** What is being composed, empty when nothing is. */
    var composing: String = ""
        private set

    /** Whether an input method has a composition open on this node. */
    var isComposing: Boolean = false
        private set

    private var keyTaken = false

    /** Text the reader is still composing. Empty ends the composition with nothing. */
    fun compose(text: String) {
        when {
            !isComposing && text.isEmpty() -> Unit
            !isComposing -> {
                isComposing = true
                composing = text
                send(TEXT_INPUT_COMPOSITION_START, text)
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
        when {
            isComposing -> end(text)
            keyTaken || text.isEmpty() -> Unit
            else -> send(TEXT_INPUT_COMMIT, text)
        }
    }

    /** Keeps what is being composed as it is, which ends the composition with it. */
    fun finishComposing() {
        if (isComposing) end(composing)
    }

    /** The node lost focus: a composition still open ends with what it had. */
    fun focusLost() {
        finishComposing()
        keyTaken = false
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
     * the [density]: the Host's caret where it said where, and otherwise a caret at the
     * node's leading edge as tall as the node, so the candidate window opens below it.
     */
    fun caretRectInRoot(bounds: Rect, density: Float): Rect {
        val caret = caretDp() ?: return Rect(bounds.left, bounds.top, bounds.left + 1f, bounds.bottom)
        val left = bounds.left + caret[0] * density
        val top = bounds.top + caret[1] * density
        return Rect(left, top, left + caret[2] * density, top + caret[3] * density)
    }

    /**
     * Notes a key press or release that passed the node's key handlers, and whether the
     * Host consumed the press.
     */
    fun key(type: KeyEventType, consumedByHost: Boolean) {
        when (type) {
            KeyEventType.KeyDown -> keyTaken = consumedByHost
            KeyEventType.KeyUp -> keyTaken = false
            else -> Unit
        }
    }

    /**
     * A character a key typed, which some platforms deliver as a key event of its own
     * rather than through the input session. Returns whether it was taken.
     */
    fun typed(event: ComposeKeyEvent): Boolean {
        if (event.type != KeyEventType.Unknown) return false
        // The input method is composing: the key is its own.
        if (isComposing) return false
        if (keyTaken) {
            keyTaken = false
            return true
        }
        // A shortcut is not text. AltGr reaches some platforms as Ctrl and Alt together,
        // and what it types is.
        if (event.isMetaPressed || (event.isCtrlPressed && !event.isAltPressed)) return false
        val text = typedText(event.utf16CodePoint) ?: return false
        send(TEXT_INPUT_COMMIT, text)
        return true
    }

    private fun end(text: String) {
        isComposing = false
        composing = ""
        send(TEXT_INPUT_COMPOSITION_END, text)
    }

    private fun send(phase: Int, text: String) {
        val handler = handlerId() ?: lastHandler ?: return
        lastHandler = handler
        dispatcher.dispatch(HostEvent.TextInput(nodeId, handler, phase, text))
    }
}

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
