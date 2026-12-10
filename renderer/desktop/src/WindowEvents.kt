@file:OptIn(androidx.compose.ui.InternalComposeUiApi::class)

package dev.darkpyonix.composerust.ui.platform

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerButtons
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerKeyboardModifiers
import androidx.compose.ui.scene.ComposeScene
import androidx.compose.ui.unit.Density
import org.thisisthepy.compose.window.HeldModifiers
import org.thisisthepy.compose.window.ModifierKeys
import org.thisisthepy.compose.window.TextScale
import org.thisisthepy.compose.window.WindowEvent

// What a window of our own heard, and how it reaches a scene.
//
// One file for all three desktops, and nothing in it names any of them. Each window reads
// its own display server and fills in these fields; turning a filled-in record into
// something Compose understands is written once, here, so a window on a platform nobody
// working on it can run behaves the same way as the one that was tested.
//
// The event record itself is the window module's `WindowEvent`. This file is apart from
// the windows because those name a platform in every line and this names none: no AppKit,
// no Win32, no Xlib and nothing of GraalVM, which is what lets the Kotlin/Native windows
// compile it through a symlink.

// Where the pointer last was in each scene, so a scroll lands there. Kept per scene because
// a scroll in a second window before any move in it must not land at the first window's
// pointer. A plain map, because this file is compiled by Kotlin/Native as well, which has no
// weak map: each window takes its scene out with `forgetPointer` when it closes the scene.
private val lastPointerPositions = mutableMapOf<ComposeScene, Offset>()

/**
 * Drops what this file remembers about the scene. A window calls it as it closes the scene,
 * so a closed scene is not kept alive by the pointer's last place.
 */
internal fun ComposeScene.forgetPointer() {
    lastPointerPositions.remove(this)
}

/**
 * Hands one thing the window heard to the scene. Answers whether a key was consumed by
 * something in the scene, which is how a window knows a zoom shortcut was the application's
 * to keep.
 *
 * Shared by every desktop for the same reason the scene's content is. They all record an
 * event into the same fields, so turning one into something Compose understands is
 * written once.
 *
 * The pointer's place arrives from the top left of the content, in whatever unit that
 * platform's scene measures in, so nothing is converted here beyond naming which kind of
 * event it was.
 */
internal fun ComposeScene.receive(event: WindowEvent): Boolean {
    var keyConsumed = false
    when (event.kind) {
        // Built from parts rather than from a platform event. The toolkit's own key
        // event is what the supported path converts, and there is none here to convert.
        WindowEvent.KEY_DOWN, WindowEvent.KEY_UP -> {
            val type = if (event.kind == WindowEvent.KEY_DOWN) {
                KeyEventType.KeyDown
            } else {
                KeyEventType.KeyUp
            }
            // Every window hands a key over in one numbering, AppKit's key codes with
            // NSEvent's modifier bits; the window module translates the other platforms' own.
            val key = macKeyEvent(event.keyCode, event.modifiers.toLong() and 0xFFFFFFFFL, type, event.codePoint)
            val consumed = sendKeyEvent(key)
            if (event.kind == WindowEvent.KEY_DOWN) keyConsumed = consumed
            KeyLog.compose(key, consumed)
        }

        WindowEvent.EDIT_COMMAND -> {
            val keys = editingKeyEvents(event.text)
            KeyLog.command(event.text, keys != null)
            keys?.forEach { sendKeyEvent(it) }
        }

        WindowEvent.POINTER_MOVE -> {
            val pos = Offset(event.x, event.y)
            lastPointerPositions[this] = pos
            sendPointerEvent(
                eventType = PointerEventType.Move,
                position = pos,
                buttons = pointerButtonsOf(event.buttons),
                keyboardModifiers = keyboardModifiersOf(event.modifiers),
            )
        }

        WindowEvent.POINTER_DOWN -> {
            val pos = Offset(event.x, event.y)
            lastPointerPositions[this] = pos
            val button = pressedButton(event)
            val mask = if (event.buttons != 0) event.buttons else 1
            sendPointerEvent(
                eventType = PointerEventType.Press,
                position = pos,
                button = button,
                buttons = pointerButtonsOf(mask),
                keyboardModifiers = keyboardModifiersOf(event.modifiers),
            )
        }

        WindowEvent.POINTER_UP -> {
            val pos = Offset(event.x, event.y)
            lastPointerPositions[this] = pos
            sendPointerEvent(
                eventType = PointerEventType.Release,
                position = pos,
                button = pressedButton(event),
                buttons = PointerButtons(isPrimaryPressed = false),
                keyboardModifiers = keyboardModifiersOf(event.modifiers),
            )
        }

        // The pointer went into a native view slot, where the scene does not get it, or came
        // back (the Windows window says so): what it hovered stops being hovered, and starts
        // again on the way back.
        WindowEvent.POINTER_EXIT -> {
            val pos = Offset(event.x, event.y)
            lastPointerPositions[this] = pos
            sendPointerEvent(eventType = PointerEventType.Exit, position = pos, buttons = pointerButtonsOf(event.buttons))
        }

        WindowEvent.POINTER_ENTER -> {
            val pos = Offset(event.x, event.y)
            lastPointerPositions[this] = pos
            sendPointerEvent(eventType = PointerEventType.Enter, position = pos, buttons = pointerButtonsOf(event.buttons))
        }

        // A native view took the keyboard: the scene lets go of its focus, so no field keeps
        // a caret or takes the input method while keys go elsewhere.
        WindowEvent.NATIVE_VIEW_FOCUS_IN -> focusManager.releaseFocus()

        // The wheel's travel arrives where a position usually is, because a scroll
        // happens wherever the pointer already was in this window.
        WindowEvent.SCROLL -> sendPointerEvent(
            eventType = PointerEventType.Scroll,
            position = lastPointerPositions[this] ?: Offset.Zero,
            scrollDelta = Offset(event.x, event.y),
            keyboardModifiers = keyboardModifiersOf(event.modifiers),
        )

        // A trackpad's fingers on the pad: Compose's own pan, so a scrollable drags with them,
        // a nested scroll hears a trackpad drag and the lift flings. The step rides in x and y
        // in scene pixels, with the sign of a scroll, which is the sign of Compose's pan offset.
        // Like a scroll, a pan happens where the pointer already was in this window.
        PAN_START, PAN_MOVE, PAN_END -> sendPointerEvent(
            eventType = when (event.kind) {
                PAN_START -> PointerEventType.PanStart
                PAN_MOVE -> PointerEventType.PanMove
                else -> PointerEventType.PanEnd
            },
            position = lastPointerPositions[this] ?: Offset.Zero,
            keyboardModifiers = keyboardModifiersOf(event.modifiers, win32),
            panGestureOffset = if (event.kind == PAN_MOVE) Offset(event.x, event.y) else Offset.Zero,
        )
    }
    return keyConsumed
}

