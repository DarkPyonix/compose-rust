package dev.darkpyonix.composerust.ui.node

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.RadialGradientShader
import androidx.compose.ui.graphics.Shader
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.asComposeImageBitmap
import androidx.compose.ui.graphics.asComposeShader
import androidx.compose.ui.graphics.skiaShader
import androidx.compose.ui.graphics.skiaPaint
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.draw.CacheDrawScope
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.Path
import org.jetbrains.skia.FilterBlurMode
import org.jetbrains.skia.MaskFilter
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.text.ExperimentalTextApi
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontListFontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntSize
import dev.darkpyonix.composerust.protocol.AssetKind
import kotlin.math.abs
import androidx.compose.ui.text.platform.SystemFont
import org.jetbrains.skia.AnimationFrameInfo
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.Canvas
import org.jetbrains.skia.Codec
import org.jetbrains.skia.Data
import org.jetbrains.skia.EncodedOrigin
import org.jetbrains.skia.FontMgr
import org.jetbrains.skia.FontSlant
import org.jetbrains.skia.FontWidth
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo
import org.jetbrains.skia.Matrix33
import org.jetbrains.skia.impl.use
import org.jetbrains.skia.svg.SVGDOM
import org.jetbrains.skia.svg.SVGLength
import org.jetbrains.skia.svg.SVGLengthUnit

/**
 * Reading pictures where Skia is the graphics stack, which is every target Compose
 * Multiplatform draws itself: the desktop native image and iOS.
 *
 * The shared interpreter knows an asset is a raster or a vector and nothing more. Which
 * decoder turns the bytes into one is the platform's business, and Android's is a
 * different file because Android draws through its own graphics stack instead.
 */
typealias VectorDocument = SVGDOM

/**
 * Decoded straight into the bitmap that is kept. `toComposeImageBitmap` draws the picture
 * into one instead, and Skia then keeps the decoded pixels in its own cache as well: a second
 * copy, which nothing reads and which stays until another picture is decoded.
 */
internal fun decodeRasterAsset(bytes: ByteArray): ImageBitmap? =
    Image.makeFromEncoded(bytes).use { image ->
        val bitmap = Bitmap()
        bitmap.allocPixels(ImageInfo.makeN32Premul(image.width, image.height))
        if (!image.readPixels(null, bitmap, 0, 0, false)) return null
        bitmap.setImmutable()
        bitmap.asComposeImageBitmap()
    }

/**
 * [decodeRasterAsset] with [sample] pixels of a side, a power of two of at most 8, made one.
 *
 * Skia reads a JPEG and a WebP smaller without reading them whole first. A PNG and a GIF it
 * does not, and a file that is cut short it reads that way only by failing, so those are read
 * whole and made smaller, and show what they always showed.
 */
internal fun decodeRasterAsset(bytes: ByteArray, sample: Int): ImageBitmap? {
    if (sample <= 1) return decodeRasterAsset(bytes)
    val kind = rasterHeaderKind(bytes)
    val smaller = if (kind == AssetKind.Jpeg || kind == AssetKind.Webp) decodeSmaller(bytes, sample) else null
    return smaller ?: decodeRasterAsset(bytes)?.sampled(sample)
}

private fun decodeSmaller(bytes: ByteArray, sample: Int): ImageBitmap? = try {
    Codec.makeFromData(Data.makeFromBytes(bytes)).use { codec ->
        val bitmap = Bitmap()
        bitmap.allocPixels(ImageInfo.makeN32Premul(sampledSide(codec.width, sample), sampledSide(codec.height, sample)))
        codec.readPixels(bitmap)
        bitmap.setImmutable()
        bitmap.turned(codec.encodedOrigin).asComposeImageBitmap()
    }
} catch (refused: RuntimeException) {
    null
}

/** This picture as its file asks to be turned: a camera held upright stores the photo on its side. */
private fun Bitmap.turned(origin: EncodedOrigin): Bitmap {
    if (origin == EncodedOrigin.TOP_LEFT) return this
    val upright = Bitmap()
    val (across, down) = if (origin.swapsWidthHeight()) height to width else width to height
    upright.allocPixels(ImageInfo.makeN32Premul(across, down))
    upright.erase(0)
    Canvas(upright).use { canvas ->
        canvas.concat(origin.toMatrix(across, down))
        Image.makeFromBitmap(this).use { canvas.drawImage(it, 0f, 0f) }
    }
    upright.setImmutable()
    return upright
}

