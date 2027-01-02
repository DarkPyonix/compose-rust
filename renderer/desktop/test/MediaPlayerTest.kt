package dev.darkpyonix.composerust.test

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asComposeCanvas
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import dev.darkpyonix.composerust.foundation.MediaEngine
import dev.darkpyonix.composerust.foundation.MediaEngineEvents
import dev.darkpyonix.composerust.foundation.MediaEngineFactory
import dev.darkpyonix.composerust.foundation.MediaPlatform
import dev.darkpyonix.composerust.foundation.MediaSourceSpec
import dev.darkpyonix.composerust.foundation.MediaSystemCommands
import dev.darkpyonix.composerust.foundation.MediaSystemControls
import dev.darkpyonix.composerust.foundation.MediaTransportCalls
import dev.darkpyonix.composerust.foundation.MediaTransportControls
import dev.darkpyonix.composerust.foundation.WindowsMediaSession
import dev.darkpyonix.composerust.foundation.BitmapMediaFrame
import dev.darkpyonix.composerust.foundation.MediaFrame
import dev.darkpyonix.composerust.foundation.LentMediaFrame
import dev.darkpyonix.composerust.foundation.SkiaMediaFrame
import dev.darkpyonix.composerust.foundation.drawVideoFrame
import dev.darkpyonix.composerust.foundation.formatMediaTime
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo
import org.jetbrains.skia.PictureRecorder
import dev.darkpyonix.composerust.protocol.ColorScheme
import dev.darkpyonix.composerust.protocol.ContentScale
import dev.darkpyonix.composerust.protocol.DesignSystem
import dev.darkpyonix.composerust.protocol.HostEvent
import dev.darkpyonix.composerust.protocol.MediaErrorCode
import dev.darkpyonix.composerust.protocol.MediaOp
import dev.darkpyonix.composerust.protocol.MediaState
import dev.darkpyonix.composerust.protocol.Modifier as ProtocolModifier
import dev.darkpyonix.composerust.protocol.Mutation
import dev.darkpyonix.composerust.protocol.PropertyKind
import dev.darkpyonix.composerust.protocol.PropertyValue
import dev.darkpyonix.composerust.protocol.ScrollWire
import dev.darkpyonix.composerust.protocol.Theme
import dev.darkpyonix.composerust.protocol.WidgetKind
import dev.darkpyonix.composerust.runtime.ComposeRustContent
import dev.darkpyonix.composerust.runtime.ComposeRustHost
import dev.darkpyonix.composerust.runtime.rememberComposeRustHost
import dev.darkpyonix.composerust.tooling.FakeHostConnection
import dev.darkpyonix.composerust.ui.node.TableError
import dev.darkpyonix.composerust.ui.node.nodeTestTag
import dev.darkpyonix.composerust.ui.platform.drawOffscreenHost
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.TimeSource

private const val ROOT = 1
private const val VIDEO = 2
private const val AUDIO = 3
private const val FALLBACK = 4
private const val PLAIN = 5
private const val STATE_HANDLER = 71L
private const val ERROR_HANDLER = 72L
private const val BYTES_KIND = 7
private const val LIST = 8
private const val ABOVE = 9
private const val BELOW = 10

/** A platform player that plays on a clock the test moves. */
private class FakeEngine(val video: Boolean, val events: MediaEngineEvents) : MediaEngine {
    var opened: MediaSourceSpec? = null
    var playing = false
    // Private setters: a public one has the JVM signature of the MediaEngine method that sets it.
    var muted = false
        private set
    var volume = 1f
        private set
    var looping = false
        private set
    var rate = 1f
        private set
    var released = false
    val seeks = ArrayList<Long>()
    override var positionMs = 0L
    override var durationMs = 10_000L
    var nextFrame: ImageBitmap? = null
    /** What taking a picture throws, for a video whose pictures turn out broken. */
    var frameFailure: Throwable? = null
    var framesAsked = 0
    var seen: Boolean? = null

    override fun open(source: MediaSourceSpec) {
        opened = source
        events.videoSize(1920, 1080)
        events.ready()
    }

    override fun play() {
        playing = true
        events.playing()
    }

    override fun pause() {
        playing = false
        events.paused()
    }

    override fun seek(positionMs: Long) {
        seeks += positionMs
        this.positionMs = positionMs
    }

    override fun setMuted(muted: Boolean) { this.muted = muted }
    override fun setVolume(volume: Float) { this.volume = volume }
    override fun setLooping(looping: Boolean) { this.looping = looping }
    override fun setRate(rate: Float) { this.rate = rate }
    override fun frame(): MediaFrame? {
        framesAsked++
        frameFailure?.let { throw it }
        return nextFrame?.let(::BitmapMediaFrame).also { nextFrame = null }
    }
    override fun setInView(inView: Boolean) { seen = inView }
    override fun release() { released = true }
}

