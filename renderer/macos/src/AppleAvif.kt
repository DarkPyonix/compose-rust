package dev.darkpyonix.composerust.ui.node

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import kotlinx.cinterop.UByteVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.usePinned
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo
import platform.CoreFoundation.CFDataCreate
import platform.CoreFoundation.CFRelease
import platform.CoreGraphics.CGBitmapContextCreate
import platform.CoreGraphics.CGColorSpaceCreateWithName
import platform.CoreGraphics.CGColorSpaceRelease
import platform.CoreGraphics.CGContextDrawImage
import platform.CoreGraphics.CGContextRelease
import platform.CoreGraphics.CGImageAlphaInfo
import platform.CoreGraphics.CGImageGetHeight
import platform.CoreGraphics.CGImageGetWidth
import platform.CoreGraphics.CGImageRelease
import platform.CoreGraphics.CGRectMake
import platform.CoreGraphics.kCGColorSpaceSRGB
import platform.ImageIO.CGImageSourceCreateImageAtIndex
import platform.ImageIO.CGImageSourceCreateWithData

/**
 * Installs ImageIO as the AVIF decoder, on macOS and iOS.
 *
 * ImageIO reads AVIF from macOS 13 and iOS 16. An older system has the same calls and
 * answers no picture, and the renderer then reads it with the decoder it carries
 * (`installNativeAvif`), so the same file draws on every version.
 *
 * One file for both: `ios/src/AppleAvif.kt` is a link to this one.
 */
internal fun installAppleAvif() {
    platformAvifDecoder = ::decodeWithImageIO
}

private fun decodeWithImageIO(bytes: ByteArray): ImageBitmap? {
    if (bytes.isEmpty()) return null
    val data = bytes.usePinned { pinned ->
        CFDataCreate(null, pinned.addressOf(0).reinterpret<UByteVar>(), bytes.size.convert())
    } ?: return null
    try {
        val source = CGImageSourceCreateWithData(data, null) ?: return null
        try {
            val image = CGImageSourceCreateImageAtIndex(source, 0u, null) ?: return null
            try {
                val width = CGImageGetWidth(image).toInt()
                val height = CGImageGetHeight(image).toInt()
                if (width <= 0 || height <= 0) return null
                val rowBytes = width * 4
                val pixels = ByteArray(rowBytes * height)
                val space = CGColorSpaceCreateWithName(kCGColorSpaceSRGB) ?: return null
                try {
                    pixels.usePinned { pinned ->
                        val context = CGBitmapContextCreate(
                            pinned.addressOf(0),
                            width.convert(),
                            height.convert(),
                            8u,
                            rowBytes.convert(),
                            space,
                            CGImageAlphaInfo.kCGImageAlphaPremultipliedLast.value,
                        ) ?: return null
                        try {
                            CGContextDrawImage(
                                context,
                                CGRectMake(0.0, 0.0, width.toDouble(), height.toDouble()),
                                image,
                            )
                        } finally {
                            CGContextRelease(context)
                        }
                    }
                } finally {
                    CGColorSpaceRelease(space)
                }
                return Image.makeRaster(
                    ImageInfo(width, height, ColorType.RGBA_8888, ColorAlphaType.PREMUL),
                    pixels,
                    rowBytes,
                ).toComposeImageBitmap()
            } finally {
                CGImageRelease(image)
            }
        } finally {
            CFRelease(source)
        }
    } finally {
        CFRelease(data)
    }
}