/** The size of the picture in [bytes] as it is drawn, turned as its file asks, read without its pixels. */
internal fun rasterSizeOf(bytes: ByteArray): IntSize? =
    Image.makeFromEncoded(bytes).use { IntSize(it.width, it.height) }

/** How many pixels the picture in [bytes] has. Skia draws a bitmap of any size, so all of them are in [bitmap]. */
@Suppress("UNUSED_PARAMETER")
internal fun pixelSizeOf(kind: AssetKind, bytes: ByteArray, bitmap: ImageBitmap): IntSize =
    IntSize(bitmap.width, bitmap.height)

/**
 * A GIF or a WebP with more than one frame, as a picture the renderer plays; null for one
 * with a single frame, which is read as a still.
 *
 * Skia's codec reads both: the GIF through wuffs and the WebP through libwebp, which skiko
 * already carries, so playing them adds no decoder to the renderer.
 */
internal fun decodeAnimatedAsset(bytes: ByteArray, warn: (String) -> Unit): AnimatedPicture? {
    val encoded = Data.makeFromBytes(bytes)
    val codec = Codec.makeFromData(encoded)
    if (codec.frameCount < 2) return null
    val frames = CodecFrames(encoded, codec.framesInfo, codec.repetitionCount) { codec }
    return FramePicture(frames.frame(0), frames)
}

/**
 * The frames of an animated picture, from Skia's codec.
 *
 * A GIF frame is often drawn over the one before it. The codec says which earlier frame a
 * frame is built on, and when that is the frame decoded last, its pixels are the start and
 * only the new frame is decoded. Otherwise the codec builds the frame from the start, which
 * it does on its own. Two bitmaps are alive at a time: the one on screen and the next.
 *
 * A codec keeps its place in the file, and calls from two threads leave it unable to read
 * any frame again, so every place that plays the picture has one of its own over the same
 * bytes. It is opened with the first frame that place asks for, off the UI thread.
 */
private class CodecFrames(
    private val encoded: Data,
    private val infos: Array<AnimationFrameInfo>,
    override val repetitionCount: Int,
    reader: () -> Codec,
) : FrameSource {
    private val codec by lazy(LazyThreadSafetyMode.NONE, reader)
    override val frameCount: Int = infos.size
    private var last: Bitmap? = null
    private var lastIndex = -1

    override fun durationMillis(index: Int): Int = infos[index].duration

    override fun forPlace(): FrameSource = CodecFrames(encoded, infos, repetitionCount) {
        // Counting the frames is what finds where each begins; without it only the first is known.
        Codec.makeFromData(encoded).also { it.frameCount }
    }

    override fun frame(index: Int): ImageBitmap {
        val bitmap = Bitmap()
        bitmap.allocPixels(codec.imageInfo)
        val required = infos[index].requiredFrame
        val prior = last
        if (required >= 0 && required == lastIndex && prior != null) {
            // The frame it is built on, copied in: drawn over a clear bitmap, which leaves it
            // exactly as it was.
            bitmap.erase(0)
            Canvas(bitmap).drawImage(Image.makeFromBitmap(prior), 0f, 0f)
            codec.readPixels(bitmap, index, required)
        } else {
            codec.readPixels(bitmap, index)
        }
        bitmap.setImmutable()
        last = bitmap
        lastIndex = index
        return Image.makeFromBitmap(bitmap).toComposeImageBitmap()
    }
}

internal fun decodeVectorAsset(bytes: ByteArray): VectorDocument? =
    SVGDOM(Data.makeFromBytes(rewriteSkiaEllipseGradients(bytes)))

private val ELLIPSE_TAG_REGEX = Regex("<ellipse\\b([^>]*?)(/?)>")
private val ELLIPSE_ATTR_REGEX = Regex("\\b(cx|cy|rx|ry)\\s*=\\s*\"([^\"]+)\"")

