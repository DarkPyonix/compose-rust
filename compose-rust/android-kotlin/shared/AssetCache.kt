package dev.darkpyonix.composerust.ui.node

import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.ui.graphics.Brush as ComposeBrush
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.IntSize
import dev.darkpyonix.composerust.protocol.AssetKind
import dev.darkpyonix.composerust.protocol.IconRole
import dev.darkpyonix.composerust.protocol.ImageErrorCode
import java.lang.InterruptedException
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine

/**
 * What one registered asset became once the Renderer read it.
 *
 * Nothing here points back at the batch buffer. The buffer is only valid for the call that
 * carried it, and an asset has to outlive the frame that draws it, so registration is where
 * the bytes stop being borrowed: a raster is decoded into a bitmap, a vector is parsed into
 * a document, and a symbol keeps nothing but the meaning it named.
 */
sealed interface Asset {
    /**
     * A decoded PNG, JPEG, WebP, GIF or AVIF.
     *
     * [animation] is there for a GIF or a WebP with more than one frame, and [bitmap] is then
     * its first frame: what anything that only wants a picture draws.
     *
     * [size] is how many pixels the file has, which is what it is laid out by. The bitmap has
     * fewer where the platform cannot draw one that large.
     *
     * [large] is there for a picture that is read at the size it is drawn. What draws one asks
     * [drawn] for the pixels, and [largePicture] for them to be read.
     */
    class Raster private constructor(
        bitmap: ImageBitmap?,
        val animation: AnimatedPicture?,
        val size: IntSize,
        internal val large: LargePicture?,
    ) : Asset {
        constructor(
            bitmap: ImageBitmap,
            animation: AnimatedPicture? = null,
            size: IntSize = IntSize(bitmap.width, bitmap.height),
        ) : this(bitmap, animation, size, null)

        internal constructor(large: LargePicture) : this(null, null, large.size, large)

        /** What is drawn now: null while a large picture has not been read. */
        internal val drawn: ImageBitmap? get() = if (large == null) bitmap else large.shown

        private var whole: ImageBitmap? = bitmap
        private var small: ImageBitmap? = null
        private var decodeAgain: () -> ImageBitmap? = { null }

        /** How many times the file was decoded, for tests that check it was only once. */
        internal var decodes = 1
            private set

        /** Whether the picture is in memory at its full size. */
        internal val holdsWhole: Boolean get() = whole != null

        /**
         * The picture at its full size, decoded again where only the icon was kept. A large
         * picture is read for the caller and not kept, and one whose file turns out to be
         * damaged is a single clear pixel.
         */
        val bitmap: ImageBitmap
            get() = if (large != null) {
                large.whole() ?: ImageBitmap(1, 1)
            } else {
                whole ?: (decodeAgain()?.also { decodes++ } ?: small!!).also { whole = it }
            }

        /** The picture as the application's icon: at the size it is shown, where that is known. */
        val icon: ImageBitmap get() = small ?: bitmap

        /**
         * Keeps the picture at [side] pixels for its longer side and lets go of the full
         * size, which [decode] reads again if a window draws the picture too.
         */
        internal fun keepAsIcon(side: Int, decode: () -> ImageBitmap?) {
            if (large != null) {
                small = large.iconOf(side)
                return
            }
            val full = whole ?: return
            if (animation != null || maxOf(full.width, full.height) <= side) return
            small = full.scaledTo(side)
            decodeAgain = decode
            whole = null
        }
    }

    /** A parsed vector document, drawn at whatever size the modifier chain gives it. */
    class Vector(val document: VectorDocument) : Asset

    /**
     * A face the application shipped, or a stack of them, which a type role or a font list
     * can be resolved to.
     *
     * The family and not the bytes: reading a font file is done once at registration, and
     * every piece of text in that role after it is a lookup.
     *
     * [face] is what one font file said about itself, and is null for a stack. [chain] is
     * the stack's families in the order they are tried, and is null for a single face.
     */
    class Font(
        val family: FontFamily,
        val face: Face? = null,
        val chain: FontChain? = null,
        /**
         * The font files this font draws with: its own file, or every file of a stack. The
         * cache lets go of each when nothing it holds draws with it any more.
         */
        val files: List<FontFile> = listOfNotNull(face?.file),
    ) : Asset {
        /**
         * The families this font's letters are looked for in: the stack, or for one font
         * file, that file alone with the letters it has. Null where the letters are not
         * known.
         *
         * A single face needs no chain where the machine finds a letter the face lacks
         * among its own fonts. Where the renderer carries the faces a letter falls back to
         * ([platformFallbackFamilies]), the chain is what says which letters go to them.
         * Made once, because the places that lay text out keep work per chain.
         */
        val letters: FontChain? by lazy(LazyThreadSafetyMode.NONE) {
            chain ?: face?.let { FontChain(listOf(FontChain.Member(family, it.hasGlyph))) }
        }

        /**
         * One font file: the Compose font that draws it, the weight and slant the file
         * declares, and which letters it has a glyph for.
         *
         * The Compose font is what lets a stack group a typeface's files into one family
         * Compose picks a weight from. Every platform gives one, so bold text in a family
         * that ships a bold file is set in that file.
         */
        class Face(
            val font: androidx.compose.ui.text.font.Font,
            val weight: Int,
            val italic: Boolean,
            val hasGlyph: (Int) -> Boolean,
            val fonts: List<androidx.compose.ui.text.font.Font> = listOf(font),
            /** The file, where the platform reads it again after registration. */
            val file: FontFile? = null,
        )
    }

    /**
     * A gradient or a picture laid out as a fill, ready for anywhere a colour can go.
     *
     * Read once at registration. A frame painted with it is a lookup and a draw.
     */
    class Brush(val brush: ComposeBrush) : Asset

    /**
     * One meaning out of the closed set, with no artwork attached.
     *
     * The artwork belongs to the design system: this is what lets the same registration
     * come out as an SF Symbols shape under Cupertino and a Material Symbols shape under
     * Material 3, which a picture or a system icon name could never do.
     */
    data class Symbol(val role: IconRole) : Asset

    /**
     * Bytes kept as they came, for a record whose content was too large to carry itself: a
     * web page's message, script or resource body. Read where the record is applied.
     */
    class Bytes(val bytes: ByteArray) : Asset
}

/**
 * This picture with [side] pixels for its longer side, its shape kept.
 *
 * Halved until one step is left, so that every pixel counts: a step of more than half would
 * skip some, because Compose reads the four nearest pixels for each new one at any
 * [FilterQuality] but the highest, and that one is for enlarging.
 */
internal fun ImageBitmap.scaledTo(side: Int): ImageBitmap {
    val longer = maxOf(width, height)
    val size = IntSize((width * side / longer).coerceAtLeast(1), (height * side / longer).coerceAtLeast(1))
    var step = this
    while (maxOf(step.width, step.height) / 2 >= side) {
        step = step.drawnAt(IntSize((step.width / 2).coerceAtLeast(1), (step.height / 2).coerceAtLeast(1)))
    }
    return if (step.width == size.width && step.height == size.height) step else step.drawnAt(size)
}

internal fun ImageBitmap.drawnAt(size: IntSize): ImageBitmap {
    val drawn = ImageBitmap(size.width, size.height)
    Canvas(drawn).drawImageRect(this, dstSize = size, paint = Paint().apply { filterQuality = FilterQuality.Low })
    return drawn
}

/**
 * One font file, as the platform keeps it, which the platform's font loader reads through
 * rather than holding the file itself.
 *
 * Compose keeps the fonts it has loaded, and every font keeps the function that reads its
 * file, in caches this renderer cannot empty. Read through here, the file goes when the
 * font is released ([AssetCache.release]) whatever those caches still hold: a font that
 * stayed in memory after the Host let go of it would be there until the process ended.
 */
interface FontFile {
    /** Lets go of the file. Nothing draws with a released font. */
    fun release()
}

/** What came of reading a font file where the program has it. */
internal sealed interface StaticFontRead {
    class Read(val font: Asset.Font) : StaticFontRead

    /** The file is not one this platform's loader reads. */
    class Refused(val reason: String) : StaticFontRead

    /** This renderer's fonts are read into memory of their own, so the Host sends the bytes. */
    data object Unsupported : StaticFontRead
}

/** One registration that was refused: why, and which nodes have been told. */
internal class AssetRefusal(val code: ImageErrorCode, val message: String) {
    // Node ids are never used again, so a node is told once however often it is composed.
    private val told = HashSet<Int>()

    /** Whether [nodeId] has still to be told, which it has not after this. */
    fun tell(nodeId: Int): Boolean = told.add(nodeId)
}

/**
 * The assets the Host registered, by id.
 *
 * The Host owns the lifetime: `RegisterAsset` puts one in, `ReleaseAsset` takes it out, and
 * an id that names neither is a reported protocol error rather than a guess or a crash.
 *
 * Reading is a map lookup and allocates nothing, so a frame that draws the same picture
 * again costs a lookup and the draw.
 */
class AssetCache {
    private val entries = mutableStateMapOf<Int, Asset>()

    fun asset(assetId: Int): Asset? = entries[assetId]

    /**
     * The most pixels a side the application's icon is shown at, or 0 where the platform
     * does not say. Set before the first batch, which carries the icon.
     */
    var iconSide = 0

    /** The picture the application named as its icon, or 0. The Host names it before it sends it. */
    internal var iconAsset = 0

    /** Ids whose bytes were asked of the Host since they were last let go of. */
    private val requested = HashSet<Int>()

    /** Ids asked for and not yet sent to the Host, oldest first. */
    private val wanted = ArrayList<Int>()

    /**
     * Ids a text waits for with no face of its font to draw in: the first family of the font
     * it is set in has not arrived, so the window waits for it rather than show boxes. State, because the window's drawing reads
     * it: while any is here the window keeps the picture it drew last.
     */
    private val holding = mutableStateListOf<Int>()

    /** Whether a text is waiting for a font it has no face of, so the window holds its picture. */
    val holdingFrame: Boolean get() = holding.isNotEmpty()

    /** Stops waiting for every font asked for so far: they took too long, and the letters are drawn as missing glyphs. */
    internal fun endHold() {
        holding.clear()
    }

    /** Stacks with a family whose bytes are still on the Host, by id, made again as they arrive. */
    private val lazyStacks = HashMap<Int, LazyStack>()

    private class LazyStack(val bytes: ByteArray, val faces: IntArray)

    /**
     * How a request for bytes asks for the frame that sends it. The composition installs the
     * frame source it serves here. A request made before there was one is sent as soon as
     * there is.
     */
    var wake: () -> Unit = {}
        set(value) {
            field = value
            if (wanted.isNotEmpty()) value()
        }