// The window's trackpad pan records: a start when the fingers go down, a move for each step
// and an end when they lift. The numbers are the window module's WindowEvent.PAN_START,
// PAN_MOVE and PAN_END, written out here so this file builds against a window module from
// before it named them; a window that does not send them never reaches these branches.
internal const val PAN_START = 25
internal const val PAN_MOVE = 26
internal const val PAN_END = 27


/**
 * The keyboard modifiers in NSEvent's flag bits (Shift 1 shl 17, Control 18, Option 19,
 * Command 20), which every window writes for its key, pointer and scroll events.
 */
internal fun keyboardModifiersOf(modifiers: Int): PointerKeyboardModifiers = PointerKeyboardModifiers(
    isShiftPressed = modifiers and ModifierKeys.SHIFT_BIT != 0,
    isCtrlPressed = modifiers and ModifierKeys.CONTROL_BIT != 0,
    isAltPressed = modifiers and ModifierKeys.OPTION_BIT != 0,
    isMetaPressed = modifiers and ModifierKeys.COMMAND_BIT != 0,
)

/**
 * The modifier keys a window's scene sees held, read as the scene's
 * `WindowInfo.keyboardModifiers`.
 *
 * A pointer event says which modifiers are held, but only when the pointer moves. Something
 * with no focused field (a code editor deciding what a hover shows while Alt is held) reads
 * the window's own idea instead, and that has to follow a modifier pressed or let go alone.
 * Every event the window hears goes through [heard]; the window losing the keyboard goes
 * through [follow], because a key let go in another window is never heard here.
 *
 * Snapshot state, so what reads it recomposes when a modifier changes.
 */
internal class WindowModifiers {
    private val held = HeldModifiers()
    private var focused = true

    /** The modifiers held now. */
    var value: PointerKeyboardModifiers by mutableStateOf(PointerKeyboardModifiers())
        private set

    /** Takes what [event] says about the modifier keys. Events that carry none change nothing. */
    fun heard(event: WindowEvent) {
        val before = held.bits
        if (held.heard(event) != before) value = keyboardModifiersOf(held.bits)
    }

    /**
     * Follows whether the window has the keyboard. Losing it lets go of every modifier; the
     * window may call this every turn, as only the change from focused to not does anything.
     */
    fun follow(focused: Boolean) {
        if (this.focused && !focused) clear()
        this.focused = focused
    }

    /** Nothing held. */
    fun clear() {
        held.clear()
        if (value != NONE) value = NONE
    }

