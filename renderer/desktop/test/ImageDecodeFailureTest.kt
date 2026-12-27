package dev.darkpyonix.composerust.test

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.Density
import dev.darkpyonix.composerust.protocol.HostEvent
import dev.darkpyonix.composerust.protocol.ImagePlayback
import dev.darkpyonix.composerust.protocol.Modifier as ProtocolModifier
import dev.darkpyonix.composerust.protocol.Mutation
import dev.darkpyonix.composerust.protocol.PropertyKind
import dev.darkpyonix.composerust.protocol.PropertyValue
import dev.darkpyonix.composerust.protocol.WidgetKind
import dev.darkpyonix.composerust.runtime.ComposeRustContent
import dev.darkpyonix.composerust.runtime.rememberComposeRustHost
import dev.darkpyonix.composerust.tooling.FakeHostConnection
import dev.darkpyonix.composerust.ui.node.AnimationRun
import dev.darkpyonix.composerust.ui.node.Asset
import dev.darkpyonix.composerust.ui.node.AssetCache
import dev.darkpyonix.composerust.ui.node.FramePicture
import dev.darkpyonix.composerust.ui.node.FrameSource
import dev.darkpyonix.composerust.ui.node.TableError
import dev.darkpyonix.composerust.ui.node.nodeTestTag
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

// The wire tags of the kinds, written out: the generated enum's positions are not the tags.
private const val WEBP_KIND = 8
private const val GIF_KIND = 9

private const val PICTURE = 7
private const val PAGE = 1
private const val LEFT = 2
private const val RIGHT = 3

private val FIRST = Color(0xFFFF0000)
private val SECOND = Color(0xFF00FF00)

/** The animated GIF, ending in the middle of its third frame. It still says it has three. */
private val CUT_GIF: ByteArray get() = ImageFixtures.ANIMATED_GIF.copyOf(930)

/** The animated WebP with one byte changed inside a frame's pixels. The other frames are whole. */
private fun damagedWebp(at: Int, value: Int): ByteArray =
    ImageFixtures.ANIMATED_WEBP.copyOf().also { it[at] = value.toByte() }

/**
 * Moves the clock [count] frames, with real time between them for the threads that decode:
 * the clock of a test is not the clock they work by.
 */
@OptIn(ExperimentalTestApi::class)
private fun ComposeUiTest.play(count: Int, until: () -> Boolean = { false }) {
    for (frame in 0 until count) {
        mainClock.advanceTimeByFrame()
        waitForIdle()
        if (until()) return
        Thread.sleep(5)
    }
}

/**
 * No picture ends the application: not one shown in several places at once, and not one
 * whose bytes turn out broken while it plays.
 */
@OptIn(ExperimentalTestApi::class)
class ImageDecodeFailureTest {
    /**
     * Two places showing one picture ask for its frames at the same time, on two threads. A
     * decoder keeps where it is in the file, so two calls at once break it for both.
     */
    @Test
    fun fr16_8_1_a_picture_in_two_places_is_decoded_one_frame_at_a_time() = runComposeUiTest {
        val source = object : FrameSource {
            val inside = AtomicInteger()
            val most = AtomicInteger()
            val decoded = AtomicInteger()

            // The first call waits here for a second one, which comes only if it is let in.
            val both = CountDownLatch(2)
            override val frameCount = 3
            override val repetitionCount = -1
            override fun durationMillis(index: Int) = 100
            override fun frame(index: Int): ImageBitmap {
                most.accumulateAndGet(inside.incrementAndGet()) { a, b -> maxOf(a, b) }
                both.countDown()
                both.await(300, TimeUnit.MILLISECONDS)
                inside.decrementAndGet()
                decoded.incrementAndGet()
                return ImageBitmap(1, 1)
            }
        }
        val picture = FramePicture(ImageBitmap(1, 1), source)
        mainClock.autoAdvance = false
        setContent {
            repeat(2) {
                picture.rememberPlayer(
                    AnimationRun(ImagePlayback.Auto, reducedMotion = false, visible = true),
                    onFinished = {},
                )
            }
        }
        play(400) { source.decoded.get() >= 4 }
        assertTrue(source.decoded.get() >= 4, "both places play, got ${source.decoded.get()} frames")
        assertEquals(1, source.most.get(), "frames of one picture decoded at once")
    }

    /** Two places read the same file at once, each by a decoder of its own, and both read all of it. */
    @Test
    fun fr16_8_1_each_place_reads_the_frames_with_its_own_decoder() {
        val cache = AssetCache()
        assertNull(cache.register(PICTURE, GIF_KIND, ImageFixtures.ANIMATED_GIF))
        val picture = assertIs<FramePicture>(assertIs<Asset.Raster>(cache.asset(PICTURE)).animation)
        val failures = AtomicInteger()
        val places = List(2) { picture.source.forPlace() }
        val threads = places.mapIndexed { offset, place ->
            Thread {
                repeat(600) { turn ->
                    val index = (turn + offset) % 3
                    val colour = runCatching { place.frame(index).toPixelMap()[8, 8] }.getOrNull()
                    if (colour != listOf(FIRST, SECOND, Color(0xFF0000FF))[index]) failures.incrementAndGet()
                }
            }
        }
        threads.forEach(Thread::start)
        threads.forEach(Thread::join)
        assertEquals(0, failures.get(), "frames that were wrong or could not be read")
    }

    /** A file that ends early plays up to the frame it is cut in, in every place it is shown. */
    @Test
    fun fr16_8_1_a_cut_gif_stays_on_the_last_frame_it_decoded() =
        staysOn(SECOND, GIF_KIND, CUT_GIF)

    @Test
    fun fr16_8_1_a_damaged_webp_stays_on_the_last_frame_it_decoded() =
        staysOn(SECOND, WEBP_KIND, damagedWebp(at = 178, value = 255))

    /** The third frame of this one is whole, and is not jumped to over the broken second. */
    @Test
    fun fr16_8_1_a_picture_stops_at_its_first_broken_frame() =
        staysOn(FIRST, WEBP_KIND, damagedWebp(at = 134, value = 0))

    private fun staysOn(colour: Color, kind: Int, bytes: ByteArray) = runComposeUiTest {
        mainClock.autoAdvance = false
        val connection = FakeHostConnection(
            buildList {
                add(Mutation.RegisterAsset(PICTURE, kind, bytes))
                add(Mutation.Create(PAGE, WidgetKind.Column))
                for ((index, id) in listOf(LEFT, RIGHT).withIndex()) {
                    add(Mutation.Create(id, WidgetKind.Image))
                    add(Mutation.SetModifier(id, 0, ProtocolModifier.Size(16f, 16f)))
                    add(Mutation.SetProp(id, PropertyKind.Asset, PropertyValue.Integer(PICTURE.toLong())))
                    add(Mutation.Insert(PAGE, id, index))
                }
            },
        )
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f)) {
                ComposeRustContent(rememberComposeRustHost(connection))
            }
        }
        // A second and a half: the three frames of 100 ms would have gone round several times.
        play(94)
        for (id in listOf(LEFT, RIGHT)) {
            assertEquals(
                colour,
                onNodeWithTag(nodeTestTag(id)).captureToImage().toPixelMap()[8, 8],
                "node $id stays on the last frame that could be decoded",
            )
        }
        val errors = connection.events.filterIsInstance<HostEvent.ProtocolError>()
        assertEquals(listOf(TableError.UNREADABLE_ASSET), errors.map { it.code }, "reported once for both places: $errors")
        assertTrue(errors.single().message.contains("asset $PICTURE"), errors.single().message)
    }
}