/**
 * Skia's SVG DOM paints an `<ellipse>` filled with an `objectBoundingBox` gradient solid black,
 * whereas an equivalent two-arc `<path>` renders the gradient as expected. Rewrite `<ellipse>`
 * elements when the document references a `url(#...)` paint server so desktop, iOS, and web
 * match Android's SVG reader.
 */
internal fun rewriteSkiaEllipseGradients(bytes: ByteArray): ByteArray {
    val text = bytes.decodeToString()
    if (!text.contains("<ellipse") || !text.contains("url(#")) return bytes
    var rewritten = false
    val updated = ELLIPSE_TAG_REGEX.replace(text) { match ->
        val attrs = match.groupValues[1]
        val selfClose = match.groupValues[2]
        var cx = 0.0
        var cy = 0.0
        var rx: Double? = null
        var ry: Double? = null
        for (attr in ELLIPSE_ATTR_REGEX.findAll(attrs)) {
            val value = attr.groupValues[2].trim().toDoubleOrNull() ?: continue
            when (attr.groupValues[1]) {
                "cx" -> cx = value
                "cy" -> cy = value
                "rx" -> rx = value
                "ry" -> ry = value
            }
        }
        val a = rx
        val b = ry
        if (a == null || b == null || a <= 0.0 || b <= 0.0) {
            match.value
        } else {
            rewritten = true
            val rest = ELLIPSE_ATTR_REGEX.replace(attrs, "")
            val x0 = cx - a
            val x1 = cx + a
            val d = "M $x0 $cy A $a $b 0 1 0 $x1 $cy A $a $b 0 1 0 $x0 $cy Z"
            "<path d=\"$d\"$rest$selfClose>"
        }
    }
    if (!rewritten) return bytes
    return updated.replace("</ellipse>", "</path>").encodeToByteArray()
}

/**
 * Reads a font file into a family one type role can be written in.
 *
 * Null where the bytes are not a font Skia can read, which is reported and leaves the
 * role on the system face. A screen in the wrong typeface is a great deal better than no
 * screen, and the report is what tells the application which it got.
 *
 * The face is handed to Compose as a font with an identity of its own, made from its
 * bytes, and the weight and slant the file declares. Compose registers a face under its
 * identity, so two weights of one typeface stay two faces: named by the family name the
 * file gives, the second weight registered would have drawn as the first.
 *
 * The file is copied into Skia once, here, and every typeface Compose makes for the face is
 * made from that copy ([skiaFileFont]), including the ones it makes again after its own
 * typeface cache lets an entry go. Nothing keeps [bytes] after this returns: a font that read
 * them would keep them in the Kotlin heap for as long as the face is registered, beside
 * Skia's copy.
 *
 * The glyph table is read out of the `cmap` table into a compact range array and the
 * validation typeface is closed right away. Compose reads the copy through [SkiaFontFile],
 * which the cache empties when the font is released, so its caches of loaded fonts do not
 * keep the file after the Host let go of it.
 */
internal fun decodeFontAsset(bytes: ByteArray): Asset.Font? = fontAsset(bytes, Data.makeFromBytes(bytes))

/**
 * Reads a font file that is part of the program, [length] bytes at [address], where it is.
 *
 * Skia reads the file at that address for as long as a typeface needs it. The byte array here
 * is for the tables this renderer reads itself, and nothing holds it after this returns.
 */
internal fun decodeStaticFontAsset(address: Long, length: Int): StaticFontRead {
    val data = skiaDataAt(address, length) ?: return StaticFontRead.Unsupported
    val bytes = data.bytes
    fontFileProblem(bytes)?.let {
        data.close()
        return StaticFontRead.Refused(it)
    }
    val font = fontAsset(bytes, data) ?: return StaticFontRead.Refused("this platform's graphics cannot read it")
    return StaticFontRead.Read(font)
}

