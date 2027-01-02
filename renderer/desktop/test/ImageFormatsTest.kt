package dev.darkpyonix.composerust.test

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.PixelMap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalDensity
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
import dev.darkpyonix.composerust.protocol.ReducedMotion
import dev.darkpyonix.composerust.protocol.WidgetKind
import dev.darkpyonix.composerust.runtime.ComposeRustContent
import dev.darkpyonix.composerust.runtime.rememberComposeRustHost
import dev.darkpyonix.composerust.tooling.FakeHostConnection
import dev.darkpyonix.composerust.ui.node.AnimationRun
import dev.darkpyonix.composerust.ui.node.AnimationTimeline
import dev.darkpyonix.composerust.ui.node.Asset
import dev.darkpyonix.composerust.ui.node.AssetCache
import dev.darkpyonix.composerust.ui.node.FramePicture
import dev.darkpyonix.composerust.ui.node.FramePlayer
import dev.darkpyonix.composerust.ui.node.TableError
import dev.darkpyonix.composerust.ui.node.bundledAvifDecoder
import dev.darkpyonix.composerust.ui.node.decodeRasterAsset
import dev.darkpyonix.composerust.ui.node.laterAvifDecoder
import dev.darkpyonix.composerust.ui.node.nodeTestTag
import dev.darkpyonix.composerust.ui.node.platformAvifDecoder
import dev.darkpyonix.composerust.ui.node.platformReducedMotionSetting
import kotlin.math.abs
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

// The wire tags of the kinds, written out: the generated enum's positions are not the tags.
private const val PNG = 1
private const val WEBP = 8
private const val GIF = 9
private const val AVIF = 10

private val RED = Color(0xFFFF0000)
private val GREEN = Color(0xFF00FF00)
private val BLUE = Color(0xFF0000FF)
private val WHITE = Color(0xFFFFFFFF)

private const val MS = 1_000_000L

private fun ImageBitmap.pixels(): List<Color> = toPixelMap().let { map ->
    (0 until map.height).flatMap { y -> (0 until map.width).map { x -> map[x, y] } }
}

/** The colour at the middle of each 8 by 8 square, top left, top right, bottom left, bottom right. */
private fun ImageBitmap.quadrants(): List<Color> = toPixelMap().let { map ->
    listOf(map[4, 4], map[12, 4], map[4, 12], map[12, 12])
}

private fun close(a: Color, b: Color, tolerance: Float) =
    abs(a.red - b.red) <= tolerance && abs(a.green - b.green) <= tolerance &&
        abs(a.blue - b.blue) <= tolerance && abs(a.alpha - b.alpha) <= tolerance

private fun registered(kind: Int, bytes: ByteArray): Pair<Asset?, TableError?> {
    val cache = AssetCache()
    val error = cache.register(1, kind, bytes)
    return cache.asset(1) to error
}

private fun animated(bytes: ByteArray): FramePicture {
    val (asset, error) = registered(GIF.takeIf { bytes[0] == 'G'.code.toByte() } ?: WEBP, bytes)
    assertNull(error, "an animated picture registers without complaint")
    val raster = assertIs<Asset.Raster>(asset)
    return assertIs<FramePicture>(raster.animation, "a picture with three frames is kept with its frames")
}

/**
 * Drives a player by hand: each step moves the clock and, as the renderer's worker would,
 * decodes the frame the player asks for. Returns the colour of the frame on screen.
 */
private fun FramePlayer.step(picture: FramePicture, nowNanos: Long, running: Boolean = true): Color {
    advance(nowNanos, running)
    frameToDecode()?.let { index -> offer(index, picture.source.frame(index)) }
    return shown.toPixelMap()[8, 8]
}

@OptIn(ExperimentalTestApi::class)
class ImageFormatsTest {
    @AfterTest
    fun forgetDecoders() {
        platformAvifDecoder = null
        bundledAvifDecoder = null
        laterAvifDecoder = null
        platformReducedMotionSetting = { ReducedMotion.Unknown }
    }

