package dev.darkpyonix.composerust.test

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.runComposeUiTest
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
import dev.darkpyonix.composerust.ui.node.LARGEST_PICTURE_PIXELS
import dev.darkpyonix.composerust.ui.node.bundledAvifDecoder
import dev.darkpyonix.composerust.ui.node.laterAvifDecoder
import dev.darkpyonix.composerust.ui.node.pictureHeaderSize
import dev.darkpyonix.composerust.ui.node.platformAvifDecoder
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

// The wire tags of the kinds, written out: the generated enum's positions are not the tags.
private const val PNG = 1
private const val JPEG = 2
private const val SVG = 3
private const val WEBP = 8
private const val GIF = 9
private const val AVIF = 10

/** A tag no kind has. */
private const val NO_KIND = 999

private const val PAGE = 1
private const val FIRST = 2
private const val SECOND = 3

private fun image(node: Int, asset: Int, handler: Long? = 100L + node) = buildList<Mutation> {
    add(Mutation.Create(node, WidgetKind.Image))
    add(Mutation.SetModifier(node, 0, ProtocolModifier.Size(16f, 16f)))
    if (handler != null) add(Mutation.SetProp(node, PropertyKind.OnImageError, PropertyValue.Integer(handler)))
    add(Mutation.SetProp(node, PropertyKind.Asset, PropertyValue.Integer(asset.toLong())))
    add(Mutation.Insert(PAGE, node, node - FIRST))
}

/** The PNG whose header says another size. Its pixels are the 16 by 16 ones it had. */
private fun pngSaying(width: Int, height: Int): ByteArray = ImageFixtures.PNG.copyOf().also {
    for ((at, side) in listOf(16 to width, 20 to height)) {
        for (byte in 0 until 4) it[at + byte] = (side ushr (24 - 8 * byte)).toByte()
    }
}

private fun gifSaying(width: Int, height: Int): ByteArray = ImageFixtures.ANIMATED_GIF.copyOf().also {
    for ((at, side) in listOf(6 to width, 8 to height)) {
        it[at] = side.toByte()
        it[at + 1] = (side ushr 8).toByte()
    }
}

/** An image that names a picture the renderer refused tells its `on_error`, once for each registration. */
@OptIn(ExperimentalTestApi::class)
class ImageErrorTest {
    @BeforeTest
    @AfterTest
    fun forgetDecoders() {
        platformAvifDecoder = null
        bundledAvifDecoder = null
        laterAvifDecoder = null
    }

    private class Shown(val connection: FakeHostConnection, val host: ComposeRustHost) {
        val errors get() = connection.events.filterIsInstance<HostEvent.ImageError>()
        val reports get() = connection.events.filterIsInstance<HostEvent.ProtocolError>()
    }

    private fun ComposeUiTest.show(vararg batch: List<Mutation>): Shown {
        val connection = FakeHostConnection(listOf(Mutation.Create(PAGE, WidgetKind.Column)) + batch.flatMap { it })
        lateinit var host: ComposeRustHost
        setContent {
            host = rememberComposeRustHost(connection)
            ComposeRustContent(host)
        }
        waitForIdle()
        return Shown(connection, host)
    }

    private fun ComposeUiTest.next(shown: Shown, mutations: List<Mutation>) {
        runOnIdle {
            shown.connection.scheduleFrame(mutations)
            shown.host.renderFrame(0L)
        }
        waitForIdle()
    }

    /** A file cut short, an SVG nested too deep and a file of another kind are each told once. */
    @Test
    fun fr16_image_error_unreadable() {
        val deep = "<svg xmlns=\"http://www.w3.org/2000/svg\" viewBox=\"0 0 10 10\">" +
            "<g>".repeat(400) + "</g>".repeat(400) + "</svg>"
        val refused = listOf(
            WEBP to ImageFixtures.WEBP.copyOf(46),
            SVG to deep.encodeToByteArray(),
            GIF to ImageFixtures.WEBP,
        )
        for ((kind, bytes) in refused) runComposeUiTest {
            val shown = show(listOf(Mutation.RegisterAsset(7, kind, bytes)), image(FIRST, 7))
            val error = shown.errors.single()
            assertEquals(FIRST, error.nodeId)
            assertEquals(102L, error.handlerId)
            assertEquals(ImageErrorCode.Unreadable, error.code, error.message)
            assertTrue("asset 7" in error.message, error.message)
            assertTrue(shown.reports.any { it.message == error.message }, "the report for the log still comes")

            // Drawn again for another reason: it has been told.
            next(shown, listOf(Mutation.SetModifier(FIRST, 0, ProtocolModifier.Size(20f, 20f))))
            assertEquals(1, shown.errors.size)
        }
    }

    /**
     * The header alone decides. The pixels behind these headers are 16 by 16, so a decoder
     * that had been asked would have answered something else.
     */
    @Test
    fun fr16_image_error_too_large() {
        for ((kind, bytes) in listOf(PNG to pngSaying(10_001, 10_000), GIF to gifSaying(65_535, 65_535))) {
            runComposeUiTest {
                val shown = show(listOf(Mutation.RegisterAsset(7, kind, bytes)), image(FIRST, 7))
                assertEquals(ImageErrorCode.TooLarge, shown.errors.single().code, shown.errors.single().message)
            }
        }
        assertEquals(LARGEST_PICTURE_PIXELS, pictureHeaderSize(pngSaying(10_000, 10_000))?.pixels, "the limit itself is let in")
    }