    private companion object {
        val NONE = PointerKeyboardModifiers()
    }
}

internal fun pointerButtonsOf(mask: Int): PointerButtons = PointerButtons(
    isPrimaryPressed = mask and 1 != 0,
    isSecondaryPressed = mask and WindowEvent.SECONDARY_BUTTON != 0,
    isTertiaryPressed = mask and 4 != 0,
    isBackPressed = mask and 8 != 0,
    isForwardPressed = mask and 16 != 0,
)

private fun pressedButton(event: WindowEvent): PointerButton = when {
    event.buttons and WindowEvent.SECONDARY_BUTTON != 0 -> PointerButton.Secondary
    event.buttons and 4 != 0 -> PointerButton.Tertiary
    event.buttons and 8 != 0 -> PointerButton.Back
    event.buttons and 16 != 0 -> PointerButton.Forward
    else -> PointerButton.Primary
}

/**
 * Puts what the input method produced into the field that asked to be typed into.
 *
 * Text does not arrive in Compose through key events. A focused field opens a session and
 * waits to be handed text, and what hands it over is the input method: `insertText` for a
 * letter that is finished and `setMarkedText` while a syllable is still being built.
 *
 * The keys themselves went to the scene already and are read there as keys: arrows, Enter
 * and backspace. Nothing is committed from a key's character, because a key that types
 * one has already produced it through the path above and doing both would type it twice.
 */
internal fun NativeTextInput.receive(event: WindowEvent, macos: Boolean = false) {
    if (macos && event.kind == WindowEvent.TEXT_COMMIT) {
        // AppKit's input methods can hand over a Control letter's own character as text,
        // and a field that takes it draws a box. Dropped here, as the Kotlin/Native window
        // drops it in its `insertText`.
        val inserted = insertableText(event.text)
        KeyLog.insertText(event.text, inserted)
        if (isActive && inserted.isNotEmpty()) commit(inserted)
        return
    }
    if (!isActive) return
    when (event.kind) {
        WindowEvent.TEXT_COMMIT -> commit(event.text)
        WindowEvent.TEXT_COMPOSE -> compose(event.text)
    }
}


/**
 * The operating system's text size one window draws at, which its scene gets as
 * `Density.fontScale`.
 *
 * Starts from what the window module read when the window opened and follows the
 * [WindowEvent.TEXT_SCALE_CHANGED] events it queues after that, so a reader who moves the
 * system's text size slider sees the text grow without restarting. The display's scale is
 * not part of it: [density] puts the two together where the window measures its buffer.
 * A platform with no such setting (macOS) reports 1 and never sends the event.
 */
internal class WindowTextScale(initial: Float) {

    /** The multiplier, 1 when the reader has not changed the system's setting. */
    var value: Float = TextScale.clamp(initial)
        private set

    /**
     * Takes the new text size from [event] when it is a text size change. Answers whether
     * the size changed, which is a frame to draw: nothing in the scene has invalidated, but
     * all of its text is about to be laid out again.
     */
    fun receive(event: WindowEvent): Boolean {
        if (!event.isTextScaleChanged) return false
        val next = TextScale.clamp(event.textScale)
        if (next == value) return false
        value = next
        return true
    }

    /** The Density a scene on a display of [scale] pixels per point is drawn at. */
    fun density(scale: Float): Density = Density(scale, value)
}

/**
 * The display scale one window is drawn at, followed from whatever the window last measured.
 *
 * A window dragged from a 1x screen to a 2x one keeps its size in points but changes its
 * backing scale, and nothing about that is a resize: AppKit may report it on its own, with
 * or without a size change, or only as a new measurement. So the window is measured on every
 * resize and every frame, and each measurement goes through [follow], which answers the new
 * Density and pixel size when the scale moved and null when it did not. The pixel size comes
 * from the same measurement, so the window's size in dp is what it was.
 */
internal class WindowBackingScale(initial: Float, private val textScale: WindowTextScale) {

    /** The scale the scene was last given. */
    var scale: Float = initial
        private set

    /** The Density a scene at the current scale is drawn at. */
    fun density(): Density = textScale.density(scale)

    /** What the scene is told when [follow] sees a new scale. */
    data class Change(val density: Density, val size: androidx.compose.ui.unit.IntSize)

    /**
     * Takes one measurement of the window. Answers the scene's new Density (with the system's
     * text size as its font scale) and its new size in pixels when the scale changed, which is
     * also a frame to draw; null when it did not.
     */
    fun follow(width: Int, height: Int, measuredScale: Float): Change? {
        if (measuredScale <= 0f || measuredScale == scale) return null
        scale = measuredScale
        return Change(textScale.density(measuredScale), androidx.compose.ui.unit.IntSize(width, height))
    }
}
