package dev.darkpyonix.composerust.ui.node

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.unit.IntSize
import dev.darkpyonix.composerust.protocol.ContentScale
import kotlin.coroutines.Continuation
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * The most pixels a picture is read whole with, when it is registered. Read whole, a photo of
 * 48 million pixels takes 195 MB however small it is drawn, and a screen has many.
 */
internal const val READ_WHOLE_PIXELS = 4_000_000L

/** The most pixels of a side that become one. JPEG is read at an eighth at the least. */
internal const val LARGEST_READ_SAMPLE = 8

/**
 * How many pixels of a side of a picture of [size] can become one for it to be drawn in a box
 * of [width] by [height] pixels as [scale] says, with no fewer pixels than the box shows. A
 * power of two, which every decoder can leave out. 0 for a box with no room.
 */
internal fun sampleToDraw(size: IntSize, width: Float, height: Float, scale: ContentScale): Int {
    if (width <= 0f || height <= 0f || size.width <= 0 || size.height <= 0) return 0
    val across = width / size.width
    val down = height / size.height
    val factor = if (scale == ContentScale.Fit) minOf(across, down) else maxOf(across, down)
    var sample = 1
    while (sample < LARGEST_READ_SAMPLE && factor * sample * 2 <= 1f) sample *= 2
    return sample
}

/** How many pixels are left of [side] when [sample] of them become one: rounded up, as the JPEG decoder rounds. */
internal fun sampledSide(side: Int, sample: Int): Int = (side + sample - 1) / sample

/** This picture with [sample] pixels of a side, a power of two, made one, halving it so that every pixel counts. */
internal fun ImageBitmap.sampled(sample: Int): ImageBitmap {
    var shown = this
    var left = sample
    while (left > 1) {
        shown = shown.drawnAt(IntSize(sampledSide(shown.width, 2), sampledSide(shown.height, 2)))
        left /= 2
    }
    return shown
}

/**
 * [sampled] for a picture of [size] of which this bitmap may hold fewer pixels already: a
 * platform that cannot draw one that large made it smaller as it read it.
 */
internal fun ImageBitmap.sampledFrom(size: IntSize, sample: Int): ImageBitmap {
    val already = (maxOf(size.width, size.height).toFloat() / maxOf(width, height)).roundToInt().coerceAtLeast(1)
    return sampled((sample / already).coerceAtLeast(1))
}

/**
 * A picture too large to keep whole: its file is kept, and as many of its pixels as the largest
 * place that has drawn it needs.
 *
 * [size] is the whole picture's. [readFile] reads the file with a number of pixels of a side made
 * one, or answers null where it cannot. [full] is there where the picture had to be read whole
 * to be registered, and is let go of once a smaller one is made of it.
 */