    /** A lossless WebP of the four squares draws the same pixels as the PNG of them. */
    @Test
    fun fr16_8_webp_draws_like_the_png() {
        val (png, _) = registered(PNG, ImageFixtures.PNG)
        val (webp, error) = registered(WEBP, ImageFixtures.WEBP)
        assertNull(error)
        val expected = assertIs<Asset.Raster>(png).bitmap
        val drawn = assertIs<Asset.Raster>(webp).bitmap
        assertNull(webp.animation, "a WebP of one frame is a still")
        assertEquals(listOf(RED, GREEN, BLUE, WHITE), expected.quadrants())
        assertEquals(expected.pixels(), drawn.pixels())
    }

    /** A GIF of one frame draws the same pixels as the PNG. */
    @Test
    fun fr16_8_gif_draws_like_the_png() {
        val (png, _) = registered(PNG, ImageFixtures.PNG)
        val (gif, error) = registered(GIF, ImageFixtures.GIF)
        assertNull(error)
        assertNull(assertIs<Asset.Raster>(gif).animation, "a GIF of one frame is a still")
        assertEquals(assertIs<Asset.Raster>(png).bitmap.pixels(), gif.bitmap.pixels())
    }

    /**
     * A new kind whose header names another format is refused and not registered. A PNG
     * whose header disagrees is still drawn, with a warning, as before.
     */
    @Test
    fun fr16_8_kind_and_header_must_agree() {
        for ((kind, bytes) in listOf(WEBP to ImageFixtures.PNG, GIF to ImageFixtures.WEBP, AVIF to ImageFixtures.GIF)) {
            val (asset, error) = registered(kind, bytes)
            assertNull(asset, "kind $kind with another format's header must not be registered")
            assertEquals(TableError.UNREADABLE_ASSET, error?.code)
            assertTrue(error!!.message.contains("header"), error.message)
        }
        val (png, warning) = registered(PNG, ImageFixtures.WEBP)
        assertIs<Asset.Raster>(png, "a PNG kind whose bytes are a WebP is still drawn")
        assertEquals(TableError.UNREADABLE_ASSET, warning?.code, "and the Host is warned")
    }

    /**
     * Three frames of 100 ms: the first at 0, the second at 100 and the third at 200, and
     * round again at 300 for a GIF that loops without end.
     */
    @Test
    fun fr16_8_1_animated_gif_plays_by_frame_duration() {
        val picture = animated(ImageFixtures.ANIMATED_GIF)
        assertEquals(3, picture.source.frameCount)
        assertEquals(-1, picture.source.repetitionCount, "the Netscape loop extension asks for no end")
        val timeline = AnimationTimeline(
            IntArray(3) { picture.source.durationMillis(it) },
            AnimationTimeline.plays(picture.source.repetitionCount, ImagePlayback.Auto),
        )
        assertEquals(listOf(100, 100, 100), timeline.durations.toList())
        val player = FramePlayer(picture.first, timeline)
        assertEquals(RED, player.step(picture, 0L))
        assertEquals(RED, player.step(picture, 50 * MS))
        assertEquals(GREEN, player.step(picture, 100 * MS))
        assertEquals(BLUE, player.step(picture, 200 * MS))
        assertEquals(RED, player.step(picture, 300 * MS))
        assertEquals(false, player.takeFinished())
    }

    /** `Once` plays through once, holds the last frame, and is finished exactly once. */
    @Test
    fun fr16_8_1_once_stops_and_reports_finished() {
        for (bytes in listOf(ImageFixtures.ANIMATED_GIF, ImageFixtures.ONCE_GIF)) {
            val picture = animated(bytes)
            val playback = if (bytes === ImageFixtures.ONCE_GIF) ImagePlayback.Auto else ImagePlayback.Once
            val timeline = AnimationTimeline(
                IntArray(3) { picture.source.durationMillis(it) },
                AnimationTimeline.plays(picture.source.repetitionCount, playback),
            )
            assertEquals(1, timeline.plays, "one run, for Once or for a file with no loop extension")
            val player = FramePlayer(picture.first, timeline)
            var finished = 0
            for (now in listOf(0L, 100L, 200L, 300L, 400L, 900L)) {
                player.step(picture, now * MS)
                if (player.takeFinished()) finished++
            }
            assertEquals(BLUE, player.shown.toPixelMap()[8, 8], "it holds the last frame")
            assertEquals(1, finished, "the end is reported once")
        }
    }

