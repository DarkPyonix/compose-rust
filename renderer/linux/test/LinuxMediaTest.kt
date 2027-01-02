package dev.darkpyonix.composerust.test

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toPixelMap
import dev.darkpyonix.composerust.foundation.LentMediaFrame
import dev.darkpyonix.composerust.foundation.MediaEngine
import dev.darkpyonix.composerust.foundation.MediaSourceSpec
import dev.darkpyonix.composerust.protocol.MediaErrorCode
import dev.darkpyonix.composerust.foundation.MediaPlatform
import dev.darkpyonix.composerust.foundation.MediaPlayback
import dev.darkpyonix.composerust.foundation.MediaSystemCommands
import dev.darkpyonix.composerust.protocol.HostEvent
import dev.darkpyonix.composerust.protocol.MediaState
import dev.darkpyonix.composerust.protocol.PropertyKind
import dev.darkpyonix.composerust.protocol.PropertyValue
import dev.darkpyonix.composerust.protocol.WidgetKind
import dev.darkpyonix.composerust.runtime.EventDispatcher
import dev.darkpyonix.composerust.ui.node.Node
import dev.darkpyonix.composerust.ui.platform.BusConnection
import dev.darkpyonix.composerust.ui.platform.DBusMessage
import dev.darkpyonix.composerust.ui.platform.Destination
import dev.darkpyonix.composerust.ui.platform.GStreamer
import dev.darkpyonix.composerust.ui.platform.GStreamerMediaEngine
import dev.darkpyonix.composerust.ui.platform.MprisMediaSystem
import dev.darkpyonix.composerust.ui.platform.installLinuxMedia
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.TimeSource

private fun spin(seconds: Double, step: () -> Boolean) {
    val start = TimeSource.Monotonic.markNow()
    while (!step() && start.elapsedNow().inWholeMilliseconds < seconds * 1000) platform.posix.usleep(20_000u)
}

/** Whether [rgb] is within [tolerance] of [expected] in each channel. */
private fun near(rgb: Int, expected: Int, tolerance: Int = 48): Boolean =
    (0..2).all { shift -> abs(((rgb shr (8 * shift)) and 0xff) - ((expected shr (8 * shift)) and 0xff)) <= tolerance }

private fun centre(frame: ImageBitmap): Int {
    val colour = frame.toPixelMap()[frame.width / 2, frame.height / 2]
    return ((colour.red * 255).toInt() shl 16) or ((colour.green * 255).toInt() shl 8) or (colour.blue * 255).toInt()
}

/**
 * The platform player as the renderer drives it, on the fixtures, polled the way the shared
 * player polls it. Each test is the criterion of the same name without the target suffix;
 * where the machine has no GStreamer the player is Unavailable, which
 * `fr96_linux_without_gstreamer_draws_the_fallback` checks, and these say so and stop.
 */
class LinuxMediaTest {
    private fun available(): Boolean {
        if (GStreamer.load()) return true
        // CI sets this: a run that skipped every media test would read as a pass.
        assertTrue(platform.posix.getenv("COMPOSE_RUST_TEST_MEDIA") == null, "COMPOSE_RUST_TEST_MEDIA is set and GStreamer did not load")
        println("fr96: no GStreamer on this machine; the player is Unavailable here")
        return false
    }

    private fun opened(video: Boolean, source: MediaSourceSpec, events: RecordedEvents): MediaEngine {
        val engine = GStreamerMediaEngine(video = video, events = events)
        engine.open(source)
        spin(5.0) { engine.poll(); "ready" in events.said || events.failure != null }
        return engine
    }

    private fun opened(video: Boolean, bytes: ByteArray, events: RecordedEvents) =
        opened(video, MediaSourceSpec.Bytes(bytes), events)

    @Test
    fun fr96_video_reports_ready_and_duration_linux() {
        if (!available()) return
        val events = RecordedEvents()
        val engine = opened(video = true, bytes = MediaFixtures.clip, events = events)
        assertEquals(listOf("ready"), events.said.filter { it != "buffering" }, "said ${events.said}")
        assertTrue(abs(engine.durationMs - MediaFixtures.CLIP_DURATION_MS) <= 50, "length ${engine.durationMs}")
        assertEquals(MediaFixtures.CLIP_WIDTH, events.width)
        assertEquals(MediaFixtures.CLIP_HEIGHT, events.height)
        engine.release()
    }