internal class LargePicture(
    val size: IntSize,
    private var full: ImageBitmap? = null,
    private val readFile: suspend (sample: Int) -> ImageBitmap?,
) {
    /** What there is to draw, or null before the first read. */
    var shown: ImageBitmap? by mutableStateOf(full)
        private set

    /** What [shown] was read at, 0 before the first read. */
    private var sample = if (full == null) 0 else 1

    /** The sample the file could not be read at, so that it is not tried on every layout. */
    private var refusedAt = 0

    /** Whether [shown] is the whole picture only because it was registered so. */
    private val shrinks: Boolean get() = full != null

    /** How often the file was read, for tests. */
    internal var reads = 0
        private set

    /** Told on the UI thread why the file could not be read, and whether a smaller picture is there to stay. */
    var onUnreadable: (cause: Throwable?, isShown: Boolean) -> Unit = { _, _ -> }

    private fun has(wanted: Int): Boolean =
        wanted <= 0 || (refusedAt != 0 && wanted <= refusedAt) || (sample in 1..wanted && !(shrinks && wanted > 1))

    /**
     * Reads as many pixels as [wanted] asks for, in [where], unless there are that many already.
     * Large pictures are read one at a time, because a decoder may need the whole of one for a moment.
     */
    suspend fun read(wanted: Int, where: CoroutineContext) {
        if (has(wanted)) return
        reading.withLock { if (!has(wanted)) readNow(wanted, where) }
    }

    private suspend fun readNow(wanted: Int, where: CoroutineContext) {
        val whole = full
        var cause: Throwable? = null
        val load: suspend () -> ImageBitmap? = {
            // Whatever a decoder throws is an answer about this picture: let out of the
            // coroutine, it would end the application.
            try {
                if (whole != null) whole.sampledFrom(size, wanted) else readFile(wanted)
            } catch (gone: CancellationException) {
                throw gone
            } catch (error: Throwable) {
                cause = error
                null
            }
        }
        val read = if (where === EmptyCoroutineContext) load() else withContext(where) { load() }
        if (whole == null) reads++
        if (read == null) {
            refusedAt = wanted
            // Made smaller from what is there, so the whole picture simply stays.
            if (whole == null) onUnreadable(cause, shown != null)
            return
        }
        full = null
        sample = wanted
        shown = read
    }

    /**
     * [read] in the call that asks: for a picture drawn without a window, where which frame
     * shows it may not depend on another thread.
     */
    fun readInPlace(wanted: Int) {
        if (has(wanted)) return
        waitlessly { readNow(wanted, EmptyCoroutineContext) }
    }

    /** The whole picture, read for the caller and not kept, or null where the file cannot be read. */
    fun whole(): ImageBitmap? {
        full?.let { return it }
        if (sample == 1) return shown
        return waitlessly { runCatching { readFile(1) }.getOrNull() } ?: shown
    }

    /** The picture with [side] pixels to its longer side, for an application's icon. */
    fun iconOf(side: Int): ImageBitmap? {
        val wanted = sampleToDraw(size, side.toFloat(), side.toFloat(), ContentScale.Fit).coerceAtLeast(1)
        val read = full ?: waitlessly { runCatching { readFile(wanted) }.getOrNull() } ?: return null
        return if (maxOf(read.width, read.height) <= side) read else read.scaledTo(side)
    }

    /** What [work] answers without waiting for anything, or null where it has to: only the browser's AVIF decoder does. */
    private fun <T> waitlessly(work: suspend () -> T): T? {
        var answer: Result<T>? = null
        work.startCoroutine(Continuation(EmptyCoroutineContext) { answer = it })
        return answer?.getOrThrow()
    }

    private companion object {
        val reading = Mutex()
    }
}

/**
 * Has the picture in [asset] read at the size this place draws it at, now and whenever that
 * grows, where it is a large one. Any other asset is as it was registered.
 */
@Composable
internal fun Modifier.largePicture(asset: Asset?, scale: ContentScale = ContentScale.Fit): Modifier {
    val large = (asset as? Asset.Raster)?.large ?: return this
    val where = LocalImageDecoding.current
    val wanted = remember(large) { mutableIntStateOf(0) }
    LaunchedEffect(large, where) {
        snapshotFlow { wanted.intValue }.collect { large.read(it, where) }
    }
    return onGloballyPositioned { coordinates ->
        val sample = coordinates.sampleOnScreen(large.size, scale)
        // Drawn without a window, this frame may be the only one, so it is read in it.
        if (where === EmptyCoroutineContext) large.readInPlace(sample)
        wanted.intValue = sample
    }
}

/** [sampleToDraw] for this box as large as it is on screen, what turns and scales it counted. */
private fun LayoutCoordinates.sampleOnScreen(picture: IntSize, scale: ContentScale): Int {
    if (!isAttached || size.width <= 0 || size.height <= 0) return 0
    val corner = localToRoot(Offset.Zero)
    val width = (localToRoot(Offset(size.width.toFloat(), 0f)) - corner).getDistance()
    val height = (localToRoot(Offset(0f, size.height.toFloat())) - corner).getDistance()
    return sampleToDraw(picture, width, height, scale)
}
