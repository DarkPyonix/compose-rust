package dev.darkpyonix.composerust.foundation

// Android builds against Google's foundation, which does not open how far a wheel event scrolls
// a container or when a run of wheel events stops; the desktop's copy of this file reads them
// from the Compose fork. Without them a wheel past a container's edge reaches no PostScroll on
// Android and a wheel run sends no Settled, rather than a guess of the renderer's own that would
// move a pull at another speed from the scroll before it. Touch and trackpad are not affected.
internal val wheelScrollRule: WheelScrollRule? = null
