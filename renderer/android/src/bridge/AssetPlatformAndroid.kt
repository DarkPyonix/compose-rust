package dev.darkpyonix.composerust.ui.node

import android.content.Context
import android.graphics.BitmapFactory
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.RadialGradientShader
import androidx.compose.ui.graphics.Shader
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.draw.CacheDrawScope
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.text.ExperimentalTextApi
import androidx.compose.ui.text.font.AndroidFont
import androidx.compose.ui.text.font.DeviceFontFamilyName
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontLoadingStrategy
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import java.io.File
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.graphics.drawable.Animatable2
import android.graphics.drawable.AnimatedImageDrawable
import android.graphics.drawable.Drawable
import android.os.Build
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import dev.darkpyonix.composerust.protocol.AssetKind
import dev.darkpyonix.composerust.protocol.ContentScale
import dev.darkpyonix.composerust.protocol.ImagePlayback
import java.nio.ByteBuffer
import kotlinx.coroutines.withContext
import org.aomedia.avif.android.AvifDecoder

/**
 * Reading pictures on Android, which draws through its own graphics stack rather than
 * through Skia directly.
 *
 * That stack has no SVG reader, so a vector is read by the renderer's own [SvgDocument],
 * which follows the rules Skia's SVG document draws by on the desktop and iOS. The same file
 * then draws the same picture on every platform, rather than an empty box here.
 */
typealias VectorDocument = SvgDocument

/** The picture in [bytes] with [least] pixels of a side, a power of two, made one, or more where Android could not draw it. */
internal fun decodeRasterAsset(bytes: ByteArray, least: Int = 1): ImageBitmap? {
    val header = headerOf(bytes) ?: return null
    return decodedToDraw(header.width, header.height, least) { sample ->
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
    }?.asImageBitmap()
}

/**
 * The most bytes a bitmap may take to be drawn. Android throws from the drawing of a larger
 * one, which nothing in the application can catch, so it would end the application. The limit
 * is 100 MB up to Android 10 and 150 MB or more in later versions; the lowest is used on all,
 * so a picture looks the same on every version.
 */
internal const val LARGEST_DRAWN_BYTES = 100 * 1024 * 1024

/** How many pixels of a side become one, a power of two, for a picture that size to be drawn. */
private fun sampleFor(width: Int, height: Int): Int {
    var sample = 1
    while ((width / sample).toLong() * (height / sample) * 4 > LARGEST_DRAWN_BYTES) sample *= 2
    return sample
}

/**
 * What [decode] reads of a picture of [width] by [height], with as few pixels left out as lets
 * Android draw it. Some pictures take more than the four bytes a pixel reckoned with, so what
 * came out is measured, and read again smaller where it is still too large.
 */
private inline fun decodedToDraw(width: Int, height: Int, least: Int = 1, decode: (sample: Int) -> Bitmap?): Bitmap? {
    var sample = maxOf(least, sampleFor(width, height))
    while (sample <= LARGEST_SAMPLE) {
        val bitmap = decode(sample) ?: return null
        if (bitmap.byteCount <= LARGEST_DRAWN_BYTES) return bitmap
        bitmap.recycle()
        sample *= 2
    }
    return null
}

private const val LARGEST_SAMPLE = 1 shl 16

/** The size a PNG, JPEG, WebP or GIF says it has, read without its pixels. */
private fun headerOf(bytes: ByteArray): IntSize? {
    val header = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, header)
    return if (header.outWidth > 0 && header.outHeight > 0) IntSize(header.outWidth, header.outHeight) else null
}

/** The size of the picture in [bytes] as it is drawn, read without its pixels. `BitmapFactory` does not turn a picture. */
internal fun rasterSizeOf(bytes: ByteArray): IntSize? = headerOf(bytes)

