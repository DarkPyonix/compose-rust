package dev.darkpyonix.composerust.ui.platform

import dev.darkpyonix.composerust.protocol.Chrome
import dev.darkpyonix.composerust.protocol.TitleBar

/**
 * How a macOS window is built: its style mask and its title bar.
 *
 * On macOS 26 a window with a toolbar has a larger corner radius and a taller title bar than
 * one without, so whether it has one decides its corners and where its content starts.
 *
 * The window's corner is the system's in every case. AppKit has no public way to set a
 * window's radius, and a radius drawn by clipping the content stands inside the system's
 * own outline and shadow.
 * The ordinary mode's larger radius and its buttons set further in are what a unified
 * toolbar gives a window, so that mode asks for one; the simple mode does not.
 */
data class MacosWindowChrome(
    /** The content runs under the title bar rather than starting below it. */
    val fullSizeContentView: Boolean,
    /** The title bar draws nothing of its own, so the content shows through it. */
    val titlebarAppearsTransparent: Boolean,
    /** The title is carried, for the switcher and Mission Control, but not drawn. */
    val titleHidden: Boolean,
    /** An empty unified toolbar, which sets the bar's height and the window's radius. */
    val unifiedToolbar: Boolean,
) {
    companion object {
        /** The window [chrome] and [titleBar] ask for. */
        fun of(chrome: Chrome, titleBar: TitleBar): MacosWindowChrome =
            if (chrome == Chrome.System) {
                MacosWindowChrome(
                    fullSizeContentView = false,
                    titlebarAppearsTransparent = false,
                    titleHidden = false,
                    unifiedToolbar = false,
                )
            } else {
                MacosWindowChrome(
                    fullSizeContentView = true,
                    titlebarAppearsTransparent = true,
                    titleHidden = true,
                    unifiedToolbar = titleBar == TitleBar.Normal,
                )
            }
    }
}
