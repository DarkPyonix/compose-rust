package dev.darkpyonix.composerust.ui.platform

/**
 * macOS has no audio session to choose; a player is always heard. Nor does it have a
 * background that stops playback: a hidden application, or one whose windows are all
 * minimised, keeps playing, so a macOS player watches no lifecycle.
 */
internal fun appleActivatePlaybackSession() {}