private class FakeSystem : MediaSystemControls {
    var owner: MediaSystemCommands? = null
    var title = ""
    var playing = false
    var allowBackground = true
    override fun claim(commands: MediaSystemCommands, title: String, video: Boolean) {
        owner = commands
        this.title = title
    }
    var durationMs = -1L
    var positionMs = 0L
    override fun update(title: String, playing: Boolean, positionMs: Long, durationMs: Long, rate: Float) {
        this.title = title
        this.playing = playing
        this.positionMs = positionMs
        this.durationMs = durationMs
    }
    override fun release(commands: MediaSystemCommands) {
        if (owner === commands) owner = null
    }
    override fun backgroundAllowed() = allowBackground
}

/** The C of the Windows media transport controls, with a window that appears when told. */
private class FakeTransportCalls : MediaTransportCalls {
    var window = false
    var title = ""
    var playing = false
    var durationMs = 0L
    val presses = ArrayDeque<Pair<Int, Long>>()
    override fun start() = window
    override fun update(title: String, playing: Boolean, positionMs: Long, durationMs: Long, rate: Double) {
        this.title = title
        this.playing = playing
        this.durationMs = durationMs
    }
    override fun clear() {
        title = ""
    }
    override fun drain(onPress: (kind: Int, value: Long) -> Unit) {
        while (presses.isNotEmpty()) {
            val (kind, value) = presses.removeFirst()
            onPress(kind, value)
        }
    }
}

private class MediaScreen(val connection: FakeHostConnection, val host: ComposeRustHost) {
    val errors get() = connection.events.filterIsInstance<HostEvent.ProtocolError>()
    val states get() = connection.events.filterIsInstance<HostEvent.MediaStateChanged>()
    val positions get() = connection.events.filterIsInstance<HostEvent.MediaPosition>()
    val failures get() = connection.events.filterIsInstance<HostEvent.MediaError>()
}

private fun theme() = Mutation.SetTheme(Theme(DesignSystem.Material3, DesignSystem.Material3, ColorScheme.Light, adaptive = false))

private fun player(id: Int, widget: WidgetKind, index: Int, vararg props: Pair<PropertyKind, PropertyValue>): List<Mutation> = buildList {
    add(Mutation.Create(id, widget))
    add(Mutation.SetModifier(id, 0, ProtocolModifier.Size(320f, 180f)))
    add(Mutation.SetProp(id, PropertyKind.OnMediaStateChanged, PropertyValue.Integer(STATE_HANDLER)))
    add(Mutation.SetProp(id, PropertyKind.OnMediaError, PropertyValue.Integer(ERROR_HANDLER)))
    for ((kind, value) in props) add(Mutation.SetProp(id, kind, value))
    add(Mutation.Insert(ROOT, id, index))
}

private fun page(vararg more: List<Mutation>): List<Mutation> = buildList {
    add(theme())
    add(Mutation.Create(ROOT, WidgetKind.Column))
    more.forEach { addAll(it) }
}

/**
 * A column 320 by 200 that scrolls, one pixel to the dp: a box [above] high, a playing video
 * 180 high, and a box 1000 high.
 */
private fun scrollingPage(above: Float): List<Mutation> = buildList {
    add(theme())
    add(Mutation.Create(LIST, WidgetKind.ScrollColumn))
    add(Mutation.SetModifier(LIST, 0, ProtocolModifier.Size(320f, 200f)))
    add(Mutation.Create(ABOVE, WidgetKind.Box))
    add(Mutation.SetModifier(ABOVE, 0, ProtocolModifier.Size(320f, above)))
    add(Mutation.Insert(LIST, ABOVE, 0))
    add(Mutation.Create(VIDEO, WidgetKind.VideoPlayer))
    add(Mutation.SetModifier(VIDEO, 0, ProtocolModifier.Size(320f, 180f)))
    add(Mutation.SetProp(VIDEO, PropertyKind.OnMediaStateChanged, PropertyValue.Integer(STATE_HANDLER)))
    add(Mutation.SetProp(VIDEO, PropertyKind.MediaUrl, PropertyValue.Text("file:///clip.mp4")))
    add(Mutation.SetProp(VIDEO, PropertyKind.MediaPlaying, PropertyValue.Bool(true)))
    add(Mutation.Insert(LIST, VIDEO, 1))
    add(Mutation.Create(BELOW, WidgetKind.Box))
    add(Mutation.SetModifier(BELOW, 0, ProtocolModifier.Size(320f, 1000f)))
    add(Mutation.Insert(LIST, BELOW, 2))
}

private fun scrollTo(y: Double) = Mutation.ScrollTo(LIST, 0, ScrollWire.TO_Y, 0.0, y)

private val url = PropertyKind.MediaUrl to PropertyValue.Text("file:///clip.mp4")