    /**
     * Asks the Host for the bytes of [assetId], which a font list or a stack named as a font
     * the Host has not sent: once per id until it is let go of. The request goes out at the
     * top of the next frame ([drainWanted]), never from inside the composition or the measure
     * call that found the letter, because the Host answers with a batch of its own.
     */
    internal fun want(assetId: Int, hold: Boolean = false) {
        if (hold && !entries.containsKey(assetId) && assetId !in holding && assetId !in heldOnce) {
            holding += assetId
            heldOnce += assetId
        }
        if (entries.containsKey(assetId) || !requested.add(assetId)) return
        wanted += assetId
        wake()
    }

    /** Hands every id asked for since the last call to [send], oldest first. */
    internal fun drainWanted(send: (Int) -> Unit) {
        while (wanted.isNotEmpty()) send(wanted.removeAt(0))
    }

    /** Ids the window has already waited for: a font that took too long is not waited for again. */
    private val heldOnce = HashSet<Int>()

    /** Registered ids, for tests that check what the cache is holding. */
    internal val size: Int get() = entries.size

    /**
     * Reads the bytes and keeps the result. Returns the error to report, or null.
     *
     * `kindTag` is the raw wire tag: a kind this Renderer cannot read has to be reported
     * without stopping the rest of the batch.
     */
    internal fun register(assetId: Int, kindTag: Int, bytes: ByteArray): TableError? {
        refusals.remove(assetId)
        val kind = assetKindForTag(kindTag)
            ?: return refuse(
                assetId,
                ImageErrorCode.Unsupported,
                TableError.UNSUPPORTED_ASSET,
                "asset $assetId has kind tag $kindTag, which this renderer cannot read",
            )
        decodeWarning = null
        pending.remove(assetId)
        headerMismatch(assetId, kind, bytes)?.let { return it }
        // Judged from the header, so that the pixels of a picture this large are never read.
        pictureHeaderSize(bytes)?.takeIf { kind in PICTURE_KINDS && it.pixels > LARGEST_PICTURE_PIXELS }?.let { size ->
            return refuse(
                assetId,
                ImageErrorCode.TooLarge,
                TableError.UNREADABLE_ASSET,
                "asset $assetId is a picture of ${size.width} by ${size.height} pixels, and this renderer " +
                    "reads pictures of up to $LARGEST_PICTURE_PIXELS pixels",
            )
        }
        if (kind == AssetKind.Avif) {
            when (val read = decodeAvif(assetId, bytes)) {
                AvifRead.Later -> {
                    // Read by a decoder that answers later, the browser's. The id is held
                    // so that a picture naming it waits rather than being reported missing.
                    entries.remove(assetId)
                    pending += assetId
                    return null
                }
                is AvifRead.Now -> if (read.bitmap == null) {
                    return refuse(
                        assetId,
                        read.code,
                        TableError.UNREADABLE_ASSET,
                        "asset $assetId could not be read as Avif: ${read.reason}",
                    )
                }
            }
        }
        // Every platform refuses the same bytes, before its own loader sees them: one loader
        // reads WOFF and another does not, and Android's answers bytes it cannot read with
        // the system face rather than with nothing.
        if (kind == AssetKind.Font && !isFontStack(bytes)) {
            fontFileProblem(bytes)?.let {
                return refuse(assetId, ImageErrorCode.Unreadable, TableError.UNREADABLE_ASSET, "asset $assetId $it")
            }
        }
        if (kind == AssetKind.Svg && SvgNesting(bytes.decodeToString()).deeperThan(SVG_NESTING_LIMIT)) {
            return refuse(
                assetId,
                ImageErrorCode.Unreadable,
                TableError.UNREADABLE_ASSET,
                "asset $assetId is an SVG nested more than $SVG_NESTING_LIMIT elements deep, which this renderer does not read",
            )
        }
        val asset = try {
            largeAsset(kind, bytes) ?: decode(kind, bytes)
        } catch (error: Throwable) {
            // A corrupt or truncated file is the Host's mistake and gets reported as one.
            // Letting the decoder's exception out would take the composition down with it.
            if (error is InterruptedException) throw error
            return refuse(
                assetId,
                ImageErrorCode.Unreadable,
                TableError.UNREADABLE_ASSET,
                "asset $assetId could not be read as $kind: ${error.message ?: "unreadable"}",
            )
        }
        if (asset == null) {
            val reason = if (kind == AssetKind.VectorIcon) {
                "does not name one of the icons this renderer draws"
            } else {
                "could not be read as $kind by this platform's graphics"
            }
            return refuse(assetId, ImageErrorCode.Unreadable, TableError.UNREADABLE_ASSET, "asset $assetId $reason")
        }
        (asset as? Asset.Raster)?.large?.onUnreadable = { cause, isShown -> largeUnreadable(assetId, asset, kind, cause, isShown) }
        ((asset as? Asset.Raster)?.animation as? FramePicture)?.onUnreadable = { index, cause ->
            // Released, or registered again, since: the picture is nobody's any more.
            if (entries[assetId] === asset) {
                lateError(
                    TableError(
                        TableError.UNREADABLE_ASSET,
                        "asset $assetId stopped playing: its frame ${index + 1} could not be read as " +
                            "$kind (${cause.message ?: "unreadable"}), so the last frame read stays",
                    ),
                )
            }
        }
        if (assetId == iconAsset && iconSide > 0 && kind != AssetKind.Avif) {
            (asset as? Asset.Raster)?.keepAsIcon(iconSide) { decodeRasterAsset(bytes) }
        }
        val replaced = entries.put(assetId, asset)
        if (replaced is Asset.Font) letGoOfFiles(replaced)
        holding.remove(assetId)
        if (kind == AssetKind.Font) {
            if (isFontStack(bytes)) {
                val faces = fontStackLazyFaces(bytes)
                if (faces.isEmpty()) lazyStacks.remove(assetId) else lazyStacks[assetId] = LazyStack(bytes, faces)
            } else {
                remakeStacksNaming(assetId)
            }
        }
        // Kept and drawn, but with a field the renderer could not honour, which the Host
        // is told about.
        val warning = decodeWarning ?: return null
        decodeWarning = null
        return TableError(TableError.UNREADABLE_ASSET, "asset $assetId: $warning")
    }

    /**
     * Keeps a font file that is part of the program: [length] bytes at [address], which are
     * there for as long as the process is. Returns the error to report, or null.
     *
     * The id behaves as one given to [register] does. What differs is that no copy of the
     * file is kept, here or in the graphics library.
     */
    internal fun registerStaticFont(assetId: Int, address: Long, length: Int): TableError? {
        refusals.remove(assetId)
        pending.remove(assetId)
        if (address == 0L || length <= 0) {
            return TableError(TableError.UNREADABLE_ASSET, "asset $assetId names a font file of $length bytes at $address")
        }
        val read = try {
            decodeStaticFontAsset(address, length)
        } catch (error: Throwable) {
            if (error is InterruptedException) throw error
            StaticFontRead.Refused(error.message ?: "unreadable")
        }
        return when (read) {
            StaticFontRead.Unsupported -> TableError(
                TableError.UNSUPPORTED_ASSET,
                "asset $assetId is a font named by its address, which this renderer does not read: send its bytes",
            )
            is StaticFontRead.Refused ->
                TableError(TableError.UNREADABLE_ASSET, "asset $assetId could not be read as Font: ${read.reason}")
            is StaticFontRead.Read -> {
                val replaced = entries.put(assetId, read.font)
                if (replaced is Asset.Font) letGoOfFiles(replaced)
                holding.remove(assetId)
                // The id may have been a font list until now.
                lazyStacks.remove(assetId)
                remakeStacksNaming(assetId)
                null
            }
        }
    }

    /** Why the last registration of an id was refused, until it is released or registered again. */
    private val refusals = mutableStateMapOf<Int, AssetRefusal>()

    /** Why the last registration of [assetId] was refused, or null where it was not. */
    internal fun refusal(assetId: Int): AssetRefusal? = refusals[assetId]

    /** Remembers why [assetId] was refused, for every image that names it, and gives the error to report. */
    private fun refuse(assetId: Int, code: ImageErrorCode, error: Int, message: String): TableError {
        refusals[assetId] = AssetRefusal(code, message)
        return TableError(error, message)
    }

    // What the decoder could not honour in an asset it still read, for the registration
    // that is under way. A brush whose ellipse cannot be drawn is drawn as a circle.
    private var decodeWarning: String? = null

    /**
     * Forgets every registration, for a Renderer that is throwing its tree away and asking
     * the Host to send the whole of it again. The ids in the new batch are the Host's to
     * assign from nothing, so keeping the old entries would leave pictures nobody names.
     */
    internal fun clear() {
        val fonts = entries.values.filterIsInstance<Asset.Font>()
        entries.clear()
        fonts.forEach(::letGoOfFiles)
        requested.clear()
        wanted.clear()
        lazyStacks.clear()
        holding.clear()
        heldOnce.clear()
        pending.clear()
        refusals.clear()
        iconAsset = 0
    }

    internal fun release(assetId: Int): TableError? {
        refusals.remove(assetId)
        if (pending.remove(assetId)) return null
        val removed = entries.remove(assetId)
            ?: return TableError(
                TableError.UNKNOWN_ASSET,
                "ReleaseAsset for asset $assetId, which is not registered",
            )
        if (removed is Asset.Font) letGoOfFiles(removed)
        // A face let go of is asked for again the next time a letter needs it.
        requested.remove(assetId)
        heldOnce.remove(assetId)
        lazyStacks.remove(assetId)
        remakeStacksNaming(assetId)
        return null
    }

    /**
     * Lets go of [font]'s files that no font still registered draws with. A face released
     * while a stack still names it keeps its file until the stack goes too.
     */
    private fun letGoOfFiles(font: Asset.Font) {
        if (font.files.isEmpty()) return
        val kept = HashSet<FontFile>()
        for (other in entries.values) {
            if (other is Asset.Font) kept.addAll(other.files)
        }
        for (file in font.files) {
            if (file !in kept) file.release()
        }
    }

    /**
     * Reads again every stack that names [faceId] as a face the Host had not sent, now that
     * it has arrived or been let go of. The stack is a new font with a new chain, so
     * everything set in it is measured and drawn again with the family as it now is.
     */
    private fun remakeStacksNaming(faceId: Int) {
        for ((stackId, stack) in lazyStacks.entries.toList()) {
            if (faceId !in stack.faces) continue
            val remade = try {
                decodeFontStack(stack.bytes, entries::get, ::want)
            } catch (refused: IllegalArgumentException) {
                // The id became something that is not a face. The stack stays as it was.
                continue
            }
            val old = entries.put(stackId, remade)
            if (old is Asset.Font) letGoOfFiles(old)
        }
    }

