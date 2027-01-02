package dev.darkpyonix.composerust.ui.node

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import dev.darkpyonix.composerust.protocol.AssetKind
import dev.darkpyonix.composerust.protocol.ContentScale
import dev.darkpyonix.composerust.protocol.ImagePlayback
import dev.darkpyonix.composerust.protocol.ReducedMotion
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Where the frames of an animated image are decoded. In a window, off the thread that draws. A
 * picture drawn without one decodes in place, so which frame it shows depends on its clock alone.
 */
internal val LocalImageDecoding = staticCompositionLocalOf<CoroutineContext> { Dispatchers.Default }

/**
 * The kind a registration's tag names.
 *
 * Looked up by tag and not by the enum's position: the tag is what the Host wrote, and the
 * generated enum only lists the kinds in order, with no room for a tag that is held but not
 * yet defined.
 */
internal fun assetKindForTag(tag: Int): AssetKind? = when (tag) {
    1 -> AssetKind.Png
    2 -> AssetKind.Jpeg
    3 -> AssetKind.Svg
    4 -> AssetKind.VectorIcon
    5 -> AssetKind.Font
    6 -> AssetKind.Brush
    7 -> AssetKind.Bytes
    8 -> AssetKind.Webp
    9 -> AssetKind.Gif
    10 -> AssetKind.Avif
    else -> null
}

/**
 * The raster format the bytes' header names, or null where it names none of them.
 *
 * The Host's `AssetKind::sniff` reads headers the same way, so an application that asked it
 * which kind to register never has the registration refused here.
 */
internal fun rasterHeaderKind(bytes: ByteArray): AssetKind? {
    fun at(index: Int): Int = if (index < bytes.size) bytes[index].toInt() and 0xFF else -1
    fun ascii(from: Int, text: String): Boolean =
        text.indices.all { at(from + it) == text[it].code }
    return when {
        ascii(1, "PNG") && at(0) == 0x89 && at(4) == 0x0D && at(5) == 0x0A -> AssetKind.Png
        at(0) == 0xFF && at(1) == 0xD8 && at(2) == 0xFF -> AssetKind.Jpeg
        ascii(0, "RIFF") && ascii(8, "WEBP") -> AssetKind.Webp
        ascii(0, "GIF87a") || ascii(0, "GIF89a") -> AssetKind.Gif
        isAvifHeader(bytes) -> AssetKind.Avif
        else -> null
    }
}

/** An ISO base media `ftyp` box whose major or compatible brands are `avif` or `avis`. */
private fun isAvifHeader(bytes: ByteArray): Boolean {
    if (bytes.size < 16) return false
    fun at(index: Int): Int = bytes[index].toInt() and 0xFF
    fun brand(from: Int, text: String) = text.indices.all { at(from + it) == text[it].code }
    if (!brand(4, "ftyp")) return false
    val size = (at(0) shl 24) or (at(1) shl 16) or (at(2) shl 8) or at(3)
    val end = minOf(if (size < 0) bytes.size else size, bytes.size)
    if (end < 16) return false
    if (brand(8, "avif") || brand(8, "avis")) return true
    var offset = 16
    while (offset + 4 <= end) {
        if (brand(offset, "avif") || brand(offset, "avis")) return true
        offset += 4
    }
    return false
}

/** The kinds that are pictures made of pixels. */
internal val PICTURE_KINDS: Set<AssetKind> =
    setOf(AssetKind.Png, AssetKind.Jpeg, AssetKind.Webp, AssetKind.Gif, AssetKind.Avif)

/**
 * The most pixels a picture may have. One of this size takes 400 MB once it is read. The limit
 * is a starting value, the same on every platform, so a picture one of them refuses is refused
 * by all.
 */
internal const val LARGEST_PICTURE_PIXELS = 100_000_000L

