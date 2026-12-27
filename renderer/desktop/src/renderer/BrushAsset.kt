package dev.darkpyonix.composerust.ui.node

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.ImageShader
import androidx.compose.ui.graphics.Matrix
import androidx.compose.ui.graphics.Shader
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.unit.IntSize

// The brush layout, which is this project's own and not a file format. A kind, a stop
// count, a tile mode, two bytes of padding, four coordinates, and then one eight byte
// record per stop. Nothing is skipped for a brush that does not use a coordinate, so the
// stops start at the same place whatever the kind is and a short buffer cannot walk a
// reader off the end.

private const val HEADER_LENGTH = 24
private const val STOP_LENGTH = 8

private const val KIND_LINEAR = 1
private const val KIND_RADIAL = 2
private const val KIND_IMAGE = 3

/**
 * A brush read from a registration, or null where the bytes are not one.
 *
 * [imageOf] answers what a picture id was registered as, because an image brush names one
 * that was registered separately: the picture is a picture in its own right and may also
 * be drawn as one.
 *
 * [report] hears about a field that could not be honoured in a brush that is still drawn,
 * such as a vertical radius that is negative or not a number: the brush is drawn as the
 * circle it would be without one, and the report says why.
 */
internal fun decodeBrushAsset(
    bytes: ByteArray,
    report: (String) -> Unit = {},
    imageOf: (Int) -> Asset?,
): Brush? {
    if (bytes.size < HEADER_LENGTH) return null
    val kind = bytes.u16(0)
    val stopCount = bytes.u16(2)
    if (bytes.size != HEADER_LENGTH + stopCount * STOP_LENGTH) return null
    val tile = tileMode(bytes.u16(4)) ?: return null
    val coordinates = FloatArray(4) { Float.fromBits(bytes.i32(8 + 4 * it)) }

    if (kind == KIND_IMAGE) {
        // The picture's id rides in the first coordinate's bits, which is where the Host
        // put it rather than giving the image case a second layout to read.
        val picture = imageOf(coordinates[0].toRawBits()) as? Asset.Raster ?: return null
        // A tile is as large as the picture is, so a large one is read whole for it.
        val pixels = if (picture.large == null) picture.bitmap else picture.large.whole() ?: return null
        return ImageBrush(pixels, tile, picture.size)
    }

    val stops = Array(stopCount) { index ->
        val at = Float.fromBits(bytes.i32(HEADER_LENGTH + index * STOP_LENGTH))
        val argb = bytes.i32(HEADER_LENGTH + index * STOP_LENGTH + 4)
        at to Color(argb)
    }
    // A gradient with nothing in it is not a fill. Reported rather than drawn as black.
    if (stops.isEmpty()) return null

    if (kind == KIND_RADIAL) {
        // The fourth coordinate is the vertical radius: zero is a circle, above zero an
        // ellipse. A radius that is negative or not a number has no ellipse to draw.
        val radiusY = coordinates[3]
        if (radiusY.isNaN() || radiusY < 0f) {
            report("a radial brush's vertical radius must be zero or more, not $radiusY; it is drawn as a circle")
            coordinates[3] = 0f
        }
    }

    return when (kind) {
        KIND_LINEAR -> FractionalGradient(stops, coordinates, tile, radial = false)
        KIND_RADIAL -> FractionalGradient(stops, coordinates, tile, radial = true)
        else -> null
    }
}

// Read by hand rather than through a byte buffer: this file is compiled for the browser
// and for Kotlin/Native as well, and neither has one.
private fun ByteArray.u16(at: Int): Int =
    (this[at].toInt() and 0xff) or ((this[at + 1].toInt() and 0xff) shl 8)

private fun ByteArray.i32(at: Int): Int =
    (this[at].toInt() and 0xff) or
        ((this[at + 1].toInt() and 0xff) shl 8) or
        ((this[at + 2].toInt() and 0xff) shl 16) or
        ((this[at + 3].toInt() and 0xff) shl 24)

private fun tileMode(tag: Int): TileMode? = when (tag) {
    1 -> TileMode.Clamp
    2 -> TileMode.Repeated
    3 -> TileMode.Mirror
    else -> null
}

/**
 * A registered picture as a fill, tiled the way the brush says. The picture is kept, not
 * only its shader, so a mask can size and place copies of it the way CSS `mask-size` and
 * `mask-repeat` do, which a shader that tiles from the corner at the picture's own size
 * cannot.
 *
 * [tileSize] is the size of one copy, the picture's own: a bitmap with fewer pixels than its
 * file is drawn larger by as much.
 */
internal class ImageBrush(
    val bitmap: ImageBitmap,
    private val tile: TileMode,
    val tileSize: IntSize = IntSize(bitmap.width, bitmap.height),
) : ShaderBrush() {
    init {
        if (tileSize.width != bitmap.width || tileSize.height != bitmap.height) {
            transform = Matrix().apply {
                scale(tileSize.width.toFloat() / bitmap.width, tileSize.height.toFloat() / bitmap.height)
            }
        }
    }

    override fun createShader(size: Size): Shader = ImageShader(bitmap, tile, tile)

    override fun equals(other: Any?): Boolean =
        other is ImageBrush && other.bitmap == bitmap && other.tile == tile && other.tileSize == tileSize

    override fun hashCode(): Int = 31 * (31 * bitmap.hashCode() + tile.hashCode()) + tileSize.hashCode()
}

/**
 * A gradient described in fractions of whatever it ends up filling.
 *
 * Fractions and not pixels, because nothing on the Host's side knows how large anything
 * ended up, and a gradient given in pixels is a gradient that looks right at one size. A
 * ShaderBrush is handed the measured area, which is the one place the two meet.
 */
private class FractionalGradient(
    private val stops: Array<Pair<Float, Color>>,
    private val coordinates: FloatArray,
    private val tile: TileMode,
    private val radial: Boolean,
) : ShaderBrush() {

    override fun createShader(size: Size): Shader = if (radial) {
        val center = Offset(coordinates[0] * size.width, coordinates[1] * size.height)
        // Of the larger side, so a circle stays a circle in a wide surface. The vertical
        // radius of an ellipse is measured the same way.
        val side = maxOf(size.width, size.height)
        val radius = coordinates[2] * side
        val radiusY = coordinates[3] * side
        if (radiusY > 0f && radius > 0f && radiusY != radius) {
            ellipticalRadialShader(
                center = center,
                radiusX = radius,
                radiusY = radiusY,
                colors = stops.map { it.second },
                colorStops = stops.map { it.first },
                tileMode = tile,
            )
        } else {
            androidx.compose.ui.graphics.RadialGradientShader(
                center = center,
                radius = radius,
                colors = stops.map { it.second },
                colorStops = stops.map { it.first },
                tileMode = tile,
            )
        }
    } else {
        androidx.compose.ui.graphics.LinearGradientShader(
            from = Offset(coordinates[0] * size.width, coordinates[1] * size.height),
            to = Offset(coordinates[2] * size.width, coordinates[3] * size.height),
            colors = stops.map { it.second },
            colorStops = stops.map { it.first },
            tileMode = tile,
        )
    }
}