@OptIn(ExperimentalTestApi::class)
private fun ComposeUiTest.screen(batch: List<Mutation>): MediaScreen {
    // A player that plays asks for every frame, so an advancing clock never comes to rest
    // under it. The clock stands still and each step below draws the frames it needs.
    mainClock.autoAdvance = false
    val connection = FakeHostConnection(batch)
    lateinit var host: ComposeRustHost
    setContent {
        CompositionLocalProvider(LocalDensity provides Density(1f)) {
            host = rememberComposeRustHost(connection)
            ComposeRustContent(host, Modifier.fillMaxSize())
        }
    }
    frames()
    return MediaScreen(connection, host)
}

/**
 * Draws enough frames for a change to be composed, for the effects it starts to run and for
 * what they change to be composed in turn.
 */
@OptIn(ExperimentalTestApi::class)
private fun ComposeUiTest.frames() {
    repeat(4) { mainClock.advanceTimeByFrame() }
    waitForIdle()
}

@OptIn(ExperimentalTestApi::class)
private fun ComposeUiTest.send(screen: MediaScreen, vararg mutations: Mutation) {
    runOnIdle {
        screen.connection.scheduleFrame(mutations.toList())
        screen.host.renderFrame(0L)
    }
    frames()
}

/**
 * The media players on the renderer's side, against a fake platform player: what the Host is
 * told and when, which commands are refused, who owns the media keys, and what happens in the
 * background. The platform players themselves are tested on each target.
 */
@OptIn(ExperimentalTestApi::class)
class MediaPlayerTest {
    private val engines = ArrayList<FakeEngine>()
    private val system = FakeSystem()

    @BeforeTest
    fun installFakes() {
        MediaPlatform.engines = MediaEngineFactory { video, events -> FakeEngine(video, events).also { engines += it } }
        MediaPlatform.system = system
        MediaPlatform.enteredForeground()
    }

    @AfterTest
    fun removeFakes() {
        MediaPlatform.engines = null
        MediaPlatform.system = null
        MediaPlatform.enteredForeground()
        WindowsMediaSession.uninstall()
    }

    @Test
    fun fr96_player_opens_its_source_and_follows_the_properties() = runComposeUiTest {
        val screen = screen(page(player(VIDEO, WidgetKind.VideoPlayer, 0, url,
            PropertyKind.MediaMuted to PropertyValue.Bool(true),
            PropertyKind.MediaVolume to PropertyValue.Float(0.25f),
            PropertyKind.MediaRate to PropertyValue.Float(1.5f),
            PropertyKind.MediaLooping to PropertyValue.Bool(true))))
        val engine = engines.single()
        assertTrue(engine.video)
        assertEquals("file:///clip.mp4", (engine.opened as MediaSourceSpec.Url).url)
        assertTrue(engine.muted)
        assertEquals(0.25f, engine.volume)
        assertEquals(1.5f, engine.rate)
        assertTrue(engine.looping)
        assertEquals(MediaState.Ready, screen.states.last().state)
        assertEquals(10_000L, screen.states.last().durationMs)

        send(screen, Mutation.SetProp(VIDEO, PropertyKind.MediaPlaying, PropertyValue.Bool(true)))
        assertTrue(engine.playing)
        assertEquals(MediaState.Playing, screen.states.last().state)
    }

    @Test
    fun fr96_playback_crosses_the_boundary_only_at_the_interval() = runComposeUiTest {
        val screen = screen(page(player(AUDIO, WidgetKind.AudioPlayer, 0, url,
            PropertyKind.MediaPositionIntervalMs to PropertyValue.Integer(500),
            PropertyKind.MediaPlaying to PropertyValue.Bool(true))))
        val engine = engines.single()
        val before = screen.connection.events.size
        repeat(60) {
            engine.positionMs += 16
            mainClock.advanceTimeByFrame()
        }
        // About a second of frames: two reports, and nothing else crossed.
        val reports = screen.positions
        assertTrue(reports.size in 1..2, "reports at 500 ms over ~1 s, got ${reports.size}")
        assertEquals(reports.size, screen.connection.events.size - before)
        assertTrue(reports.all { it.state == MediaState.Playing })
    }

    @Test
    fun fr96_interval_zero_never_reports() = runComposeUiTest {
        val screen = screen(page(player(AUDIO, WidgetKind.AudioPlayer, 0, url,
            PropertyKind.MediaPositionIntervalMs to PropertyValue.Integer(0),
            PropertyKind.MediaPlaying to PropertyValue.Bool(true))))
        mainClock.advanceTimeBy(3_000)
        assertTrue(screen.positions.isEmpty())
    }

    @Test
    fun fr96_media_actions_play_pause_and_seek() = runComposeUiTest {
        val screen = screen(page(player(VIDEO, WidgetKind.VideoPlayer, 0, url)))
        val engine = engines.single()
        send(screen, Mutation.MediaAction(VIDEO, MediaOp.Play, 0))
        assertTrue(engine.playing)
        send(screen, Mutation.MediaAction(VIDEO, MediaOp.Seek, 1_500), Mutation.MediaAction(VIDEO, MediaOp.SeekBy, -500))
        assertEquals(listOf(1_500L, 1_000L), engine.seeks)
        send(screen, Mutation.MediaAction(VIDEO, MediaOp.Seek, 99_000))
        assertEquals(10_000L, engine.seeks.last(), "a seek stops at the end")
        send(screen, Mutation.MediaAction(VIDEO, MediaOp.Pause, 0))
        assertTrue(!engine.playing)
        assertEquals(MediaState.Paused, screen.states.last().state)
    }