    @Test
    fun fr96_video_draws_decoded_frames_linux() {
        if (!available()) return
        val events = RecordedEvents()
        val engine = opened(video = true, bytes = MediaFixtures.clip, events = events)
        engine.setMuted(true)
        engine.play()
        spin(2.0) { engine.poll(); "playing" in events.said }
        assertTrue("playing" in events.said, "said ${events.said}")
        // One second in, the clip has turned from red to green.
        var frame: ImageBitmap? = null
        var mostWaiting = 0
        spin(3.0) {
            engine.poll()
            engine.frame()?.let { frame = it.toImageBitmap() }
            mostWaiting = maxOf(mostWaiting, LentMediaFrame.waiting)
            engine.positionMs >= 1200 && frame != null
        }
        val drawn = assertNotNull(frame, "a frame came out")
        assertEquals(MediaFixtures.CLIP_WIDTH, drawn.width)
        assertEquals(MediaFixtures.CLIP_HEIGHT, drawn.height)
        val colour = centre(drawn)
        assertTrue(near(colour, MediaFixtures.CLIP_SECOND_COLOUR), "the frame at 1 s is green, got ${colour.toString(16)}")
        assertFalse(near(colour, MediaFixtures.CLIP_FIRST_COLOUR), "and not the first second's red")
        // The frame before the newest waits one call to be seen unused and one more to be freed.
        assertTrue(mostWaiting <= 3, "frames give their memory back as newer ones come, $mostWaiting waited")
        engine.release()
    }

    @Test
    fun fr96_video_ends_or_loops_linux() {
        if (!available()) return
        val ends = RecordedEvents()
        val once = opened(video = true, bytes = MediaFixtures.clip, events = ends)
        once.setMuted(true)
        once.play()
        spin(4.0) { once.poll(); "ended" in ends.said }
        assertTrue("ended" in ends.said, "said ${ends.said}")
        once.release()

        val loops = RecordedEvents()
        val looping = opened(video = true, bytes = MediaFixtures.clip, events = loops)
        looping.setMuted(true)
        looping.setLooping(true)
        looping.play()
        var wentBack = false
        var last = 0L
        spin(3.5) {
            looping.poll()
            val now = looping.positionMs
            if (now + 500 < last) wentBack = true
            last = now
            false
        }
        assertFalse("ended" in loops.said, "a looping player does not end: ${loops.said}")
        assertTrue(wentBack, "the position went back to the start")
        looping.release()
    }

    /**
     * Out of view the shared player asks for no picture and polls ten times a second, no more.
     * Nobody empties the sink then, and a 30 fps video has to end when it should.
     */
    @Test
    fun fr96_a_video_out_of_view_ends_on_time_linux() {
        if (!available()) return
        val events = RecordedEvents()
        val engine = opened(video = true, bytes = MediaFixtures.hdClip, events = events)
        engine.setInView(false)
        engine.setMuted(true)
        engine.play()
        spin(3.0) { engine.poll(); engine.positionMs > 0 }
        val from = engine.positionMs
        val moving = TimeSource.Monotonic.markNow()
        while ("ended" !in events.said && moving.elapsedNow().inWholeMilliseconds < 5_000) {
            platform.posix.usleep(100_000u)
            engine.poll()
        }
        val took = moving.elapsedNow().inWholeMilliseconds
        assertTrue("ended" in events.said, "said ${events.said}")
        val left = MediaFixtures.CLIP_DURATION_MS - from
        assertTrue(took in left - 200..left + 500, "$left ms were left, and it took $took ms")
        engine.release()
    }

    @Test
    fun fr96_seek_moves_the_position_linux() {
        if (!available()) return
        val events = RecordedEvents()
        val engine = opened(video = true, bytes = MediaFixtures.clip, events = events)
        engine.seek(1500)
        spin(2.0) { engine.poll(); abs(engine.positionMs - 1500) <= 100 }
        assertTrue(abs(engine.positionMs - 1500) <= 100, "position ${engine.positionMs}")
        engine.release()
    }

    /**
     * The sound half of the criterion: a 2 s MP3 reports ready and its length, seeks and
     * ends like a video. That `description` is the accessible name is
     * `fr96_audio_player_description_is_its_accessible_name` in the shared tests, which this
     * target's interpreter shares.
     */
    @Test
    fun fr96_audio_player_plays_and_is_named_linux() {
        if (!available()) return
        val events = RecordedEvents()
        val engine = opened(video = false, bytes = MediaFixtures.sound, events = events)
        assertTrue("ready" in events.said, "said ${events.said}")
        assertTrue(abs(engine.durationMs - MediaFixtures.SOUND_DURATION_MS) <= 80, "length ${engine.durationMs}")
        engine.seek(1500)
        spin(2.0) { engine.poll(); abs(engine.positionMs - 1500) <= 100 }
        assertTrue(abs(engine.positionMs - 1500) <= 100, "position ${engine.positionMs}")
        engine.setMuted(true)
        engine.play()
        spin(3.0) { engine.poll(); "ended" in events.said }
        assertTrue("ended" in events.said, "said ${events.said}")
        engine.release()
    }