/** The size an AVIF says it has. libavif reads the address of the bytes, so they go in a buffer outside the heap. */
private fun avifHeaderOf(bytes: ByteArray): IntSize? {
    val encoded = ByteBuffer.allocateDirect(bytes.size).put(bytes)
    encoded.rewind()
    val info = AvifDecoder.Info()
    return if (AvifDecoder.getInfo(encoded, bytes.size, info)) IntSize(info.width, info.height) else null
}

/**
 * How many pixels the picture in [bytes] has, of which [bitmap] may hold fewer
 * ([decodedToDraw]). A decoder that turned the picture as its file asks has its sides the
 * other way round from the header.
 */
internal fun pixelSizeOf(kind: AssetKind, bytes: ByteArray, bitmap: ImageBitmap): IntSize {
    val decoded = IntSize(bitmap.width, bitmap.height)
    val header = (if (kind == AssetKind.Avif) avifHeaderOf(bytes) else headerOf(bytes)) ?: return decoded
    val turned = (header.width > header.height) != (decoded.width > decoded.height)
    return if (turned) IntSize(header.height, header.width) else header
}

/**
 * A GIF or a WebP with more than one frame, as a picture the renderer plays; null for one
 * with a single frame, which is read as a still.
 *
 * Android plays it with its own `AnimatedImageDrawable`, which decodes the next frame on the
 * render thread rather than on this one. That arrived in API 28. Before it there is no
 * animated decoder this renderer is willing to use (`android.graphics.Movie` is deprecated
 * and reads GIF alone), so the first frame is drawn and the Host is told why.
 */
internal fun decodeAnimatedAsset(bytes: ByteArray, warn: (String) -> Unit): AnimatedPicture? {
    if (Build.VERSION.SDK_INT < 28) {
        if (saysItIsAnimated(bytes)) {
            warn(
                "this Android (API ${Build.VERSION.SDK_INT}) has no animated image decoder " +
                    "before API 28, so only the first frame is drawn",
            )
        }
        return null
    }
    val drawable = decodeMoving(bytes) ?: return null
    val first = decodeRasterAsset(bytes) ?: return null
    return DrawablePicture(first, bytes, drawable)
}

private fun decodeMoving(bytes: ByteArray): AnimatedImageDrawable? =
    ImageDecoder.decodeDrawable(ImageDecoder.createSource(ByteBuffer.wrap(bytes))) { decoder, info, _ ->
        decoder.setTargetSampleSize(sampleFor(info.size.width, info.size.height))
    } as? AnimatedImageDrawable

/**
 * An animated picture Android plays itself.
 *
 * The drawable keeps its own clock and cannot be moved to a frame, so holding the first
 * frame (for `Paused` and reduced motion) draws the first frame as a still instead, and a
 * picture off screen is stopped where it is. `Once` sets the drawable to a single run.
 *
 * One drawable is one clock, so each place that shows the picture has a drawable of its own:
 * a place that is stopped or done leaves the others playing.
 */
