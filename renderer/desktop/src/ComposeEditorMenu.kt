@file:OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)

package dev.darkpyonix.composerust.ui.platform

import androidx.compose.foundation.ContextMenuState
import androidx.compose.foundation.LocalContextMenuData
import androidx.compose.foundation.LocalContextMenuRepresentation
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.LocalTextContextMenu
import androidx.compose.foundation.text.TextContextMenu
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import dev.darkpyonix.composerust.foundation.LocalOsMenuPresenter
import dev.darkpyonix.composerust.foundation.code.EditorMenuAction
import dev.darkpyonix.composerust.foundation.code.EditorMenuRequest
import dev.darkpyonix.composerust.foundation.code.EditorMenuState
import dev.darkpyonix.composerust.foundation.code.platformEditorMenu
import kotlinx.coroutines.flow.first

/**
 * Gives every code editor of a JVM or native-image window its menu.
 *
 * Compose for the desktop has two more places than the other targets where an application can
 * say what a text menu is, and one where it adds entries. Where any of them is used, the
 * editor's menu goes through them; otherwise it is the window's, as on the other targets.
 */
internal fun installDesktopEditorMenu() {
    platformEditorMenu = { state ->
        val representation = LocalContextMenuRepresentation.current
        val windows = representation is NativeContextMenuRepresentation || representation is OsMenuContextMenuRepresentation
        val untouched = windows && LocalOsMenuPresenter.current != null &&
            LocalTextContextMenu.current === TextContextMenu.Default && LocalContextMenuData.current == null
        if (untouched) PresentedEditorMenu(state) else ComposeEditorMenu(state)
    }
}

/** The editor's entries in the text menu Compose, or the application, has in effect. */
@Composable
private fun ComposeEditorMenu(state: EditorMenuState) {
    val menu = remember { ContextMenuState() }
    val entries = remember { EditorTextManager() }
    // No size, so it takes no press: the editor opens the menu, never the area.
    val origin = remember { arrayOf(Offset.Zero) }
    Box(Modifier.size(0.dp).onGloballyPositioned { origin[0] = it.positionInWindow() }) {
        LocalTextContextMenu.current.Area(entries, menu) {}
    }
    val request = state.request
    LaunchedEffect(request) {
        if (request == null) return@LaunchedEffect
        entries.request = request
        menu.status = ContextMenuState.Status.Open(request.anchor.translate(-origin[0]))
        snapshotFlow { menu.status }.first { it is ContextMenuState.Status.Closed }
        state.close(request)
    }
}

/**
 * The entries of the last request, in the form a text menu reads. The request is kept after
 * the menu closes, because a menu closes before it runs the entry that was chosen.
 */
private class EditorTextManager : TextContextMenu.TextManager {
    var request: EditorMenuRequest? = null

    private fun entry(action: EditorMenuAction): TextContextMenu.Action? {
        val request = request ?: return null
        val entry = request.entries.first { it.action == action }
        return TextContextMenu.Action(entry.enabled) { request.choose(action) }
    }

    override val selectedText: AnnotatedString get() = AnnotatedString(request?.selectedText?.invoke().orEmpty())
    override val cut get() = entry(EditorMenuAction.Cut)
    override val copy get() = entry(EditorMenuAction.Copy)
    override val paste get() = entry(EditorMenuAction.Paste)
    override val selectAll get() = entry(EditorMenuAction.SelectAll)

    // The editor has put the caret where it belongs before it asks for the menu.
    override fun selectWordAtPositionIfNotAlreadySelected(offset: Offset) = Unit
}