/** The sides a picture's header gives it, which a damaged or a made up header can make any size. */
internal class PictureSize(val width: Long, val height: Long) {
    // Compared by division: two sides of 32 bits multiplied can pass what a Long holds.
    val pixels: Long
        get() = if (width > 0 && height > Long.MAX_VALUE / width) Long.MAX_VALUE else width * height
}

/**
 * The size the header of a picture names, read without its pixels, or null where [bytes] are
 * none of the five formats or end before saying it.
 *
 * The renderer reads it rather than each platform's decoder, so that every platform judges the
 * same bytes alike, the browser's decoder included, which gives no size before the pixels.
 */
internal fun pictureHeaderSize(bytes: ByteArray): PictureSize? {
    val file = HeaderBytes(bytes)
    return try {
        when (rasterHeaderKind(bytes)) {
            // The first chunk is IHDR, which starts with the two sides.
            AssetKind.Png -> PictureSize(file.u32(16), file.u32(20))
            AssetKind.Gif -> PictureSize(file.u16Little(6), file.u16Little(8))
            AssetKind.Jpeg -> file.jpegSize()
            AssetKind.Webp -> file.webpSize()
            AssetKind.Avif -> file.avifSize()
            else -> null
        }
    } catch (cut: IndexOutOfBoundsException) {
        // The file ends inside its header. The decoder refuses it with a reason of its own.
        null
    }
}

/** Numbers out of a picture's header. Reading past the end throws [IndexOutOfBoundsException] on every platform. */
private class HeaderBytes(private val bytes: ByteArray) {
    fun u8(at: Int): Int {
        if (at < 0 || at >= bytes.size) throw IndexOutOfBoundsException("$at of ${bytes.size}")
        return bytes[at].toInt() and 0xFF
    }

    fun u16(at: Int): Long = ((u8(at) shl 8) or u8(at + 1)).toLong()

    fun u32(at: Int): Long = (u16(at) shl 16) or u16(at + 2)

    fun u16Little(at: Int): Long = ((u8(at + 1) shl 8) or u8(at)).toLong()

    private fun u24Little(at: Int): Long = (u8(at + 2).toLong() shl 16) or u16Little(at)

    private fun isText(at: Int, text: String): Boolean = text.indices.all { u8(at + it) == text[it].code }

    /** The frame header, which any number of other segments may come before. */
    fun jpegSize(): PictureSize? {
        var at = 2
        while (true) {
            if (u8(at) != 0xFF) return null
            val marker = u8(at + 1)
            when (marker) {
                // Filling before a marker.
                0xFF -> at += 1
                // Markers that are nothing but themselves.
                0x01, in 0xD0..0xD8 -> at += 2
                // The pixels begin, or the picture ends, and no size came.
                0xD9, 0xDA -> return null
                // Every frame header but the three numbers that are tables.
                0xC0, 0xC1, 0xC2, 0xC3, 0xC5, 0xC6, 0xC7, 0xC9, 0xCA, 0xCB, 0xCD, 0xCE, 0xCF ->
                    return PictureSize(width = u16(at + 7), height = u16(at + 5))
                else -> {
                    val length = u16(at + 2).toInt()
                    if (length < 2) return null
                    at += 2 + length
                }
            }
        }
    }

    /** The canvas of an extended file, or the one picture of a simple one, lossy or lossless. */
    fun webpSize(): PictureSize? = when {
        isText(12, "VP8X") -> PictureSize(u24Little(24) + 1, u24Little(27) + 1)
        isText(12, "VP8L") -> {
            val sides = u16Little(21) or (u16Little(23) shl 16)
            PictureSize((sides and 0x3FFF) + 1, ((sides shr 14) and 0x3FFF) + 1)
        }
        // Two bits of each side are how a browser may enlarge it, not its size.
        isText(12, "VP8 ") -> PictureSize(u16Little(26) and 0x3FFF, u16Little(28) and 0x3FFF)
        else -> null
    }

