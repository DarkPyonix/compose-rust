// Taking text from the platform's input session without a text field in between is not
// something Compose offers through a settled API: the request type and the session are
// marked as still moving. They are used here and in the drawn code editor's input, and are
// pinned to Compose 1.11.1, so a version that changes them fails these files rather than
// quietly typing nothing into the box.
@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)

package dev.darkpyonix.composerust.foundation

import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusEventModifierNode
import androidx.compose.ui.focus.FocusState
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.node.GlobalPositionAwareModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.PlatformTextInputMethodRequest
import androidx.compose.ui.platform.PlatformTextInputModifierNode
import androidx.compose.ui.platform.establishTextInputSession
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.BackspaceCommand
import androidx.compose.ui.text.input.CommitTextCommand
import androidx.compose.ui.text.input.DeleteSurroundingTextCommand
import androidx.compose.ui.text.input.DeleteSurroundingTextInCodePointsCommand
import androidx.compose.ui.text.input.EditCommand
import androidx.compose.ui.text.input.FinishComposingTextCommand
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.ImeOptions
import androidx.compose.ui.text.input.SetComposingTextCommand
import androidx.compose.ui.text.input.TextEditingScope
import androidx.compose.ui.text.input.TextEditorState
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.rememberTextMeasurer
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Gives a node that takes text input the platform's input session. Called once, before the
 * first frame, by the platforms whose input session takes this request: the desktop
 * windows on macOS, Windows and Linux, iOS and the web. Android's session takes a request
 * of another type, which its bridge installs.
 *
 * [lettersReplaced] is for macOS, whose Korean input method first composes by replacing the
 * letter it put in; see [BoxTextInput.holding].
 */
internal fun installBoxTextInputSession(lettersReplaced: Boolean = false) {
    boxLettersReplaced = lettersReplaced
    platformBoxTextInput = { modifier, input ->
        val measurer = rememberTextMeasurer()
        val density = LocalDensity.current.density
        modifier then BoxTextInputElement(input, measurer, density)
    }
}

/**
 * Told when a node's input session opens, with the request the platform reads, and when it
 * closes, with null. Tests watch sessions through it; null in production.
 */
internal var boxTextInputSessionObserver: ((BoxTextInput, PlatformTextInputMethodRequest?) -> Unit)? = null

private class BoxTextInputElement(
    val input: BoxTextInput,
    val measurer: TextMeasurer,
    val density: Float,
) : ModifierNodeElement<BoxTextInputNode>() {
    override fun create() = BoxTextInputNode(input, measurer, density)

    override fun update(node: BoxTextInputNode) {
        node.input = input
        node.measurer = measurer
        node.density = density
    }

    override fun equals(other: Any?) =
        other is BoxTextInputElement && other.input === input && other.measurer === measurer &&
            other.density == density

    override fun hashCode() = (input.hashCode() * 31 + measurer.hashCode()) * 31 + density.hashCode()
}

/**
 * Holds the input session open while the focus target after it is focused, and keeps where
 * the node is so the input method can put its candidate window beside it.
 */
private class BoxTextInputNode(
    var input: BoxTextInput,
    var measurer: TextMeasurer,
    var density: Float,
) : Modifier.Node(),
    PlatformTextInputModifierNode,
    FocusEventModifierNode,
    GlobalPositionAwareModifierNode {
    private var session: Job? = null

    /** The node's bounds in the root, empty until it has been placed. */
    var bounds: Rect = Rect.Zero
        private set

    override fun onGloballyPositioned(coordinates: LayoutCoordinates) {
        bounds = coordinates.boundsInRoot()
    }

    override fun onFocusEvent(focusState: FocusState) {
        if (focusState.isFocused) {
            if (session == null) {
                session = coroutineScope.launch {
                    establishTextInputSession {
                        val request = BoxTextInputRequest(this@BoxTextInputNode)
                        boxTextInputSessionObserver?.invoke(input, request)
                        try {
                            startInputMethod(request)
                        } finally {
                            boxTextInputSessionObserver?.invoke(input, null)
                        }
                    }
                }
            }
        } else if (session != null) {
            session?.cancel()
            session = null
            input.focusLost()
        }
    }

    override fun onDetach() {
        session?.cancel()
        session = null
    }
}

