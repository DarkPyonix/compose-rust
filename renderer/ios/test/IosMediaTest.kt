package dev.darkpyonix.composerust.test

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toPixelMap
import dev.darkpyonix.composerust.foundation.MediaEngine
import dev.darkpyonix.composerust.foundation.MediaSourceSpec
import dev.darkpyonix.composerust.protocol.MediaErrorCode
import dev.darkpyonix.composerust.foundation.MediaEngineEvents
import dev.darkpyonix.composerust.foundation.MediaEngineFactory
import dev.darkpyonix.composerust.foundation.MediaPlatform
import dev.darkpyonix.composerust.foundation.MediaPlayback
import dev.darkpyonix.composerust.foundation.MediaSystemCommands
import dev.darkpyonix.composerust.foundation.MediaSystemControls
import dev.darkpyonix.composerust.protocol.HostEvent
import dev.darkpyonix.composerust.protocol.MediaState
import dev.darkpyonix.composerust.protocol.PropertyKind
import dev.darkpyonix.composerust.protocol.PropertyValue
import dev.darkpyonix.composerust.protocol.WidgetKind
import dev.darkpyonix.composerust.runtime.EventDispatcher
import dev.darkpyonix.composerust.ui.node.Node
import dev.darkpyonix.composerust.ui.platform.AppleMediaEngine
import dev.darkpyonix.composerust.ui.platform.AppleMediaSystem
import dev.darkpyonix.composerust.ui.platform.observeAppleMediaLifecycle
import platform.Foundation.NSDate
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSRunLoop
import platform.Foundation.dateWithTimeIntervalSinceNow
import platform.Foundation.runUntilDate
import platform.MediaPlayer.MPMediaItemPropertyPlaybackDuration
import platform.MediaPlayer.MPMediaItemPropertyTitle
import platform.MediaPlayer.MPNowPlayingInfoCenter
import platform.UIKit.UIApplicationDidEnterBackgroundNotification
import platform.UIKit.UIApplicationWillEnterForegroundNotification
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.TimeSource
import kotlin.time.measureTime
import kotlin.time.measureTimedValue

