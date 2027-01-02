@file:OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)

package dev.darkpyonix.composerust.ui.platform

import androidx.compose.foundation.text.contextmenu.builder.buildTextContextMenuData
import androidx.compose.foundation.text.contextmenu.builder.item
import androidx.compose.foundation.text.contextmenu.builder.textContextMenuLabel
import androidx.compose.foundation.text.contextmenu.data.TextContextMenuData
import androidx.compose.foundation.text.contextmenu.data.TextContextMenuKeys
import androidx.compose.foundation.text.contextmenu.provider.TextContextMenuDataProvider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.platform.LocalLayoutDirection
import dev.darkpyonix.composerust.foundation.LocalOsMenuPresenter
import dev.darkpyonix.composerust.foundation.NativeRect
import dev.darkpyonix.composerust.foundation.OsMenuEntry
import dev.darkpyonix.composerust.foundation.OsMenuRequest
import dev.darkpyonix.composerust.foundation.OsMenuResult
import dev.darkpyonix.composerust.foundation.code.EditorMenuAction
import dev.darkpyonix.composerust.foundation.code.EditorMenuRequest
import dev.darkpyonix.composerust.foundation.code.EditorMenuState
import dev.darkpyonix.composerust.foundation.code.applicationTextMenu
import dev.darkpyonix.composerust.foundation.code.platformEditorMenu
import dev.darkpyonix.composerust.foundation.resolveOsMenuPath
import kotlin.math.roundToInt

/** Gives every code editor of a Kotlin/Native desktop window the window's own menu. */
internal fun installPresentedEditorMenu() {
    platformEditorMenu = { state -> PresentedEditorMenu(state) }
}

/** The key Compose gives the entry, by which an application's own menu recognises it. */
private val EditorMenuAction.key: Any
    get() = when (this) {
        EditorMenuAction.Cut -> TextContextMenuKeys.CutKey
        EditorMenuAction.Copy -> TextContextMenuKeys.CopyKey
        EditorMenuAction.Paste -> TextContextMenuKeys.PasteKey
        EditorMenuAction.SelectAll -> TextContextMenuKeys.SelectAllKey
    }

/** The label a text field's menu has for the entry, in the reader's language. */
internal val EditorMenuAction.label: String get() = textContextMenuLabel(key) ?: name

/**
 * A code editor's menu, put up through the window's [LocalOsMenuPresenter]: the system's
 * menu, or the design system's where the window draws its menus. A text menu the application
 * gave through Compose's `LocalTextContextMenuDropdownProvider` is used instead of it.
 */
@Composable
internal fun PresentedEditorMenu(state: EditorMenuState) {
    val request = state.request ?: return
    val application = applicationTextMenu()
    if (application != null) {
        LaunchedEffect(request, application) {
            try {
                application.showTextContextMenu(EditorMenuData(request))
            } finally {
                state.close(request)
            }
        }
        return
    }
    val presenter = LocalOsMenuPresenter.current
    val layoutDirection = LocalLayoutDirection.current
    DisposableEffect(request, presenter) {
        val entries = request.entries.mapIndexed { index, entry ->
            OsMenuEntry.Item(id = index, label = entry.action.label, enabled = entry.enabled)
        }
        val anchor = NativeRect(
            x = request.anchor.left.roundToInt(),
            y = request.anchor.top.roundToInt(),
            width = request.anchor.width.roundToInt().coerceAtLeast(1),
            height = request.anchor.height.roundToInt().coerceAtLeast(1),
        )
        val handle = presenter?.open(OsMenuRequest(entries, anchor, layoutDirection)) { result ->
            state.close(request)
            if (result is OsMenuResult.Chosen) {
                val chosen = resolveOsMenuPath(entries, result.path)
                if (chosen != null) request.choose(request.entries[chosen.id].action)
            }
        }
        if (handle == null) state.close(request)
        onDispose { handle?.close() }
    }
}

/** The request in the form a text menu of the application's reads. */
private class EditorMenuData(private val request: EditorMenuRequest) : TextContextMenuDataProvider {
    override fun position(destinationCoordinates: LayoutCoordinates): Offset =
        destinationCoordinates.windowToLocal(request.anchor.bottomLeft)

    override fun contentBounds(destinationCoordinates: LayoutCoordinates): Rect =
        Rect(destinationCoordinates.windowToLocal(request.anchor.topLeft), request.anchor.size)

    override fun data(): TextContextMenuData = buildTextContextMenuData {
        for (entry in request.entries) {
            item(key = entry.action.key, label = entry.action.label, enabled = entry.enabled) {
                close()
                request.choose(entry.action)
            }
        }
    }
}