private class DrawablePicture(
    override val first: ImageBitmap,
    private val bytes: ByteArray,
    registered: AnimatedImageDrawable,
) : AnimatedPicture {
    private val fileRepeats = registered.repeatCount

    /** What registering the picture decoded, for the first place that shows it. */
    private var unused: AnimatedImageDrawable? = registered

    private fun takeUnused(): AnimatedImageDrawable? = unused.also { unused = null }

    @Composable
    override fun rememberPlayer(run: AnimationRun, onFinished: () -> Unit): AnimationPlayer {
        val ticks = remember(this) { mutableLongStateOf(0L) }
        val playing = remember(this) { mutableStateOf(false) }
        val finished by rememberUpdatedState(onFinished)
        val decodesIn = LocalImageDecoding.current
        // The first frame is drawn as a still until this place's drawable is there. A file that
        // cannot be read again stays that still.
        val own by produceState<AnimatedImageDrawable?>(null, this) {
            value = takeUnused() ?: withContext(decodesIn) { runCatching { decodeMoving(bytes) }.getOrNull() }
        }
        DisposableEffect(own) {
            val drawable = own ?: return@DisposableEffect onDispose {}
            val callback = object : Animatable2.AnimationCallback() {
                override fun onAnimationEnd(ended: Drawable?) {
                    // Stopped by this place, out of view or held, is not the end of the run.
                    if (!playing.value) return
                    playing.value = false
                    finished()
                }
            }
            drawable.registerAnimationCallback(callback)
            onDispose {
                drawable.unregisterAnimationCallback(callback)
                drawable.stop()
            }
        }
        LaunchedEffect(own, run.playback, run.holdsFirstFrame, run.advances) {
            val drawable = own ?: return@LaunchedEffect
            drawable.repeatCount = if (run.playback == ImagePlayback.Once) 0 else fileRepeats
            if (!run.advances) {
                playing.value = false
                drawable.stop()
                return@LaunchedEffect
            }
            drawable.start()
            playing.value = true
            // The drawable draws whichever frame its clock is at, so the node is drawn again
            // on every frame while it runs.
            while (drawable.isRunning) {
                withFrameNanos { now -> ticks.longValue = now }
            }
        }
        return remember(this, run.holdsFirstFrame) {
            object : AnimationPlayer {
                override fun DrawScope.drawFrame(scale: ContentScale) {
                    val drawable = own
                    if (run.holdsFirstFrame || drawable == null) {
                        drawBitmapScaled(first, scale)
                        return
                    }
                    ticks.longValue
                    val bounds = scaledBounds(
                        drawable.intrinsicWidth,
                        drawable.intrinsicHeight,
                        size.width,
                        size.height,
                        scale,
                    )
                    drawable.setBounds(
                        bounds[0].toInt(),
                        bounds[1].toInt(),
                        bounds[2].toInt(),
                        bounds[3].toInt(),
                    )
                    drawIntoCanvas { canvas ->
                        val native = canvas.nativeCanvas
                        val saved = native.save()
                        native.clipRect(0f, 0f, size.width, size.height)
                        drawable.draw(native)
                        native.restoreToCount(saved)
                    }
                }
            }
        }
    }
}

/**
 * Installs Android's AVIF decoders: the system's from API 31, which reads AVIF through
 * `ImageDecoder`, and before that the decoder libavif's own Android library carries (libavif
 * with dav1d, from `org.aomedia.avif.android:avif`), which reads it on every API this
 * renderer runs on.
 */
internal fun installAndroidAvif() {
    platformAvifDecoder = if (Build.VERSION.SDK_INT >= 31) {
        { bytes ->
            try {
                // The size is not known before the decoder has read the header.
                decodedToDraw(1, 1) { sample ->
                    ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(bytes))) { decoder, info, _ ->
                        // Software, so the pixels can be read and drawn anywhere, like a PNG's.
                        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                        decoder.setTargetSampleSize(maxOf(sample, sampleFor(info.size.width, info.size.height)))
                    }
                }?.asImageBitmap()
            } catch (unreadable: java.io.IOException) {
                null
            }
        }
    } else {
        null
    }
    bundledAvifDecoder = { bytes ->
        // libavif reads the address of the bytes, so they go in a buffer outside the heap.
        val encoded = ByteBuffer.allocateDirect(bytes.size).put(bytes)
        encoded.rewind()
        val info = AvifDecoder.Info()
        if (AvifDecoder.getInfo(encoded, bytes.size, info)) {
            // libavif scales what it read to the bitmap it is given.
            decodedToDraw(info.width, info.height) { sample ->
                Bitmap.createBitmap(
                    (info.width / sample).coerceAtLeast(1),
                    (info.height / sample).coerceAtLeast(1),
                    Bitmap.Config.ARGB_8888,
                ).takeIf { AvifDecoder.decode(encoded, bytes.size, it) }
            }?.asImageBitmap()
        } else {
            null
        }
    }
}

