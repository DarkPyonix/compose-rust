@file:JvmName("GraalAvifCalls")

package dev.darkpyonix.composerust.ui.platform

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import dev.darkpyonix.composerust.ui.node.bundledAvifDecoder
import dev.darkpyonix.composerust.ui.node.platformAvifDecoder
import org.graalvm.nativeimage.PinnedObject
import org.graalvm.nativeimage.StackValue
import org.graalvm.nativeimage.c.function.CFunction
import org.graalvm.nativeimage.c.type.CCharPointer
import org.graalvm.nativeimage.c.type.CCharPointerPointer
import org.graalvm.nativeimage.c.type.CIntPointer
import org.graalvm.nativeimage.c.type.CTypeConversion
import org.graalvm.word.WordFactory
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo

// The AVIF decoders of a GraalVM native image: the libavif and dav1d every desktop image
// links (`c/dxc_avif.c`), and on Windows the system's WIC (`windows/native/dxc_wic_avif.c`).
// Reached through `c/dxc_avif_graal.c`, which defines the slots those objects register into
// and wraps them in functions a @CFunction can name.
//
// In its own file and kept out of the renderer's shared sources for the reason the windows
// beside it are: a development run on a JVM must never load a GraalVM type. That run installs
// nothing, and an AVIF there is reported unreadable with the reason the asset cache gives.

@CFunction("dxc_avif_graal_has_bundled")
private external fun hasBundled(): Int

@CFunction("dxc_avif_graal_decode")
private external fun decodeBundled(
    data: CCharPointer?,
    size: Int,
    width: CIntPointer?,
    height: CIntPointer?,
    rgba: CCharPointerPointer?,
): Int

@CFunction("dxc_avif_graal_free")
private external fun freeBundled(rgba: CCharPointer?)

@CFunction("dxc_avif_graal_has_system")
private external fun hasSystem(): Int

@CFunction("dxc_avif_graal_decode_system")
private external fun decodeSystem(
    data: CCharPointer?,
    size: Int,
    width: CIntPointer?,
    height: CIntPointer?,
    rgba: CCharPointerPointer?,
): Int

@CFunction("dxc_avif_graal_free_system")
private external fun freeSystem(rgba: CCharPointer?)

/** Installs the decoders this image was linked with. Called once, from the image's entry. */
internal fun installGraalAvif() {
    if (hasSystem() != 0) platformAvifDecoder = { bytes -> decodeThroughC(bytes, system = true) }
    if (hasBundled() != 0) bundledAvifDecoder = { bytes -> decodeThroughC(bytes, system = false) }
}

private fun decodeThroughC(bytes: ByteArray, system: Boolean): ImageBitmap? {
    if (bytes.isEmpty()) return null
    val width = StackValue.get(CIntPointer::class.java)
    val height = StackValue.get(CIntPointer::class.java)
    val rgba = StackValue.get(CCharPointerPointer::class.java)
    rgba.write(WordFactory.nullPointer())
    val status = PinnedObject.create(bytes).use { pinned ->
        val data = pinned.addressOfArrayElement<CCharPointer>(0)
        if (system) {
            decodeSystem(data, bytes.size, width, height, rgba)
        } else {
            decodeBundled(data, bytes.size, width, height, rgba)
        }
    }
    val pixels = rgba.read()
    if (pixels.isNull) return null
    try {
        if (status != 0) return null
        val w = width.read()
        val h = height.read()
        if (w <= 0 || h <= 0 || w.toLong() * h * 4 > Int.MAX_VALUE) return null
        val copied = ByteArray(w * h * 4)
        CTypeConversion.asByteBuffer(pixels, copied.size).get(copied)
        return Image.makeRaster(
            ImageInfo(w, h, ColorType.RGBA_8888, ColorAlphaType.UNPREMUL),
            copied,
            w * 4,
        ).toComposeImageBitmap()
    } finally {
        if (system) freeSystem(pixels) else freeBundled(pixels)
    }
}