    /**
     * The largest `ispe` property: the picture's own where it is one image, and the whole
     * grid's where it is made of tiles, whose sizes are there as well.
     */
    fun avifSize(): PictureSize? {
        val end = bytes.size.toLong()
        val meta = box("meta", 0, end) ?: return null
        // `meta` starts with a version and flags before the boxes in it.
        val properties = box("iprp", meta.first + 4, meta.last + 1) ?: return null
        val container = box("ipco", properties.first, properties.last + 1) ?: return null
        var largest: PictureSize? = null
        var at = container.first
        while (true) {
            val found = box("ispe", at, container.last + 1) ?: return largest
            val size = PictureSize(u32(found.first.toInt() + 4), u32(found.first.toInt() + 8))
            if (size.pixels > (largest?.pixels ?: -1L)) largest = size
            at = found.last + 1
        }
    }

    /** Where the content of the next box called [name] is, between [from] and [end], or null. */
    private fun box(name: String, from: Long, end: Long): LongRange? {
        var at = from
        while (at + 8 <= end) {
            val start = at.toInt()
            val said = u32(start)
            val header = if (said == 1L) 16L else 8L
            val length = when (said) {
                // To the end of the file.
                0L -> end - at
                // Too long for 32 bits, so the length follows the name.
                1L -> if (u32(start + 8) == 0L) u32(start + 12) else Long.MAX_VALUE / 2
                else -> said
            }
            if (length < header) return null
            if (isText(start + 4, name)) return at + header until minOf(at + length, end)
            at += length
        }
        return null
    }
}

/** Whether a WebP is an animation, which its extended header says in one bit. */
internal fun webpHasFrames(bytes: ByteArray): Boolean =
    bytes.size > 20 && "VP8X".indices.all { bytes[12 + it].toInt() == "VP8X"[it].code } && bytes[20].toInt() and 0x02 != 0

/** Whether a GIF or a WebP says it has more than one frame, read from its header alone. */
internal fun saysItIsAnimated(bytes: ByteArray): Boolean {
    val text = bytes.copyOf(minOf(bytes.size, 4096)).decodeToString()
    // A GIF that loops names the Netscape extension; a WebP with frames has an ANIM chunk.
    return text.contains("NETSCAPE2.0") || text.contains("ANIM")
}

/**
 * When a picture's frames are shown.
 *
 * [durationsMillis] are the file's frame lengths. A length under 10 ms is read as 100 ms,
 * the convention the browsers keep: files written with a delay of 0 meant "as fast as the
 * viewer likes", and played literally they spin. [plays] is how many times the whole run
 * goes through, 0 for without end.
 */
class AnimationTimeline(durationsMillis: IntArray, val plays: Int) {
    val durations: IntArray = IntArray(durationsMillis.size) { index ->
        durationsMillis[index].let { if (it < 10) 100 else it }
    }
    private val total: Long = durations.fold(0L) { sum, each -> sum + each }

    /** Which frame is on screen [elapsedMillis] after the start, and whether the run is over. */
    fun position(elapsedMillis: Long): Position {
        if (durations.isEmpty() || total <= 0L) return Position(0, finished = true)
        if (plays > 0 && elapsedMillis >= total * plays) {
            return Position(durations.size - 1, finished = true)
        }
        var into = elapsedMillis.coerceAtLeast(0L) % total
        for (index in durations.indices) {
            if (into < durations[index]) return Position(index, finished = false)
            into -= durations[index]
        }
        return Position(durations.size - 1, finished = false)
    }

    data class Position(val index: Int, val finished: Boolean)

    companion object {
        /**
         * The number of runs for a file's repetition count and the playback asked for.
         * Skia and Android both count repetitions after the first run, with -1 for without
         * end; `Once` is a single run whatever the file says.
         */
        fun plays(repetitionCount: Int, playback: ImagePlayback): Int = when {
            playback == ImagePlayback.Once -> 1
            repetitionCount < 0 -> 0
            else -> repetitionCount + 1
        }
    }
}