internal fun decodeVectorAsset(bytes: ByteArray): VectorDocument? = SvgDocument.parse(bytes)

/**
 * Not read here: Android's typefaces are made from a file, so the font would be copied out of the
 * program whatever it was named by. The Host sends this renderer the bytes.
 */
@Suppress("UNUSED_PARAMETER")
internal fun decodeStaticFontAsset(address: Long, length: Int): StaticFontRead = StaticFontRead.Unsupported

/**
 * Reads a font file into a family, through a file because that is the only door Android
 * offers.
 *
 * `Typeface.createFromFile` reads every Android this renderer runs on, while the byte
 * buffer loaders arrive only in API 29, so the bytes go to the cache directory once, at
 * registration. The file is deleted as soon as the faces are built: a typeface holds the
 * parsed font, not the path.
 *
 * The bytes are checked first ([fontFileProblem]). Android answers a file it cannot read
 * with the system face rather than with nothing, so without the check garbage was taken for
 * a font and drawn in the wrong typeface with no report. Which letters the face has is read
 * from its `cmap` table, the way the Skia renderers read it, and asked of the typeface only
 * where the table has no Unicode subtable this renderer reads.
 *
 * The face goes to Compose as a font of its own, at the weight and slant the file
 * declares, and not as a ready typeface. A family made from a typeface is that typeface
 * at every weight, which is how bold and semibold text came out regular here: a stack's
 * semibold file was never asked for. As fonts, a stack's files group into one family and
 * Compose sets each weight in the nearest face, drawing a bold where the family has none.
 *
 * A variable font with a `wght` axis is one face per standard weight within the axis, each
 * built with its `wght` set (`Typeface.Builder.setFontVariationSettings`, API 26). Android's
 * loader reads the axis's default otherwise, so text at 300 and at 700 came out the same.
 */
internal fun decodeFontAsset(bytes: ByteArray): Asset.Font? {
    if (fontFileProblem(bytes) != null) return null
    val file = File.createTempFile("dxc-font", ".ttf")
    return try {
        file.writeBytes(bytes)
        val typeface = android.graphics.Typeface.createFromFile(file)
        // The file says what it is. Where it has no OS/2 table, the typeface is asked, and
        // below API 28 bold or not is all it can answer.
        val declared = declaredFaceStyle(bytes) ?: DeclaredFaceStyle(
            weight = if (android.os.Build.VERSION.SDK_INT >= 28) typeface.weight else if (typeface.isBold) 700 else 400,
            italic = typeface.isItalic,
        )
        val style = if (declared.italic) FontStyle.Italic else FontStyle.Normal
        val glyphs = parseCmapRanges(bytes)
        val hasGlyph: (Int) -> Boolean = glyphs?.let { it::contains } ?: typefaceGlyphs(typeface)
        val axis = if (android.os.Build.VERSION.SDK_INT >= 26) variableWeightAxis(bytes) else null
        if (axis != null) {
            val weights = buildSet {
                add(axis.first)
                add(axis.last)
                add(declared.weight.coerceIn(axis))
                for (standard in 100..900 step 100) {
                    if (standard in axis) add(standard)
                }
            }.sorted()
            val fonts = weights.map { weight ->
                val face = android.graphics.Typeface.Builder(file)
                    .setFontVariationSettings("'wght' $weight")
                    .build()
                LoadedFaceFont(face, FontWeight(weight), style)
            }
            val primary = fonts.minBy { kotlin.math.abs(it.weight.weight - declared.weight) }
            return Asset.Font(
                family = FontFamily(fonts),
                face = Asset.Font.Face(primary, declared.weight, declared.italic, hasGlyph, fonts),
            )
        }
        val font = LoadedFaceFont(typeface, FontWeight(declared.weight), style)
        Asset.Font(
            family = FontFamily(font),
            face = Asset.Font.Face(font, declared.weight, declared.italic, hasGlyph),
        )
    } catch (error: RuntimeException) {
        // An unreadable font is the application's mistake and is reported as one.
        null
    } finally {
        file.delete()
    }
}

