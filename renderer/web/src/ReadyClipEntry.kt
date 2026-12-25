package dev.darkpyonix.composerust.ui.platform

import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.platform.ClipEntry

/**
 * A clipboard entry of [text] that a text field reads without waiting: nothing else, no key
 * and no other change, can come between asking for its text and having it.
 *
 * The plain text is set beside the browser's item because the item's own text can only be
 * read by waiting, and Compose takes the plain text first where there is one.
 */
@OptIn(InternalComposeUiApi::class)
internal fun readyClipEntry(text: String): ClipEntry =
    ClipEntry.withPlainText(text).apply { fallbackPlainText = text }