/**
 * The frames of an animated picture, decoded one at a time.
 *
 * [frame] is called off the UI thread and never twice at once, in the order the frames are
 * shown, so a decoder that builds a frame on the one before it can keep that one. It throws
 * for a frame that cannot be decoded: a file can end early or be damaged past the first
 * frame, which is all that registering it reads.
 */
interface FrameSource {
    val frameCount: Int

    /** Repetitions after the first run, -1 for without end, as the file says. */
    val repetitionCount: Int

    fun durationMillis(index: Int): Int

    fun frame(index: Int): ImageBitmap

    /**
     * The same frames for one more place that plays them, read by a decoder of its own where
     * decoding keeps a state. Two places are rarely at the same frame, and a decoder that
     * goes back and forth between them decodes every frame before the one it is asked for.
     */
    fun forPlace(): FrameSource = this
}

/** What decides whether a picture moves: what the Host asked for and what the system says. */
data class AnimationRun(
    val playback: ImagePlayback,
    val reducedMotion: Boolean,
    val visible: Boolean,
) {
    /** `Paused` and reduced motion hold the first frame; the rest play. */
    val holdsFirstFrame: Boolean get() = playback == ImagePlayback.Paused || reducedMotion

    /** Playing, and somewhere it can be seen. A picture off screen stands still. */
    val advances: Boolean get() = !holdsFirstFrame && visible
}

/** One animated picture as it plays in one place on the screen. */
interface AnimationPlayer {
    fun DrawScope.drawFrame(scale: ContentScale)
}

/**
 * A registered GIF or WebP with more than one frame.
 *
 * The cache keeps [first] as the picture's still, so anything that only wants a picture
 * (an image brush, an icon slot) draws the first frame and never plays.
 */
interface AnimatedPicture {
    val first: ImageBitmap

    @Composable
    fun rememberPlayer(run: AnimationRun, onFinished: () -> Unit): AnimationPlayer
}

/**
 * The player's state for a picture whose frames the renderer decodes itself.
 *
 * Kept apart from the composition so the clock can be driven by hand: [advance] takes the
 * frame time, [offer] takes a decoded frame, and [frameToDecode] says which frame is wanted
 * next. Nothing here decodes, and nothing here waits.
 */
class FramePlayer(first: ImageBitmap, private val timeline: AnimationTimeline) {
    var shown: ImageBitmap by mutableStateOf(first)
        private set
    var shownIndex: Int = 0
        private set
    private val firstFrame = first
    private var elapsedNanos = 0L
    private var lastNanos = -1L
    private var pending: Pair<Int, ImageBitmap>? = null
    private var reported = false
    private var target = timeline.position(0)

    /** Whether a frame could not be decoded, so the picture stays on the one shown. */
    var stopped = false
        private set

    /** Where the run is, in milliseconds since it started. */
    val elapsedMillis: Long get() = elapsedNanos / 1_000_000

    /**
     * Moves the clock to [nowNanos] if [running]. A player that is not running keeps its
     * place, and the next running frame carries on from there rather than jumping ahead by
     * the time it stood still.
     */
    fun advance(nowNanos: Long, running: Boolean): AnimationTimeline.Position {
        if (!running) {
            lastNanos = -1L
            return target
        }
        if (lastNanos >= 0L) elapsedNanos += (nowNanos - lastNanos).coerceAtLeast(0L)
        lastNanos = nowNanos
        target = timeline.position(elapsedMillis)
        val ready = pending
        if (ready != null && ready.first == target.index) {
            shown = ready.second
            shownIndex = ready.first
            pending = null
        }
        return target
    }

    /** The frame to decode next, or null when the one on screen is the one wanted and the next is in hand. */
    fun frameToDecode(): Int? {
        val wanted = if (target.index != shownIndex) {
            target.index
        } else if (target.finished) {
            return null
        } else {
            (shownIndex + 1) % timeline.durations.size
        }
        return if (pending?.first == wanted) null else wanted
    }

    /** A frame decoded off the UI thread, shown when its time comes. */
    fun offer(index: Int, bitmap: ImageBitmap) {
        if (index == target.index && index != shownIndex) {
            shown = bitmap
            shownIndex = index
        } else {
            pending = index to bitmap
        }
    }

