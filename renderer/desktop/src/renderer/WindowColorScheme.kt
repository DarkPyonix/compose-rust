package dev.darkpyonix.composerust.ui.platform

import dev.darkpyonix.composerust.protocol.ColorScheme
import dev.darkpyonix.composerust.protocol.Theme

/**
 * The code the fork's Windows window takes its light or dark from: one is light, two is dark,
 * and zero leaves the window on the system's setting, which it follows as it changes.
 *
 * The window's frame, and the material behind it, are drawn in what it is given here and know
 * nothing of the theme, so a light theme on a dark system needs the window told.
 */
internal fun windowAppearanceCode(scheme: ColorScheme): Int = when (scheme) {
    ColorScheme.Light -> 1
    ColorScheme.Dark -> 2
    ColorScheme.FollowSystem -> 0
}

/**
 * Keeps one window on the colour scheme the application's theme resolves to.
 *
 * For a window that has no window manager to read its theme after every batch. The window
 * gives [apply] its own way of setting the appearance, and calls [follow] once before the
 * first frame, so the window is not drawn in the wrong material and corrected a moment
 * later, and again whenever the theme changes. A theme that names no scheme, or no theme
 * at all, is the system's.
 *
 * [apply] is only called when the scheme actually changed: setting the appearance makes
 * AppKit redraw everything in the window.
 */
internal class WindowSchemeFollower(private val apply: (ColorScheme) -> Unit) {
    private var applied: ColorScheme? = null

    /** The scheme the window was last given, or null before the first theme. */
    val scheme: ColorScheme? get() = applied

    fun follow(theme: Theme?) {
        val scheme = theme?.colorScheme ?: ColorScheme.FollowSystem
        if (scheme == applied) return
        applied = scheme
        apply(scheme)
    }
}
