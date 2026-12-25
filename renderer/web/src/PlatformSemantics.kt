package dev.darkpyonix.composerust.ui

import androidx.compose.ui.semantics.SemanticsPropertyReceiver
import androidx.compose.ui.semantics.hasPopup

/**
 * Whether this platform's Compose has its own has-popup property for a reader.
 *
 * The browser does: the Compose fork's accessibility overlay writes
 * `SemanticsProperties.HasPopup` into the DOM as `aria-haspopup`, which a screen reader
 * announces itself. The state description then leaves "has popup" out, so it is not read
 * twice. The other renderers share a file of the same name that answers no.
 */
internal const val PLATFORM_NAMES_HAS_POPUP: Boolean = true

/** Gives the node the browser's own has-popup property, which becomes `aria-haspopup`. */
internal fun SemanticsPropertyReceiver.platformHasPopup() {
    hasPopup = true
}
