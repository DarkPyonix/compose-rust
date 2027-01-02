@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package dev.darkpyonix.composerust.ui.platform

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asSkiaBitmap
import dev.darkpyonix.composerust.runtime.ComposeRustHost
import dev.darkpyonix.composerust.ui.node.Asset
import kotlinx.cinterop.UByteVar
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.set
import kotlinx.coroutines.delay
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.ImageInfo
import org.thisisthepy.compose.window.DockIcon
import org.thisisthepy.compose.window.windows.c.dxc_native_set_icon

// The window's icon on Windows: the caption, the task bar and Alt+Tab. The asset the
// application named (SetWindow.icon, or a Window node's WindowIcon) arrives a little after the
// batch that names it, so it is looked for until it is there, through the window module's
// DockIcon as on macOS.

/** An icon's picture: unpadded RGBA rows, premultiplied as the window module takes them. */
private class IconPixels(val rgba: ByteArray, val width: Int, val height: Int)

/** The pixels of [picture], or null while they cannot be read. */
private fun iconPixels(picture: ImageBitmap): IconPixels? {
    val bitmap = picture.asSkiaBitmap()
    val info = ImageInfo(bitmap.width, bitmap.height, ColorType.RGBA_8888, ColorAlphaType.PREMUL)
    val rgba = bitmap.readPixels(info, info.minRowBytes) ?: return null
    return IconPixels(rgba, bitmap.width, bitmap.height)
}

/** Puts [picture] on [window], which wears it at the sizes Windows asks for. */
private fun applyWindowsIcon(window: Win32Window, picture: IconPixels) {
    window.select()
    memScoped {
        val bytes = allocArray<UByteVar>(picture.rgba.size)
        for (index in picture.rgba.indices) bytes[index] = picture.rgba[index].toUByte()
        dxc_native_set_icon(bytes, picture.width, picture.height)
    }
}

/**
 * Looks for asset [assetId] until it is there and its pixels can be read, and puts it on [window]
 * once. Nothing for 0, the application naming no icon.
 */
@Composable
internal fun WindowsIconEffect(host: ComposeRustHost, window: Win32Window, assetId: Int) {
    if (assetId == 0) return
    LaunchedEffect(window, assetId) {
        val icon = DockIcon(
            lookup = { id -> (host.table.assets.asset(id) as? Asset.Raster)?.bitmap?.let(::iconPixels) },
            apply = { picture -> applyWindowsIcon(window, picture) },
        )
        while (!icon.tryApply(assetId)) delay(100)
    }
}
