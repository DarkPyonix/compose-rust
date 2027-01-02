@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package dev.darkpyonix.composerust.ui.platform

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo

/**
 * The browser's AVIF decoder, which the renderer reads AVIF with on the web.
 *
 * Every browser that runs this renderer (it needs WebAssembly garbage collection) reads
 * AVIF, so the web carries no decoder of its own. The browser decodes in the background
 * and answers later: the registration returns at once, the picture draws when the answer
 * comes, and one the browser cannot read is reported then. This is inside the renderer,
 * not on a boundary call, and no Host call waits for it.
 */
internal fun installWebAvif() {
    dev.darkpyonix.composerust.ui.node.laterAvifDecoder = { bytes, answer ->
        val encoded = newBytes(bytes.size)
        for (index in bytes.indices) setByte(encoded, index, bytes[index].toInt() and 0xFF)
        decodeAvif(
            encoded,
            // Pixels no picture can be made of are a file that cannot be read, like any other.
            { width, height, rgba -> answer(runCatching { picture(width, height, rgba) }.getOrNull()) },
            { answer(null) },
        )
    }
}

private fun picture(width: Int, height: Int, rgba: JsAny): ImageBitmap? {
    if (width <= 0 || height <= 0) return null
    val pixels = ByteArray(width * height * 4)
    for (index in pixels.indices) pixels[index] = byteAt(rgba, index).toByte()
    return Image.makeRaster(
        ImageInfo(width, height, ColorType.RGBA_8888, ColorAlphaType.UNPREMUL),
        pixels,
        width * 4,
    ).toComposeImageBitmap()
}

// The file as a blob the browser decodes, drawn onto a canvas of its own size and read back
// as RGBA. `premultiplyAlpha: 'none'` keeps the colours of translucent pixels as the file
// has them. Exactly one of the two callbacks is called, whichever step fails; what a callback
// itself throws is not an answer about the file, so both are called outside the try.
@Suppress("UNUSED_PARAMETER")
private fun decodeAvif(
    bytes: JsAny,
    done: (Int, Int, JsAny) -> Unit,
    failed: () -> Unit,
): Unit = js(
    """{
    try {
        createImageBitmap(new Blob([bytes], { type: 'image/avif' }), { premultiplyAlpha: 'none' })
            .then(function (bitmap) {
                var data = null;
                try {
                    var canvas = new OffscreenCanvas(bitmap.width, bitmap.height);
                    var context = canvas.getContext('2d');
                    context.drawImage(bitmap, 0, 0);
                    data = context.getImageData(0, 0, bitmap.width, bitmap.height);
                } catch (error) {
                    data = null;
                }
                bitmap.close();
                if (data) done(data.width, data.height, data.data); else failed();
            }, function () { failed(); });
    } catch (error) {
        failed();
    }
}""",
)

@Suppress("UNUSED_PARAMETER")
private fun byteAt(array: JsAny, index: Int): Int = js("array[index]")

@Suppress("UNUSED_PARAMETER")
private fun newBytes(length: Int): JsAny = js("new Uint8Array(length)")

@Suppress("UNUSED_PARAMETER")
private fun setByte(array: JsAny, index: Int, value: Int): Unit = js("{ array[index] = value; }")
