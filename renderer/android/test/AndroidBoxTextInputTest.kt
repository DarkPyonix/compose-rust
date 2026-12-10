package dev.darkpyonix.composerust.ui.platform

import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.CursorAnchorInfo
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import androidx.compose.ui.geometry.Rect
import org.robolectric.RuntimeEnvironment
import dev.darkpyonix.composerust.foundation.BoxTextInput
import dev.darkpyonix.composerust.foundation.textInputCaret
import dev.darkpyonix.composerust.protocol.HostEvent
import dev.darkpyonix.composerust.runtime.EventDispatcher
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.test.assertEquals

private const val NODE = 7
private const val HANDLER = 51L

/**
 * Android's input connection for a box that takes text input, driven the way a keyboard
 * drives it, against a fake Host that records what it is sent.
 */
// SDK 34 runs on Java 17; Robolectric 4.14.1 needs Java 21 for SDK 35.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AndroidBoxTextInputTest {
    private val sent = mutableListOf<HostEvent>()
    private val host = EventDispatcher { event ->
        sent += event
        false
    }
    private val keys = mutableListOf<KeyEvent>()
    private val anchors = mutableListOf<CursorAnchorInfo>()

    private fun connection(input: BoxTextInput, caret: Rect = Rect(10f, 20f, 11f, 120f)): InputConnection {
        val view = View(RuntimeEnvironment.getApplication())
        return BoxInputConnection(
            view = view,
            input = { input },
            caretInRoot = { caret },
            outAttributes = EditorInfo(),
            keySink = { keys += it },
            cursorSink = { anchors += it },
        )
    }

    private fun textInputs() = sent.filterIsInstance<HostEvent.TextInput>()

    private fun input(phase: Int, text: String) = HostEvent.TextInput(NODE, HANDLER, phase, text)

    /**
     * A composition reports its start, its change and its commit; finishing with nothing open
     * sends nothing; text with no composition is phase 3; and a deletion while nothing is
     * composed goes on as the Backspace key, not as text.
     */
    @Test
    fun fr5_2_android_input_connection_reports_text_input_phases() {
        val box = BoxTextInput(NODE, { HANDLER }, host)
        val connection = connection(box)

        connection.setComposingText("ㅎ", 1)
        connection.setComposingText("하", 1)
        connection.commitText("한", 1)
        connection.finishComposingText()
        connection.commitText("a", 1)
        connection.deleteSurroundingText(1, 0)

        assertEquals(
            listOf(input(0, ""), input(1, "ㅎ"), input(1, "하"), input(2, "한"), input(3, "a")),
            textInputs(),
        )
        assertEquals(
            listOf(KeyEvent.ACTION_DOWN to KeyEvent.KEYCODE_DEL, KeyEvent.ACTION_UP to KeyEvent.KEYCODE_DEL),
            keys.map { it.action to it.keyCode },
        )

        // A deletion inside a composition is the input method's own and sends no key.
        keys.clear()
        connection.setComposingText("ㄱ", 1)
        connection.deleteSurroundingText(1, 0)
        connection.finishComposingText()
        assertEquals(emptyList(), keys)
        assertEquals(listOf(input(0, ""), input(1, "ㄱ"), input(2, "ㄱ")), textInputs().takeLast(3))

        // A hardware key the Host consumed cannot start a composition: the keyboard's first
        // call for it is dropped. A consumed arrow holds nothing back.
        val before = textInputs().size
        box.key(composeKey(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_G), consumedByHost = true)
        connection.setComposingText("ㅎ", 1)
        box.key(composeKey(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_G), consumedByHost = false)
        assertEquals(before, textInputs().size)
        box.key(composeKey(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_LEFT), consumedByHost = true)
        connection.commitText("한", 1)
        box.key(composeKey(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DPAD_LEFT), consumedByHost = false)
        assertEquals(listOf(input(3, "한")), textInputs().drop(before))
    }

    private fun composeKey(action: Int, code: Int) =
        androidx.compose.ui.input.key.KeyEvent(KeyEvent(action, code))

    /**
     * The caret the input method is told is the Host's `TextInputCaret` rect placed in the
     * node, and it is reported once when asked for and again as the composition changes
     * while the input method monitors it.
     */
    @Test
    fun fr5_2_android_input_connection_reports_the_caret() {
        val blob = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
            .putFloat(12f).putFloat(4.5f).putFloat(1f).putFloat(18f)
            .array()
        val box = BoxTextInput(NODE, { HANDLER }, host, { textInputCaret(blob) })
        val bounds = Rect(10f, 20f, 210f, 120f)
        val caret = box.caretRectInRoot(bounds, 2f)
        assertEquals(Rect(34f, 29f, 36f, 65f), caret)
        var reported = caret
        val view = View(RuntimeEnvironment.getApplication())
        val connection = BoxInputConnection(
            view = view,
            input = { box },
            caretInRoot = { reported },
            outAttributes = EditorInfo(),
            keySink = { keys += it },
            cursorSink = { anchors += it },
        )

        connection.requestCursorUpdates(InputConnection.CURSOR_UPDATE_IMMEDIATE)
        assertEquals(1, anchors.size)
        val first = anchors.single()
        assertEquals(34f, first.insertionMarkerHorizontal)
        assertEquals(29f, first.insertionMarkerTop)
        assertEquals(65f, first.insertionMarkerBottom)
        assertEquals(0, first.selectionStart)

        connection.requestCursorUpdates(InputConnection.CURSOR_UPDATE_MONITOR)
        connection.setComposingText("하", 1)
        val composing = anchors.last()
        assertEquals("하", composing.composingText?.toString())
        assertEquals(1, composing.selectionStart)
        assertEquals(34f, composing.insertionMarkerHorizontal)

        // While the input method monitors the caret, a caret the Host moves, or a node that
        // moves, is reported again at once, with no keyboard call in between.
        val count = anchors.size
        reported = Rect(50f, 60f, 52f, 96f)
        connection.caretChanged()
        assertEquals(count + 1, anchors.size)
        assertEquals(50f, anchors.last().insertionMarkerHorizontal)
        assertEquals(60f, anchors.last().insertionMarkerTop)

        // The Host's caret changing is what tells the node so.
        var told = 0
        box.onCaretChanged = { told++ }
        box.caretSeen(floatArrayOf(12f, 4.5f, 1f, 18f))
        box.caretSeen(floatArrayOf(12f, 4.5f, 1f, 18f))
        box.caretSeen(floatArrayOf(20f, 4.5f, 1f, 18f))
        assertEquals(2, told)

        // Without a caret from the Host the marker is the node's own rectangle.
        val plain = BoxTextInput(NODE, { HANDLER }, host)
        assertEquals(bounds, plain.caretRectInRoot(bounds, 2f))
    }
}
