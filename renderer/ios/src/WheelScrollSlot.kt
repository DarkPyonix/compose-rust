package dev.darkpyonix.composerust.foundation

// iOS builds against JetBrains' Compose, not the fork, so it has no `mouseWheelScrollDelta` or
// `MouseWheelScrollRun`; the desktop's copy of this file reads them from the fork. iOS has no
// mouse wheel to pull past an edge with, and its touch and trackpad scrolls reach nested scroll
// through Compose's own drag path, so nothing goes missing here.
internal val wheelScrollRule: WheelScrollRule? = null