    /**
     * `Paused` and reduced motion hold the first frame: the player does not run, and a
     * player that was running goes back to it.
     */
    @Test
    fun fr16_8_1_paused_and_reduced_motion_hold_the_first_frame() {
        assertTrue(AnimationRun(ImagePlayback.Paused, reducedMotion = false, visible = true).holdsFirstFrame)
        assertTrue(AnimationRun(ImagePlayback.Auto, reducedMotion = true, visible = true).holdsFirstFrame)
        assertTrue(AnimationRun(ImagePlayback.Once, reducedMotion = true, visible = true).holdsFirstFrame)
        assertEquals(false, AnimationRun(ImagePlayback.Auto, reducedMotion = false, visible = true).holdsFirstFrame)

        val picture = animated(ImageFixtures.ANIMATED_GIF)
        val player = FramePlayer(picture.first, AnimationTimeline(IntArray(3) { 100 }, 0))
        player.step(picture, 0L)
        assertEquals(GREEN, player.step(picture, 150 * MS))
        player.holdFirst()
        assertEquals(RED, player.shown.toPixelMap()[8, 8])

        // Drawn in a window: a paused picture and one under reduced motion are its first
        // frame long after the second was due.
        for ((playback, reduced) in listOf(1L to ReducedMotion.Off, 0L to ReducedMotion.On)) {
            platformReducedMotionSetting = { reduced }
            assertEquals(RED, drawnCentre(ImageFixtures.ANIMATED_GIF, playback, afterMillis = 250))
        }
    }

    /** A picture that cannot be seen keeps its place, and carries on from it when it can. */
    @Test
    fun fr16_8_1_offscreen_animation_does_not_advance() {
        assertEquals(false, AnimationRun(ImagePlayback.Auto, reducedMotion = false, visible = false).advances)
        val picture = animated(ImageFixtures.ANIMATED_GIF)
        val player = FramePlayer(picture.first, AnimationTimeline(IntArray(3) { 100 }, 0))
        player.step(picture, 0L)
        assertEquals(GREEN, player.step(picture, 120 * MS))
        // Off screen from 120 ms to 10 s: nothing moves.
        assertEquals(GREEN, player.step(picture, 5_000 * MS, running = false))
        assertEquals(120L, player.elapsedMillis)
        // Back on screen: the clock picks up where it was, so 90 ms later it is the third.
        player.step(picture, 10_000 * MS)
        assertEquals(BLUE, player.step(picture, 10_090 * MS))
    }

    /** An animated WebP plays as the GIF does. */
    @Test
    fun fr16_8_1_animated_webp_plays() {
        val picture = animated(ImageFixtures.ANIMATED_WEBP)
        assertEquals(3, picture.source.frameCount)
        val timeline = AnimationTimeline(
            IntArray(3) { picture.source.durationMillis(it) },
            AnimationTimeline.plays(picture.source.repetitionCount, ImagePlayback.Once),
        )
        val player = FramePlayer(picture.first, timeline)
        assertEquals(RED, player.step(picture, 0L))
        assertEquals(GREEN, player.step(picture, 100 * MS))
        assertEquals(BLUE, player.step(picture, 200 * MS))
        player.step(picture, 300 * MS)
        assertTrue(player.takeFinished())
    }

    /**
     * Where the system's decoder cannot read the file, the decoder the renderer carries
     * does, and where the system's can, the carried one is not asked. The decoders here
     * stand in for ImageIO and libavif, which the macOS and Linux modules test for real.
     */
    @Test
    fun fr16_8_avif_falls_back_to_the_bundled_decoder() {
        val still = decodeRasterAsset(ImageFixtures.PNG)!!
        var bundledAsked = 0
        platformAvifDecoder = { null }
        bundledAvifDecoder = { bundledAsked++; still }
        val (fromBundled, error) = registered(AVIF, ImageFixtures.AVIF)
        assertNull(error)
        assertEquals(still, assertIs<Asset.Raster>(fromBundled).bitmap)
        assertEquals(1, bundledAsked)

        platformAvifDecoder = { still }
        val (fromSystem, _) = registered(AVIF, ImageFixtures.AVIF)
        assertEquals(still, assertIs<Asset.Raster>(fromSystem).bitmap)
        assertEquals(1, bundledAsked, "the bundled decoder is not asked where the system reads it")

        platformAvifDecoder = null
        bundledAvifDecoder = null
        val (nothing, unreadable) = registered(AVIF, ImageFixtures.AVIF)
        assertNull(nothing)
        assertEquals(TableError.UNREADABLE_ASSET, unreadable?.code)
    }

