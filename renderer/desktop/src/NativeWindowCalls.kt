@file:JvmName("NativeWindowCalls")

package dev.darkpyonix.composerust.ui.platform

import androidx.compose.ui.graphics.asSkiaBitmap
import org.graalvm.nativeimage.UnmanagedMemory
import org.graalvm.nativeimage.c.function.CFunction
import org.graalvm.nativeimage.c.type.CCharPointer
import org.graalvm.nativeimage.c.type.CTypeConversion
import org.graalvm.word.Pointer

// The few calls into a window's C that the Compose half makes and the fork's window modules do
// not wrap: the caret for the input method, what the application's own caption buttons do, the
// hand-off of a drag to the window manager, and a paste the window is holding. The C symbols are
// the ones the fork's `x11_window.c`, `appkit_window.m` and `win32_window.c` all define, so these
// are declared once here. The Win32 and X11 loops reach the clipboard and the icon through these
// rather than through the AppKit module's wrappers, so their images name nothing of that module.

@CFunction("dxc_native_set_ime_spot")
private external fun setImeSpot(x: Float, y: Float)

@CFunction("dxc_native_window_action")
private external fun windowAction(action: Int)

@CFunction("dxc_native_window_begin_drag")
private external fun beginWindowDrag(edge: Int)

@CFunction("dxc_native_clipboard_read")
private external fun clipboardRead(out: Pointer?, capacity: Int): Int

@CFunction("dxc_native_clipboard_write")
private external fun clipboardWrite(text: CCharPointer?)

@CFunction("dxc_native_set_icon")
private external fun setIcon(rgba: CCharPointer?, width: Int, height: Int)

/** The most text a paste reads from the window's clipboard, in UTF-8 bytes. */
private const val CLIPBOARD_BYTES = 4 * 1024 * 1024

/** What is on the window's clipboard, or empty where it holds something that is not text. */
internal fun readNativeClipboard(): String {
    val buffer = UnmanagedMemory.malloc<Pointer>(CLIPBOARD_BYTES)
    try {
        val length = clipboardRead(buffer, CLIPBOARD_BYTES)
        if (length <= 0) return ""
        val bytes = ByteArray(length)
        for (index in 0 until length) {
            bytes[index] = buffer.readByte(index)
        }
        return String(bytes, Charsets.UTF_8)
    } finally {
        UnmanagedMemory.free(buffer)
    }
}

/** Puts text on the window's clipboard, replacing what was there. */
internal fun writeNativeClipboard(text: String) {
    val holder = CTypeConversion.toCString(text)
    try {
        clipboardWrite(holder.get())
    } finally {
        holder.close()
    }
}

/** Puts premultiplied RGBA pixels, row after row, on the application as its icon. */
private fun setNativeIcon(rgba: ByteArray, width: Int, height: Int) {
    val holder = CTypeConversion.toCBytes(rgba)
    try {
        setIcon(holder.get(), width, height)
    } finally {
        holder.close()
    }
}

/** Tells the window where the caret is, so the input method's candidates open beside it. */
internal fun reportCaret(textInput: NativeTextInput) {
    val spot = textInput.caretSpot() ?: return
    if (spot == lastCaret) return
    lastCaret = spot
    setImeSpot(spot.x, spot.y)
}

private var lastCaret: androidx.compose.ui.geometry.Offset? = null

/** Brings the window forward. Safe from any thread: it is a request the window acts on in its next turn. */
internal fun bringNativeWindowToFront() = windowAction(3)

/** What a button of the application's own caption does to the window. */
internal fun nativeWindowActions() = dev.darkpyonix.composerust.runtime.WindowActions(
    minimise = { windowAction(0) },
    maximise = { windowAction(1) },
    close = { windowAction(2) },
)

/**
 * Hands the move or the resize of an undecorated window to the window manager, which does
 * it better than a drag measured here could: 0 moves, and 1 to 8 pull the edge or corner
 * [WindowEdge] names.
 */
internal fun beginNativeWindowDrag(edge: Int) = beginWindowDrag(edge)

/**
 * Puts the picture the application named on the window, once the asset has arrived.
 *
 * Asked each frame until it is there, because the id is known from the first batch and the
 * bitmap a little later. Answers true once it has been put on, so the caller can stop.
 */
internal fun applyNamedIcon(host: dev.darkpyonix.composerust.runtime.ComposeRustHost, id: Int): Boolean {
    if (id == 0) return true
    val raster = host.table.assets.asset(id) as? dev.darkpyonix.composerust.ui.node.Asset.Raster
        ?: return false
    iconPixels(raster.bitmap)?.let { (pixels, width, height) ->
        setNativeIcon(pixels, width, height)
    }
    return true
}

/** The pixels [setNativeIcon] takes, from a picture Compose holds. */
internal fun iconPixels(picture: androidx.compose.ui.graphics.ImageBitmap): Triple<ByteArray, Int, Int>? {
    val bitmap = picture.asSkiaBitmap()
    val info = org.jetbrains.skia.ImageInfo(
        bitmap.width,
        bitmap.height,
        org.jetbrains.skia.ColorType.RGBA_8888,
        org.jetbrains.skia.ColorAlphaType.PREMUL,
    )
    val pixels = bitmap.readPixels(info, info.minRowBytes) ?: return null
    return Triple(pixels, bitmap.width, bitmap.height)
}