/** The font of the file [data] holds, whose content is [bytes]. Closes [data] where there is none. */
private fun fontAsset(bytes: ByteArray, data: Data): Asset.Font? {
    val typeface = FontMgr.default.makeFromData(data) ?: run {
        data.close()
        return null
    }
    val declared = typeface.fontStyle
    val weight = declared.weight.value.coerceIn(1, 1000)
    // The slant is read from the file where the file says: one loader takes it from the
    // `OS/2` table and another from the platform's own traits, which miss a face that
    // declares itself italic there and nowhere else.
    val italic = declaredFaceStyle(bytes)?.italic ?: (declared.slant != FontSlant.UPRIGHT)
    val wghtBounds = typeface.variationAxes
        ?.firstOrNull { it.tag == "wght" && it.maxValue > it.minValue }
        ?.let { it.minValue.toInt().coerceIn(1, 1000) to it.maxValue.toInt().coerceIn(1, 1000) }
    val glyphs = parseCmapRanges(bytes) ?: probeGlyphRanges(typeface)
    typeface.close()
    val style = if (italic) FontStyle.Italic else FontStyle.Normal
    val file = SkiaFontFile(data)
    val baseIdentity = "compose-rust-font-${bytes.size}-${bytes.contentHashCode()}"
    if (wghtBounds != null) {
        val (minWeight, maxWeight) = wghtBounds
        val weights = buildSet {
            add(minWeight)
            add(maxWeight)
            add(weight.coerceIn(minWeight, maxWeight))
            for (standard in 100..900 step 100) {
                if (standard in minWeight..maxWeight) add(standard)
            }
        }.sorted()
        val fonts = weights.map { w ->
            skiaFileFont(
                identity = "$baseIdentity-w$w",
                getData = file::read,
                weight = FontWeight(w),
                style = style,
                variationSettings = FontVariation.Settings(FontVariation.weight(w)),
            )
        }
        val primary = fonts.minBy { abs(it.weight.weight - weight) }
        return Asset.Font(
            family = FontFamily(fonts),
            face = Asset.Font.Face(primary, weight, italic, glyphs::contains, fonts, file),
        )
    }
    val font = skiaFileFont(
        identity = baseIdentity,
        getData = file::read,
        weight = FontWeight(weight),
        style = style,
    )
    return Asset.Font(
        family = FontFamily(font),
        face = Asset.Font.Face(font, weight, italic, glyphs::contains, file = file),
    )
}

/**
 * Skia's hold on one font file: a copy of its own, or the place in the program where the file
 * is. A typeface already made holds the file itself, so closing this one takes nothing from it.
 */
internal class SkiaFontFile(data: Data) : FontFile {
    private var held: Data? = data

    /**
     * The file, or an empty one once it was let go of: only a loader that had not read it yet
     * could still ask, and it gets a file it cannot read rather than one that is closed.
     */
    fun read(): Data = held ?: Data.makeFromBytes(ByteArray(0))

    override fun release() {
        held?.close()
        held = null
    }
}

private fun probeGlyphRanges(typeface: org.jetbrains.skia.Typeface): GlyphRanges {
    val out = RangeBuilder()
    for (cp in 0..0xFFFF) {
        if (cp !in 0xD800..0xDFFF && typeface.getUTF32Glyph(cp) != 0.toShort()) {
            out.add(cp, cp)
        }
    }
    return out.finish()
}

/**
 * The installed family called [name], with every face of it the machine has, or null where
 * this machine has none by that name.
 *
 * The font manager is asked for the family by name, and each face it answers is asked what
 * it actually is: a manager asked for a name it does not have can answer with a substitute,
 * and a font list has to move on to its next candidate rather than take that substitute for
 * the one it named.
 *
 * Every face of the family becomes one font of it, at the weight and slant the face itself
 * declares. Text in bold or italic is then set in the family's own bold or italic, the way a
 * browser sets it, and where the family has no bold, Compose sees that it has none and draws
 * one, rather than taking the regular face labelled bold at its word.
 *
 * The faces are listed rather than asked for one weight at a time. On macOS, asking for a
 * weight that one of the system's own families does not have (SF Mono has nothing under
 * 300) answers nothing, and from then on that family answers nothing for any weight, so
 * the face Compose later loads by name would be Helvetica.
 *
 * Kept per name: the machine's fonts do not change while the application runs, and the
 * same family object each time is what lets Compose reuse a layout it has already made.
 */
