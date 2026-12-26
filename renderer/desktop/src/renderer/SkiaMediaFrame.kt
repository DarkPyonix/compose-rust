package dev.darkpyonix.composerust.foundation

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import org.jetbrains.skia.Image
import org.jetbrains.skia.Rect
import org.jetbrains.skia.SamplingMode

/**
 * A decoded picture that is a Skia image already, on every target that draws with Skia.
 *
 * It goes straight to Skia's canvas. Wrapping it in an `ImageBitmap` first would copy the
 * whole picture, eight megabytes for a 1080p one, and then draw the copy.
 */
internal class SkiaMediaFrame(private val image: Image) : MediaFrame {
    override val width: Int get() = image.width
    override val height: Int get() = image.height

    override fun DrawScope.draw(dstOffset: IntOffset, dstSize: IntSize) = drawPicture(image, dstOffset, dstSize)

    override fun toImageBitmap(): ImageBitmap = image.toComposeImageBitmap()

    /**
     * Lets the picture go without waiting for the garbage collector, which does not see how
     * large it is. Only for a frame nothing will draw again; what has been drawn already
     * holds the picture itself.
     */
    fun close() = image.close()
}

/** Draws the whole of [image] into the rectangle at [dstOffset] of [dstSize], copying nothing. */
internal fun DrawScope.drawPicture(image: Image, dstOffset: IntOffset, dstSize: IntSize) = drawIntoCanvas { canvas ->
    canvas.nativeCanvas.drawImageRect(
        image,
        Rect.makeWH(image.width.toFloat(), image.height.toFloat()),
        Rect.makeXYWH(dstOffset.x.toFloat(), dstOffset.y.toFloat(), dstSize.width.toFloat(), dstSize.height.toFloat()),
        SamplingMode.LINEAR,
        null,
        true,
    )
}