    /** A platform that hands pictures over late gives the last one after the player stopped. */
    @Test
    fun fr96_a_picture_that_comes_after_a_pause_is_drawn() = runComposeUiTest {
        val screen = screen(page(player(VIDEO, WidgetKind.VideoPlayer, 0, url)))
        val engine = engines.single()
        engine.nextFrame = androidx.compose.ui.graphics.ImageBitmap(4, 4)
        mainClock.advanceTimeBy(500)
        assertTrue(engine.nextFrame != null, "before the player plays, the poster stays")
        send(screen, Mutation.MediaAction(VIDEO, MediaOp.Play, 0))
        mainClock.advanceTimeBy(500)
        assertTrue(engine.nextFrame == null, "a playing player draws what comes")
        send(screen, Mutation.MediaAction(VIDEO, MediaOp.Pause, 0))
        engine.nextFrame = androidx.compose.ui.graphics.ImageBitmap(4, 4)
        mainClock.advanceTimeBy(500)
        assertTrue(engine.nextFrame == null, "the picture that came after the pause was not taken")
    }

    /** Scrolled out, a video plays on to its end, and nobody takes its pictures. */
    @Test
    fun fr96_a_video_out_of_view_plays_on_without_its_pictures() = runComposeUiTest {
        val screen = screen(scrollingPage(above = 100f))
        val engine = engines.single()
        assertEquals(true, engine.seen)
        engine.nextFrame = ImageBitmap(4, 4)
        mainClock.advanceTimeBy(100)
        assertTrue(engine.nextFrame == null, "in view, a picture is drawn")

        // 60 of the video's 180 are left, then none.
        send(screen, scrollTo(220.0))
        engine.nextFrame = ImageBitmap(4, 4)
        mainClock.advanceTimeBy(100)
        assertTrue(engine.nextFrame == null, "partly in view counts as in view")
        send(screen, scrollTo(600.0))
        assertEquals(false, engine.seen)
        val asked = engine.framesAsked
        val told = screen.positions.size
        engine.nextFrame = ImageBitmap(4, 4)
        engine.positionMs = 4_000
        mainClock.advanceTimeBy(2_500)
        assertEquals(asked, engine.framesAsked, "out of view no picture is taken")
        assertTrue(engine.playing, "and it plays on")
        assertTrue(screen.positions.size - told in 2..3, "the Host still hears where it is")
        assertEquals(4_000L, screen.positions.last().positionMs)
        assertEquals(4_000L, runOnIdle { system.positionMs }, "and so does the system's display")

        send(screen, scrollTo(0.0))
        assertEquals(true, engine.seen)
        assertTrue(engine.nextFrame == null, "back in view the newest picture is drawn")

        send(screen, scrollTo(600.0))
        runOnIdle { engine.events.ended() }
        mainClock.advanceTimeBy(200)
        assertEquals(MediaState.Ended, screen.states.last().state)
    }

    /** Paused out of view, a video shows where it stopped, not where it was last seen. */
    @Test
    fun fr96_a_video_paused_out_of_view_shows_its_last_picture() = runComposeUiTest {
        val screen = screen(scrollingPage(above = 400f))
        val engine = engines.single()
        assertEquals(false, engine.seen)
        engine.nextFrame = ImageBitmap(4, 4)
        send(screen, Mutation.MediaAction(VIDEO, MediaOp.Pause, 0))
        mainClock.advanceTimeBy(500)
        assertEquals(0, engine.framesAsked, "never seen, never asked")
        send(screen, scrollTo(400.0))
        mainClock.advanceTimeBy(200)
        assertTrue(engine.nextFrame == null, "the picture it stopped at was not taken")
    }

    /**
     * The clock of a picture drawn without a window stops when nothing asks for a frame, which
     * is when a window stops drawing.
     */
    @Test
    fun fr96_a_video_out_of_view_lets_the_window_rest() {
        fun page(above: Float) = drawOffscreenHost(FakeHostConnection(scrollingPage(above)), 320, 200, 1f)
        assertFalse(page(above = 0f).settled, "a video in view asks for every frame")
        assertTrue(page(above = 400f).settled, "a video out of view asks for none")
        assertTrue(engines.last().playing)
    }