    private fun raster(
        kind: AssetKind,
        bytes: ByteArray,
        bitmap: ImageBitmap,
        animation: AnimatedPicture? = null,
    ): Asset.Raster = Asset.Raster(bitmap, animation, pixelSizeOf(kind, bytes, bitmap))

    /**
     * The picture in [bytes] as one that is read when it is first laid out, or null for one
     * that is read now: a small one, one that plays, and whatever is no picture.
     */
    private fun largeAsset(kind: AssetKind, bytes: ByteArray): Asset? {
        if (kind !in PICTURE_KINDS) return null
        val said = pictureHeaderSize(bytes) ?: return null
        if (said.pixels <= READ_WHOLE_PIXELS) return null
        if (kind == AssetKind.Avif) {
            // Read before this by [decodeAvif]: what a file turns itself by is known only then.
            val whole = lastAvif ?: return null
            lastAvif = null
            val size = pixelSizeOf(kind, bytes, whole)
            return Asset.Raster(LargePicture(size, whole) { sample -> avifAgain(bytes)?.sampledFrom(size, sample) })
        }
        if (kind == AssetKind.Gif || (kind == AssetKind.Webp && webpHasFrames(bytes))) {
            decodeAnimatedAsset(bytes) { why -> decodeWarning = why }?.let { return raster(kind, bytes, it.first, it) }
        }
        val size = rasterSizeOf(bytes) ?: return null
        return Asset.Raster(LargePicture(size) { sample -> decodeRasterAsset(bytes, sample) })
    }

    /** The AVIF in [bytes] read once more, for a place that draws it larger. */
    private suspend fun avifAgain(bytes: ByteArray): ImageBitmap? =
        platformAvifDecoder?.let { runCatching { it(bytes) }.getOrNull() }
            ?: bundledAvifDecoder?.let { runCatching { it(bytes) }.getOrNull() }
            ?: laterAvifDecoder?.let { later -> suspendCoroutine<ImageBitmap?> { answer -> later(bytes) { answer.resume(it) } } }

    /**
     * The file of a large picture turned out to be damaged. With nothing read before, it is
     * refused as it would have been at registration. With a smaller picture on screen, that stays.
     */
    private fun largeUnreadable(assetId: Int, asset: Asset, kind: AssetKind, cause: Throwable?, isShown: Boolean) {
        // Released, or registered again, since: the picture is nobody's any more.
        if (entries[assetId] !== asset) return
        val why = cause?.message ?: "unreadable"
        if (isShown) {
            lateError(
                TableError(
                    TableError.UNREADABLE_ASSET,
                    "asset $assetId could not be read again as $kind at a larger size ($why), so the smaller picture stays",
                ),
            )
            return
        }
        val error = refuse(
            assetId,
            ImageErrorCode.Unreadable,
            TableError.UNREADABLE_ASSET,
            "asset $assetId could not be read as $kind: $why",
        )
        entries.remove(assetId)
        lateError(error)
    }

    private fun decode(kind: AssetKind, bytes: ByteArray): Asset? = when (kind) {
        AssetKind.Png, AssetKind.Jpeg -> decodeRasterAsset(bytes)?.let { raster(kind, bytes, it) }

        // A GIF or a WebP with more than one frame is kept with its frames, to be played
        // where it is drawn as an image. One with a single frame is a still like a PNG.
        AssetKind.Webp, AssetKind.Gif -> {
            val animation = decodeAnimatedAsset(bytes) { why -> decodeWarning = why }
            if (animation != null) {
                raster(kind, bytes, animation.first, animation)
            } else {
                decodeRasterAsset(bytes)?.let { raster(kind, bytes, it) }
            }
        }

        // Read before this by [decodeAvif], which is where the decoder is chosen.
        AssetKind.Avif -> lastAvif?.let { raster(kind, bytes, it) }.also { lastAvif = null }

        AssetKind.Svg -> decodeVectorAsset(bytes)?.let(Asset::Vector)

        // A stack names faces registered before it, so like an image brush it is read
        // against what this cache already holds. Anything else is a font file.
        AssetKind.Font -> if (isFontStack(bytes)) {
            decodeFontStack(bytes, entries::get, ::want)
        } else {
            decodeFontAsset(bytes)
        }

        // An image brush names a picture registered in its own right, so the lookup is
        // into what this cache is already holding. A brush registered before the picture
        // it names is unreadable and says so, rather than drawing nothing quietly.
        AssetKind.Brush -> decodeBrushAsset(bytes, { why -> decodeWarning = why }, entries::get)
            ?.let(Asset::Brush)

        // A vector icon registers a meaning, so its bytes are the role tag and nothing
        // else. There is no artwork on the wire and no icon name to look up at run time.
        AssetKind.VectorIcon -> iconRole(bytes)?.let(Asset::Symbol)

        // Nothing to read: the record that names it takes the bytes as they are.
        AssetKind.Bytes -> Asset.Bytes(bytes)
    }

    /**
     * The refusal for bytes whose header names another format than the kind they were
     * registered as, or null where they agree.
     *
     * A WebP, a GIF and an AVIF are refused outright, so that no registration draws only
     * because a decoder recognised the bytes on its own. A PNG or a JPEG that disagrees is
     * still drawn, as it always was, and the Host is warned: applications exist that send a
     * JPEG under the PNG kind, and refusing them now would break them.
     */
    private fun headerMismatch(assetId: Int, kind: AssetKind, bytes: ByteArray): TableError? {
        val strict = kind == AssetKind.Webp || kind == AssetKind.Gif || kind == AssetKind.Avif
        if (!strict && kind != AssetKind.Png && kind != AssetKind.Jpeg) return null
        val named = rasterHeaderKind(bytes)
        if (named == kind) return null
        val what = named?.let { "that of a $it" } ?: "none this renderer knows"
        if (strict) {
            return refuse(
                assetId,
                ImageErrorCode.Unreadable,
                TableError.UNREADABLE_ASSET,
                "asset $assetId was registered as $kind but its header is $what, so it is " +
                    "not registered; register it under the kind its bytes are",
            )
        }
        decodeWarning = "registered as $kind but its header is $what; it is drawn anyway, " +
            "and a later version may refuse a kind that disagrees with the bytes"
        return null
    }

    /** What reading an AVIF came to. */
    private sealed interface AvifRead {
        /** Read in the call, or not readable, with the reason. */
        class Now(
            val bitmap: ImageBitmap?,
            val reason: String,
            val code: ImageErrorCode = ImageErrorCode.Unreadable,
        ) : AvifRead

        /** Handed to a decoder that answers later. */
        data object Later : AvifRead
    }

    // The picture [decodeAvif] read for the registration under way, for [decode] to keep.
    private var lastAvif: ImageBitmap? = null

    /**
     * Reads an AVIF with the system's decoder where there is one, and with the decoder the
     * renderer carries where there is not, so that the picture draws on every platform.
     */
    private fun decodeAvif(assetId: Int, bytes: ByteArray): AvifRead {
        val tried = mutableListOf<String>()
        platformAvifDecoder?.let { system ->
            val bitmap = try {
                system(bytes)
            } catch (error: Throwable) {
                if (error is InterruptedException) throw error
                null
            }
            if (bitmap != null) {
                lastAvif = bitmap
                return AvifRead.Now(bitmap, "")
            }
            tried += "the system's decoder could not read it"
        }
        bundledAvifDecoder?.let { bundled ->
            val bitmap = try {
                bundled(bytes)
            } catch (error: Throwable) {
                if (error is InterruptedException) throw error
                null
            }
            if (bitmap != null) {
                lastAvif = bitmap
                return AvifRead.Now(bitmap, "")
            }
            tried += "the bundled decoder could not read it"
        }
        laterAvifDecoder?.let { later ->
            later(bytes) { bitmap -> arrived(assetId, bytes, bitmap) }
            return AvifRead.Later
        }
        if (tried.isEmpty()) return AvifRead.Now(null, NO_AVIF_DECODER, ImageErrorCode.Unsupported)
        return AvifRead.Now(null, tried.joinToString("; "))
    }

    /** Ids whose picture a decoder that answers later is still reading. */
    private val pending = HashSet<Int>()

    /** Whether the picture under [assetId] is still being read, so drawing it waits rather than reports it missing. */
    internal fun isPending(assetId: Int): Boolean = assetId in pending

    /**
     * Where a picture that turns out unreadable after its registration was accepted, or a
     * frame of one that plays, is reported. The composition installs the Host's error report here.
     */
    var lateError: (TableError) -> Unit = {}

    private fun arrived(assetId: Int, bytes: ByteArray, bitmap: ImageBitmap?) {
        // Released, or registered again, while it was being read: the answer is for nobody.
        if (!pending.remove(assetId)) return
        if (bitmap != null) {
            lastAvif = bitmap
            val asset = largeAsset(AssetKind.Avif, bytes) ?: Asset.Raster(bitmap)
            lastAvif = null
            (asset as? Asset.Raster)?.large?.onUnreadable =
                { cause, isShown -> largeUnreadable(assetId, asset, AssetKind.Avif, cause, isShown) }
            entries[assetId] = asset
        } else {
            lateError(
                refuse(
                    assetId,
                    ImageErrorCode.Unreadable,
                    TableError.UNREADABLE_ASSET,
                    "asset $assetId could not be read as Avif by the browser",
                ),
            )
        }
    }

    private fun iconRole(bytes: ByteArray): IconRole? {
        if (bytes.size < 2) return null
        val tag = (bytes[0].toInt() and 0xFF) or ((bytes[1].toInt() and 0xFF) shl 8)
        return IconRole.entries.getOrNull(tag - 1)
    }
}

/**
 * How deep an SVG may be nested. The readers go down a document by calling themselves, a few
 * hundred bytes of stack a level or more, on stacks as small as a megabyte. Drawings nest a few dozen deep.
 */
private const val SVG_NESTING_LIMIT = 256

/**
 * How deep an SVG goes, found without going down it: elements inside elements, and elements
 * that draw another by its id (`use`, a gradient, a pattern, a clip), each of which is one
 * more level to whoever reads or draws the document.
 *
 * It reads just enough of the text for that, and says nothing about whether the document is
 * well formed. An end that matches no open element is left out, so a damaged document is
 * counted deeper rather than shallower.
 */
internal class SvgNesting(private val text: String) {
    private class Open(val name: String, val id: String?)

    /** An element [target] drawn from [depth] levels below where it was counted from. */
    private class Reference(val target: String, val depth: Int)

    private val unclosed = ArrayList<Open>()
    private val references = ArrayList<Reference>()

    /** For each id, how many levels are inside its element, and what is drawn from in there. */
    private val heights = HashMap<String, Int>()
    private val inside = HashMap<String, ArrayList<Reference>>()