internal fun systemFontFamily(name: String): FontFamily? =
    installedFamilies.getOrPut(name) { InstalledFamily(buildSystemFontFamily(name)) }.family

private class InstalledFamily(val family: FontFamily?)

private val installedFamilies = HashMap<String, InstalledFamily>()

@OptIn(ExperimentalTextApi::class)
private fun buildSystemFontFamily(name: String): FontFamily? {
    val set = FontMgr.default.matchFamily(name)
    val faces = LinkedHashSet<Pair<Int, Boolean>>()
    for (index in 0 until set.count()) {
        val face = set.getTypeface(index) ?: continue
        if (!face.familyName.equals(name, ignoreCase = true)) continue
        val declared = face.fontStyle
        faces += declared.weight.value.coerceIn(1, 1000) to (declared.slant != FontSlant.UPRIGHT)
    }
    if (faces.isEmpty()) return null
    return FontFamily(
        faces.map { (weight, italic) ->
            SystemFont(name, FontWeight(weight), if (italic) FontStyle.Italic else FontStyle.Normal)
        },
    )
}

/**
 * The `trak` tracking of the installed face [family] sets text in at [weight] and slant,
 * or null where it has none, which is every face but Apple's own.
 *
 * Only a family of installed faces named by identity is read (the platform's interface
 * family, and the installed families a font list names): the face is the one Compose
 * itself loads for that identity, weight and slant, asked of the same font manager, so
 * the table read is the table of the face the letters are drawn in. A family made from
 * font bytes or from the toolkit's generic names is not tracked.
 *
 * Kept per identity, weight and slant: the machine's fonts do not change while the
 * application runs, and text is resolved every time it is measured or drawn.
 */
@OptIn(ExperimentalTextApi::class)
internal fun fontTracking(family: FontFamily?, weight: Int, italic: Boolean): FontTracking? {
    val fonts = (family as? FontListFontFamily)?.fonts ?: return null
    var identity: String? = null
    for (font in fonts) {
        if (font is SystemFont) {
            identity = font.identity
            break
        }
    }
    if (identity == null) return null
    val key = TrackingKey(identity, weight, italic)
    return trackings.getOrPut(key) { KnownTracking(readTracking(identity, weight, italic)) }.tracking
}

private data class TrackingKey(val identity: String, val weight: Int, val italic: Boolean)

private class KnownTracking(val tracking: FontTracking?)

private val trackings = HashMap<TrackingKey, KnownTracking>()

private fun readTracking(identity: String, weight: Int, italic: Boolean): FontTracking? {
    val style = org.jetbrains.skia.FontStyle(
        org.jetbrains.skia.FontWeight(weight.coerceIn(1, 1000)),
        FontWidth.NORMAL,
        if (italic) FontSlant.ITALIC else FontSlant.UPRIGHT,
    )
    val face = FontMgr.default.matchFamilyStyle(identity, style) ?: return null
    val bytes = face.getTableData("trak")?.bytes ?: return null
    val table = TrackTable.parse(bytes, face.unitsPerEm) ?: return null
    return FontTracking(table) { codePoint -> face.getUTF32Glyph(codePoint) != 0.toShort() }
}

/**
 * [family] with its face set at the optical size for letters [size] sp tall in [weight] and
 * slant, or [family] itself where that changes nothing: where it is not a family of
 * installed faces, where the face has no optical size axis (`opsz`), or where the face as
 * the font manager loads it is already at that optical size.
 *
 * A face with an optical size axis is drawn differently at different sizes: SF, one face
 * with `opsz` from 17 to 96, switches to its tighter Display design from 20 points.
 * CoreText and every browser set the axis to the size of the text. Compose loads an
 * installed face where the font manager leaves it (SF at 17) and keeps it there at every
 * size, so text from 20 points up was set with the spacing of the small design and came
 * out 3% wide at 20px and 11% at 32px.
 *
 * The size is the text's own size, before the font scale or any zoom, which is the size in
 * points a browser on a Mac reads at no zoom, and the size the tracking is read at. It is
 * clamped to the axis, and set to a quarter point, which no one can see and which keeps
 * the faces made for a size that animates to a few hundred at most.
 *
 * The face is the one Compose itself loads: the font of the family it matches to [weight]
 * and slant, asked of the same font manager by the same name and style. Only the optical
 * size moves. Every other axis keeps the position the face was loaded at, so the weight is
 * the weight that was asked for. A font that names its own optical size is left at it, as
 * `font-variation-settings` wins over `font-optical-sizing` in CSS.
 *
 * The family that comes back is that one face, so it is right for letters in [weight] and
 * slant only: a run in another weight or slant, or at another size, asks for its own. It
 * is not a family of installed faces, so [fontTracking] does not read it: the tracking is
 * read from [family].
 *
 * Kept per font and optical size: the machine's fonts do not change while the application
 * runs, and the same family object each time is what lets Compose reuse a layout it has
 * already made. Asking again for a size already made allocates nothing.
 */