/** Which letters [typeface] has, asked of Android a letter at a time. */
private fun typefaceGlyphs(typeface: android.graphics.Typeface): (Int) -> Boolean {
    val paint = android.graphics.Paint().apply { this.typeface = typeface }
    return { codePoint -> paint.hasGlyph(String(Character.toChars(codePoint))) }
}

/**
 * A face already read at registration, handed to Compose as a font.
 *
 * Loading it is giving back the typeface, so it is blocking and costs nothing. Two faces
 * are two fonts by identity, so two weights of one typeface never stand in for each
 * other.
 */
@OptIn(ExperimentalTextApi::class)
private class LoadedFaceFont(
    val typeface: android.graphics.Typeface,
    override val weight: FontWeight,
    override val style: FontStyle,
) : AndroidFont(FontLoadingStrategy.Blocking, Loader, FontVariation.Settings()) {
    private object Loader : TypefaceLoader {
        override fun loadBlocking(context: Context, font: AndroidFont): android.graphics.Typeface =
            (font as LoadedFaceFont).typeface

        override suspend fun awaitLoad(context: Context, font: AndroidFont): android.graphics.Typeface =
            (font as LoadedFaceFont).typeface
    }

    override fun toString(): String = "LoadedFaceFont(weight=$weight, style=$style)"
}

/**
 * The installed family called [name], at every weight and slant, or null where this device
 * has none by that name.
 *
 * Android answers an unknown family with its default face rather than with nothing, so a
 * name that comes back as the default, and is not a name for the default, is taken to be
 * missing and the font list moves on to its next candidate.
 *
 * The family is a font for each standard weight in each slant, each naming the installed
 * family, rather than the one typeface the name answers. That typeface is the regular face,
 * and a family made from it sets bold text regular. Compose asks the device for the weight
 * it needs when text first uses it.
 *
 * Kept per name: the device's fonts do not change while the application runs, and the same
 * family object each time is what lets Compose reuse a layout it has already made.
 */
internal fun systemFontFamily(name: String): FontFamily? =
    installedFamilies.getOrPut(name) { InstalledFamily(buildSystemFontFamily(name)) }.family

private class InstalledFamily(val family: FontFamily?)

private val installedFamilies = HashMap<String, InstalledFamily>()

@OptIn(ExperimentalTextApi::class)
private fun buildSystemFontFamily(name: String): FontFamily? {
    val typeface = android.graphics.Typeface.create(name, android.graphics.Typeface.NORMAL)
        ?: return null
    val isDefault = typeface == android.graphics.Typeface.DEFAULT ||
        typeface == android.graphics.Typeface.SANS_SERIF
    val namesDefault = name.equals("sans-serif", ignoreCase = true) ||
        name.equals("default", ignoreCase = true)
    if (isDefault && !namesDefault) return null
    val device = DeviceFontFamilyName(name)
    return FontFamily(
        (100..900 step 100).flatMap { weight ->
            listOf(FontStyle.Normal, FontStyle.Italic).map { style -> Font(device, FontWeight(weight), style) }
        },
    )
}

/**
 * No face here is tracked by its `trak` table. The table is Apple's, Android's own faces
 * (Roboto, Noto) carry none, and Android's text stack does not read it, so text set here
 * already matches the platform's own text.
 */
@Suppress("UNUSED_PARAMETER")
internal fun fontTracking(family: FontFamily?, weight: Int, italic: Boolean): FontTracking? = null

/**
 * [family] itself: no face here is given an optical size. Android sets text through its own
 * text stack rather than Skia's paragraph, which loads a face once and keeps it at one
 * optical size, and Android's own faces (Roboto, Noto) have no optical size axis to set.
 */
@Suppress("UNUSED_PARAMETER")
internal fun opticalSizeFamily(family: FontFamily?, size: Float, weight: Int, italic: Boolean): FontFamily? = family