    fun deeperThan(limit: Int): Boolean {
        var at = text.indexOf('<')
        while (at >= 0) {
            val next = when {
                text.startsWith("<!--", at) -> past("-->", at + 4)
                text.startsWith("<![CDATA[", at) -> past("]]>", at)
                text.startsWith("<?", at) -> past("?>", at)
                text.startsWith("<!", at) -> pastDeclaration(at)
                text.startsWith("</", at) -> endTag(at)
                else -> startTag(at, limit) ?: return true
            }
            at = text.indexOf('<', next)
        }
        val known = HashMap<String, Int>()
        return references.any { it.depth + levels(it.target, 0, limit, known, HashSet()) > limit }
    }

    private fun past(end: String, from: Int): Int = text.indexOf(end, from).let { if (it < 0) text.length else it + end.length }

    /** A document type can hold declarations of its own in brackets, which end in `>` too. */
    private fun pastDeclaration(from: Int): Int {
        var brackets = 0
        for (index in from until text.length) {
            when (text[index]) {
                '[' -> brackets++
                ']' -> brackets--
                '>' -> if (brackets <= 0) return index + 1
            }
        }
        return text.length
    }

    private fun endTag(from: Int): Int {
        val end = text.indexOf('>', from).let { if (it < 0) text.length else it }
        if (unclosed.lastOrNull()?.name == text.substring(from + 2, end).trim()) unclosed.removeAt(unclosed.lastIndex)
        return minOf(end + 1, text.length)
    }

    /** Reads a start tag. Null once the element is deeper than [limit]. */
    private fun startTag(from: Int, limit: Int): Int? {
        var at = from + 1
        while (at < text.length && !text[at].isWhitespace() && text[at] != '>' && text[at] != '/') at++
        val name = text.substring(from + 1, at)
        var id: String? = null
        var targets: ArrayList<String>? = null
        while (at < text.length && text[at] != '>') {
            val quote = text[at]
            if (quote != '"' && quote != '\'') {
                at++
                continue
            }
            val end = text.indexOf(quote, at + 1).let { if (it < 0) text.length else it }
            val value = text.substring(at + 1, end)
            if (id == null && attributeBefore(at) == "id") id = value
            // `#name`, alone in an `href` or inside `url(...)`. A colour written the same way
            // names no element, so it counts for nothing.
            val mark = value.indexOf('#')
            if (mark >= 0) {
                val target = value.substring(mark + 1).takeWhile { it != ')' && it != '"' && it != '\'' && !it.isWhitespace() }
                if (target.isNotEmpty()) targets = (targets ?: ArrayList()).also { it += target }
            }
            at = minOf(end + 1, text.length)
        }
        val alone = at > from && at <= text.length && text[at - 1] == '/'
        unclosed += Open(name, id)
        if (unclosed.size > limit) return null
        for ((level, ancestor) in unclosed.withIndex()) {
            val named = ancestor.id ?: continue
            val below = unclosed.size - level
            if (below > (heights[named] ?: 0)) heights[named] = below
            targets?.forEach { inside.getOrPut(named) { ArrayList() }.add(Reference(it, below)) }
        }
        targets?.forEach { references += Reference(it, unclosed.size) }
        if (alone) unclosed.removeAt(unclosed.lastIndex)
        return minOf(at + 1, text.length)
    }

    /** The name of the attribute whose value opens with the quote at [quote]. */
    private fun attributeBefore(quote: Int): String {
        var end = quote
        while (end > 0 && (text[end - 1].isWhitespace() || text[end - 1] == '=')) end--
        var start = end
        while (start > 0 && !text[start - 1].isWhitespace() && text[start - 1] != '"' && text[start - 1] != '\'') start--
        return text.substring(start, end)
    }

    /**
     * The levels the element [id] adds where it is drawn, its own references followed. Never
     * goes deeper than [limit] itself, and an element that reaches itself ends there, as it
     * does in the readers.
     */
    private fun levels(id: String, hops: Int, limit: Int, known: HashMap<String, Int>, path: HashSet<String>): Int {
        if (hops > limit) return limit + 1
        known[id]?.let { return it }
        var most = heights[id] ?: return 0
        if (!path.add(id)) return 0
        for (reference in inside[id].orEmpty()) {
            most = maxOf(most, reference.depth + levels(reference.target, hops + 1, limit, known, path))
            if (most > limit) break
        }
        path.remove(id)
        known[id] = most
        return most
    }
}

/**
 * Families tried a letter at a time, the way CSS reads a `font-family` list.
 *
 * Text is set in the first family, and each letter that family has no glyph for is set in
 * the next family that has one. A family whose letters are not known here (an installed or
 * a generic family) takes every letter that reaches it, and ends the chain. Letters that no
 * family has are looked for in [platformFallbackFamilies], and after those are left to the
 * platform's own fallback, which is what happened to every letter before the chain existed.
 *
 * Compose sets a run of text in one family and asks the platform for a letter it lacks,
 * and the platform answers from the machine's fonts before anything the application
 * registered. So the chain is applied as spans: [spans] says which stretches of a text go
 * to a later family, and every place that lays text out in a chained family adds them.
 */
class FontChain(val members: List<Member>) {
    init {
        require(members.isNotEmpty()) { "a font chain has at least one family" }
    }

    /** Whether the first family is one whose bytes have not arrived. */
    private val firstPending = members[0].pending != null

    /** Whether any family is. */
    private val anyPending = members.any { it.pending != null }

    /**
     * One family of the chain, and which letters it has, or null where that is unknown.
     *
     * [pending] is set for a family whose bytes are still on the Host: a `LazyAsset` of a
     * font list, or a lazy family of a stack, before they arrive. It takes every letter that
     * reaches it, as a family whose letters are unknown does, so no letter falls past it to
     * a later family or the machine's own fonts. Those letters are drawn as missing glyphs
     * ([MissingGlyphFaces]) and the bytes are asked for.
     */
    class Member(
        val family: FontFamily,
        hasGlyph: ((Int) -> Boolean)?,
        val pending: PendingFace? = null,
    ) {
        private val ask = hasGlyph
        private val known = HashMap<Int, Boolean>()

        /** The answers for ASCII, which is most of what is asked: 0 not asked, 1 has, 2 lacks. */
        private val ascii = ByteArray(128)

        fun has(codePoint: Int): Boolean {
            val ask = ask ?: return true
            if (codePoint in ascii.indices) {
                if (ascii[codePoint] == 0.toByte()) ascii[codePoint] = if (ask(codePoint)) 1 else 2
                return ascii[codePoint] == 1.toByte()
            }
            return known.getOrPut(codePoint) { ask(codePoint) }
        }
    }

    /** The family text in this chain is set in. */
    val primary: FontFamily get() = members.first().family

    /**
     * The stretches of [text] whose letters come from a family after the first, or from
     * one of [platformFallbackFamilies], each with the span style that sets them there.
     * Empty where the first family has every letter, which is the usual case and costs a
     * lookup per letter.
     *
     * A letter that changes how the one before it is drawn (a combining mark, a joiner, a
     * variation selector) stays with that letter, so a syllable is never split between two
     * faces.
     */
    fun spans(text: String): List<AnnotatedString.Range<SpanStyle>> {
        val fallback = platformFallbackFamilies
        if (text.isEmpty() || (members.size + fallback.size < 2 && !anyPending)) return emptyList()
        val out = ArrayList<AnnotatedString.Range<SpanStyle>>()
        var runStart = 0
        var runMember = UNSET
        var index = 0
        while (index < text.length) {
            val codePoint = codePointAt(text, index)
            val width = if (codePoint > 0xFFFF) 2 else 1
            val member = if (index > 0 && attaches(codePoint)) runMember else memberFor(codePoint, fallback)
            if (member != runMember) {
                if (spanned(runMember)) addRun(out, runMember, runStart, index, fallback, text)
                runStart = index
                runMember = member
            }
            index += width
        }
        if (spanned(runMember)) addRun(out, runMember, runStart, text.length, fallback, text)
        return out
    }

    /**
     * Whether letters drawn by [member] need a span: every family after the first, and the
     * first as well while its bytes have not arrived, because its letters are drawn as
     * missing glyphs and not in the family the text is set in.
     */
    private fun spanned(member: Int): Boolean = member > 0 || (member == 0 && firstPending)

    /**
     * Which family draws [codePoint]: an index into [members], or past their end, into
     * [fallback]. Zero, the first family, where nothing has the letter. [UNSET] for a
     * control character, which no family is asked about and no span covers.
     */
    private fun memberFor(codePoint: Int, fallback: List<Member>): Int {
        if (codePoint < 0x20) return UNSET
        if (members[0].has(codePoint)) return 0
        for (at in 1 until members.size) {
            if (members[at].has(codePoint)) return at
        }
        for (at in fallback.indices) {
            if (fallback[at].has(codePoint)) return members.size + at
        }
        return 0
    }

    private fun addRun(
        out: MutableList<AnnotatedString.Range<SpanStyle>>,
        member: Int,
        start: Int,
        end: Int,
        fallback: List<Member>,
        text: String,
    ) {
        val drawn = if (member < members.size) members[member] else fallback[member - members.size]
        val pending = drawn.pending
        if (pending == null) {
            out += AnnotatedString.Range(SpanStyle(fontFamily = drawn.family), start, end)
            return
        }
        // A letter reached a family whose bytes are not here. It is not handed on to a
        // later family or to the machine: it is drawn as a missing glyph until they arrive.
        // A letter of the first family has no face at all to be drawn in: the window
        // waits a moment for it rather than show boxes.
        pending.request(hold = member == 0)
        MissingGlyphFaces.runs(text, start, end) { from, until, family ->
            out += AnnotatedString.Range(SpanStyle(fontFamily = family ?: drawn.family), from, until)
        }
    }

    private companion object {
        /** No family: what a control character and the start of a text are. */
        const val UNSET = -1
    }
}

/**
 * A family of a chain whose bytes are still on the Host: the ids to ask for, and how.
 *
 * Asking is cheap to repeat: the cache asks the Host once per id ([AssetCache.want]), so
 * every text that reaches the family in a frame asks, and one request goes out.
 */
class PendingFace(
    val assetIds: IntArray,
    private val want: (Int, Boolean) -> Unit,
) {
    /** Asks for the bytes; [hold] when a text has no other face to draw these letters in. */
    fun request(hold: Boolean = false) {
        for (id in assetIds) want(id, hold)
    }
}

