package dev.darkpyonix.composerust.ui.platform

import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.platform.ClipEntry

/**
 * A clipboard entry of [text] that a text field reads without waiting: nothing else, no key
 * and no other change, can come between asking for its text and having it.
 */
@OptIn(ExperimentalComposeUiApi::class)
internal fun readyClipEntry(text: String): ClipEntry = ClipEntry.withPlainText(text)
