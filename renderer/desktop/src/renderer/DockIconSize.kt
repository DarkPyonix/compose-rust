package dev.darkpyonix.composerust.ui.platform

/**
 * The most pixels a side the Dock draws an icon at: 128 points when it is magnified all the
 * way, on a display with two pixels to the point. AppKit keeps several copies of the picture it
 * is given, so a larger one is memory for pixels nobody sees.
 */
internal const val DOCK_ICON_SIDE = 256
