package dev.darkpyonix.composerust.ui

import androidx.compose.ui.semantics.SemanticsPropertyReceiver

/**
 * Whether this platform's Compose has its own has-popup property for a reader.
 *
 * Not here: the desktop windows read [DeclaredHasPopup] themselves, and Android's and iOS's
 * Compose have no such property, so the node says "has popup" in its state description. The
 * web renderer has a file of the same name that answers yes, because the fork's browser
 * overlay turns the property into `aria-haspopup`.
 */
internal const val PLATFORM_NAMES_HAS_POPUP: Boolean = false

/** Gives the node the platform's own has-popup property. There is none on this platform. */
internal fun SemanticsPropertyReceiver.platformHasPopup() = Unit
