package dev.darkpyonix.composerust.test

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntSize
import dev.darkpyonix.composerust.protocol.ContentScale
import dev.darkpyonix.composerust.protocol.HostEvent
import dev.darkpyonix.composerust.protocol.ImageErrorCode
import dev.darkpyonix.composerust.protocol.Modifier as ProtocolModifier
import dev.darkpyonix.composerust.protocol.Mutation
import dev.darkpyonix.composerust.protocol.PropertyKind
import dev.darkpyonix.composerust.protocol.PropertyValue
import dev.darkpyonix.composerust.protocol.WidgetKind
import dev.darkpyonix.composerust.runtime.ComposeRustContent
import dev.darkpyonix.composerust.runtime.ComposeRustHost
import dev.darkpyonix.composerust.runtime.rememberComposeRustHost
import dev.darkpyonix.composerust.tooling.FakeHostConnection
import dev.darkpyonix.composerust.ui.connectGraphics
import dev.darkpyonix.composerust.ui.node.Asset
import dev.darkpyonix.composerust.ui.node.LocalImageDecoding
import dev.darkpyonix.composerust.ui.node.decodeRasterAsset
import dev.darkpyonix.composerust.ui.node.sampleToDraw
import dev.darkpyonix.composerust.ui.platform.drawOffscreenHost
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import kotlin.coroutines.CoroutineContext
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Paint
import org.jetbrains.skia.Rect
import org.jetbrains.skia.Surface

// The wire tags of the kinds, written out: the generated enum's positions are not the tags.
private const val PNG = 1
private const val JPEG = 2
private const val WEBP = 8

private const val PAGE = 1
private const val PICTURE = 2
private const val OTHER = 3
private const val ASSET = 7

/** Six million pixels, the left half red and the right half blue. */
private const val WIDTH = 3000
private const val HEIGHT = 2000

private fun photo(format: EncodedImageFormat): ByteArray {
    val surface = Surface.makeRasterN32Premul(WIDTH, HEIGHT)
    surface.canvas.clear(0xFFFF0000.toInt())
    surface.canvas.drawRect(
        Rect.makeLTRB(WIDTH / 2f, 0f, WIDTH.toFloat(), HEIGHT.toFloat()),
        Paint().apply { color = 0xFF0000FF.toInt() },
    )
    return surface.makeImageSnapshot().encodeToData(format, 90)!!.bytes
}

/** The JPEG with the note a camera held upright writes: to be shown a quarter turn clockwise. */
private fun turned(jpeg: ByteArray): ByteArray {
    val exif = intArrayOf(
        0xFF, 0xE1, 0, 34, 'E'.code, 'x'.code, 'i'.code, 'f'.code, 0, 0,
        'M'.code, 'M'.code, 0, 42, 0, 0, 0, 8, 0, 1, 0x01, 0x12, 0, 3, 0, 0, 0, 1, 0, 6, 0, 0, 0, 0, 0, 0,
    ).map { it.toByte() }.toByteArray()
    return jpeg.copyOf(2) + exif + jpeg.copyOfRange(2, jpeg.size)
}

private fun assertNear(expected: Color, actual: Color, what: String) = assertTrue(
    abs(expected.red - actual.red) < 0.05f && abs(expected.blue - actual.blue) < 0.05f && actual.green < 0.05f,
    "$what: expected $expected, got $actual",
)

private fun page(kind: Int, bytes: ByteArray, width: Float, height: Float): List<Mutation> = listOf(
    Mutation.RegisterAsset(ASSET, kind, bytes),
    Mutation.Create(PAGE, WidgetKind.Column),
    Mutation.Create(PICTURE, WidgetKind.Image),
    Mutation.SetModifier(PICTURE, 0, ProtocolModifier.Size(width, height)),
    Mutation.SetProp(PICTURE, PropertyKind.OnImageError, PropertyValue.Integer(102L)),
    Mutation.SetProp(PICTURE, PropertyKind.Asset, PropertyValue.Integer(ASSET.toLong())),
    Mutation.Insert(PAGE, PICTURE, 0),
    Mutation.Create(OTHER, WidgetKind.Box),
    Mutation.SetModifier(OTHER, 0, ProtocolModifier.Size(10f, 10f)),
    Mutation.Insert(PAGE, OTHER, 1),
)