/**
 * Faces that draw letters as missing glyphs: an outlined box, a blank for white space, and
 * nothing at all for a mark or an invisible format character.
 *
 * A letter whose family is still on the Host has to be drawn somehow for the frame before
 * its bytes arrive, and it must not be drawn in a face of the machine's own: that is the
 * screen in the wrong typeface the application shipped its fonts to avoid. A family that
 * lacks the letter is no answer, because the platform then fills the letter in from the
 * machine's fonts. So the box comes from a face that has the letter.
 *
 * Which face a letter is in is fixed, and does not depend on the text it stands in: three
 * faces have every letter of the Basic Multilingual Plane between them, and every 4,096 code
 * points above it have one. A face made for the letters of one stretch of text is a new face
 * for nearly every stretch, and a long conversation held 23 MB of them. Measuring and drawing
 * a text get the same face, so they agree on the width the boxes take.
 */
internal object MissingGlyphFaces {
    /** The face's units, and how wide its box is in them: three fifths of an em. */
    const val UNITS_PER_EM = 1000
    const val ADVANCE = 600

    /** How wide its blank for white space is: a quarter of an em. */
    const val SPACE_ADVANCE = 250

    /** The faces made, by number. */
    private val made = HashMap<Int, FontFamily>()
    private var base: FontFamily? = null

    /**
     * The family of a font list whose first candidate has not arrived: a face of this kind
     * made for the space alone, so the text has a family with no letters of the machine's in
     * it. Every letter of that text is drawn from one of [runs] by a span.
     */
    val empty: FontFamily
        get() = base ?: (fresh() ?: FontFamily.Default).also { base = it }

    /**
     * A family of its own, for a stack whose first family has not arrived: a theme finds a
     * stack by the identity of its first family, so two stacks must not share one.
     */
    fun fresh(): FontFamily? = decode(intArrayOf(SPACE))

    /**
     * The stretches of [text] from [start] to [end] that one face draws, in order, each with
     * its family, or null where the platform could not read the face. White space, punctuation
     * and marks are in every face and never end a stretch.
     */
    fun runs(text: String, start: Int, end: Int, use: (Int, Int, FontFamily?) -> Unit) {
        var from = start
        var face = IN_EVERY_FACE
        var index = start
        while (index < end) {
            val codePoint = codePointAt(text, index)
            val next = faceOf(codePoint)
            if (next != IN_EVERY_FACE && next != face) {
                if (face != IN_EVERY_FACE) {
                    use(from, index, family(face))
                    from = index
                }
                face = next
            }
            index += if (codePoint > 0xFFFF) 2 else 1
        }
        if (from < end) use(from, end, family(if (face == IN_EVERY_FACE) LETTERS else face))
    }

    /** The number of the face that draws [codePoint], or [IN_EVERY_FACE]. */
    internal fun faceOf(codePoint: Int): Int = when {
        shared.any { codePoint in it } -> IN_EVERY_FACE
        codePoint > 0xFFFF -> codePoint / BLOCK
        codePoint in ideographs -> IDEOGRAPHS
        codePoint in privateUse -> PRIVATE_USE
        else -> LETTERS
    }

    /** What the face numbered [face] has, sorted. */
    internal fun codePointsOf(face: Int): IntArray {
        val own = when (face) {
            LETTERS -> listOf(0x20 until ideographs.first, ideographs.last + 1 until SURROGATES, privateUse.last + 1 until 0xFFFF)
            IDEOGRAPHS -> shared + listOf(ideographs)
            PRIVATE_USE -> shared + listOf(privateUse)
            else -> shared + listOf(face * BLOCK until (face + 1) * BLOCK)
        }
        return own.sortedBy { it.first }.flatMap { it }.toIntArray()
    }

    private fun family(face: Int): FontFamily? =
        made[face] ?: decode(codePointsOf(face))?.also { made[face] = it }

    private fun decode(codePoints: IntArray): FontFamily? = try {
        decodeFontAsset(missingGlyphFont(codePoints))?.family
    } catch (failure: RuntimeException) {
        null
    }

    private const val SPACE = 0x20
    private const val SURROGATES = 0xD800

    /** How many code points above the Basic Multilingual Plane one face has. */
    private const val BLOCK = 0x1000

    internal const val IN_EVERY_FACE = -1

    /** Every script but the ideographs: the face nearly every text is drawn with. */
    internal const val LETTERS = 0
    internal const val IDEOGRAPHS = 1

    /** Where the fonts of icons have theirs. */
    internal const val PRIVATE_USE = 2

    private val ideographs = 0x3400..0x9FFF
    private val privateUse = 0xE000..0xF8FF

    /**
     * What stands among the letters of any script: Latin, the combining marks, general
     * punctuation, kana and the punctuation of the ideographs, variation selectors, and the
     * wide forms.
     */
    private val shared = listOf(
        0x20..0xFF,
        0x300..0x36F,
        0x2000..0x206F,
        0x3000..0x30FF,
        0xFE00..0xFE0F,
        0xFF00..0xFFEF,
    )
}

/** Glyph ids of a missing glyph face: `.notdef`, the box, the blank, and nothing. */
private const val GLYPH_BOX = 1
private const val GLYPH_BLANK = 2
private const val GLYPH_NONE = 3
private const val MISSING_GLYPHS = 4

/**
 * A TrueType font that maps each of [codePoints] (sorted, distinct) to a box, to a blank for
 * white space, or to nothing with no advance for a mark or an invisible format character.
 *
 * The `cmap` table has a format 4 subtable for the code points of the Basic Multilingual Plane,
 * and a format 12 one for all of them where some are above it: the two every platform's font
 * loader reads. Format 4 takes two bytes a letter, and at most some 32,000 letters.
 */
internal fun missingGlyphFont(codePoints: IntArray): ByteArray {
    val glyphs = IntArray(codePoints.size) { missingGlyphFor(codePoints[it]) }
    val tables = listOf(
        "OS/2" to missingOs2(codePoints),
        "cmap" to missingCmap(codePoints, glyphs),
        "glyf" to missingGlyf(),
        "head" to missingHead(),
        "hhea" to missingHhea(),
        "hmtx" to missingHmtx(),
        "loca" to missingLoca(),
        "maxp" to missingMaxp(),
        "name" to missingName(),
        "post" to missingPost(),
    )
    val count = tables.size
    var power = 1
    var selector = 0
    while (power * 2 <= count) {
        power *= 2
        selector++
    }
    val directory = 12 + 16 * count
    val total = directory + tables.sumOf { padded(it.second.size) }
    return fontTable(total) {
        u32(0x00010000)
        u16(count)
        u16(power * 16)
        u16(selector)
        u16(count * 16 - power * 16)
        var offset = directory
        for ((name, data) in tables) {
            tag(name)
            u32(checksum(data))
            u32(offset)
            u32(data.size)
            offset += padded(data.size)
        }
        for ((_, data) in tables) {
            bytes(data)
            repeat(padded(data.size) - data.size) { u8(0) }
        }
    }
}

private fun missingGlyphFor(codePoint: Int): Int = when {
    attaches(codePoint) || invisible(codePoint) -> GLYPH_NONE
    codePoint <= 0xFFFF && Char(codePoint).isWhitespace() -> GLYPH_BLANK
    else -> GLYPH_BOX
}

/** A default ignorable code point: drawn as nothing by any face. */
private fun invisible(codePoint: Int): Boolean =
    codePoint == 0x00AD || codePoint == 0x034F || codePoint == 0x061C ||
        codePoint == 0x115F || codePoint == 0x3164 || codePoint == 0xFEFF || codePoint == 0xFFA0 ||
        codePoint in 0x17B4..0x17B5 ||
        codePoint in 0x180B..0x180F ||
        codePoint in 0x200B..0x200F ||
        codePoint in 0x202A..0x202E ||
        codePoint in 0x2060..0x206F ||
        codePoint in 0xFFF0..0xFFF8 ||
        codePoint in 0x1BCA0..0x1BCA3 ||
        codePoint in 0x1D173..0x1D17A ||
        codePoint in 0xE0000..0xE0FFF

private fun padded(size: Int) = (size + 3) / 4 * 4

private fun checksum(data: ByteArray): Int {
    var sum = 0
    var at = 0
    while (at < data.size) {
        var word = 0
        for (offset in 0 until 4) {
            val byte = if (at + offset < data.size) data[at + offset].toInt() and 0xFF else 0
            word = (word shl 8) or byte
        }
        sum += word
        at += 4
    }
    return sum
}

/** A big-endian writer over a buffer of a size known in advance, as font tables are. */
private class FontTableWriter(size: Int) {
    val out = ByteArray(size)
    var at = 0

    fun u8(value: Int) {
        out[at++] = value.toByte()
    }

    fun u16(value: Int) {
        u8(value ushr 8)
        u8(value)
    }

    fun u32(value: Int) {
        u16(value ushr 16)
        u16(value)
    }

    fun tag(value: String) {
        for (char in value) u8(char.code)
    }

    fun bytes(value: ByteArray) {
        value.copyInto(out, at)
        at += value.size
    }
}

private fun fontTable(size: Int, write: FontTableWriter.() -> Unit): ByteArray {
    val writer = FontTableWriter(size)
    writer.write()
    check(writer.at == size) { "a font table was declared at $size bytes and written at ${writer.at}" }
    return writer.out
}

/**
 * The box, the one glyph with an outline: two contours, the outer clockwise and the inner
 * the other way, so the inside stays empty. 56 bytes.
 */
private fun missingGlyf() = fontTable(56) {
    u16(2)
    u16(50)
    u16(0)
    u16(550)
    u16(700)
    u16(3)
    u16(7)
    u16(0)
    repeat(8) { u8(1) }
    for (x in intArrayOf(50, 0, 500, 0, -450, 400, 0, -400)) u16(x)
    for (y in intArrayOf(0, 700, 0, -700, 50, 0, 600, 0)) u16(y)
}

/** Short offsets, in halves of a byte offset: only the box has bytes. */
private fun missingLoca() = fontTable((MISSING_GLYPHS + 1) * 2) {
    u16(0)
    u16(0)
    u16(28)
    u16(28)
    u16(28)
}

private fun missingHmtx() = fontTable(MISSING_GLYPHS * 4) {
    for ((advance, bearing) in listOf(
        MissingGlyphFaces.ADVANCE to 0,
        MissingGlyphFaces.ADVANCE to 50,
        MissingGlyphFaces.SPACE_ADVANCE to 0,
        0 to 0,
    )) {
        u16(advance)
        u16(bearing)
    }
}

private fun missingHead() = fontTable(54) {
    u32(0x00010000)
    u32(0x00010000)
    u32(0)
    u32(0x5F0F3CF5)
    u16(0x000B)
    u16(MissingGlyphFaces.UNITS_PER_EM)
    repeat(4) { u32(0) }
    u16(0)
    u16(0)
    u16(550)
    u16(700)
    u16(0)
    u16(8)
    u16(2)
    u16(0)
    u16(0)
}