    @Test
    fun fr96_errors_are_events_not_aborts_linux() {
        if (!available()) return
        val missing = RecordedEvents()
        val nowhere = opened(video = true, source = MediaSourceSpec.Url("file:///nonexistent/compose-rust-missing.mp4"), events = missing)
        spin(5.0) { nowhere.poll(); missing.failure != null }
        assertEquals(MediaErrorCode.Network, missing.failure)
        nowhere.release()

        val broken = RecordedEvents()
        val garbage = opened(video = true, bytes = MediaFixtures.garbage, events = broken)
        spin(5.0) { garbage.poll(); broken.failure != null }
        assertEquals(MediaErrorCode.Decode, broken.failure)
        garbage.release()

        // Still here, and a player made afterwards still plays.
        val after = RecordedEvents()
        val next = opened(video = false, bytes = MediaFixtures.tone, events = after)
        assertTrue("ready" in after.said, "said ${after.said}")
        next.release()
    }

    /**
     * A machine without GStreamer: the core library's name points at nothing, so the
     * factory Linux installs makes no player. The shared playback then reports Unavailable
     * through the error handler and says it is unavailable, which is what makes the node
     * draw its fallback children instead of a player.
     */
    @Test
    fun fr96_linux_without_gstreamer_draws_the_fallback() {
        val saved = GStreamer.coreLibrary
        GStreamer.coreLibrary = "libgstreamer-absent-for-this-test.so.0"
        GStreamer.forget()
        try {
            installLinuxMedia()
            val heard = ArrayList<HostEvent>()
            val node = Node(7, WidgetKind.VideoPlayer)
            node.props[PropertyKind.OnMediaError] = PropertyValue.Integer(41)
            node.props[PropertyKind.OnMediaStateChanged] = PropertyValue.Integer(42)
            val playback = MediaPlayback(node, video = true, dispatcher = EventDispatcher { heard += it; true }, factory = MediaPlatform.engines)
            playback.open(MediaSourceSpec.Url("file:///clip.mp4"), "url:file:///clip.mp4")
            assertTrue(playback.unavailable, "the node draws its fallback")
            assertEquals(MediaState.Error, playback.state)
            val failure = heard.filterIsInstance<HostEvent.MediaError>().single()
            assertEquals(MediaErrorCode.Unavailable, failure.code)
            assertEquals(41L, failure.handlerId)
            playback.release()
        } finally {
            GStreamer.coreLibrary = saved
            GStreamer.forget()
            MediaPlatform.engines = null
            MediaPlatform.system = null
        }
    }

    /**
     * MPRIS on a stand-in session bus: a PlayPause call from the desktop's media keys reaches
     * the owner, and what the desktop's Now Playing reads carries the title and the length.
     * That the owner then pauses and reports Paused is the shared
     * `fr96_media_keys_and_now_playing`, which this target's interpreter shares.
     */
    @Test
    fun fr96_media_keys_and_now_playing_linux() {
        val bus = StandInBus()
        val system = MprisMediaSystem({ bus }, "compose rust test")
        val commands = HeardCommands()
        system.claim(commands, "Episode 12", video = false)
        assertTrue(bus.sent.any { DBusMessage.parse(it)?.member == "RequestName" }, "the player name is asked for")

        bus.incoming += DBusMessage.methodCall(
            7,
            Destination("org.mpris.MediaPlayer2.compose_rust_test", "/org/mpris/MediaPlayer2", "org.mpris.MediaPlayer2.Player"),
            "PlayPause",
            null,
            ByteArray(0),
        )
        system.update("Episode 12", playing = true, positionMs = 500, durationMs = 2000, rate = 1f)
        assertEquals(listOf("toggle"), commands.heard)

        val changed = bus.sent.last { DBusMessage.parse(it)?.member == "PropertiesChanged" }
        val text = changed.decodeToString()
        assertTrue("Episode 12" in text, "the title is shown")
        assertTrue("mpris:length" in text, "and the length")
        assertTrue("Playing" in text)

        system.release(commands)
        assertTrue(bus.closed, "the player leaves the bus with its owner")
    }

    /** The 1080p30 frame cost on this target's player; the printed line is the record. */
    @Test
    fun fr96_video_frame_cost_is_recorded_linux() {
        if (!available()) return
        val engine = GStreamerMediaEngine(video = true, events = RecordedEvents())
        val result = VideoFrameCost.measure("linux", engine) { seconds, until -> spin(seconds, until) }
        println(result.line)
        assertTrue(result.overheadMs <= VideoFrameCost.BUDGET_MS, result.line)
    }

}

/** A session bus that answers nothing and hands over what the test queued. */
private class StandInBus : BusConnection {
    val sent = ArrayList<ByteArray>()
    val incoming = ArrayDeque<ByteArray>()
    var closed = false
    override fun send(message: ByteArray): Boolean {
        sent += message
        return true
    }
    override fun receive(timeoutMillis: Int): ByteArray? = incoming.removeFirstOrNull()
    override fun close() { closed = true }
}

private class HeardCommands : MediaSystemCommands {
    val heard = ArrayList<String>()
    override fun play() { heard += "play" }
    override fun pause() { heard += "pause" }
    override fun toggle() { heard += "toggle" }
    override fun seek(positionMs: Long) { heard += "seek $positionMs" }
    override fun skipBy(deltaMs: Long) { heard += "skip $deltaMs" }
}