/** A picture of more than four million pixels, read when it is laid out and at the size it is drawn. */
@OptIn(ExperimentalTestApi::class)
class LargePictureTest {
    init {
        connectGraphics()
    }

    private class Shown(val connection: FakeHostConnection, val host: ComposeRustHost) {
        val raster get() = assertIs<Asset.Raster>(host.table.assets.asset(ASSET))
        val drawn: ImageBitmap? get() = raster.drawn
    }

    private fun ComposeUiTest.show(batch: List<Mutation>, decoding: CoroutineContext = Dispatchers.Default): Shown {
        val connection = FakeHostConnection(batch)
        lateinit var host: ComposeRustHost
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f), LocalImageDecoding provides decoding) {
                host = rememberComposeRustHost(connection)
                ComposeRustContent(host)
            }
        }
        waitForIdle()
        return Shown(connection, host)
    }

    private fun ComposeUiTest.next(shown: Shown, vararg mutations: Mutation) {
        runOnIdle {
            shown.connection.scheduleFrame(mutations.toList())
            shown.host.renderFrame(0L)
        }
        waitForIdle()
    }

    private fun ComposeUiTest.until(what: String, done: () -> Boolean) =
        waitUntil(what, timeoutMillis = 10_000, condition = done)

    @Test
    fun fr16_a_large_picture_is_read_at_the_size_it_is_drawn() {
        for ((kind, format) in listOf(JPEG to EncodedImageFormat.JPEG, WEBP to EncodedImageFormat.WEBP, PNG to EncodedImageFormat.PNG)) {
            runComposeUiTest {
                val shown = show(page(kind, photo(format), 300f, 200f))
                until("the $format to be read") { shown.drawn != null }
                val small = shown.drawn!!
                assertEquals(375 to 250, small.width to small.height, "$format: an eighth of a side is enough for 300 pixels")
                val map = small.toPixelMap()
                assertNear(Color.Red, map[90, 125], "$format, the left half")
                assertNear(Color.Blue, map[280, 125], "$format, the right half")
                assertEquals(IntSize(WIDTH, HEIGHT), shown.raster.size, "it is laid out by its own size")

                next(shown, Mutation.SetModifier(PICTURE, 0, ProtocolModifier.Size(900f, 600f)))
                until("the $format to be read again") { shown.drawn!!.width == 1500 }
                next(shown, Mutation.SetModifier(PICTURE, 0, ProtocolModifier.Size(300f, 200f)))
                assertEquals(1500, shown.drawn!!.width, "$format: made smaller, it is not read again")
                assertEquals(2, shown.raster.large!!.reads)
            }
        }
    }

    @Test
    fun fr16_a_large_turned_photo_stands_upright() {
        val bytes = turned(photo(EncodedImageFormat.JPEG))
        for (sample in listOf(1, 2, 8)) {
            val read = decodeRasterAsset(bytes, sample)!!
            assertEquals(HEIGHT / sample to WIDTH / sample, read.width to read.height, "at 1/$sample")
            val map = read.toPixelMap()
            assertNear(Color.Red, map[read.width / 2, read.height / 4], "the top at 1/$sample")
            assertNear(Color.Blue, map[read.width / 2, read.height * 3 / 4], "the bottom at 1/$sample")
        }
        runComposeUiTest {
            assertEquals(IntSize(HEIGHT, WIDTH), show(page(JPEG, bytes, 20f, 30f)).raster.size)
        }
    }

    /** A JPEG that is cut short shows the part that is there, as it does when it is small. */
    @Test
    fun fr16_a_large_jpeg_cut_short_shows_what_there_is() {
        val whole = photo(EncodedImageFormat.JPEG)
        val read = decodeRasterAsset(whole.copyOf(whole.size / 2), 4)!!
        assertEquals(750 to 500, read.width to read.height)
        assertNear(Color.Red, read.toPixelMap()[180, 50], "the part that is there")
    }

    @Test
    fun fr16_image_error_of_a_large_picture() = runComposeUiTest {
        val whole = photo(EncodedImageFormat.WEBP)
        val shown = show(page(WEBP, whole.copyOf(whole.size / 2), 300f, 200f))
        fun errors() = shown.connection.events.filterIsInstance<HostEvent.ImageError>()
        until("the picture to be refused") { errors().isNotEmpty() }
        next(shown, Mutation.SetModifier(PICTURE, 0, ProtocolModifier.Size(900f, 600f)))
        val error = errors().single()
        assertEquals(ImageErrorCode.Unreadable, error.code, error.message)
        assertTrue(shown.connection.events.filterIsInstance<HostEvent.ProtocolError>().any { it.message == error.message })
        assertNull(shown.host.table.assets.asset(ASSET), "as one refused at registration")
    }

    /** With the reading held up, the window goes on: another node is laid out and the picture's place is empty. */
    @Test
    fun nfr9_a_large_picture_is_read_off_the_ui_thread() {
        val held = CountDownLatch(1)
        val worker = Executors.newSingleThreadExecutor()
        try {
            worker.execute { held.await() }
            runComposeUiTest {
                val shown = show(page(JPEG, photo(EncodedImageFormat.JPEG), 300f, 200f), worker.asCoroutineDispatcher())
                for (step in 1..5) next(shown, Mutation.SetModifier(OTHER, 0, ProtocolModifier.Size(10f + step, 10f)))
                assertNull(shown.drawn)
                held.countDown()
                until("the picture to be read") { shown.drawn != null }
            }
        } finally {
            held.countDown()
            worker.shutdown()
        }
    }

    /** A picture drawn without a window has one moment to show it in. */
    @Test
    fun fr16_a_large_picture_is_in_the_first_frame_drawn_without_a_window() {
        val frame = drawOffscreenHost(FakeHostConnection(page(JPEG, photo(EncodedImageFormat.JPEG), 300f, 200f)), 300, 200, 1f, atMillis = 0L)
        fun red(x: Int, y: Int) = frame.pixels[(y * 300 + x) * 4].toInt() and 0xFF
        assertTrue(red(75, 100) > 240, "the left half is red: ${red(75, 100)}")
        assertTrue(red(225, 100) < 15, "the right half is not: ${red(225, 100)}")
    }

    @Test
    fun fr16_a_picture_is_never_read_with_fewer_pixels_than_are_shown() {
        val photo = IntSize(8064, 6048)
        assertEquals(4, sampleToDraw(photo, 1600f, 1200f, ContentScale.Fit))
        assertEquals(8, sampleToDraw(photo, 1008f, 756f, ContentScale.Fit), "exactly an eighth")
        assertEquals(4, sampleToDraw(photo, 1009f, 757f, ContentScale.Fit), "a pixel more")
        assertEquals(8, sampleToDraw(photo, 10f, 10f, ContentScale.Fit), "an eighth at the least")
        assertEquals(1, sampleToDraw(photo, 9000f, 9000f, ContentScale.Fit))
        assertEquals(8, sampleToDraw(photo, 4032f, 100f, ContentScale.Fit), "all of it in a low box")
        assertEquals(2, sampleToDraw(photo, 4032f, 100f, ContentScale.Crop), "covering a low box")
        assertEquals(2, sampleToDraw(photo, 4032f, 100f, ContentScale.FillBounds), "stretched to it")
        assertEquals(0, sampleToDraw(photo, 0f, 100f, ContentScale.Fit), "no room, nothing to read")
    }
}