    @Test
    fun fr16_image_error_unsupported() {
        for ((kind, bytes) in listOf(NO_KIND to byteArrayOf(1), AVIF to ImageFixtures.AVIF)) runComposeUiTest {
            val shown = show(listOf(Mutation.RegisterAsset(7, kind, bytes)), image(FIRST, 7))
            assertEquals(ImageErrorCode.Unsupported, shown.errors.single().code, shown.errors.single().message)
        }
    }

    /** Refused long before the second image came, and told to it all the same. */
    @Test
    fun fr16_image_error_reaches_a_later_image() = runComposeUiTest {
        val cut = ImageFixtures.WEBP.copyOf(46)
        val shown = show(listOf(Mutation.RegisterAsset(7, WEBP, cut)), image(FIRST, 7))
        next(shown, image(SECOND, 7))
        assertEquals(listOf(FIRST to 102L, SECOND to 103L), shown.errors.map { it.nodeId to it.handlerId })

        // Registered again and refused again: news to both.
        next(shown, listOf(Mutation.RegisterAsset(7, WEBP, cut)))
        assertEquals(listOf(FIRST, SECOND, FIRST, SECOND), shown.errors.map { it.nodeId })

        // Registered with a picture that can be read, and nothing more is said.
        next(shown, listOf(Mutation.RegisterAsset(7, WEBP, ImageFixtures.WEBP)))
        assertEquals(4, shown.errors.size)
    }

    /** The browser's decoder answers after the image is on screen, and the image hears it then. */
    @Test
    fun fr16_image_error_comes_when_a_late_decoder_gives_up() = runComposeUiTest {
        var answer: ((ImageBitmap?) -> Unit)? = null
        laterAvifDecoder = { _, later -> answer = later }
        val shown = show(listOf(Mutation.RegisterAsset(7, AVIF, ImageFixtures.AVIF)), image(FIRST, 7))
        assertEquals(emptyList(), shown.errors, "nothing is known yet")
        runOnIdle { answer!!(null) }
        waitForIdle()
        assertEquals(ImageErrorCode.Unreadable, shown.errors.single().code)
    }

    /**
     * Pictures registered under each other's kind are drawn with a warning in the log. An id
     * that was released is a mistake of the Host's and not a picture that could not be read.
     */
    @Test
    fun fr16_image_warning_is_no_error() = runComposeUiTest {
        val shown = show(
            listOf(Mutation.RegisterAsset(7, JPEG, ImageFixtures.PNG), Mutation.RegisterAsset(8, PNG, ImageFixtures.WEBP)),
            image(FIRST, 7),
            image(SECOND, 8),
        )
        assertTrue(shown.reports.isNotEmpty(), "the warning is reported")
        next(shown, listOf(Mutation.RegisterAsset(9, WEBP, ImageFixtures.WEBP.copyOf(46)), Mutation.ReleaseAsset(9)))
        next(shown, listOf(Mutation.SetProp(FIRST, PropertyKind.Asset, PropertyValue.Integer(9))))
        assertEquals(emptyList(), shown.errors)
    }

    @Test
    fun fr16_an_image_without_a_handler_is_told_nothing() = runComposeUiTest {
        val shown = show(
            listOf(Mutation.RegisterAsset(7, WEBP, ImageFixtures.WEBP.copyOf(46))),
            image(FIRST, 7, handler = null),
        )
        assertEquals(emptyList(), shown.errors)
    }

    /** Every format's header is read as its decoder reads it, and one that is cut names no size. */
    @Test
    fun fr16_a_picture_header_names_its_size() {
        fun size(bytes: ByteArray) = pictureHeaderSize(bytes)?.let { it.width to it.height }
        val square = 16L to 16L
        assertEquals(square, size(ImageFixtures.PNG))
        assertEquals(square, size(ImageFixtures.GIF))
        assertEquals(square, size(ImageFixtures.WEBP), "lossless")
        assertEquals(square, size(ImageFixtures.ANIMATED_WEBP), "extended")
        assertEquals(square, size(ImageFixtures.AVIF))

        val lossy = "RIFF".encodeToByteArray() + byteArrayOf(0, 0, 0, 0) + "WEBPVP8 ".encodeToByteArray() +
            byteArrayOf(0, 0, 0, 0, 0, 0, 0, 0x9D.toByte(), 0x01, 0x2A, 0x2C, 0x01, 0xC8.toByte(), 0x40)
        assertEquals(300L to 200L, size(lossy), "lossy, with a bit of its height that is not size")

        // A comment holding what looks like a frame header, then a progressive frame header.
        val jpeg = byteArrayOf(
            0xFF.toByte(), 0xD8.toByte(),
            0xFF.toByte(), 0xFE.toByte(), 0, 9, 0xFF.toByte(), 0xC0.toByte(), 0, 11, 8, 1, 1,
            0xFF.toByte(), 0xFF.toByte(), 0xC2.toByte(), 0, 11, 8, 0, 0xC8.toByte(), 0x01, 0x2C, 1, 1, 0x11, 0,
        )
        assertEquals(300L to 200L, size(jpeg))
        for (length in listOf(3, 8, 20)) assertNull(size(jpeg.copyOf(length)), "cut at $length")
        assertNull(size(ImageFixtures.PNG.copyOf(22)))
        assertNull(size("not a picture".encodeToByteArray()))
    }
}