private fun missingHhea() = fontTable(36) {
    u32(0x00010000)
    u16(800)
    u16(-200)
    u16(0)
    u16(MissingGlyphFaces.ADVANCE)
    u16(0)
    u16(0)
    u16(550)
    u16(1)
    u16(0)
    u16(0)
    repeat(4) { u16(0) }
    u16(0)
    u16(MISSING_GLYPHS)
}

private fun missingMaxp() = fontTable(32) {
    u32(0x00010000)
    u16(MISSING_GLYPHS)
    u16(8)
    u16(2)
    repeat(2) { u16(0) }
    u16(2)
    repeat(8) { u16(0) }
}

/**
 * A format 4 subtable for the letters in the Basic Multilingual Plane, one segment each,
 * where there are few enough to fit one, and a format 12 subtable for all of them.
 */
private fun missingCmap(codePoints: IntArray, glyphs: IntArray): ByteArray {
    val bmp = codePoints.count { it < 0xFFFF }
    // Where each stretch of code points with none missing between them starts.
    val starts = (0 until bmp).filter { it == 0 || codePoints[it] != codePoints[it - 1] + 1 }
    val segments = starts.size + 1
    val format4Length = 16 + 8 * segments + 2 * bmp
    check(format4Length <= 0xFFFF) { "a missing glyph face cannot map $bmp letters of the first plane" }
    val format12 = bmp < codePoints.size
    val format12Length = if (format12) 16 + 12 * codePoints.size else 0
    val subtables = if (format12) 2 else 1
    val header = 4 + 8 * subtables
    return fontTable(header + format4Length + format12Length) {
        u16(0)
        u16(subtables)
        u16(3)
        u16(1)
        u32(header)
        if (format12) {
            u16(3)
            u16(10)
            u32(header + format4Length)
        }
        var power = 1
        var selector = 0
        while (power * 2 <= segments) {
            power *= 2
            selector++
        }
        u16(4)
        u16(format4Length)
        u16(0)
        u16(segments * 2)
        u16(power * 2)
        u16(selector)
        u16(segments * 2 - power * 2)
        for (at in starts.indices) u16(codePoints[(starts.getOrNull(at + 1) ?: bmp) - 1])
        u16(0xFFFF)
        u16(0)
        for (start in starts) u16(codePoints[start])
        u16(0xFFFF)
        repeat(starts.size) { u16(0) }
        u16(1)
        // From where each of these stands to the glyph of its stretch's first letter.
        for (at in starts.indices) u16(2 * (segments - at) + 2 * starts[at])
        u16(0)
        for (at in 0 until bmp) u16(glyphs[at])
        if (format12) {
            u16(12)
            u16(0)
            u32(format12Length)
            u32(0)
            u32(codePoints.size)
            for (at in codePoints.indices) {
                u32(codePoints[at])
                u32(codePoints[at])
                u32(glyphs[at])
            }
        }
    }
}

/** The family name, in UTF-16 big-endian, written by hand: it is ASCII, and not every target has a charset for it. */
private fun missingName(): ByteArray {
    fun utf16(text: String) = ByteArray(text.length * 2) { at -> if (at % 2 == 0) 0 else text[at / 2].code.toByte() }
    val family = utf16("compose-rust missing glyph")
    val style = utf16("Regular")
    return fontTable(6 + 24 + family.size + style.size) {
        u16(0)
        u16(2)
        u16(30)
        for ((id, text, at) in listOf(Triple(1, family, 0), Triple(2, style, family.size))) {
            u16(3)
            u16(1)
            u16(0x409)
            u16(id)
            u16(text.size)
            u16(at)
        }
        bytes(family)
        bytes(style)
    }
}

private fun missingPost() = fontTable(32) {
    u32(0x00030000)
    u32(0)
    u16(-100)
    u16(50)
    u32(0)
    repeat(4) { u32(0) }
}

private fun missingOs2(codePoints: IntArray) = fontTable(96) {
    val first = codePoints.firstOrNull()?.coerceAtMost(0xFFFF) ?: 0x20
    val last = codePoints.lastOrNull()?.coerceAtMost(0xFFFF) ?: 0x20
    u16(4)
    u16(MissingGlyphFaces.ADVANCE)
    u16(400)
    u16(5)
    u16(0)
    for (value in intArrayOf(650, 600, 0, 75, 650, 600, 0, 350, 50, 300)) u16(value)
    u16(0)
    repeat(10) { u8(0) }
    repeat(4) { u32(0) }
    tag("NONE")
    u16(0x0040)
    u16(first)
    u16(last)
    u16(800)
    u16(-200)
    u16(0)
    u16(800)
    u16(200)
    u32(1)
    u32(0)
    u16(500)
    u16(700)
    u16(0)
    u16(0x20)
    u16(1)
}

/**
 * The families a letter is looked for in when no family of its chain has it, in order.
 *
 * Empty wherever the machine has fonts of its own, because there the platform's fallback
 * finds the letter. A browser gives a canvas none, so a letter the text's families lack
 * was drawn as an empty box: the web renderer puts the fallback faces it carries here
 * before the first frame, and every chain ends in them.
 *
 * Each member says which letters it has. One that could not say would take every letter
 * that reached it, and the ones after it would never be asked.
 */
var platformFallbackFamilies: List<FontChain.Member> = emptyList()

/**
 * The normal track of a font's `trak` table: how far Apple's text system moves every
 * letter of the font apart, or together, at each size.
 *
 * Apple's own faces (SF, SF Mono, New York) carry this table, and CoreText applies it to
 * every advance it hands out, so every AppKit line and every browser on a Mac sets them
 * tracked. Skia's shaper takes its advances from the font's horizontal metrics and leaves
 * the table alone, so text set here in the same face came out wider than the same text
 * anywhere else on the machine: at 16px, SF is set 0.31px tighter per letter by the
 * table, which is 15px over a 48 letter line.
 *
 * The table gives a value in font units at a list of sizes. Between two sizes the value is
 * interpolated in a straight line, and outside the list the nearest size's value holds,
 * which is what CoreText does (measured at 4, 5, 7.5, 16.5, 150 and 200 points on macOS 26).
 */
internal class TrackTable private constructor(
    private val sizes: FloatArray,
    private val values: FloatArray,
    private val unitsPerEm: Int,
) {
    /**
     * What the table adds after every letter at [size] points, as a fraction of the size:
     * the letter spacing in em.
     */
    fun em(size: Float): Float {
        val last = sizes.size - 1
        val units = when {
            last == 0 || size <= sizes[0] -> values[0]
            size >= sizes[last] -> values[last]
            else -> {
                var upper = 1
                while (sizes[upper] < size) upper++
                val from = sizes[upper - 1]
                val to = sizes[upper]
                values[upper - 1] + (size - from) / (to - from) * (values[upper] - values[upper - 1])
            }
        }
        return units / unitsPerEm
    }

    companion object {
        private const val VERSION_1 = 0x00010000
        private const val HEADER_LENGTH = 12
        private const val TRACK_DATA_LENGTH = 8
        private const val TRACK_ENTRY_LENGTH = 8

        /**
         * Reads the normal track (track value 0) of a `trak` table, or null where the bytes
         * are not a table this reads, the table has no horizontal track data, there is no
         * normal track, or the normal track is zero at every size and so changes nothing.
         *
         * The layout is Apple's: a 12 byte header (version 1.0, format 0, the offset of the
         * horizontal track data, the offset of the vertical, a reserved word), then at that
         * offset the count of tracks, the count of sizes and the offset of the size table,
         * then one 8 byte entry per track (its value as 16.16 fixed point, a name index, and
         * the offset of its per-size values). The sizes are 16.16 fixed point and the values
         * signed 16 bit font units. Every offset counts from the start of the table.
         */
        fun parse(table: ByteArray, unitsPerEm: Int): TrackTable? {
            if (unitsPerEm <= 0 || table.size < HEADER_LENGTH) return null
            fun u16(at: Int): Int = ((table[at].toInt() and 0xFF) shl 8) or (table[at + 1].toInt() and 0xFF)
            fun i32(at: Int): Int = (u16(at) shl 16) or u16(at + 2)
            fun fits(at: Int, length: Int): Boolean = at >= 0 && length >= 0 && at.toLong() + length <= table.size
            if (i32(0) != VERSION_1 || u16(4) != 0) return null
            val horizontal = u16(6)
            if (horizontal == 0 || !fits(horizontal, TRACK_DATA_LENGTH)) return null
            val tracks = u16(horizontal)
            val count = u16(horizontal + 2)
            val sizeTable = i32(horizontal + 4)
            if (count == 0 || !fits(horizontal + TRACK_DATA_LENGTH, tracks * TRACK_ENTRY_LENGTH)) return null
            if (!fits(sizeTable, count * 4)) return null
            var normal = -1
            for (track in 0 until tracks) {
                val entry = horizontal + TRACK_DATA_LENGTH + track * TRACK_ENTRY_LENGTH
                if (i32(entry) == 0) {
                    normal = u16(entry + 6)
                    break
                }
            }
            if (normal < 0 || !fits(normal, count * 2)) return null
            val sizes = FloatArray(count) { i32(sizeTable + it * 4) / 65536f }
            for (at in 1 until count) if (sizes[at] <= sizes[at - 1]) return null
            val values = FloatArray(count) { u16(normal + it * 2).toShort().toFloat() }
            if (values.all { it == 0f }) return null
            return TrackTable(sizes, values, unitsPerEm)
        }
    }
}

/**
 * The tracking of the face text is set in, and which letters that face has.
 *
 * A letter the face has no glyph for is drawn from a fallback face, which is not tracked by
 * this face's table: CoreText tracks each face by its own table, and the faces it falls back
 * to for Hangul, kana or ideographs have none. [untracked] finds those letters so they can
 * be set without this face's tracking.
 */
internal class FontTracking(val table: TrackTable, private val hasGlyph: (Int) -> Boolean) {
    /** 0 for unknown, 1 for has a glyph, 2 for has none, for the first 256 code points. */
    private val latin = ByteArray(256)
    private val known = HashMap<Int, Boolean>()

    fun has(codePoint: Int): Boolean {
        if (codePoint < 0x20) return true
        if (codePoint < latin.size) {
            if (latin[codePoint] == 0.toByte()) latin[codePoint] = if (hasGlyph(codePoint)) 1 else 2
            return latin[codePoint] == 1.toByte()
        }
        return known.getOrPut(codePoint) { hasGlyph(codePoint) }
    }