    /**
     * A picture of a video that cannot be read stops the video with an error, told once. The
     * engine is not asked again, and the application goes on.
     */
    @Test
    fun fr96_a_video_picture_that_cannot_be_read_is_an_error_and_not_the_end() = runComposeUiTest {
        val screen = screen(page(player(VIDEO, WidgetKind.VideoPlayer, 0, url)))
        val engine = engines.single()
        send(screen, Mutation.MediaAction(VIDEO, MediaOp.Play, 0))
        engine.nextFrame = androidx.compose.ui.graphics.ImageBitmap(4, 4)
        mainClock.advanceTimeBy(100)
        assertTrue(engine.nextFrame == null, "a playing player draws what comes")
        engine.frameFailure = IllegalStateException("no picture in these bytes")
        mainClock.advanceTimeBy(1_000)
        val asked = engine.framesAsked
        mainClock.advanceTimeBy(1_000)
        assertEquals(asked, engine.framesAsked, "a broken video is not asked for more pictures")
        assertEquals(listOf(MediaErrorCode.Decode), screen.failures.map { it.code })
        assertEquals(MediaState.Error, screen.states.last().state)
        assertFalse(engine.playing, "the sound stops with the picture")
    }

    @Test
    fun fr96_media_action_for_a_node_that_plays_nothing_is_a_table_error() = runComposeUiTest {
        val screen = screen(page(listOf(Mutation.Create(PLAIN, WidgetKind.Box), Mutation.Insert(ROOT, PLAIN, 0))))
        send(screen, Mutation.MediaAction(PLAIN, MediaOp.Play, 0))
        assertEquals(TableError.INVALID_MEDIA_COMMAND, screen.errors.single().code)
    }

    @Test
    fun fr96_url_and_asset_both_play_neither() = runComposeUiTest {
        val screen = screen(page(
            listOf(Mutation.RegisterAsset(9, BYTES_KIND, ByteArray(16))),
            player(VIDEO, WidgetKind.VideoPlayer, 0, url, PropertyKind.MediaAsset to PropertyValue.Integer(9)),
        ))
        assertEquals(TableError.INVALID_MEDIA_COMMAND, screen.errors.single().code)
        assertTrue(engines.isEmpty(), "nothing was opened")
    }

    @Test
    fun fr96_asset_that_is_not_bytes_or_too_large_is_refused() = runComposeUiTest {
        val screen = screen(page(
            listOf(Mutation.RegisterAsset(9, BYTES_KIND, ByteArray(16 * 1024 * 1024 + 1))),
            player(AUDIO, WidgetKind.AudioPlayer, 0, PropertyKind.MediaAsset to PropertyValue.Integer(9)),
        ))
        assertEquals(TableError.INVALID_MEDIA_COMMAND, screen.errors.single().code)
        assertTrue(engines.isEmpty())
    }

    @Test
    fun fr96_bytes_asset_is_handed_to_the_player() = runComposeUiTest {
        val bytes = ByteArray(32) { it.toByte() }
        screen(page(
            listOf(Mutation.RegisterAsset(9, BYTES_KIND, bytes)),
            player(AUDIO, WidgetKind.AudioPlayer, 0, PropertyKind.MediaAsset to PropertyValue.Integer(9)),
        ))
        val opened = engines.single().opened as MediaSourceSpec.Bytes
        assertTrue(opened.bytes.contentEquals(bytes))
    }

    @Test
    fun fr96_no_player_draws_the_fallback_and_reports_unavailable() = runComposeUiTest {
        MediaPlatform.engines = null
        val screen = screen(page(
            player(VIDEO, WidgetKind.VideoPlayer, 0, url),
            listOf(Mutation.Create(FALLBACK, WidgetKind.Text), Mutation.SetProp(FALLBACK, PropertyKind.Text, PropertyValue.Text("no video")), Mutation.Insert(VIDEO, FALLBACK, 0)),
        ))
        assertEquals(MediaErrorCode.Unavailable, screen.failures.single().code)
        onNodeWithTag(nodeTestTag(FALLBACK)).assertExists()
    }

    /** A player can find out that it cannot play only after it was made. */
    @Test
    fun fr96_a_player_that_turns_out_unavailable_draws_the_fallback() = runComposeUiTest {
        val screen = screen(page(
            player(VIDEO, WidgetKind.VideoPlayer, 0, url),
            listOf(Mutation.Create(FALLBACK, WidgetKind.Text), Mutation.SetProp(FALLBACK, PropertyKind.Text, PropertyValue.Text("no video")), Mutation.Insert(VIDEO, FALLBACK, 0)),
        ))
        onNodeWithTag(nodeTestTag(FALLBACK)).assertDoesNotExist()
        runOnIdle { engines.single().events.failed(MediaErrorCode.Unavailable, "blocked") }
        frames()
        assertEquals(MediaErrorCode.Unavailable, screen.failures.single().code)
        onNodeWithTag(nodeTestTag(FALLBACK)).assertExists()
    }

    @Test
    fun fr96_removing_the_player_releases_it() = runComposeUiTest {
        val screen = screen(page(player(VIDEO, WidgetKind.VideoPlayer, 0, url)))
        send(screen, Mutation.Remove(VIDEO))
        assertTrue(engines.single().released)
    }

