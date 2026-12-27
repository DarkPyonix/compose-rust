@file:OptIn(androidx.compose.ui.InternalComposeUiApi::class)

package dev.darkpyonix.composerust.ui.platform

import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.asComposeCanvas
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntSize
import dev.darkpyonix.composerust.ui.SceneFrames
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorSpace
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.ImageInfo
import org.jetbrains.skia.Surface

// One picture of a scene without a window, a graphics device or a display: the scene a window
// draws, drawn into memory by Skia's raster backend. Time is counted, not measured, so the same
// content gives the same picture on every run.

/** How far the clock moves between two frames. */
internal const val OFFSCREEN_STEP_MILLIS = 16L

/** Where a scene that never comes to rest is drawn. */
internal const val OFFSCREEN_LIMIT_MILLIS = 10_000L

/**
 * A drawn picture: [pixels] are rows of red, green, blue and alpha, eight bits each and not
 * multiplied by the alpha. It was drawn at [atMillis]; [settled] is false where the scene was
 * still moving when the limit was reached.
 */
internal class OffscreenFrame(
    val width: Int,
    val height: Int,
    val pixels: ByteArray,
    val atMillis: Long,
    val settled: Boolean,
)

/**
 * Draws [content] in [width] by [height] pixels at [scale] pixels a dp. With [atMillis] it draws
 * that moment. Without, the clock runs until nothing in the scene moves any more, and to
 * [OFFSCREEN_LIMIT_MILLIS] at most. A wait for a time (`delay`) runs on the same clock, but does
 * not keep it going: a blinking light that waits half a second between two looks is at rest.
 *
 * [runMainWork] runs what was sent to the platform's main dispatcher, before each frame, where a
 * window's loop would have run it.
 */
internal fun drawOffscreen(
    width: Int,
    height: Int,
    scale: Float,
    atMillis: Long? = null,
    runMainWork: () -> Unit = {},
    content: @Composable () -> Unit,
): OffscreenFrame {
    require(width > 0 && height > 0) { "a picture of $width by $height pixels" }
    require(scale.isFinite() && scale > 0f) { "a scale of $scale" }
    require(atMillis == null || atMillis >= 0) { "a picture at $atMillis ms" }
    val info = ImageInfo(width, height, ColorType.RGBA_8888, ColorAlphaType.PREMUL, ColorSpace.sRGB)
    val surface = Surface.makeRaster(info)
    val clock = OffscreenClock()
    val frames = SceneFrames(work = clock, density = Density(scale), size = IntSize(width, height))
    try {
        frames.scene.setContent(content = content)
        val canvas = surface.canvas.asComposeCanvas()
        fun draw(millis: Long) {
            clock.advanceTo(millis)
            runMainWork()
            surface.canvas.clear(0)
            frames.render(canvas, millis * 1_000_000L)
        }
        var now = 0L
        draw(now)
        // The first pass measures the picture, and what reads the size, such as the window's
        // class, composes again. No time passes in between: this is still the same moment, and
        // a tree with nothing moving is at rest in it.
        if (frames.needsFrame()) draw(now)
        val end = atMillis ?: OFFSCREEN_LIMIT_MILLIS
        while (now < end && (atMillis != null || frames.needsFrame())) {
            now = minOf(now + OFFSCREEN_STEP_MILLIS, end)
            draw(now)
        }
        val bitmap = Bitmap()
        try {
            bitmap.allocPixels(info.withColorAlphaType(ColorAlphaType.UNPREMUL))
            check(surface.readPixels(bitmap, 0, 0)) { "the picture could not be read back" }
            val pixels = checkNotNull(bitmap.readPixels()) { "the picture has no pixels" }
            return OffscreenFrame(width, height, pixels, now, settled = atMillis != null || !frames.needsFrame())
        } finally {
            bitmap.close()
        }
    } finally {
        frames.close()
        surface.close()
    }
}