/**
 * What the box offers the platform's input session: the composition, after the end of what was
 * typed here where the platform's input methods look for it. The rest of the text around it is
 * drawn by the application and is not the renderer's to show. The
 * candidate window is placed at the Host's caret, or beside the node where it said nothing.
 */
private class BoxTextInputRequest(private val node: BoxTextInputNode) : PlatformTextInputMethodRequest {
    private val input: BoxTextInput get() = node.input

    override val value: () -> TextFieldValue = {
        val text = input.typedBefore + input.composing
        TextFieldValue(text, TextRange(text.length), markedRange())
    }

    override val state: TextEditorState = object : TextEditorState {
        override val length: Int get() = input.typedBefore.length + input.composing.length

        override fun get(index: Int): Char = text[index]

        override fun subSequence(startIndex: Int, endIndex: Int): CharSequence = text.subSequence(startIndex, endIndex)

        override val selection: TextRange get() = TextRange(length)

        override val composition: TextRange? get() = markedRange()

        override val text: String get() = input.typedBefore + input.composing

        override fun toString(): String = text
    }

    /** What the input method marked. A letter that is held it put in as finished text. */
    private fun markedRange(): TextRange? {
        if (!input.isComposing || input.holding) return null
        val start = input.typedBefore.length
        return TextRange(start, start + input.composing.length)
    }

    override val imeOptions: ImeOptions = ImeOptions.Default

    override val onEditCommand: (List<EditCommand>) -> Unit = { commands ->
        val replaced = commands.replacedByText()
        if (replaced != null) {
            input.replace(replaced.first, replaced.second)
        } else for (command in commands) {
            when (command) {
                is CommitTextCommand -> input.commit(command.text)
                is SetComposingTextCommand -> input.compose(command.text)
                is FinishComposingTextCommand -> input.finishComposing()
                // The text around the caret is the application's, so a deletion reaches
                // it as the keys that would have made it.
                is DeleteSurroundingTextCommand ->
                    input.deleteSurrounding(command.lengthBeforeCursor, command.lengthAfterCursor)
                is DeleteSurroundingTextInCodePointsCommand ->
                    input.deleteSurrounding(command.lengthBeforeCursor, command.lengthAfterCursor)
                is BackspaceCommand -> input.deleteSurrounding(1, 0)
                else -> Unit
            }
        }
    }

    override val onImeAction: ((ImeAction) -> Unit)? = null

    override val textLayoutResult: () -> TextLayoutResult = { node.measurer.measure(input.composing) }

    // The Host's caret where it said where, else the node's own rectangle.
    override val focusedRectInRoot: () -> Rect = { input.caretRectInRoot(node.bounds, node.density) }

    override val textFieldRectInRoot: () -> Rect = { node.bounds }

    override val textClippingRectInRoot: () -> Rect = { node.bounds }

    override val unclippedTextOffsetInRoot: () -> Offset = { node.bounds.topLeft }

    override val editText: ((TextEditingScope) -> Unit) -> Unit = { block ->
        block(
            object : TextEditingScope {
                override fun deleteSurroundingTextInCodePoints(lengthBeforeCursor: Int, lengthAfterCursor: Int) {
                    input.deleteSurrounding(lengthBeforeCursor, lengthAfterCursor)
                }

                // The selection and the text around it are the application's: the only text
                // held here is the composition, so there is nothing to select or to mark.
                override fun setSelection(start: Int, end: Int) = Unit

                override fun setComposingRegion(start: Int, end: Int) = Unit

                override fun commitText(text: CharSequence, newCursorPosition: Int) {
                    input.commit(text.toString())
                }

                override fun setComposingText(text: CharSequence, newCursorPosition: Int) {
                    input.compose(text.toString())
                }

                override fun finishComposingText() {
                    input.finishComposing()
                }
            },
        )
    }
}

/**
 * The letters before the caret and the finished text that goes in their place, where that is
 * what one step of an input method is, or null.
 */
private fun List<EditCommand>.replacedByText(): Pair<Int, String>? {
    val taken = (firstOrNull() as? DeleteSurroundingTextCommand) ?: return null
    val put = (getOrNull(1) as? CommitTextCommand) ?: return null
    if (size != 2 || taken.lengthBeforeCursor <= 0 || taken.lengthAfterCursor != 0) return null
    return taken.lengthBeforeCursor to put.text
}