    @Test
    fun fr96_media_keys_belong_to_the_player_that_started_last() = runComposeUiTest {
        val screen = screen(page(
            player(VIDEO, WidgetKind.VideoPlayer, 0, url, PropertyKind.MediaDescription to PropertyValue.Text("Trailer")),
            player(AUDIO, WidgetKind.AudioPlayer, 1, url, PropertyKind.MediaDescription to PropertyValue.Text("Episode")),
        ))
        send(screen, Mutation.MediaAction(VIDEO, MediaOp.Play, 0))
        assertEquals("Trailer", system.title)
        send(screen, Mutation.MediaAction(AUDIO, MediaOp.Play, 0))
        assertEquals("Episode", system.title)
        // A media key reaches the owner only.
        runOnIdle { system.owner!!.pause() }
        frames()
        assertTrue(!engines[1].playing)
        assertTrue(engines[0].playing)
    }

    @Test
    fun fr96_now_playing_title_falls_back_to_the_url() = runComposeUiTest {
        val screen = screen(page(player(AUDIO, WidgetKind.AudioPlayer, 0,
            PropertyKind.MediaUrl to PropertyValue.Text("https://example.com/shows/episode-12.mp3?token=1"))))
        send(screen, Mutation.MediaAction(AUDIO, MediaOp.Play, 0))
        assertEquals("episode-12.mp3", system.title)
    }

    @Test
    fun fr96_background_playback_is_opt_in() = runComposeUiTest {
        val screen = screen(page(
            player(VIDEO, WidgetKind.VideoPlayer, 0, url, PropertyKind.MediaPlaying to PropertyValue.Bool(true)),
            player(AUDIO, WidgetKind.AudioPlayer, 1, url,
                PropertyKind.MediaPlaying to PropertyValue.Bool(true),
                PropertyKind.MediaBackground to PropertyValue.Bool(true)),
        ))
        runOnIdle { MediaPlatform.enteredBackground() }
        frames()
        assertTrue(!engines[0].playing, "a player that did not ask pauses")
        assertTrue(engines[1].playing, "a player that asked goes on")

        // Where the application did not declare background audio, asking is refused.
        runOnIdle {
            MediaPlatform.enteredForeground()
            engines[1].play()
            system.allowBackground = false
            MediaPlatform.enteredBackground()
        }
        frames()
        assertTrue(!engines[1].playing)
        assertEquals(MediaErrorCode.NotAllowed, screen.failures.last().code)
    }

    @Test
    fun fr96_media_keys_and_now_playing_windows() = runComposeUiTest {
        val calls = FakeTransportCalls()
        val controls = MediaTransportControls(calls)
        MediaPlatform.system = controls
        val screen = screen(page(player(AUDIO, WidgetKind.AudioPlayer, 0, url,
            PropertyKind.MediaDescription to PropertyValue.Text("Episode"))))
        send(screen, Mutation.MediaAction(AUDIO, MediaOp.Play, 0))
        // Before the window is shown the controls find nothing to attach to.
        assertTrue(!controls.attached)
        runOnIdle {
            calls.window = true
            controls.poll()
        }
        assertEquals("Episode", calls.title)
        assertEquals(10_000L, calls.durationMs)
        assertTrue(calls.playing)

        // The pause key, taken on the window's turn, pauses the player and is reported.
        runOnIdle {
            calls.presses += MediaTransportControls.PRESS_PAUSE to 0L
            controls.poll()
        }
        frames()
        assertTrue(!engines[0].playing)
        assertEquals(MediaState.Paused, screen.states.last().state)
        assertTrue(!calls.playing, "the flyout shows it paused")
    }

    @Test
    fun fr96_hidden_window_keeps_playing_on_windows() = runComposeUiTest {
        // The Windows renderers' own session: minimised or behind a locked session is a hidden
        // window, not a background, and a desktop player goes on playing behind it whether or
        // not it asked to play in the background.
        val calls = FakeTransportCalls()
        WindowsMediaSession.install(calls)
        val window = Any()
        val screen = screen(page(
            player(VIDEO, WidgetKind.VideoPlayer, 0, url, PropertyKind.MediaPlaying to PropertyValue.Bool(true)),
            player(AUDIO, WidgetKind.AudioPlayer, 1, url,
                PropertyKind.MediaPlaying to PropertyValue.Bool(true),
                PropertyKind.MediaBackground to PropertyValue.Bool(true)),
        ))
        runOnIdle {
            WindowsMediaSession.visibility.opened(window)
            WindowsMediaSession.visibility.hidden(window)
        }
        frames()
        assertTrue(engines[0].playing, "a player that did not ask goes on while the window is hidden")
        assertTrue(engines[1].playing, "a player that asked goes on")
        assertTrue(!MediaPlatform.inBackground, "a hidden window is not the background")
        assertTrue(screen.states.none { it.state == MediaState.Paused }, "no pause is reported")
        assertTrue(screen.failures.isEmpty())

        // Shown again, the controls find the window and say what plays.
        runOnIdle {
            calls.window = true
            WindowsMediaSession.visibility.shown(window)
            WindowsMediaSession.visibility.closed(window)
        }
        frames()
        assertTrue(WindowsMediaSession.controls?.attached == true)
        assertTrue(calls.playing)
        assertTrue(engines[0].playing && engines[1].playing)
    }