/** Draws the document into the whole of the current drawing area. */
internal fun DrawScope.drawVectorDocument(document: VectorDocument) = drawSvgDocument(document)

/**
 * Draws the document scaled to the whole of the current drawing area, whatever size its
 * root declares, the way an icon slot draws a picture.
 */
internal fun DrawScope.drawVectorDocumentFitted(document: VectorDocument) = document.draw(this, fit = true)

/**
 * A radial gradient [radiusX] across and [radiusY] tall around [center]: the circle of
 * [radiusX], squashed vertically about its centre by the shader's local matrix.
 */
internal fun ellipticalRadialShader(
    center: Offset,
    radiusX: Float,
    radiusY: Float,
    colors: List<Color>,
    colorStops: List<Float>,
    tileMode: TileMode,
): Shader {
    val shader = RadialGradientShader(center, radiusX, colors, colorStops, tileMode)
    shader.setLocalMatrix(
        android.graphics.Matrix().apply { setScale(1f, radiusY / radiusX, center.x, center.y) },
    )
    return shader
}

/** The size the document says it is in its own units, or null where it says none. */
internal fun vectorIntrinsicSize(document: VectorDocument): Size? = document.intrinsicSize

/** Whether the document says which of its units it shows, so that it fits itself to any area. */
internal fun vectorHasViewBox(document: VectorDocument): Boolean = document.hasViewBox

/** The size the document asks to be shown at where nothing else decides. */
internal fun vectorNaturalSize(document: VectorDocument): Size? = document.naturalSize

/**
 * Draws a blurred box shadow: [shape] in [brush], blurred by a Gaussian of standard deviation
 * [sigma], over a shadow of [width] by [height].
 *
 * Android blurs through a layer: the shape is drawn into it with room for the blur around it,
 * and the layer is blurred as a whole. The Skia renderers draw the shape with a blurring
 * paint instead; Android's own canvas and its blur are a different path, and its pictures
 * were matched to the desktop's falloff through this layer.
 */
internal fun CacheDrawScope.blurredShadow(
    shape: Path,
    brush: Brush,
    sigma: Float,
    width: Float,
    height: Float,
): DrawScope.() -> Unit {
    val margin = kotlin.math.ceil(3f * sigma)
    val layer = obtainGraphicsLayer()
    layer.record(
        this,
        layoutDirection,
        IntSize(kotlin.math.ceil(width + 2f * margin).toInt(), kotlin.math.ceil(height + 2f * margin).toInt()),
    ) {
        translate(margin, margin) { drawPath(shape, brush) }
    }
    layer.renderEffect = BlurEffect(composeBlurRadius(sigma), composeBlurRadius(sigma), TileMode.Decal)
    return { translate(-margin, -margin) { drawLayer(layer) } }
}

/**
 * The radius Compose's blur takes for a Gaussian of standard deviation [sigma].
 *
 * Compose turns a blur radius r into a deviation of 0.57735 r + 0.5, the conversion Skia
 * and Android both use, so this is that conversion run backwards. Below half a pixel there
 * is nothing to blur.
 */
private fun composeBlurRadius(sigma: Float): Float = kotlin.math.max(0f, (sigma - 0.5f) / 0.57735f)

/**
 * Where a line of [text] may end, as offsets after 0 in increasing order, the end of the
 * text last: ICU's opportunities, which are the ones Android's line breaker breaks at.
 */
internal fun lineBreakOpportunities(text: String): IntArray {
    if (text.isEmpty()) return IntArray(0)
    val breaks = android.icu.text.BreakIterator.getLineInstance()
    breaks.setText(text)
    val out = ArrayList<Int>()
    var at = breaks.next()
    while (at != android.icu.text.BreakIterator.DONE) {
        if (at > 0) out += at
        at = breaks.next()
    }
    return out.toIntArray()
}