    /**
     * The stretches of [text] whose letters this face has no glyph for, as start and end
     * pairs, flattened. Empty where the face has every letter, which is the usual case.
     * A letter that is drawn as part of the one before it stays with that letter.
     */
    fun untracked(text: String): IntArray {
        var out: IntArray? = null
        var count = 0
        var start = -1
        var index = 0
        var previousMissing = false
        while (index < text.length) {
            val codePoint = codePointAt(text, index)
            val width = if (codePoint > 0xFFFF) 2 else 1
            val missing = if (index > 0 && attaches(codePoint)) previousMissing else !has(codePoint)
            if (missing && start < 0) start = index
            if (!missing && start >= 0) {
                out = append(out, count, start, index)
                count += 2
                start = -1
            }
            previousMissing = missing
            index += width
        }
        if (start >= 0) {
            out = append(out, count, start, text.length)
            count += 2
        }
        return if (out == null) NONE else out.copyOf(count)
    }

    private fun append(out: IntArray?, count: Int, start: Int, end: Int): IntArray {
        val grown = if (out == null) IntArray(8) else if (count + 2 > out.size) out.copyOf(out.size * 2) else out
        grown[count] = start
        grown[count + 1] = end
        return grown
    }

    private companion object {
        val NONE = IntArray(0)
    }
}

/** The code point at [index], joining a surrogate pair. */
private fun codePointAt(text: String, index: Int): Int {
    val high = text[index]
    if (high.isHighSurrogate() && index + 1 < text.length) {
        val low = text[index + 1]
        if (low.isLowSurrogate()) return ((high.code - 0xD800) shl 10) + (low.code - 0xDC00) + 0x10000
    }
    return high.code
}

/** A letter drawn as part of the one before it rather than on its own. */
private fun attaches(codePoint: Int): Boolean =
    codePoint in 0x0300..0x036F || // combining diacritical marks
        codePoint in 0x1AB0..0x1AFF ||
        codePoint in 0x1DC0..0x1DFF ||
        codePoint in 0x20D0..0x20FF ||
        codePoint in 0xFE20..0xFE2F ||
        codePoint in 0xFE00..0xFE0F || // variation selectors
        codePoint in 0xE0100..0xE01EF ||
        codePoint == 0x200C || codePoint == 0x200D || // joiners
        codePoint == 0x2060 || // word joiner, which keep-all puts between letters
        codePoint == 0x200B || // zero width space, which break-all puts between letters
        codePoint in 0x1160..0x11FF || // conjoining jamo after the first
        codePoint in 0xD7B0..0xD7FF ||
        codePoint in 0x1F3FB..0x1F3FF // skin tone modifiers

/** The magic a font stack's bytes start with, which no font file starts with. */
private val FONT_STACK_MAGIC = byteArrayOf('C'.code.toByte(), 'R'.code.toByte(), 'F'.code.toByte(), 'S'.code.toByte())
private const val FONT_STACK_VERSION = 1

/**
 * The layout of a stack with a family whose bytes are still on the Host: version 1 with a
 * kind word before each family's face count, [FONT_STACK_FACES] or [FONT_STACK_LAZY_FACES].
 */
private const val FONT_STACK_LAZY_VERSION = 2
private const val FONT_STACK_FACES = 1
private const val FONT_STACK_LAZY_FACES = 4
private const val MAX_FONT_STACK_FAMILIES = 8
private const val MAX_FONT_STACK_FACES = 18

internal fun isFontStack(bytes: ByteArray): Boolean =
    bytes.size >= 4 && (0 until 4).all { bytes[it] == FONT_STACK_MAGIC[it] }

/**
 * Reads a font stack: the families of faces registered before it, in the order they are
 * tried.
 *
 * A stack that names an id which is not a registered face is refused whole, with the id in
 * the report, rather than drawn with a family missing: a screen that quietly lost its
 * Korean face is the mistake this is here to make visible. The roles that named the stack
 * then stay on the machine's own face.
 *
 * A lazy family's faces may not be here yet, and that is not a mistake: the Host keeps
 * them until they are needed. Until every one of them has arrived the family is pending
 * ([FontChain.Member.pending]): the letters that reach it are drawn as missing glyphs and
 * [want] asks for the faces that are missing. The cache reads the stack again as they
 * arrive.
 */
internal fun decodeFontStack(
    bytes: ByteArray,
    lookup: (Int) -> Asset?,
    want: (Int, Boolean) -> Unit = { _, _ -> },
): Asset.Font {
    fun word(at: Int): Int {
        require(at + 4 <= bytes.size) { "the font stack ends early" }
        return (bytes[at].toInt() and 0xFF) or
            ((bytes[at + 1].toInt() and 0xFF) shl 8) or
            ((bytes[at + 2].toInt() and 0xFF) shl 16) or
            ((bytes[at + 3].toInt() and 0xFF) shl 24)
    }
    val version = word(4)
    require(version == FONT_STACK_VERSION || version == FONT_STACK_LAZY_VERSION) {
        "font stack version $version is not one this renderer reads"
    }
    val count = word(8)
    require(count in 1..MAX_FONT_STACK_FAMILIES) { "a font stack holds 1 to $MAX_FONT_STACK_FAMILIES families, not $count" }
    var at = 12
    val members = ArrayList<FontChain.Member>(count)
    val files = ArrayList<FontFile>()
    repeat(count) {
        val lazy = if (version == FONT_STACK_LAZY_VERSION) {
            val kind = word(at)
            require(kind == FONT_STACK_FACES || kind == FONT_STACK_LAZY_FACES) {
                "a font stack family is of kind $kind, which is neither registered faces ($FONT_STACK_FACES) nor faces the Host keeps ($FONT_STACK_LAZY_FACES)"
            }
            at += 4
            kind == FONT_STACK_LAZY_FACES
        } else {
            false
        }
        val faces = word(at)
        require(faces in 1..MAX_FONT_STACK_FACES) { "a font stack family holds 1 to $MAX_FONT_STACK_FACES faces, not $faces" }
        at += 4
        val fonts = ArrayList<Asset.Font>(faces)
        val missing = ArrayList<Int>()
        repeat(faces) {
            val id = word(at)
            at += 4
            val found = lookup(id)
            if (found == null && lazy) {
                missing += id
            } else {
                val font = found as? Asset.Font
                require(font?.face != null) { "the font stack names asset $id, which is not a registered font file" }
                fonts += font!!
                files += font.files
            }
        }
        members += if (missing.isEmpty()) {
            stackMember(fonts)
        } else {
            // The first family of a stack is how a theme finds it, so it is one no other
            // stack shares. A later family is never asked for by identity.
            val family = (if (members.isEmpty()) MissingGlyphFaces.fresh() else null) ?: MissingGlyphFaces.empty
            FontChain.Member(family, hasGlyph = null, pending = PendingFace(missing.toIntArray(), want))
        }
    }
    require(at == bytes.size) { "the font stack has ${bytes.size - at} bytes after its last family" }
    // The chain's first family is made here and is a family no other text is set in: that
    // is what lets the theme tell text in this stack from text in its first face.
    return Asset.Font(family = members.first().family, chain = FontChain(members), files = files.distinct())
}

/**
 * The faces a stack names in its lazy families, which the cache reads the stack again for
 * as they arrive or are let go of. Empty for a stack with none, and for bytes that are not
 * a stack this reads, which registering refuses on its own.
 */
internal fun fontStackLazyFaces(bytes: ByteArray): IntArray {
    fun word(at: Int): Int? = if (at < 0 || at + 4 > bytes.size) {
        null
    } else {
        (bytes[at].toInt() and 0xFF) or
            ((bytes[at + 1].toInt() and 0xFF) shl 8) or
            ((bytes[at + 2].toInt() and 0xFF) shl 16) or
            ((bytes[at + 3].toInt() and 0xFF) shl 24)
    }
    val none = IntArray(0)
    if (!isFontStack(bytes) || word(4) != FONT_STACK_LAZY_VERSION) return none
    val count = word(8) ?: return none
    if (count !in 1..MAX_FONT_STACK_FAMILIES) return none
    val out = ArrayList<Int>()
    var at = 12
    repeat(count) {
        val kind = word(at) ?: return none
        val faces = word(at + 4) ?: return none
        if (faces !in 1..MAX_FONT_STACK_FACES) return none
        at += 8
        repeat(faces) {
            val id = word(at) ?: return none
            if (kind == FONT_STACK_LAZY_FACES) out += id
            at += 4
        }
    }
    return out.toIntArray()
}

/**
 * One family of a stack: its faces as one family Compose picks a weight from, and the
 * letters any of them has.
 */
private fun stackMember(fonts: List<Asset.Font>): FontChain.Member {
    val faces = fonts.map { it.face!! }
    val family = FontFamily(faces.flatMap { it.fonts })
    return FontChain.Member(family, hasGlyph = { codePoint -> faces.any { it.hasGlyph(codePoint) } })
}

/** The weight, 1 to 1000, and the slant a font file declares for itself. */
data class DeclaredFaceStyle(val weight: Int, val italic: Boolean)

/**
 * The weight and slant a font file declares in its `OS/2` table, or null where the bytes
 * are not a font that has one.
 *
 * Read from the bytes rather than asked of the platform's loader, because not every loader
 * can say. Android below API 28 answers only bold or not, so a medium and a semibold face
 * read as regular and bold, and two faces of one family claim the same weight.
 *
 * A collection (`ttcf`) is read by its first face, the one a loader opens when it is
 * handed the file.
 */
internal fun declaredFaceStyle(bytes: ByteArray): DeclaredFaceStyle? {
    fun u16(at: Int): Int? = if (at < 0 || at + 2 > bytes.size) {
        null
    } else {
        ((bytes[at].toInt() and 0xFF) shl 8) or (bytes[at + 1].toInt() and 0xFF)
    }
    fun u32(at: Int): Int? {
        val high = u16(at) ?: return null
        val low = u16(at + 2) ?: return null
        return (high shl 16) or low
    }
    fun tag(at: Int, name: String): Boolean =
        at + 4 <= bytes.size && (0 until 4).all { bytes[at + it] == name[it].code.toByte() }

    val start = if (tag(0, "ttcf")) u32(12) ?: return null else 0
    val tables = u16(start + 4) ?: return null
    for (index in 0 until tables) {
        val record = start + 12 + 16 * index
        if (!tag(record, "OS/2")) continue
        val table = u32(record + 8) ?: return null
        val weight = u16(table + 4) ?: return null
        val selection = u16(table + 62) ?: return null
        // Bit 0 says italic and bit 9 oblique; a slanted face is set for italic text either way.
        val italic = selection and 0x0201 != 0
        return DeclaredFaceStyle(weight.coerceIn(1, 1000), italic)
    }
    return null
}

/**
 * Sorted, non-overlapping inclusive `[start, end]` pairs of Unicode code points the face
 * maps to a non-zero glyph id.
 *
 * A face with a few hundred ranges takes a couple of kilobytes instead of a second
 * multi-megabyte Skia typeface in native memory.
 */
