package dev.darkpyonix.composerust.foundation.code

import androidx.compose.foundation.text.contextmenu.provider.LocalTextContextMenuDropdownProvider
import androidx.compose.foundation.text.contextmenu.provider.TextContextMenuProvider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.changedToDown
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.ClipboardManager
import androidx.compose.ui.text.AnnotatedString
import dev.darkpyonix.composerust.foundation.platformContextMenuTaken

// The text menu of a code editor.
//
// The editor's field holds only the lines around the screen, and shows lenses, suggestions
// and zones among them. The menu a text field brings acts on what the field holds, so its
// Select All stopped at the lines around the screen and its Copy took what was shown rather
// than the document. The editor therefore takes the press itself and opens a menu whose
// entries act on the document, as its keys do.

/** What an entry of the editor's menu does, in the order the entries are shown. */
enum class EditorMenuAction { Cut, Copy, Paste, SelectAll }

/** An entry of the editor's menu, and whether it can be chosen now. */
class EditorMenuEntry(val action: EditorMenuAction, val enabled: Boolean)

/**
 * One menu to put up. [anchor] is in the window's pixels: the point that was pressed, or the
 * caret where a key asked for the menu. [choose] does what the chosen entry says, and
 * [selectedText] reads the text the reader has selected.
 */
class EditorMenuRequest(
    val entries: List<EditorMenuEntry>,
    val anchor: Rect,
    val selectedText: () -> String,
    val choose: (EditorMenuAction) -> Unit,
)

/** The menu of one editor: the request that is up, or none. */
class EditorMenuState {
    var request by mutableStateOf<EditorMenuRequest?>(null)
        private set

    fun open(request: EditorMenuRequest) {
        this.request = request
    }

    /** Takes [closed] down, and leaves a newer request alone. */
    fun close(closed: EditorMenuRequest) {
        if (request === closed) request = null
    }
}

/**
 * Puts the editor's menu up while its state holds a request. Installed by the desktop
 * platforms. Null where the field's own menu is the right one: a touch platform, whose text
 * menu comes with selection handles, and the web, whose menu is the browser's.
 */
var platformEditorMenu: (@Composable (EditorMenuState) -> Unit)? = null

/** What the menu needs of an editor, however the editor draws its text. */
internal interface EditorMenuTarget {
    val model: CodeEditorModel
    val clipboard: ClipboardManager

    /** Whether an input method is composing, whose keys are its own. */
    val composing: Boolean

    /** The document position nearest to [point], or null before the text is laid out. */
    fun positionAt(point: Offset): CodePosition?

    /** [point], given in the pixels of the part of the editor that takes the press, in the window. */
    fun toWindow(point: Offset): Offset

    /** Where the caret is in the window, or the view's corner where it is scrolled away. */
    fun caretInWindow(): Rect

    fun focus()

    /** Puts the caret at [position], as a press there does. */
    fun placeCaret(position: CodePosition)

    /** Brings what the reader has typed into the model, which the entries act on. */
    fun commit()

    /** Replaces every selection with [text], as one step. */
    fun replaceSelection(text: String)

    fun selectAll()
}

private fun EditorMenuTarget.copySelection(): Boolean {
    commit()
    val selection = model.selection
    if (selection.collapsed) return false
    clipboard.setText(AnnotatedString(model.document.textBetween(selection.start, selection.end)))
    return true
}

private fun EditorMenuTarget.perform(action: EditorMenuAction) {
    when (action) {
        EditorMenuAction.Cut -> if (copySelection()) replaceSelection("")
        EditorMenuAction.Copy -> copySelection()
        EditorMenuAction.Paste -> {
            val pasted = runCatching { clipboard.getText()?.text }.getOrNull()
            if (!pasted.isNullOrEmpty()) replaceSelection(pasted)
        }
        EditorMenuAction.SelectAll -> selectAll()
    }
}