private fun spin(seconds: Double, step: () -> Boolean) {
    val start = TimeSource.Monotonic.markNow()
    while (!step() && start.elapsedNow().inWholeMilliseconds < seconds * 1000) NSRunLoop.mainRunLoop.runUntilDate(NSDate.dateWithTimeIntervalSinceNow(0.02))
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
 * AVPlayer is the macOS one, so these are `AppleMediaTest` run on the simulator.
 */
class IosMediaTest {
    // AVFoundation is part of every iOS, so the player is always there.
    private fun available(): Boolean = true

    /**
     * Where the time went while the last player was opened. On CI the sound case sometimes hears
     * nothing in the 5 seconds it waits, with the main thread free the whole time (#1233).
     */
    private var opening = ""

    private fun opened(video: Boolean, source: MediaSourceSpec, events: RecordedEvents): MediaEngine {
        val (engine, made) = measureTimedValue { AppleMediaEngine(video = video, events = events) }
        val asked = measureTime { engine.open(source) }
        var slowestPoll = Duration.ZERO
        var slowestTurn = Duration.ZERO
        var turns = 0
        val waited = TimeSource.Monotonic.markNow()
        var turnBegan = waited
        spin(5.0) {
            if (turns++ > 0) slowestTurn = maxOf(slowestTurn, turnBegan.elapsedNow())
            slowestPoll = maxOf(slowestPoll, measureTime { engine.poll() })
            turnBegan = TimeSource.Monotonic.markNow()
            "ready" in events.said || events.failure != null
        }
        opening = "made in $made, opened in $asked, waited ${waited.elapsedNow()} over $turns polls, " +
            "slowest poll $slowestPoll, slowest run loop turn $slowestTurn"
        return engine
    }

    /**
     * What became of a sound that was not ready in time, which is a failure whatever this says:
     * whether it comes late or never, and whether a second player of the same sound, made while
     * the first still waits, is ready. If only the second one is, the first is what is stuck.
     */
    private fun afterTheWait(engine: MediaEngine, events: RecordedEvents): String {
        val again = RecordedEvents()
        val second = AppleMediaEngine(video = false, events = again)
        val since = TimeSource.Monotonic.markNow()
        second.open(MediaSourceSpec.Bytes(MediaFixtures.sound))
        var firstCame: Duration? = null
        var secondCame: Duration? = null
        spin(20.0) {
            engine.poll()
            second.poll()
            if (firstCame == null && ("ready" in events.said || events.failure != null)) firstCame = since.elapsedNow()
            if (secondCame == null && ("ready" in again.said || again.failure != null)) secondCame = since.elapsedNow()
            firstCame != null && secondCame != null
        }
        second.release()
        return "after that the first player said ${events.said} ${events.failure ?: ""} at ${firstCame ?: "no time in 20 s"}, " +
            "and a second one said ${again.said} ${again.failure ?: ""} at ${secondCame ?: "no time in 20 s"}"
    }

    private fun opened(video: Boolean, bytes: ByteArray, events: RecordedEvents) =
        opened(video, MediaSourceSpec.Bytes(bytes), events)

    @Test
    fun fr96_video_reports_ready_and_duration_ios() {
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
    fun fr96_video_draws_decoded_frames_ios() {
        if (!available()) return
        val events = RecordedEvents()
        val engine = opened(video = true, bytes = MediaFixtures.clip, events = events)
        engine.setMuted(true)
        engine.play()
        spin(2.0) { engine.poll(); "playing" in events.said }
        assertTrue("playing" in events.said, "said ${events.said}")
        // One second in, the clip has turned from red to green.
        var frame: ImageBitmap? = null
        spin(3.0) {
            engine.poll()
            engine.frame()?.let { frame = it.toImageBitmap() }
            engine.positionMs >= 1200 && frame != null
        }
        val drawn = assertNotNull(frame, "a frame came out")
        assertEquals(MediaFixtures.CLIP_WIDTH, drawn.width)
        assertEquals(MediaFixtures.CLIP_HEIGHT, drawn.height)
        val colour = centre(drawn)
        assertTrue(near(colour, MediaFixtures.CLIP_SECOND_COLOUR), "the frame at 1 s is green, got ${colour.toString(16)}")
        assertFalse(near(colour, MediaFixtures.CLIP_FIRST_COLOUR), "and not the first second's red")
        engine.release()
    }

    @Test
    fun fr96_video_ends_or_loops_ios() {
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

    @Test
    fun fr96_seek_moves_the_position_ios() {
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
    fun fr96_audio_player_plays_and_is_named_ios() {
        if (!available()) return
        val events = RecordedEvents()
        val engine = opened(video = false, bytes = MediaFixtures.sound, events = events)
        val inTime = "ready" in events.said
        val first = opening
        val after = if (inTime) "" else afterTheWait(engine, events)
        assertTrue(inTime, "ready within 5 s; $first; $after")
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
    fun fr96_errors_are_events_not_aborts_ios() {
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
        assertTrue("ready" in after.said, "said ${after.said}; $opening")
        next.release()
    }

    /**
     * What the Control Centre and the lock screen show: the title and the length, from the
     * owner's update. The command centre's presses come from the system and cannot be sent
     * from a test; that a pause reaches the owner and is reported as Paused is the shared
     * `fr96_media_keys_and_now_playing`, and the presses are checked by hand.
     */
    @Test
    fun fr96_media_keys_and_now_playing_ios() {
        val system = AppleMediaSystem(ios = true)
        val commands = object : MediaSystemCommands {
            override fun play() {}
            override fun pause() {}
            override fun toggle() {}
            override fun seek(positionMs: Long) {}
            override fun skipBy(deltaMs: Long) {}
        }
        system.claim(commands, "Episode 12", video = false)
        system.update("Episode 12", playing = true, positionMs = 500, durationMs = 2000, rate = 1f)
        val info = assertNotNull(MPNowPlayingInfoCenter.defaultCenter().nowPlayingInfo)
        assertEquals("Episode 12", info[MPMediaItemPropertyTitle])
        assertEquals(2.0, (info[MPMediaItemPropertyPlaybackDuration] as platform.Foundation.NSNumber).doubleValue)
        system.release(commands)
        assertEquals(null, MPNowPlayingInfoCenter.defaultCenter().nowPlayingInfo)
    }

    /**
     * The application going to the background, as UIKit says it: a player that did not ask
     * pauses and reports Paused, one that asked goes on where the application declares
     * background audio, and where it does not (this test bundle, which has no
     * `UIBackgroundModes`) it pauses too and reports NotAllowed.
     */
    @Test
    fun fr96_background_playback_is_opt_in_ios() {
        observeAppleMediaLifecycle()
        val declared = BackgroundSystem(allowed = true)
        try {
            val heard = ArrayList<HostEvent>()
            val engines = ArrayList<StandInEngine>()
            MediaPlatform.system = declared
            val plain = playback(heard, engines, background = false)
            val opted = playback(heard, engines, background = true)
            post(UIApplicationDidEnterBackgroundNotification)
            assertTrue(MediaPlatform.inBackground)
            assertFalse(engines[0].playing, "a player that did not ask pauses")
            assertEquals(MediaState.Paused, plain.state)
            assertTrue(engines[1].playing, "a player that asked goes on")
            assertEquals(MediaState.Playing, opted.state)
            post(UIApplicationWillEnterForegroundNotification)
            assertFalse(MediaPlatform.inBackground)

            // The real controls read this bundle's Info.plist, which declares no audio.
            MediaPlatform.system = AppleMediaSystem(ios = true)
            assertFalse(MediaPlatform.system!!.backgroundAllowed())
            opted.userPlay()
            post(UIApplicationDidEnterBackgroundNotification)
            assertFalse(engines[1].playing)
            assertEquals(MediaErrorCode.NotAllowed, heard.filterIsInstance<HostEvent.MediaError>().last().code)
            post(UIApplicationWillEnterForegroundNotification)
            plain.release()
            opted.release()
        } finally {
            MediaPlatform.enteredForeground()
            MediaPlatform.engines = null
            MediaPlatform.system = null
        }
    }

    private fun post(name: String?) {
        NSNotificationCenter.defaultCenter.postNotificationName(name!!, null)
        // The observers run on the main queue.
        spin(0.2) { false }
    }

    /** The 1080p30 frame cost on this target's player; the printed line is the record. */
    @Test
    fun fr96_video_frame_cost_is_recorded_ios() {
        val engine = AppleMediaEngine(video = true, events = RecordedEvents())
        val result = VideoFrameCost.measure("ios", engine) { seconds, until -> spin(seconds, until) }
        println(result.line)
        assertTrue(result.overheadMs <= VideoFrameCost.BUDGET_MS, result.line)
    }

    /**
     * The same cost beside a still picture and beside the video with its copies put back. The
     * printed lines are collected from many runs; nothing but the measuring is judged.
     */
    @Test
    fun fr96_video_frame_cost_beside_a_still_picture_ios() {
        val engine = AppleMediaEngine(video = true, events = RecordedEvents())
        val beside = VideoFrameCost.besideStill("ios", engine) { seconds, until -> spin(seconds, until) }
        beside.lines.forEach(::println)
        assertTrue(beside.video.frames > 0 && beside.copied.frames > 0, "the player gave pictures for both")
    }

}

private class StandInEngine(val events: MediaEngineEvents) : MediaEngine {
    var playing = false
    override var positionMs = 0L
    override var durationMs = 2000L
    override fun open(source: MediaSourceSpec) = events.ready()
    override fun play() { playing = true; events.playing() }
    override fun pause() { playing = false; events.paused() }
    override fun seek(positionMs: Long) { this.positionMs = positionMs }
    override fun setMuted(muted: Boolean) {}
    override fun setVolume(volume: Float) {}
    override fun setLooping(looping: Boolean) {}
    override fun setRate(rate: Float) {}
    override fun frame(): dev.darkpyonix.composerust.foundation.MediaFrame? = null
    override fun release() {}
}

private class BackgroundSystem(private val allowed: Boolean) : MediaSystemControls {
    override fun claim(commands: MediaSystemCommands, title: String, video: Boolean) {}
    override fun update(title: String, playing: Boolean, positionMs: Long, durationMs: Long, rate: Float) {}
    override fun release(commands: MediaSystemCommands) {}
    override fun backgroundAllowed() = allowed
}

/** A playing player on a stand-in engine, with `background` as given. */
private fun playback(heard: MutableList<HostEvent>, engines: MutableList<StandInEngine>, background: Boolean): MediaPlayback {
    val node = Node(10 + engines.size, WidgetKind.AudioPlayer)
    node.props[PropertyKind.OnMediaError] = PropertyValue.Integer(41)
    node.props[PropertyKind.OnMediaStateChanged] = PropertyValue.Integer(42)
    val factory = MediaEngineFactory { _, events -> StandInEngine(events).also { engines += it } }
    val playback = MediaPlayback(node, video = false, dispatcher = EventDispatcher { heard += it; true }, factory = factory)
    playback.open(MediaSourceSpec.Url("file:///sound.mp3"), "url:file:///sound.mp3")
    playback.follow(playing = true, muted = true, volume = 1f, looping = false, rate = 1f, title = "sound", background = background)
    return playback
}