    /**
     * Whether the run has just come to an end on its last frame. True once: a picture that
     * stays on its last frame is not finished again on every frame after.
     */
    fun takeFinished(): Boolean {
        if (reported || !target.finished || shownIndex != target.index) return false
        reported = true
        return true
    }

    /** The next frame cannot be decoded: the last one that could stays on screen. */
    fun stop() {
        stopped = true
        pending = null
    }

    /** Back to the first frame and the start of the run, for `Paused` and reduced motion. */
    fun holdFirst() {
        stopped = false
        shown = firstFrame
        shownIndex = 0
        elapsedNanos = 0L
        lastNanos = -1L
        pending = null
        target = timeline.position(0)
    }
}

/** An animated picture whose frames come from a [FrameSource]: everywhere Skia draws. */
class FramePicture(override val first: ImageBitmap, val source: FrameSource) : AnimatedPicture {
    /** One frame of this picture at a time, whichever place asks for it. */
    private val decoding = Mutex()
    private var reported = false

    /**
     * Told on the UI thread when a frame cannot be decoded: which one, and why. Once for the
     * picture, however many places show it and however often they come back into view.
     */
    internal var onUnreadable: (index: Int, cause: Throwable) -> Unit = { _, _ -> }

    private fun reportUnreadable(index: Int, cause: Throwable) {
        if (reported) return
        reported = true
        onUnreadable(index, cause)
    }

    /**
     * The frame, decoded in [where] ([LocalImageDecoding]), or why it cannot be. Whatever the decoder throws
     * is an answer about this picture: let out of the coroutine, it would end the application.
     */
    private suspend fun decode(where: CoroutineContext, from: FrameSource, index: Int): Result<ImageBitmap> =
        withContext(where) {
            decoding.withLock { runCatching { from.frame(index) } }
        }

    @Composable
    override fun rememberPlayer(run: AnimationRun, onFinished: () -> Unit): AnimationPlayer {
        val plays = AnimationTimeline.plays(source.repetitionCount, run.playback)
        val player = remember(this, plays) {
            FramePlayer(
                first,
                AnimationTimeline(IntArray(source.frameCount) { source.durationMillis(it) }, plays),
            )
        }
        val place = remember(this) { source.forPlace() }
        val finished by rememberUpdatedState(onFinished)
        val decodesIn = LocalImageDecoding.current
        LaunchedEffect(player, run.holdsFirstFrame, run.advances) {
            if (run.holdsFirstFrame) {
                player.holdFirst()
                return@LaunchedEffect
            }
            if (!run.advances) {
                player.advance(0L, running = false)
                return@LaunchedEffect
            }
            var asked = false
            while (!player.stopped) {
                val position = withFrameNanos { now -> player.advance(now, running = true) }
                if (player.takeFinished()) {
                    finished()
                    break
                }
                if (position.finished && player.shownIndex == position.index) break
                val next = player.frameToDecode()
                if (next != null && !asked) {
                    asked = true
                    // Off the UI thread: the frame is ready before it is due, and the frame
                    // that draws it only draws. One decode at a time, in order, because a
                    // GIF frame is often built on the one before it.
                    launch {
                        decode(decodesIn, place, next).fold(
                            onSuccess = { player.offer(next, it) },
                            onFailure = { cause ->
                                player.stop()
                                reportUnreadable(next, cause)
                            },
                        )
                        asked = false
                    }
                }
            }
        }
        return remember(player) {
            object : AnimationPlayer {
                override fun DrawScope.drawFrame(scale: ContentScale) {
                    drawBitmapScaled(player.shown, scale)
                }
            }
        }
    }
}

/** Whether the system asks for reduced motion, asked again when the window comes back into use. */
@Composable
internal fun rememberReducedMotion(): Boolean {
    val focused = LocalWindowInfo.current.isWindowFocused
    return remember(focused) { platformReducedMotionSetting() == ReducedMotion.On }
}