@OptIn(ExperimentalTextApi::class)
internal fun opticalSizeFamily(family: FontFamily?, size: Float, weight: Int, italic: Boolean): FontFamily? {
    if (!(size > 0f)) return family
    val fonts = (family as? FontListFontFamily)?.fonts ?: return family
    val font = matchedSystemFont(fonts, weight, italic) ?: return family
    val face = opticalFaces.getOrPut(font) { OpticalFace.load(font) }
    return face.at(size) ?: family
}

/**
 * The installed font of [fonts] that CSS font matching (and Compose's, which follows it)
 * sets text in [weight] and slant in: the requested slant where the family has it, and
 * among those the nearest weight in the order CSS gives. Null where any font of the list
 * is not an installed one.
 */
@OptIn(ExperimentalTextApi::class)
private fun matchedSystemFont(fonts: List<androidx.compose.ui.text.font.Font>, weight: Int, italic: Boolean): SystemFont? {
    val style = if (italic) FontStyle.Italic else FontStyle.Normal
    var best: SystemFont? = null
    var bestRank = Int.MAX_VALUE
    for (sameStyle in BOTH_PASSES) {
        for (index in fonts.indices) {
            val font = fonts[index] as? SystemFont ?: return null
            if (sameStyle && font.style != style) continue
            val rank = weightRank(font.weight.weight, weight)
            if (rank < bestRank) {
                best = font
                bestRank = rank
            }
        }
        if (best != null) return best
    }
    return null
}

private val BOTH_PASSES = booleanArrayOf(true, false)

/**
 * How far [weight] is from [desired] in CSS's order of preference, lower first: the weight
 * itself; then, for 400 to 500, the weights up to 500, then the lighter ones nearest first,
 * then the heavier; below 400 the lighter ones nearest first, then the heavier; above 500
 * the heavier ones nearest first, then the lighter.
 */
private fun weightRank(weight: Int, desired: Int): Int = when {
    weight == desired -> 0
    desired in 400..500 -> when {
        weight in desired..500 -> 1 + (weight - desired)
        weight < desired -> 2000 + (desired - weight)
        else -> 4000 + (weight - desired)
    }
    desired < 400 -> if (weight < desired) 1000 + (desired - weight) else 3000 + (weight - desired)
    else -> if (weight > desired) 1000 + (weight - desired) else 3000 + (desired - weight)
}

@OptIn(ExperimentalTextApi::class)
private val opticalFaces = HashMap<SystemFont, OpticalFace>()

/**
 * One installed font's face and the families made from it at each optical size, or a face
 * with no axis to set, which answers null for every size.
 */
