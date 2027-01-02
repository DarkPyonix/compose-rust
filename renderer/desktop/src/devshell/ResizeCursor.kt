package dev.darkpyonix.composerust.ui

import androidx.compose.ui.input.pointer.PointerIcon
import dev.darkpyonix.composerust.foundation.platformResizeCursor
import java.awt.Cursor

/** Gives the split pane's divider the toolkit's left and right resize pointer. */
internal fun installResizeCursor() {
    platformResizeCursor = PointerIcon(Cursor(Cursor.E_RESIZE_CURSOR))
}