    @Test
    fun fr96_time_is_written_as_minutes_and_seconds() {
        assertEquals("0:00", formatMediaTime(0))
        assertEquals("1:05", formatMediaTime(65_400))
        assertEquals("1:00:01", formatMediaTime(3_601_000))
    }

    /**
     * The CPU path's own cost: drawing one 1080p frame into a 1080p node. Recorded rather than
     * asserted tightly, because the machine decides most of it; the ceiling is a tenth of a
     * 30 fps frame, which is the budget the path is held to.
     *
     * The frame is the kind the engines hand over: an opaque Skia image. An `ImageBitmap`
     * made here would be a transparent one that can still change, which Compose copies and
     * blends on every draw, and no player gives one.
     */
    @OptIn(androidx.compose.ui.InternalComposeUiApi::class)
    @Test
    fun fr96_video_frame_cost_is_recorded() {
        // No window is open here, and a window is what fills the registry graphics reach Skia
        // through: run alone, this test had no bitmap to make. Idempotent.
        androidx.compose.ui.platform.registerSkikoComposeImplementation()
        val info = ImageInfo(1920, 1080, ColorType.BGRA_8888, ColorAlphaType.OPAQUE)
        val frame = SkiaMediaFrame(Image.makeRaster(info, ByteArray(1920 * 1080 * 4), 1920 * 4))
        val target = ImageBitmap(1920, 1080)
        val canvas = Canvas(target)
        val scope = CanvasDrawScope()
        val draw = {
            scope.draw(Density(1f), LayoutDirection.Ltr, canvas, Size(1920f, 1080f)) {
                drawVideoFrame(frame, ContentScale.Fit)
            }
        }
        repeat(30) { draw() }
        val frames = 300
        val start = TimeSource.Monotonic.markNow()
        repeat(frames) { draw() }
        val perFrameMs = start.elapsedNow().inWholeMicroseconds / 1000.0 / frames
        println("fr96 1080p frame draw: ${"%.3f".format(perFrameMs)} ms per frame")
        assertNotNull(perFrameMs)
        assertTrue(perFrameMs < 33.3 * 0.10, "a 1080p frame took $perFrameMs ms; the budget is 3.33 ms")
    }

    /**
     * A player's memory stays lent while a recorded picture still draws the frame, and one
     * call longer, because Skia may read it until the pass that draws the picture is over.
     */
    @Test
    fun fr96_a_lent_frame_goes_back_once_nothing_draws_it() {
        val info = ImageInfo(8, 8, ColorType.BGRA_8888, ColorAlphaType.OPAQUE)
        var givenBack = 0
        val frame = LentMediaFrame(Image.makeRaster(info, ByteArray(8 * 8 * 4), 8 * 4)) { givenBack++ }
        val recorder = PictureRecorder()
        val canvas = recorder.beginRecording(org.jetbrains.skia.Rect.makeWH(8f, 8f)).asComposeCanvas()
        CanvasDrawScope().draw(Density(1f), LayoutDirection.Ltr, canvas, Size(8f, 8f)) {
            drawVideoFrame(frame, ContentScale.Fit)
        }
        val picture = recorder.finishRecordingAsPicture()

        frame.retire()
        repeat(5) { LentMediaFrame.freeUnused() }
        assertEquals(0, givenBack, "a picture still draws the frame")

        picture.close()
        recorder.close()
        LentMediaFrame.freeUnused()
        assertEquals(0, givenBack, "the pass that drew the picture may still read it")
        LentMediaFrame.freeUnused()
        assertEquals(1, givenBack, "nothing reads it any more")
        LentMediaFrame.freeUnused()
        assertEquals(1, givenBack, "it goes back once")
    }

    /** A video frame of one colour, as the fake engine hands it over. */
    private fun solidFrame(colour: Color): ImageBitmap {
        val frame = ImageBitmap(64, 36)
        androidx.compose.ui.graphics.Canvas(frame).drawRect(
            0f, 0f, 64f, 36f, androidx.compose.ui.graphics.Paint().apply { color = colour },
        )
        return frame
    }

