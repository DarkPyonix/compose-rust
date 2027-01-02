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

/**
 * A decoded picture whose Skia image is a view of memory the player lent.
 *
 * Nothing copies the eight megabytes of a 1080p picture, so the memory has to outlive every
 * reader of it; [giveBack] hands it to the player again, once, when nothing reads it any more.
 * It is drawn straight to Skia's canvas, because an `ImageBitmap` of it would be a copy.
 */
internal class LentMediaFrame(private val image: Image, private val giveBack: () -> Unit) : MediaFrame {
    override val width: Int = image.width
    override val height: Int = image.height
    private var seenUnused = false

    /** Whether this object holds the only reference to the image: no picture draws it. */
    private val unused: Boolean get() = image.refCount == 1

    /** The player has a newer frame, or is gone: the memory goes back once nothing draws this. */
    fun retire() {
        retired += this
    }

    override fun DrawScope.draw(dstOffset: IntOffset, dstSize: IntSize) = drawPicture(image, dstOffset, dstSize)

    override fun toImageBitmap(): ImageBitmap = image.toComposeImageBitmap()

    private fun free() {
        image.close()
        giveBack()
    }

    companion object {
        /** Frames no player shows any more, whose memory is not given back yet. */
        private val retired = ArrayList<LentMediaFrame>()

        /** How many frames wait to give their memory back. */
        val waiting: Int get() = retired.size

        /**
         * Gives back the memory of the retired frames nothing draws any more.
         *
         * Two things read it: the recorded pictures that hold the image, and the upload Skia
         * makes of it when one of them is drawn. The image's reference count says when the
         * pictures have let go. The upload is made in the pass that draws the picture, before
         * the next frame begins, so a frame seen unused is freed on the call after, never on
         * the same one. Called whenever a player asks for a frame and when one is released; the
         * last frames of the last player wait here until the next player's first frame.
         */
        fun freeUnused() {
            val each = retired.iterator()
            while (each.hasNext()) {
                val frame = each.next()
                if (frame.seenUnused) {
                    frame.free()
                    each.remove()
                } else if (frame.unused) {
                    frame.seenUnused = true
                }
            }
        }
    }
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