@OptIn(ExperimentalTextApi::class)
private class OpticalFace private constructor(
    private val font: SystemFont,
    private val typeface: org.jetbrains.skia.Typeface?,
    private val min: Float,
    private val max: Float,
    /** The optical size the face is at as the font manager loads it. */
    private val loaded: Float,
) {
    private var sizes = FloatArray(4)
    private var families = arrayOfNulls<FontFamily>(4)
    private var count = 0

    /** The family at the optical size for [size], or null where that is the face as loaded. */
    fun at(size: Float): FontFamily? {
        val face = typeface ?: return null
        val opsz = kotlin.math.round(size.coerceIn(min, max) * 4f) / 4f
        if (opsz == loaded) return null
        for (index in 0 until count) {
            if (sizes[index] == opsz) return families[index]
        }
        val clone = face.makeClone(arrayOf(org.jetbrains.skia.FontVariation(OPSZ, opsz)))
        val slant = if (font.style == FontStyle.Italic) "italic" else "normal"
        val alias = "compose-rust-opsz-${font.identity}-${font.weight.weight}-$slant-$opsz"
        val family = FontFamily(androidx.compose.ui.text.platform.Typeface(clone, alias))
        if (count == sizes.size) {
            sizes = sizes.copyOf(count * 2)
            families = families.copyOf(count * 2)
        }
        sizes[count] = opsz
        families[count] = family
        count++
        return family
    }

    companion object {
        private const val OPSZ = "opsz"

        @OptIn(ExperimentalTextApi::class)
        fun load(font: SystemFont): OpticalFace {
            val none = OpticalFace(font, null, 0f, 0f, 0f)
            if (font.variationSettings.settings.any { it.axisName == OPSZ }) return none
            val style = org.jetbrains.skia.FontStyle(
                org.jetbrains.skia.FontWeight(font.weight.weight.coerceIn(1, 1000)),
                FontWidth.NORMAL,
                if (font.style == FontStyle.Italic) FontSlant.ITALIC else FontSlant.UPRIGHT,
            )
            val loaded = FontMgr.default.matchFamilyStyle(font.identity, style)
                ?: FontMgr.default.legacyMakeTypeface(font.identity, style)
                ?: return none
            val face = if (font.variationSettings.settings.isEmpty()) {
                loaded
            } else {
                loaded.makeClone(
                    font.variationSettings.settings
                        .map { org.jetbrains.skia.FontVariation(it.axisName, it.toVariationValue(null)) }
                        .toTypedArray(),
                )
            }
            val axis = face.variationAxes?.firstOrNull { it.tag == OPSZ && it.maxValue > it.minValue } ?: return none
            val at = face.variations?.firstOrNull { it.tag == OPSZ }?.value ?: axis.defaultValue
            return OpticalFace(font, face, axis.minValue, axis.maxValue, at)
        }
    }
}

/** Draws the document into the whole of the current drawing area. */
internal fun DrawScope.drawVectorDocument(document: VectorDocument) {
    document.setContainerSize(size.width, size.height)
    drawIntoCanvas { canvas -> document.render(canvas.nativeCanvas) }
}

/**
 * Draws the document scaled to the whole of the current drawing area, whatever size its
 * root declares, the way an icon slot draws a picture.
 *
 * Many icon sets write a fixed size on the root (`width='24' height='24'`) beside the
 * `viewBox`, and Skia draws such a root at that size, so a 24 unit icon stayed 24 pixels in
 * a slot of 48. The root is given the whole area for this one draw and its own size is put
 * back after, because an `Image` with no size of its own is laid out from it.
 */
internal fun DrawScope.drawVectorDocumentFitted(document: VectorDocument) {
    val root = document.root
    if (root == null || root.viewBox == null) {
        drawVectorDocument(document)
        return
    }
    val width = root.width
    val height = root.height
    root.width = WHOLE_AREA
    root.height = WHOLE_AREA
    try {
        drawVectorDocument(document)
    } finally {
        root.width = width
        root.height = height
    }
}

private val WHOLE_AREA = SVGLength(100f, SVGLengthUnit.PERCENTAGE)

/**
 * A radial gradient [radiusX] across and [radiusY] tall around [center].
 *
 * Compose's radial gradient is a circle, so this is the circle of [radiusX] with a local
 * matrix that squashes it vertically about its centre. The stops then fall on ellipses, as
 * CSS `radial-gradient(ellipse ...)` places them.
 */
internal fun ellipticalRadialShader(
    center: Offset,
    radiusX: Float,
    radiusY: Float,
    colors: List<Color>,
    colorStops: List<Float>,
    tileMode: TileMode,
): Shader {
    val circle = RadialGradientShader(center, radiusX, colors, colorStops, tileMode)
    val squash = radiusY / radiusX
    return circle.skiaShader.makeWithLocalMatrix(
        Matrix33(1f, 0f, 0f, 0f, squash, center.y * (1f - squash), 0f, 0f, 1f),
    ).asComposeShader()
}

