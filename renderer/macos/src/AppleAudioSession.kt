package dev.darkpyonix.composerust.ui.platform

import dev.darkpyonix.composerust.foundation.MediaPlatform
import platform.AppKit.NSApplicationDidHideNotification
import platform.AppKit.NSApplicationDidUnhideNotification
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSOperationQueue

/** macOS has no audio session to choose; a player is always heard. */
internal fun appleActivatePlaybackSession() {}

/**
 * The background on macOS is a hidden application: a player that did not ask to keep
 * playing pauses when the application is hidden.
 */
internal fun observeAppleMediaLifecycle() {
    val center = NSNotificationCenter.defaultCenter
    center.addObserverForName(NSApplicationDidHideNotification, null, NSOperationQueue.mainQueue) { _ ->
        MediaPlatform.enteredBackground()
    }
    center.addObserverForName(NSApplicationDidUnhideNotification, null, NSOperationQueue.mainQueue) { _ ->
        MediaPlatform.enteredForeground()
    }
}