    @Test
    fun fr96_controls_and_clip_draw_over_the_video() = runComposeUiTest {
        val screen = screen(page(player(VIDEO, WidgetKind.VideoPlayer, 0, url, PropertyKind.MediaPlaying to PropertyValue.Bool(true))))
        send(screen,
            Mutation.SetModifier(VIDEO, 1, ProtocolModifier.Shape(24f, 24f, 24f, 24f)),
            Mutation.SetModifier(VIDEO, 2, ProtocolModifier.Clip(true)),
        )
        engines.single().nextFrame = solidFrame(Color.Red)
        mainClock.advanceTimeByFrame()
        mainClock.advanceTimeByFrame()
        val image = onNodeWithTag(nodeTestTag(VIDEO)).captureToImage().toPixelMap()
        val middle = image[image.width / 2, image.height / 3]
        assertTrue(middle.red > 0.9f && middle.green < 0.1f, "the video's frame is drawn in the node, got $middle")
        val corner = image[1, 1]
        assertTrue(!(corner.red > 0.9f && corner.green < 0.1f && corner.alpha > 0.9f), "the rounded corner clips the video, got $corner")
        // The controls row sits over the bottom of the video, darkening it where it is.
        val underControls = image[image.width / 2, image.height - 4]
        assertTrue(underControls.red < 0.8f, "the controls draw over the video's pixels, got $underControls")
    }

    /**
     * A video in a box of another shape fills the box with Crop and is letterboxed with Fit,
     * as an `Image` is: the box the screen gives the player is the box the picture is placed
     * in, not one of the video's own shape.
     */
    @Test
    fun fr96_content_scale_places_the_video_in_the_node_box() = runComposeUiTest {
        val screen = screen(page(player(VIDEO, WidgetKind.VideoPlayer, 0, url,
            PropertyKind.MediaPlaying to PropertyValue.Bool(true),
            PropertyKind.MediaControls to PropertyValue.Bool(false),
            PropertyKind.ContentScale to PropertyValue.Integer((ContentScale.Crop.ordinal + 1).toLong()))))
        send(screen, Mutation.SetModifier(VIDEO, 0, ProtocolModifier.Size(200f, 200f)))
        engines.single().nextFrame = solidFrame(Color.Red)
        mainClock.advanceTimeByFrame()
        mainClock.advanceTimeByFrame()
        val image = onNodeWithTag(nodeTestTag(VIDEO)).captureToImage().toPixelMap()
        assertEquals(200, image.height, "the node keeps the size the screen gave it")
        val top = image[image.width / 2, 4]
        assertTrue(top.red > 0.9f && top.green < 0.1f, "Crop covers the whole box, got $top at its top")
    }

    @Test
    fun fr96_controls_play_and_are_accessible() = runComposeUiTest {
        val screen = screen(page(player(VIDEO, WidgetKind.VideoPlayer, 0, url)))
        val engine = engines.single()
        onNodeWithContentDescription("Play").assertExists().performClick()
        frames()
        assertTrue(engine.playing)
        assertEquals(MediaState.Playing, screen.states.last().state)
        onNodeWithContentDescription("Pause").assertExists()
        onNodeWithContentDescription("Position", useUnmergedTree = true)
            .assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo))
    }

    @Test
    fun fr96_moving_the_node_keeps_playback() = runComposeUiTest {
        val screen = screen(page(
            listOf(Mutation.Create(PLAIN, WidgetKind.Box), Mutation.Insert(ROOT, PLAIN, 0)),
            player(VIDEO, WidgetKind.VideoPlayer, 1, url, PropertyKind.MediaPlaying to PropertyValue.Bool(true)),
        ))
        val engine = engines.single()
        engine.positionMs = 4_200
        send(screen, Mutation.Move(PLAIN, VIDEO, 0))
        assertEquals(1, engines.size, "no second player was made")
        assertTrue(!engine.released, "the player was kept")
        assertTrue(engine.playing)
        assertEquals(4_200L, engine.positionMs)
        assertTrue(engine.seeks.isEmpty(), "nothing moved the position")
    }

    @Test
    fun fr96_media_keys_and_now_playing() = runComposeUiTest {
        val screen = screen(page(player(VIDEO, WidgetKind.VideoPlayer, 0, url,
            PropertyKind.MediaDescription to PropertyValue.Text("Trailer"))))
        send(screen, Mutation.MediaAction(VIDEO, MediaOp.Play, 0))
        assertEquals("Trailer", system.title)
        assertEquals(10_000L, system.durationMs)
        assertTrue(system.playing)
        // The play/pause key.
        runOnIdle { system.owner!!.toggle() }
        frames()
        assertTrue(!engines.single().playing)
        assertEquals(MediaState.Paused, screen.states.last().state)
        assertTrue(!system.playing)
    }

    @Test
    fun fr96_audio_player_description_is_its_accessible_name() = runComposeUiTest {
        screen(page(player(AUDIO, WidgetKind.AudioPlayer, 0, url,
            PropertyKind.MediaDescription to PropertyValue.Text("Episode 12"))))
        onNodeWithTag(nodeTestTag(AUDIO)).assert(
            SemanticsMatcher("named Episode 12") { node ->
                node.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Episode 12") == true
            },
        )
    }
}