    /**
     * The JVM development shell links no C, so it has no AVIF decoder. An AVIF there is
     * reported unreadable, and the report says why, rather than the picture drawing blank.
     */
    @Test
    fun fr16_8_jvm_dev_shell_reports_avif_unreadable_with_its_reason() {
        platformAvifDecoder = null
        bundledAvifDecoder = null
        laterAvifDecoder = null
        val cache = AssetCache()
        val error = cache.register(4, AVIF, ImageFixtures.AVIF)
        assertEquals(TableError.UNREADABLE_ASSET, error?.code)
        assertTrue(
            error!!.message.contains("JVM development shell"),
            "the report names the reason, got: ${error.message}",
        )
        assertNull(cache.asset(4))
        assertFalse(cache.isPending(4), "nothing will answer later, so the id does not wait")
    }

    /**
     * The browser answers later: the registration is accepted, the id waits rather than
     * being missing, the picture arrives with the answer, and a refusal is reported then.
     */
    @Test
    fun fr16_8_avif_draws_on_every_target() {
        val still = decodeRasterAsset(ImageFixtures.PNG)!!
        val answers = mutableListOf<(ImageBitmap?) -> Unit>()
        laterAvifDecoder = { _, answer -> answers += answer }
        val cache = AssetCache()
        val late = mutableListOf<TableError>()
        cache.lateError = { late += it }
        assertNull(cache.register(1, AVIF, ImageFixtures.AVIF))
        assertNull(cache.register(2, AVIF, ImageFixtures.AVIF))
        assertTrue(cache.isPending(1))
        assertNull(cache.asset(1))
        answers[0](still)
        assertEquals(still, assertIs<Asset.Raster>(cache.asset(1)).bitmap)
        answers[1](null)
        assertNull(cache.asset(2))
        assertEquals(listOf(TableError.UNREADABLE_ASSET), late.map { it.code })
        // Released while being read: the answer is for nobody and nothing is reported.
        assertNull(cache.register(3, AVIF, ImageFixtures.AVIF))
        assertNull(cache.release(3))
        answers[2](still)
        assertNull(cache.asset(3))
        assertEquals(1, late.size)
    }

    /** What the centre of an `Image` of [bytes] shows [afterMillis] after it first drew. */
    private fun drawnCentre(bytes: ByteArray, playback: Long, afterMillis: Long): Color {
        var centre: Color? = null
        runComposeUiTest {
            val connection = FakeHostConnection(
                listOf(
                    Mutation.RegisterAsset(7, GIF, bytes),
                    Mutation.Create(1, WidgetKind.Image),
                    Mutation.SetModifier(1, 0, ProtocolModifier.Size(16f, 16f)),
                    Mutation.SetProp(1, PropertyKind.Asset, PropertyValue.Integer(7)),
                    Mutation.SetProp(1, PropertyKind.ImagePlayback, PropertyValue.Integer(playback)),
                ),
            )
            setContent {
                CompositionLocalProvider(LocalDensity provides Density(1f)) {
                    ComposeRustContent(rememberComposeRustHost(connection))
                }
            }
            waitForIdle()
            mainClock.advanceTimeBy(afterMillis)
            waitForIdle()
            val pixels: PixelMap = onNodeWithTag(nodeTestTag(1)).captureToImage().toPixelMap()
            centre = pixels[8, 8]
            assertEquals(
                emptyList(),
                connection.events.filterIsInstance<HostEvent.ProtocolError>(),
                "a GIF played as asked reports nothing",
            )
        }
        return assertNotNull(centre)
    }
}
