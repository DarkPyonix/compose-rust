@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)

package dev.darkpyonix.composerust.ui.platform

import android.content.Context
import android.graphics.Matrix
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.CursorAnchorInfo
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusEventModifierNode
import androidx.compose.ui.focus.FocusState
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.node.GlobalPositionAwareModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.PlatformTextInputMethodRequest
import androidx.compose.ui.platform.PlatformTextInputModifierNode
import androidx.compose.ui.platform.establishTextInputSession
import dev.darkpyonix.composerust.foundation.BoxTextInput
import dev.darkpyonix.composerust.foundation.platformBoxTextInput
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Gives a node that takes text input Android's input session, through the same platform
 * text input API a Compose text field opens its keyboard with. Called once, before the Host
 * starts.
 */
internal fun installAndroidBoxTextInput() {
    platformBoxTextInput = { modifier, input ->
        val view = LocalView.current
        val density = LocalDensity.current.density
        modifier then AndroidBoxTextInputElement(input, view, density)
    }
}

private class AndroidBoxTextInputElement(
    val input: BoxTextInput,
    val view: View,
    val density: Float,
) : ModifierNodeElement<AndroidBoxTextInputNode>() {
    override fun create() = AndroidBoxTextInputNode(input, view, density)

    override fun update(node: AndroidBoxTextInputNode) {
        node.input = input
        node.view = view
        node.density = density
    }

    override fun equals(other: Any?) =
        other is AndroidBoxTextInputElement && other.input === input && other.view === view &&
            other.density == density

    override fun hashCode() = (input.hashCode() * 31 + view.hashCode()) * 31 + density.hashCode()
}

/** Holds the session open while the focus target after it is focused. */
private class AndroidBoxTextInputNode(
    var input: BoxTextInput,
    var view: View,
    var density: Float,
) : Modifier.Node(),
    PlatformTextInputModifierNode,
    FocusEventModifierNode,
    GlobalPositionAwareModifierNode {
    private var session: Job? = null

    /** The node's bounds in the root view, in pixels. */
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
                        val node = this@AndroidBoxTextInputNode
                        startInputMethod(
                            object : PlatformTextInputMethodRequest {
                                override fun createInputConnection(outAttributes: EditorInfo): InputConnection =
                                    BoxInputConnection(node, outAttributes)
                            },
                        )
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

    /** Tells the input method where the caret is, for a floating or handwriting keyboard. */
    fun reportCaret() {
        val caret = input.caretRectInRoot(bounds, density)
        val onScreen = IntArray(2)
        view.getLocationOnScreen(onScreen)
        val matrix = Matrix().apply { setTranslate(onScreen[0].toFloat(), onScreen[1].toFloat()) }
        val info = CursorAnchorInfo.Builder()
            .setMatrix(matrix)
            .setSelectionRange(input.composing.length, input.composing.length)
            .apply {
                if (input.isComposing) setComposingText(0, input.composing)
            }
            .setInsertionMarkerLocation(
                caret.left,
                caret.top,
                caret.bottom,
                caret.bottom,
                CursorAnchorInfo.FLAG_HAS_VISIBLE_REGION,
            )
            .build()
        val manager = view.context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        manager.updateCursorAnchorInfo(view, info)
    }
}

/**
 * What the keyboard edits: the composition alone, which is reported to the Host and never
 * kept as text of the renderer's. Deletion outside a composition is sent on as the
 * Backspace or Delete key, so it reaches the node's key handlers as a hardware key would.
 */
private class BoxInputConnection(
    private val node: AndroidBoxTextInputNode,
    outAttributes: EditorInfo,
) : BaseInputConnection(node.view, false) {
    private val input: BoxTextInput get() = node.input
    private var cursorUpdates = false

    init {
        outAttributes.inputType = EditorInfo.TYPE_CLASS_TEXT
        outAttributes.imeOptions = EditorInfo.IME_FLAG_NO_FULLSCREEN or EditorInfo.IME_ACTION_NONE
        outAttributes.initialSelStart = 0
        outAttributes.initialSelEnd = 0
    }

    override fun setComposingText(text: CharSequence?, newCursorPosition: Int): Boolean {
        input.compose(text?.toString().orEmpty())
        if (cursorUpdates) node.reportCaret()
        return true
    }

    override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
        input.commit(text?.toString().orEmpty())
        if (cursorUpdates) node.reportCaret()
        return true
    }

    override fun finishComposingText(): Boolean {
        input.finishComposing()
        return true
    }

    override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
        if (input.isComposing) return true
        repeat(beforeLength) { sendKey(KeyEvent.KEYCODE_DEL) }
        repeat(afterLength) { sendKey(KeyEvent.KEYCODE_FORWARD_DEL) }
        return true
    }

    override fun requestCursorUpdates(cursorUpdateMode: Int): Boolean {
        cursorUpdates = cursorUpdateMode and InputConnection.CURSOR_UPDATE_MONITOR != 0
        if (cursorUpdateMode and InputConnection.CURSOR_UPDATE_IMMEDIATE != 0 || cursorUpdates) {
            node.reportCaret()
        }
        return true
    }

    private fun sendKey(code: Int) {
        sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
        sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
    }
}
