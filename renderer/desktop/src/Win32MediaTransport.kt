@file:JvmName("Win32MediaTransport")
@file:OptIn(org.thisisthepy.compose.window.InternalWindowApi::class)

package dev.darkpyonix.composerust.ui.platform

import dev.darkpyonix.composerust.foundation.MediaTransportCalls
import dev.darkpyonix.composerust.foundation.WindowsMediaSession
import org.thisisthepy.compose.window.WindowEvent
import org.thisisthepy.compose.window.graalvm.windows.Win32MediaControls

// The native image's way to the Windows media transport controls: the Compose fork's
// `Win32MediaControls` in graalvm-windows, over the same C the Kotlin/Native renderer calls
// by symbol name. That object is internal to the fork's window layer, so this file is the
// only one that names it.
//
// Kept out of the renderer's shared sources for the reason the windows beside it are: a
// development run on a JVM must never load a GraalVM type.

private object GraalMediaTransportCalls : MediaTransportCalls {
    override fun start(): Boolean = Win32MediaControls.start()

    override fun update(title: String, playing: Boolean, positionMs: Long, durationMs: Long, rate: Double) =
        Win32MediaControls.update(title, playing, positionMs, durationMs, rate)

    override fun clear() = Win32MediaControls.clear()

    override fun drain(onPress: (kind: Int, value: Long) -> Unit) = Win32MediaControls.drain(onPress)
}

/**
 * Installs the media keys and the Now Playing flyout. The wake that asks for a frame when a
 * key is pressed is registered by the C entry point, which starts the isolate's thread.
 */
internal fun installWin32MediaTransport() {
    WindowsMediaSession.install(GraalMediaTransportCalls)
}

/**
 * Tells the media players what the window's hidden and shown events say: minimised or behind
 * a locked session is hidden, and a player that did not ask to play in the background pauses.
 */
internal fun receiveWin32Visibility(window: Any, event: WindowEvent) {
    when {
        event.isWindowHidden -> WindowsMediaSession.visibility.hidden(window)
        event.isWindowShown -> WindowsMediaSession.visibility.shown(window)
    }
}