/**
 * The size the document says it is, in its own units: its viewBox, or where it has none, a
 * width and a height given as plain numbers or pixels. Null where it says neither, which
 * leaves it a drawing with no proportions of its own.
 */
internal fun vectorIntrinsicSize(document: VectorDocument): Size? {
    val root = document.root ?: return null
    val box = root.viewBox
    if (box != null && box.width > 0f && box.height > 0f) return Size(box.width, box.height)
    val width = root.width
    val height = root.height
    val absolute = setOf(SVGLengthUnit.NUMBER, SVGLengthUnit.PX)
    if (width.unit !in absolute || height.unit !in absolute) return null
    if (width.value <= 0f || height.value <= 0f) return null
    return Size(width.value, height.value)
}

/** Whether the document says which of its units it shows, so that it fits itself to any area. */
internal fun vectorHasViewBox(document: VectorDocument): Boolean = document.root?.viewBox != null

/**
 * The size the document asks to be shown at where nothing else decides: the width and height
 * on its root where both are plain numbers or pixels, or its [vectorIntrinsicSize].
 */
internal fun vectorNaturalSize(document: VectorDocument): Size? {
    val root = document.root ?: return null
    val absolute = setOf(SVGLengthUnit.NUMBER, SVGLengthUnit.PX)
    val width = root.width
    val height = root.height
    if (width.unit in absolute && height.unit in absolute && width.value > 0f && height.value > 0f) {
        return Size(width.value, height.value)
    }
    return vectorIntrinsicSize(document)
}

/**
 * Draws a blurred box shadow: [shape] in [brush], blurred by a Gaussian of standard deviation
 * [sigma], as one path drawn with a paint that blurs it. [width] and [height] are the
 * shadow's size, which only a renderer that blurs through a layer needs.
 *
 * No layer, on purpose. A shadow blurred as a layer is drawn offscreen at its full size on
 * every frame, and on Metal the textures that takes stay held while the shadow is on screen:
 * 12 to 13 MB across the screens of an application with a few dozen shadows, which no purge
 * of Skia's caches gave back. Skia blurs a path's coverage itself, analytically for
 * rectangles and rounded rectangles, with nothing offscreen the size of the shadow.
 */
@Suppress("UNUSED_PARAMETER")
internal fun CacheDrawScope.blurredShadow(
    shape: Path,
    brush: Brush,
    sigma: Float,
    width: Float,
    height: Float,
): DrawScope.() -> Unit {
    val paint = blurredShadowPaint(brush, size, sigma)
    return { drawContext.canvas.drawPath(shape, paint) }
}

/**
 * The paint a blurred shadow is drawn with: [brush] laid over [size], and a mask filter that
 * blurs whatever is drawn with it by a Gaussian of standard deviation [sigma].
 *
 * The deviation is in the canvas's own units, so a shadow under a scaled layer is blurred
 * with it, as the layer it replaces was.
 */
internal fun blurredShadowPaint(brush: Brush, size: Size, sigma: Float): Paint = Paint().also {
    brush.applyTo(size, it, 1f)
    it.skiaPaint.maskFilter = MaskFilter.makeBlur(FilterBlurMode.NORMAL, sigma, true)
}

/**
 * Where a line of [text] may end, as offsets after 0 in increasing order, the end of the
 * text last: the line breaker's own opportunities, which are the ones Skia's paragraph
 * breaks at. A word joiner forbids one and a zero width space makes one, as they do there.
 */
internal fun lineBreakOpportunities(text: String): IntArray {
    if (text.isEmpty()) return IntArray(0)
    val breaks = org.jetbrains.skia.BreakIterator.makeLineInstance()
    try {
        breaks.setText(text)
        val out = ArrayList<Int>()
        var at = breaks.next()
        while (at != org.jetbrains.skia.BreakIterator.DONE) {
            if (at > 0) out += at
            at = breaks.next()
        }
        return out.toIntArray()
    } finally {
        breaks.close()
    }
}