/** Opens [target]'s menu at [anchor], with the entries a text field would enable. */
internal fun EditorMenuState.openFor(target: EditorMenuTarget, anchor: Rect) {
    target.commit()
    val selection = target.model.selection
    val everything = selection.start == CodePosition.Zero && selection.end == target.model.document.end
    open(
        EditorMenuRequest(
            entries = listOf(
                EditorMenuEntry(EditorMenuAction.Cut, !selection.collapsed),
                EditorMenuEntry(EditorMenuAction.Copy, !selection.collapsed),
                EditorMenuEntry(EditorMenuAction.Paste, runCatching { target.clipboard.hasText() }.getOrDefault(false)),
                EditorMenuEntry(EditorMenuAction.SelectAll, !everything),
            ),
            anchor = anchor,
            selectedText = { target.model.document.textBetween(target.model.selection.start, target.model.selection.end) },
            choose = { target.perform(it) },
        ),
    )
}

/**
 * Takes a press of the secondary button over the editor's text and opens the menu there.
 *
 * On the way down, so neither the field's own menu nor that of a selection area around the
 * editor hears the press. The Host has heard it by then, and a press it consumed for a menu of
 * its own arrives consumed and is left alone. [inText] says whether a point is over the text
 * rather than the gutter.
 */
internal fun Modifier.editorMenuPress(
    menu: EditorMenuState,
    target: EditorMenuTarget,
    inText: (Offset) -> Boolean = { true },
): Modifier = if (platformEditorMenu == null) this else pointerInput(menu, target) {
    awaitPointerEventScope {
        while (true) {
            val event = awaitPointerEvent(PointerEventPass.Initial)
            if (event.type != PointerEventType.Press || !event.buttons.isSecondaryPressed) continue
            val change = event.changes.firstOrNull() ?: continue
            if (!change.changedToDown() || !inText(change.position)) continue
            change.consume()
            // A window that puts up a text menu of its own leaves this press to the editor.
            platformContextMenuTaken()
            target.focus()
            val position = target.positionAt(change.position)
            if (position != null) {
                val selection = target.model.selection
                val inside = !selection.collapsed && position >= selection.start && position <= selection.end
                if (!inside) target.placeCaret(position)
            }
            menu.openFor(target, Rect(target.toWindow(change.position), Size.Zero))
        }
    }
}

/**
 * Opens the menu at the caret for the menu key and Shift with F10. It goes outside the
 * Host's pointer node, which answers the same keys first where the Host listens for a menu.
 */
internal fun Modifier.editorMenuKey(menu: EditorMenuState, target: EditorMenuTarget): Modifier =
    if (platformEditorMenu == null) this else onKeyEvent { event ->
        val asks = event.key == Key.Menu || (event.key == Key.F10 && event.isShiftPressed)
        if (event.type != KeyEventType.KeyDown || !asks || target.composing) return@onKeyEvent false
        menu.openFor(target, target.caretInWindow())
        true
    }

/**
 * The text menus around a selection area: the one the application gave outside it, and the
 * one Compose put in the area by default. An editor in the area has to tell them apart, since
 * the application's replaces the editor's menu and Compose's default does not.
 */
internal class RegionTextMenu(val application: TextContextMenuProvider?, val default: TextContextMenuProvider?)

internal val LocalRegionTextMenu = compositionLocalOf<RegionTextMenu?> { null }

/** The text menu the application gave in place of the platform's, or null where it gave none. */
@Composable
internal fun applicationTextMenu(): TextContextMenuProvider? {
    val current = LocalTextContextMenuDropdownProvider.current
    val region = LocalRegionTextMenu.current ?: return current
    return if (current === region.default) region.application else current
}

/** Runs [content], which is inside a selection area, with [application]'s menu remembered. */
@Composable
internal fun RememberTextMenuAround(application: TextContextMenuProvider?, content: @Composable () -> Unit) {
    val region = RegionTextMenu(application, LocalTextContextMenuDropdownProvider.current)
    CompositionLocalProvider(LocalRegionTextMenu provides region, content = content)
}