internal class GlyphRanges(private val ranges: IntArray) {
    fun contains(codePoint: Int): Boolean {
        var low = 0
        var high = (ranges.size ushr 1) - 1
        while (low <= high) {
            val mid = (low + high) ushr 1
            val at = mid shl 1
            val start = ranges[at]
            val end = ranges[at + 1]
            when {
                codePoint < start -> high = mid - 1
                codePoint > end -> low = mid + 1
                else -> return true
            }
        }
        return false
    }
}

internal class RangeBuilder {
    private var data = IntArray(64)
    var size = 0
        private set

    fun add(start: Int, end: Int) {
        if (start > end) return
        if (size >= 2 && data[size - 2] <= start && start <= data[size - 1] + 1) {
            if (end > data[size - 1]) data[size - 1] = end
            return
        }
        if (size + 2 > data.size) data = data.copyOf(data.size * 2)
        data[size++] = start
        data[size++] = end
    }

    fun finish(): GlyphRanges {
        if (size <= 2) return GlyphRanges(data.copyOf(size))
        // Subtables are usually in code-point order; sort and merge if any were not.
        var sorted = true
        var at = 2
        while (at < size) {
            if (data[at] <= data[at - 1] + 1) {
                sorted = false
                break
            }
            at += 2
        }
        if (sorted) return GlyphRanges(data.copyOf(size))
        val pairs = ArrayList<IntRange>(size ushr 1)
        var index = 0
        while (index < size) {
            pairs += data[index]..data[index + 1]
            index += 2
        }
        pairs.sortBy { it.first }
        val merged = RangeBuilder()
        for (range in pairs) merged.add(range.first, range.last)
        return GlyphRanges(merged.data.copyOf(merged.size))
    }
}

/**
 * Reads the Unicode `cmap` subtable (format 12 first, then format 4) of a TrueType or
 * OpenType file, or the first face of a `ttcf` collection. Null where the file has neither
 * format, so the caller can fall back to asking the Skia typeface before closing it.
 */
internal fun parseCmapRanges(bytes: ByteArray): GlyphRanges? {
    fun u16(at: Int): Int? = if (at < 0 || at + 2 > bytes.size) {
        null
    } else {
        ((bytes[at].toInt() and 0xFF) shl 8) or (bytes[at + 1].toInt() and 0xFF)
    }
    fun s16(at: Int): Int? = u16(at)?.toShort()?.toInt()
    fun u32(at: Int): Int? {
        val high = u16(at) ?: return null
        val low = u16(at + 2) ?: return null
        return (high shl 16) or low
    }
    fun tag(at: Int, name: String): Boolean =
        at + 4 <= bytes.size && (0 until 4).all { bytes[at + it] == name[it].code.toByte() }

    val start = if (tag(0, "ttcf")) u32(12) ?: return null else 0
    val tables = u16(start + 4) ?: return null
    var cmap = -1
    for (index in 0 until tables) {
        val record = start + 12 + 16 * index
        if (tag(record, "cmap")) {
            cmap = u32(record + 8) ?: return null
            break
        }
    }
    if (cmap < 0) return null
    val numTables = u16(cmap + 2) ?: return null
    var format12 = -1
    var format4 = -1
    for (index in 0 until numTables) {
        val record = cmap + 4 + 8 * index
        val platform = u16(record) ?: return null
        val encoding = u16(record + 2) ?: return null
        val offset = u32(record + 4) ?: return null
        if (offset <= 0 || cmap.toLong() + offset >= bytes.size) continue
        val sub = cmap + offset
        val unicode = platform == 0 || (platform == 3 && (encoding == 1 || encoding == 10))
        if (!unicode) continue
        when (u16(sub)) {
            12 -> if (format12 < 0) format12 = sub
            4 -> if (format4 < 0) format4 = sub
        }
    }
    if (format12 >= 0) {
        val count = u32(format12 + 12) ?: return null
        if (count in 0..0x100000 && format12.toLong() + 16 + count.toLong() * 12 <= bytes.size) {
            val out = RangeBuilder()
            for (index in 0 until count) {
                val group = format12 + 16 + 12 * index
                val startCode = u32(group) ?: return null
                val endCode = u32(group + 4) ?: return null
                val startGlyph = u32(group + 8) ?: return null
                if (startCode < 0 || endCode < startCode) return null
                if (startGlyph != 0) {
                    out.add(startCode, endCode)
                } else if (endCode > startCode) {
                    out.add(startCode + 1, endCode)
                }
            }
            return out.finish()
        }
    }
    if (format4 >= 0) {
        val segCountX2 = u16(format4 + 6) ?: return null
        val segCount = segCountX2 ushr 1
        val endBase = format4 + 14
        val startBase = endBase + segCountX2 + 2
        val deltaBase = startBase + segCountX2
        val rangeBase = deltaBase + segCountX2
        if (segCount > 0 && rangeBase.toLong() + segCountX2 <= bytes.size) {
            val out = RangeBuilder()
            for (seg in 0 until segCount) {
                val endCode = u16(endBase + 2 * seg) ?: return null
                val startCode = u16(startBase + 2 * seg) ?: return null
                val delta = s16(deltaBase + 2 * seg) ?: return null
                val rangeOffset = u16(rangeBase + 2 * seg) ?: return null
                if (startCode == 0xFFFF && endCode == 0xFFFF) break
                if (endCode < startCode) return null
                if (rangeOffset == 0) {
                    var c = startCode
                    while (c <= endCode) {
                        if (((c + delta) and 0xFFFF) != 0) {
                            val zero = (-delta) and 0xFFFF
                            val runEnd = if (zero in (c + 1)..endCode) zero - 1 else endCode
                            out.add(c, runEnd)
                            c = runEnd + 1
                        } else {
                            c++
                        }
                    }
                } else {
                    val rangeAddr = rangeBase + 2 * seg
                    for (c in startCode..endCode) {
                        val glyphAddr = rangeAddr + rangeOffset + 2 * (c - startCode)
                        val glyph = u16(glyphAddr) ?: return null
                        if (glyph != 0 && ((glyph + delta) and 0xFFFF) != 0) {
                            out.add(c, c)
                        }
                    }
                }
            }
            return out.finish()
        }
    }
    return null
}

/**
 * What is wrong with [bytes] as a font file, said after "asset N", or null where they are
 * one: a TrueType or OpenType file, or a collection of them, whose tables all lie inside it.
 *
 * The same answer on every platform, before any platform's loader is asked. Skia reads WOFF
 * on some machines and not on others, and Android answers a file it cannot read with the
 * system face, so leaving the question to the loader drew the same bytes on one OS and in
 * the wrong face, or not at all, on another.
 */
internal fun fontFileProblem(bytes: ByteArray): String? {
    fun u16(at: Int): Int? = if (at < 0 || at + 2 > bytes.size) {
        null
    } else {
        ((bytes[at].toInt() and 0xFF) shl 8) or (bytes[at + 1].toInt() and 0xFF)
    }
    fun u32(at: Int): Long? {
        val high = u16(at) ?: return null
        val low = u16(at + 2) ?: return null
        return (high.toLong() shl 16) or low.toLong()
    }
    fun tag(at: Int): String? =
        if (at < 0 || at + 4 > bytes.size) null else (0 until 4).map { (bytes[at + it].toInt() and 0xFF).toChar() }.joinToString("")

    when (tag(0)) {
        "wOFF" -> return "is WOFF, which this renderer does not decompress: register the TrueType or OpenType file inside it"
        "wOF2" -> return "is WOFF2, which this renderer does not decompress: register the TrueType or OpenType file inside it"
    }
    val start = when (tag(0)) {
        "ttcf" -> u32(12)?.takeIf { (u32(8) ?: 0L) >= 1L && it < bytes.size }?.toInt()
            ?: return "is a font collection whose first face is not inside it"
        null -> return "is not a font file: ${bytes.size} bytes are too few"
        else -> 0
    }
    val version = u32(start)
    if (version != 0x00010000L && tag(start) != "OTTO" && tag(start) != "true") {
        return "is not a font file: it starts with none of the TrueType, OpenType or collection signatures"
    }
    val tables = u16(start + 4) ?: return "is not a font file: it ends inside its header"
    if (tables == 0 || start.toLong() + 12 + 16L * tables > bytes.size) {
        return "is not a font file: its table directory does not fit in it"
    }
    val found = HashSet<String>()
    for (index in 0 until tables) {
        val record = start + 12 + 16 * index
        val name = tag(record) ?: return "is not a font file: its table directory does not fit in it"
        val offset = u32(record + 8)!!
        val length = u32(record + 12)!!
        if (offset + length > bytes.size) {
            return "is not a whole font file: its '$name' table runs past its end, at ${bytes.size} bytes"
        }
        found += name
    }
    val missing = REQUIRED_FONT_TABLES.filter { it !in found }
    if (missing.isNotEmpty()) return "is not a font file: it has no ${missing.joinToString { "'$it'" }} table"
    return null
}

/** The tables every TrueType and OpenType face has, without which no loader can draw it. */
private val REQUIRED_FONT_TABLES = listOf("cmap", "head", "hhea", "hmtx", "maxp")

/**
 * The range of the `wght` axis of a variable font, read from its `fvar` table, or null for a
 * font with no such axis. The weights are clamped to 1 to 1000.
 *
 * Read from the bytes so a platform whose loader does not say (Android's) can still make one
 * face per weight with the axis set.
 */
internal fun variableWeightAxis(bytes: ByteArray): IntRange? {
    fun u16(at: Int): Int? = if (at < 0 || at + 2 > bytes.size) {
        null
    } else {
        ((bytes[at].toInt() and 0xFF) shl 8) or (bytes[at + 1].toInt() and 0xFF)
    }
    fun u32(at: Int): Int? {
        val high = u16(at) ?: return null
        val low = u16(at + 2) ?: return null
        return (high shl 16) or low
    }
    fun tag(at: Int, name: String): Boolean =
        at + 4 <= bytes.size && (0 until 4).all { bytes[at + it] == name[it].code.toByte() }

    val start = if (tag(0, "ttcf")) u32(12) ?: return null else 0
    val tables = u16(start + 4) ?: return null
    for (index in 0 until tables) {
        val record = start + 12 + 16 * index
        if (!tag(record, "fvar")) continue
        val fvar = u32(record + 8) ?: return null
        val axesAt = fvar + (u16(fvar + 4) ?: return null)
        val axes = u16(fvar + 8) ?: return null
        val axisSize = u16(fvar + 10) ?: return null
        for (axis in 0 until axes) {
            val at = axesAt + axis * axisSize
            if (!tag(at, "wght")) continue
            // Fixed 16.16: the whole part is the weight.
            val min = (u32(at + 4) ?: return null) shr 16
            val max = (u32(at + 12) ?: return null) shr 16
            if (max <= min) return null
            return min.coerceIn(1, 1000)..max.coerceIn(1, 1000)
        }
        return null
    }
    return null
}
