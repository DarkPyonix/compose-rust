package dev.darkpyonix.composerust.ui.platform

import org.thisisthepy.compose.window.NativeViews
import org.thisisthepy.compose.window.graalvm.macos.NativeWindow

// The one place the GraalVM macOS window's platform view slot is reached. Everything else
// goes through PlatformNativeViewWindow, the same as the X11 window.
//
// The pinned fork's `NativeWindow` has no `nativeViews` member yet, so this extension
// answers null and the window refuses every view. A member of the same name in the fork
// wins over this extension wherever `window.nativeViews` is written, so moving the pin to
// a fork that has the member lights the slot up without touching the call site; the
// compiler then warns that the extension is shadowed, which is the cue to delete it.
internal val NativeWindow.nativeViews: NativeViews? get() = null

/**
 * Whether the GraalVM macOS window places platform views, known before the window opens.
 *
 * The Host is started before there is a window (the window is made from the first batch),
 * and that first batch may already attach a view, so the answer cannot wait for the window.
 * It follows the fork the renderer is built against: false while its `NativeWindow` has no
 * slot, true once it does. Once the window opens, its own answer replaces this one.
 */
internal const val APPKIT_WINDOW_HAS_SLOTS: Boolean = false