/**
 * Lays a bitmap into the box it was given, as [scale] says.
 *
 * `Fit` keeps its proportions and shows all of it, centred. `Crop` keeps its proportions and
 * covers the box, centred, cut to the box. `FillBounds` stretches it to the box in each
 * direction on its own.
 */
internal fun DrawScope.drawBitmapScaled(bitmap: ImageBitmap, scale: ContentScale) {
    if (bitmap.width <= 0 || bitmap.height <= 0) return
    if (scale == ContentScale.FillBounds) {
        drawImage(
            image = bitmap,
            dstOffset = IntOffset.Zero,
            dstSize = IntSize(size.width.toInt(), size.height.toInt()),
        )
        return
    }
    val factor = if (scale == ContentScale.Crop) {
        maxOf(size.width / bitmap.width, size.height / bitmap.height)
    } else {
        minOf(size.width / bitmap.width, size.height / bitmap.height)
    }
    val width = bitmap.width * factor
    val height = bitmap.height * factor
    val offset = IntOffset(((size.width - width) / 2f).toInt(), ((size.height - height) / 2f).toInt())
    val drawn = IntSize(width.toInt(), height.toInt())
    if (scale == ContentScale.Crop) {
        clipRect { drawImage(image = bitmap, dstOffset = offset, dstSize = drawn) }
    } else {
        drawImage(image = bitmap, dstOffset = offset, dstSize = drawn)
    }
}

/**
 * Where a picture of [width] by [height] goes in a box of [boxWidth] by [boxHeight], as
 * [scale] says: left, top, right, bottom. For a platform that draws a picture of its own
 * rather than a bitmap.
 */
internal fun scaledBounds(
    width: Int,
    height: Int,
    boxWidth: Float,
    boxHeight: Float,
    scale: ContentScale,
): FloatArray {
    if (width <= 0 || height <= 0 || scale == ContentScale.FillBounds) {
        return floatArrayOf(0f, 0f, boxWidth, boxHeight)
    }
    val factor = if (scale == ContentScale.Crop) {
        maxOf(boxWidth / width, boxHeight / height)
    } else {
        minOf(boxWidth / width, boxHeight / height)
    }
    val drawnWidth = width * factor
    val drawnHeight = height * factor
    val left = (boxWidth - drawnWidth) / 2f
    val top = (boxHeight - drawnHeight) / 2f
    return floatArrayOf(left, top, left + drawnWidth, top + drawnHeight)
}

/**
 * The system's AVIF decoder, installed by the platform's entry where it has one: ImageIO on
 * Apple platforms, WIC on Windows, `ImageDecoder` on Android 12 and later. It answers null
 * for a picture it cannot read, which is also what an older system that has the call but
 * not the format answers, and the picture is then read by [bundledAvifDecoder].
 */
var platformAvifDecoder: ((ByteArray) -> ImageBitmap?)? = null

/**
 * The AVIF decoder the renderer carries (libavif with dav1d), for a system without one:
 * Linux, Windows without the AV1 extension, older macOS, iOS and Android.
 */
var bundledAvifDecoder: ((ByteArray) -> ImageBitmap?)? = null

/**
 * Why an AVIF is unreadable where no decoder is installed at all.
 *
 * Every renderer a build script produces installs one: the system's, the bundled libavif, or
 * the browser's. What is left is the JVM development shell, which links no C and so has none,
 * and a module's own test executable. The picture is reported unreadable with this reason
 * rather than drawn blank, so a developer sees why it is missing.
 */
const val NO_AVIF_DECODER: String =
    "no AVIF decoder is linked in: the JVM development shell has none, " +
        "and only a native renderer build carries libavif and dav1d"

/**
 * A decoder that answers after the registration has returned, the browser's. The picture
 * draws once it has answered; a picture it cannot read is reported then.
 */
var laterAvifDecoder: ((ByteArray, (ImageBitmap?) -> Unit) -> Unit)? = null
