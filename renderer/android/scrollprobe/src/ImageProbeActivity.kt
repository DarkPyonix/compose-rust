package dev.darkpyonix.composerust.android

import android.graphics.Bitmap
import android.graphics.Rect
import android.graphics.RenderNode
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Choreographer
import android.view.PixelCopy
import android.view.View
import androidx.activity.ComponentActivity
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.unit.dp
import dev.darkpyonix.composerust.foundation.pictureSize
import dev.darkpyonix.composerust.protocol.ContentScale
import dev.darkpyonix.composerust.protocol.ImagePlayback
import dev.darkpyonix.composerust.test.ImageFixtures
import dev.darkpyonix.composerust.ui.node.AnimatedPicture
import dev.darkpyonix.composerust.ui.node.AnimationRun
import dev.darkpyonix.composerust.ui.node.Asset
import dev.darkpyonix.composerust.ui.node.AssetCache
import dev.darkpyonix.composerust.ui.node.TableError
import dev.darkpyonix.composerust.ui.node.bundledAvifDecoder
import dev.darkpyonix.composerust.ui.node.decodeRasterAsset
import dev.darkpyonix.composerust.ui.node.installAndroidAvif
import dev.darkpyonix.composerust.ui.node.platformAvifDecoder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.nio.ByteBuffer
import java.util.zip.CRC32
import java.util.zip.DeflaterOutputStream
import kotlin.coroutines.resume
import kotlin.math.abs
import kotlin.math.roundToInt

// The wire tags of the kinds, written out: the generated enum's positions are not the tags.
private const val PNG = 1
private const val WEBP = 8
private const val GIF = 9
private const val AVIF = 10

/**
 * The Android renderer's picture formats, run on a device or emulator so that Android's own
 * decoders do the reading: `BitmapFactory` for WebP and GIF, `ImageDecoder` for AVIF from
 * API 31, and libavif's Android library before that (and here on every API, by taking the
 * system's decoder away).
 *
 * The pictures are the fixtures the desktop, iOS, Windows and web tests read
 * (`desktop/test/ImageFixtures.kt`, linked here). Each case keeps the name of the test it is.
 * Every line goes to logcat as "image probe: ..." under DxcImageProbe; the last is
 * "image probe: ok" or "image probe: N failed". Nothing waits on wall time: the cases run one
 * per frame, so each starts on a frame of its own.
 */
class ImageProbeActivity : ComponentActivity() {
    private val scope = MainScope()
    private val failures = ArrayList<String>()
    private var case = ""

    private fun log(line: String) = Log.i(TAG, "image probe: $line")

