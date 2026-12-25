package dev.darkpyonix.composerust.ui.node

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.CPointerVar
import kotlinx.cinterop.UByteVar
import kotlinx.cinterop.UIntVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.readBytes
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo
import renderer_avif.dxc_avif_decode_bundled
import renderer_avif.dxc_avif_decode_system
import renderer_avif.dxc_avif_free_bundled
import renderer_avif.dxc_avif_free_system
import renderer_avif.dxc_avif_has_bundled
import renderer_avif.dxc_avif_has_system

/**
 * Installs the AVIF decoders written in C that this renderer was linked with.
 *
 * The bundled one (libavif with dav1d) is in every Kotlin/Native renderer a build script
 * produces, for the systems that cannot read AVIF themselves. The system one is Windows'
 * WIC. A module's own test executable links neither, and installs nothing.
 *
 * Kotlin/Native only: the slots are C, so this file is linked into the macOS, iOS, Linux
 * and Windows modules and not into the web or Android ones.
 */
internal fun installNativeAvif() {
    if (dxc_avif_has_system() != 0) {
        platformAvifDecoder = { bytes -> decodeThroughSlot(bytes, system = true) }
    }
    if (dxc_avif_has_bundled() != 0) {
        bundledAvifDecoder = { bytes -> decodeThroughSlot(bytes, system = false) }
    }
}

private fun decodeThroughSlot(bytes: ByteArray, system: Boolean): ImageBitmap? {
    if (bytes.isEmpty()) return null
    return memScoped {
        val width = alloc<UIntVar>()
        val height = alloc<UIntVar>()
        val rgba = alloc<CPointerVar<UByteVar>>()
        val status = bytes.usePinned { pinned ->
            val data = pinned.addressOf(0).reinterpret<UByteVar>()
            if (system) {
                dxc_avif_decode_system(data, bytes.size.convert(), width.ptr, height.ptr, rgba.ptr)
            } else {
                dxc_avif_decode_bundled(data, bytes.size.convert(), width.ptr, height.ptr, rgba.ptr)
            }
        }
        val pixels: CPointer<UByteVar> = rgba.value ?: return@memScoped null
        try {
            if (status != 0) return@memScoped null
            val w = width.value.toInt()
            val h = height.value.toInt()
            if (w <= 0 || h <= 0) return@memScoped null
            val copied = pixels.readBytes(w * h * 4)
            Image.makeRaster(ImageInfo(w, h, ColorType.RGBA_8888, ColorAlphaType.UNPREMUL), copied, w * 4)
                .toComposeImageBitmap()
        } finally {
            if (system) dxc_avif_free_system(pixels) else dxc_avif_free_bundled(pixels)
        }
    }
}