    private fun check(ok: Boolean, what: String) {
        if (ok) {
            log("pass: $case: $what")
        } else {
            failures += "$case: $what"
            log("FAIL: $case: $what")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        scope.launch {
            val cases = listOf<Pair<String, () -> Unit>>(
                "fr16_8_webp_draws_like_the_png" to ::fr16_8_webp_draws_like_the_png,
                "fr16_8_gif_draws_like_the_png" to ::fr16_8_gif_draws_like_the_png,
                "fr16_8_kind_and_header_must_agree" to ::fr16_8_kind_and_header_must_agree,
                "fr16_8_avif_draws_on_every_target" to ::fr16_8_avif_draws_on_every_target,
                "fr16_8_avif_falls_back_to_the_bundled_decoder" to ::fr16_8_avif_falls_back_to_the_bundled_decoder,
                "fr16_a_picture_too_large_to_draw_is_drawn_smaller" to ::fr16_a_picture_too_large_to_draw_is_drawn_smaller,
                "fr16_a_large_picture_is_read_at_the_size_it_is_drawn" to ::fr16_a_large_picture_is_read_at_the_size_it_is_drawn,
                "fr16_an_animation_too_large_to_draw_is_drawn_smaller" to
                    ::fr16_an_animation_too_large_to_draw_is_drawn_smaller,
            )
            log("API ${Build.VERSION.SDK_INT}")
            for ((name, run) in cases) runCase(name) { run() }
            runCase("fr16_8_1_two_places_play_one_picture_apart") { fr16_8_1_two_places_play_one_picture_apart() }
            log(if (failures.isEmpty()) "ok" else "${failures.size} failed")
        }
    }

    private suspend fun runCase(name: String, run: suspend () -> Unit) {
        awaitFrame()
        case = name
        log("start: $name")
        try {
            run()
        } catch (error: CancellationException) {
            // The activity was destroyed, as a configuration change does, and the
            // one that replaces it runs every case again. This one says nothing, so
            // the run script reads that one's verdict, not cases that never ran.
            throw error
        } catch (error: Throwable) {
            check(false, "ran to the end ($error)")
        } finally {
            platformAvifDecoder = null
            bundledAvifDecoder = null
        }
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private suspend fun awaitFrame(): Long = suspendCancellableCoroutine { continuation ->
        Choreographer.getInstance().postFrameCallback { continuation.resume(it) }
    }

    private fun registered(kind: Int, bytes: ByteArray): Pair<Asset?, TableError?> {
        val cache = AssetCache()
        val error = cache.register(1, kind, bytes)
        return cache.asset(1) to error
    }

    private fun ImageBitmap.pixels(): List<Color> = toPixelMap().let { map ->
        (0 until map.height).flatMap { y -> (0 until map.width).map { x -> map[x, y] } }
    }

    private fun ImageBitmap.quadrants(): List<Color> = toPixelMap().let { map ->
        listOf(map[4, 4], map[12, 4], map[4, 12], map[12, 12])
    }

    private fun png(): ImageBitmap = (registered(PNG, ImageFixtures.PNG).first as Asset.Raster).bitmap

    /** Same pixels as the PNG, exactly: both are lossless. */
    private fun drawsLikeThePng(kind: Int, bytes: ByteArray) {
        val (asset, error) = registered(kind, bytes)
        check(error == null, "registers without complaint (${error?.message})")
        val raster = asset as? Asset.Raster
        check(raster != null, "is a raster picture")
        raster ?: return
        check(raster.bitmap.width == 16 && raster.bitmap.height == 16, "is 16 by 16")
        check(raster.bitmap.pixels() == png().pixels(), "has the PNG's pixels")
    }

    /** Within a tenth of the PNG at the middle of each square: AVIF is lossy and subsampled. */
    private fun avifLooksLikeThePng(what: String) {
        val (asset, error) = registered(AVIF, ImageFixtures.AVIF)
        check(error == null, "$what reads the AVIF (${error?.message})")
        val raster = asset as? Asset.Raster ?: return check(false, "$what gives a raster picture")
        val close = png().quadrants().zip(raster.bitmap.quadrants()).all { (want, got) ->
            abs(want.red - got.red) <= 0.1f && abs(want.green - got.green) <= 0.1f &&
                abs(want.blue - got.blue) <= 0.1f
        }
        check(close, "$what draws the four squares of the PNG (${raster.bitmap.quadrants()})")
    }

    fun fr16_8_webp_draws_like_the_png() = drawsLikeThePng(WEBP, ImageFixtures.WEBP)

    fun fr16_8_gif_draws_like_the_png() = drawsLikeThePng(GIF, ImageFixtures.GIF)

    fun fr16_8_kind_and_header_must_agree() {
        val cache = AssetCache()
        val error = cache.register(1, WEBP, ImageFixtures.PNG)
        check(error?.code == TableError.UNREADABLE_ASSET, "a PNG sent as WebP is unreadable (${error?.code})")
        check(cache.asset(1) == null, "and its id is not registered")
        val gif = AssetCache()
        gif.register(2, GIF, ImageFixtures.WEBP)
        check(gif.asset(2) == null, "a WebP sent as GIF is not registered")
    }

    /** The decoders the renderer installs on this device: the system's from API 31. */
    fun fr16_8_avif_draws_on_every_target() {
        installAndroidAvif()
        check((platformAvifDecoder != null) == (Build.VERSION.SDK_INT >= 31), "the system decoder is used from API 31")
        avifLooksLikeThePng("the installed decoders")
    }

    /** With the system's decoder taken away, libavif's Android library reads it. */
    fun fr16_8_avif_falls_back_to_the_bundled_decoder() {
        installAndroidAvif()
        platformAvifDecoder = { null }
        avifLooksLikeThePng("the bundled decoder")
    }

    /**
     * One picture that plays once, in view in one place and out of view in another. The first
     * plays to its end and says so once; the second, which stands still, says nothing. What the
     * window shows agrees: the first has left the red it starts with, and the second has not.
     */
    suspend fun fr16_8_1_two_places_play_one_picture_apart() {
        // Android plays no animated picture before API 28.
        if (Build.VERSION.SDK_INT < 28) return
        val picture = (registered(GIF, ImageFixtures.ONCE_GIF).first as? Asset.Raster)?.animation
        check(picture != null, "is an animated picture")
        picture ?: return
        var seenEnded = 0
        var unseenEnded = 0
        val compose = ComposeView(this)
        compose.setContent {
            Column {
                Place(picture, visible = true) { seenEnded++ }
                Place(picture, visible = false) { unseenEnded++ }
            }
        }
        setContentView(compose)
        withTimeoutOrNull(10_000) { while (seenEnded == 0) delay(20) }
        // Long enough for a second end, or the other place's, to come too.
        delay(500)
        check(seenEnded == 1, "the place in view plays to its end once ($seenEnded)")
        check(unseenEnded == 0, "the place out of view does not end ($unseenEnded)")
        val (seen, unseen) = shownBy(compose, places = 2)
        check(near(seen, Color.Blue), "the place in view stops on the last frame ($seen)")
        check(near(unseen, Color.Red), "the place out of view still shows the first frame ($unseen)")
    }

    private fun near(one: Color, other: Color): Boolean =
        abs(one.red - other.red) < 0.05f && abs(one.green - other.green) < 0.05f && abs(one.blue - other.blue) < 0.05f

    /** The colour in the middle of each [Place] of a column of [places], read from the window's own picture. */
    private suspend fun shownBy(column: View, places: Int): List<Color> {
        val side = (PLACE.value * resources.displayMetrics.density).roundToInt()
        val (left, top) = IntArray(2).also(column::getLocationInWindow)
        val picture = Bitmap.createBitmap(side, side * places, Bitmap.Config.ARGB_8888)
        val result = suspendCancellableCoroutine<Int> { continuation ->
            PixelCopy.request(
                window,
                Rect(left, top, left + side, top + side * places),
                picture,
                { continuation.resume(it) },
                Handler(Looper.getMainLooper()),
            )
        }
        check(result == PixelCopy.SUCCESS, "the window's picture is read ($result)")
        return List(places) { Color(picture.getPixel(side / 2, side * it + side / 2)) }
    }

    @Composable
    private fun Place(picture: AnimatedPicture, visible: Boolean, onFinished: () -> Unit) {
        val player = picture.rememberPlayer(AnimationRun(ImagePlayback.Once, reducedMotion = false, visible = visible), onFinished)
        Canvas(Modifier.size(PLACE)) { with(player) { drawFrame(ContentScale.Fit) } }
    }

    /**
     * Drawn as a window draws, into a display list. Android refuses a bitmap over its limit
     * there, by throwing; in a window that throw ends the application.
     */
    private fun drawsInAWindow(bitmap: ImageBitmap): Throwable? {
        val node = RenderNode("picture").apply { setPosition(0, 0, 16, 16) }
        return try {
            node.beginRecording().drawBitmap(bitmap.asAndroidBitmap(), null, Rect(0, 0, 16, 16), null)
            null
        } catch (refused: RuntimeException) {
            refused
        } finally {
            node.endRecording()
        }
    }

    /** 8,000 pixels a side are 256 MB decoded. The left half is red and the right half blue. */
    fun fr16_a_picture_too_large_to_draw_is_drawn_smaller() {
        val (asset, error) = registered(PNG, largePng(LARGE))
        check(error == null, "registers without complaint (${error?.message})")
        val raster = asset as? Asset.Raster ?: return check(false, "is a raster picture")
        val refused = drawsInAWindow(raster.bitmap)
        check(refused == null, "is drawn in a window ($refused)")
        check(pictureSize(raster) == Size(LARGE.toFloat(), LARGE.toFloat()), "keeps its size in the layout (${pictureSize(raster)})")
        val bitmap = raster.bitmap.asAndroidBitmap()
        val (left, right) = bitmap.width / 4 to bitmap.width * 3 / 4
        val middle = bitmap.height / 2
        check(
            bitmap.getPixel(left, middle) == 0xFFFF0000.toInt() && bitmap.getPixel(right, middle) == 0xFF0000FF.toInt(),
            "shows the whole picture",
        )
    }

    /** Registered, only its header is read. An eighth of a side is what is then asked of the decoder. */
    fun fr16_a_large_picture_is_read_at_the_size_it_is_drawn() {
        val bytes = largePng(LARGE)
        val (asset, error) = registered(PNG, bytes)
        check(error == null, "registers without complaint (${error?.message})")
        check((asset as? Asset.Raster)?.drawn == null, "is not read before it is laid out")
        val read = decodeRasterAsset(bytes, 8)
        check(read != null && read.width == LARGE / 8 && read.height == LARGE / 8, "is read at an eighth (${read?.width} by ${read?.height})")
    }

    fun fr16_an_animation_too_large_to_draw_is_drawn_smaller() {
        val (asset, error) = registered(GIF, largeGif(LARGE))
        check(error == null, "registers without complaint (${error?.message})")
        val raster = asset as? Asset.Raster ?: return check(false, "is a raster picture")
        check(raster.animation != null, "has its frames")
        val refused = drawsInAWindow(raster.bitmap)
        check(refused == null, "its first frame is drawn in a window ($refused)")
        check(pictureSize(raster) == Size(LARGE.toFloat(), LARGE.toFloat()), "keeps its size in the layout (${pictureSize(raster)})")
    }

    companion object {
        const val LARGE = 8000

        /** The side of a [Place]. */
        private val PLACE = 40.dp

        /** A PNG of [side] pixels a side in two colours, one bit a pixel, so it is made without its pixels. */
        private fun largePng(side: Int): ByteArray {
            val rowBytes = side / 8
            val row = ByteArray(1 + rowBytes) { if (it > rowBytes / 2) 0xFF.toByte() else 0 }
            val pixels = ByteArrayOutputStream()
            DeflaterOutputStream(pixels).use { out -> repeat(side) { out.write(row) } }
            val out = ByteArrayOutputStream()
            val data = DataOutputStream(out)
            data.write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
            fun chunk(type: String, body: ByteArray) {
                val named = type.toByteArray(Charsets.US_ASCII) + body
                data.writeInt(body.size)
                data.write(named)
                data.writeInt(CRC32().apply { update(named) }.value.toInt())
            }
            val header = ByteBuffer.allocate(13).putInt(side).putInt(side).put(byteArrayOf(1, 3, 0, 0, 0)).array()
            chunk("IHDR", header)
            chunk("PLTE", byteArrayOf(0xFF.toByte(), 0, 0, 0, 0, 0xFF.toByte()))
            chunk("IDAT", pixels.toByteArray())
            chunk("IEND", ByteArray(0))
            return out.toByteArray()
        }

        /** A GIF of [side] pixels a side with two frames, each of one pixel in the corner. */
        private fun largeGif(side: Int): ByteArray {
            val out = ByteArrayOutputStream()
            fun bytes(vararg values: Int) = values.forEach(out::write)
            out.write("GIF89a".toByteArray(Charsets.US_ASCII))
            bytes(side and 0xFF, side shr 8, side and 0xFF, side shr 8, 0x80, 0, 0)
            bytes(0xFF, 0, 0, 0, 0, 0xFF)
            repeat(2) {
                bytes(0x21, 0xF9, 4, 0, 10, 0, 0, 0)
                bytes(0x2C, 0, 0, 0, 0, 1, 0, 1, 0, 0)
                bytes(2, 2, 0x44, 0x01, 0)
            }
            bytes(0x3B)
            return out.toByteArray()
        }

        const val TAG = "DxcImageProbe"
    }
}
