package dev.darkpyonix.composerust.test

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toPixelMap
import dev.darkpyonix.composerust.foundation.MediaEngine
import dev.darkpyonix.composerust.foundation.MediaSourceSpec
import dev.darkpyonix.composerust.protocol.MediaErrorCode
import dev.darkpyonix.composerust.foundation.MediaPlatform
import dev.darkpyonix.composerust.foundation.LentMediaFrame
import dev.darkpyonix.composerust.foundation.MediaSystemCommands
import dev.darkpyonix.composerust.ui.platform.AppleMediaEngine
import dev.darkpyonix.composerust.ui.platform.AppleMediaSystem
import dev.darkpyonix.composerust.foundation.drawVideoFrame
import dev.darkpyonix.composerust.ui.platform.mediaFileExtension
import platform.MediaPlayer.MPMediaItemPropertyPlaybackDuration
import platform.MediaPlayer.MPMediaItemPropertyTitle
import platform.MediaPlayer.MPNowPlayingInfoCenter
import dev.darkpyonix.composerust.ui.platform.installAppleMedia
import platform.AppKit.NSApplicationDidHideNotification
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSDate
import platform.Foundation.NSRunLoop
import platform.Foundation.dateWithTimeIntervalSinceNow
import platform.Foundation.runUntilDate
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.TimeSource

private fun spin(seconds: Double, until: () -> Boolean) {
    val start = TimeSource.Monotonic.markNow()
    while (!until() && start.elapsedNow().inWholeMilliseconds < seconds * 1000) {
        NSRunLoop.mainRunLoop.runUntilDate(NSDate.dateWithTimeIntervalSinceNow(0.02))
    }
}

/** Whether [rgb] is within [tolerance] of [expected] in each channel. */
private fun near(rgb: Int, expected: Int, tolerance: Int = 48): Boolean =
    (0..2).all { shift -> abs(((rgb shr (8 * shift)) and 0xff) - ((expected shr (8 * shift)) and 0xff)) <= tolerance }

private fun centre(frame: ImageBitmap): Int {
    val colour = frame.toPixelMap()[frame.width / 2, frame.height / 2]
    return ((colour.red * 255).toInt() shl 16) or ((colour.green * 255).toInt() shl 8) or (colour.blue * 255).toInt()
}

private fun opened(video: Boolean, bytes: ByteArray, events: RecordedEvents): MediaEngine {
    val engine = AppleMediaEngine(video = video, events = events)
    engine.open(MediaSourceSpec.Bytes(bytes))
    spin(5.0) { engine.poll(); "ready" in events.said || events.failure != null }
    return engine
}

/**
 * AVPlayer as the renderer drives it, on the fixtures: polled, the way the shared player polls
 * it, because the engine reads the player's state only when it is asked.
 */
class AppleMediaTest {
    @Test
    fun fr96_video_reports_ready_and_duration() {
        val events = RecordedEvents()
        val engine = opened(video = true, bytes = MediaFixtures.clip, events = events)
        assertEquals(listOf("ready"), events.said.filter { it != "buffering" }, "said ${events.said} ${events.failureMessage.orEmpty()}")
        assertTrue(abs(engine.durationMs - MediaFixtures.CLIP_DURATION_MS) <= 50, "length ${engine.durationMs}")
        engine.release()
    }

    /** AVFoundation reads a file by its name, so bytes are written under their container's. */
    @Test
    fun fr96_bytes_are_named_for_the_container_they_are() {
        assertEquals("mp4", mediaFileExtension(MediaFixtures.clip))
        assertEquals("mp4", mediaFileExtension(MediaFixtures.hdClip))
        assertEquals("mp3", mediaFileExtension(MediaFixtures.sound))
        assertEquals(null, mediaFileExtension(MediaFixtures.garbage))
        assertEquals(null, mediaFileExtension(ByteArray(0)))
    }

    @Test
    fun fr96_video_draws_decoded_frames() {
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

    /**
     * A frame is drawn from the player's own pixel buffer, straight to the canvas, and the
     * buffer goes back to the player once nothing draws the frame: none pile up while the
     * clip plays.
     */
    @OptIn(androidx.compose.ui.InternalComposeUiApi::class)
    @Test
    fun fr96_video_frames_are_drawn_from_their_buffers_and_give_them_back() {
        androidx.compose.ui.platform.registerSkikoComposeImplementation()
        val events = RecordedEvents()
        val engine = opened(video = true, bytes = MediaFixtures.clip, events = events)
        engine.setMuted(true)
        engine.play()
        val target = ImageBitmap(MediaFixtures.CLIP_WIDTH, MediaFixtures.CLIP_HEIGHT)
        val canvas = androidx.compose.ui.graphics.Canvas(target)
        val scope = androidx.compose.ui.graphics.drawscope.CanvasDrawScope()
        val size = androidx.compose.ui.geometry.Size(MediaFixtures.CLIP_WIDTH.toFloat(), MediaFixtures.CLIP_HEIGHT.toFloat())
        var frames = 0
        var mostWaiting = 0
        var colour = 0
        spin(4.0) {
            engine.poll()
            engine.frame()?.let { fresh ->
                scope.draw(androidx.compose.ui.unit.Density(1f), androidx.compose.ui.unit.LayoutDirection.Ltr, canvas, size) {
                    drawVideoFrame(fresh, dev.darkpyonix.composerust.protocol.ContentScale.Fit)
                }
                frames++
                mostWaiting = maxOf(mostWaiting, LentMediaFrame.waiting)
                colour = centre(target)
            }
            frames >= 10 && near(colour, MediaFixtures.CLIP_SECOND_COLOUR)
        }
        assertTrue(frames >= 10, "ten frames were drawn, got $frames")
        // One second in, the clip has turned from red to green.
        assertTrue(near(colour, MediaFixtures.CLIP_SECOND_COLOUR), "the drawn frame after 1 s is green, got ${colour.toString(16)}")
        // The frame before the newest waits one call to be seen unused and one more to be freed.
        assertTrue(mostWaiting <= 3, "frames give their buffers back as newer ones come, $mostWaiting waited")
        engine.release()
    }

    @Test
    fun fr96_video_ends_or_loops() {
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
    fun fr96_seek_moves_the_position() {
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
     * `fr96_audio_player_description_is_its_accessible_name` in the shared tests.
     */
    @Test
    fun fr96_audio_player_plays_and_is_named() {
        val events = RecordedEvents()
        val opening = TimeSource.Monotonic.markNow()
        val engine = opened(video = false, bytes = MediaFixtures.sound, events = events)
        val inTime = "ready" in events.said
        if (!inTime) {
            // Still a failure. It has happened once on a hosted runner with no error from the
            // player, so the log says whether the sound came late or not at all.
            spin(30.0) { engine.poll(); "ready" in events.said || events.failure != null }
            println("fr96 sound macos: late, said ${events.said} ${events.failureMessage.orEmpty()} after ${opening.elapsedNow()}")
        }
        assertTrue(inTime, "ready within 5 s; said ${events.said} ${events.failureMessage.orEmpty()} after ${opening.elapsedNow()}")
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
    fun fr96_errors_are_events_not_aborts() {
        val missing = RecordedEvents()
        val nowhere = AppleMediaEngine(video = true, events = missing)
        nowhere.open(MediaSourceSpec.Url("file:///nonexistent/compose-rust-missing.mp4"))
        spin(5.0) { nowhere.poll(); missing.failure != null }
        assertEquals(MediaErrorCode.Network, missing.failure)
        nowhere.release()

        val broken = RecordedEvents()
        val garbage = AppleMediaEngine(video = true, events = broken)
        garbage.open(MediaSourceSpec.Bytes(MediaFixtures.garbage))
        spin(5.0) { garbage.poll(); broken.failure != null }
        assertEquals(MediaErrorCode.Decode, broken.failure)
        garbage.release()

        // Still here, and a player made afterwards still plays.
        val after = RecordedEvents()
        val next = opened(video = false, bytes = MediaFixtures.tone, events = after)
        assertTrue("ready" in after.said)
        next.release()
    }

    @Test
    fun fr96_hidden_application_keeps_playing_macos() {
        // A hidden application is not a background on macOS: what it plays goes on.
        installAppleMedia(ios = false)
        try {
            MediaPlatform.enteredForeground()
            NSNotificationCenter.defaultCenter.postNotificationName(NSApplicationDidHideNotification, null)
            spin(0.1) { false }
            assertFalse(MediaPlatform.inBackground, "hiding the application must not pause its players")
        } finally {
            MediaPlatform.engines = null
            MediaPlatform.system = null
        }
    }

    /**
     * What the menu bar's Now Playing shows: the title and the length, from the owner's
     * update, withdrawn with the owner. The media keys' presses come from the system and
     * cannot be sent from a test; that a pause reaches the owner and is reported as Paused is
     * the shared `fr96_media_keys_and_now_playing`, and the keys are checked by hand.
     */
    @Test
    fun fr96_media_keys_and_now_playing_macos() {
        val system = AppleMediaSystem(ios = false)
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

    /** The 1080p30 frame cost on this target's player; the printed line is the record. */
    @Test
    fun fr96_video_frame_cost_is_recorded_macos() {
        val engine = AppleMediaEngine(video = true, events = RecordedEvents())
        val result = VideoFrameCost.measure("macos", engine) { seconds, until -> spin(seconds, until) }
        println(result.line)
        assertTrue(result.overheadMs <= VideoFrameCost.BUDGET_MS, result.line)
    }

    /**
     * The same cost beside a still picture and beside the video with its copies put back. The
     * printed lines are collected from many runs; nothing but the measuring is judged.
     */
    @Test
    fun fr96_video_frame_cost_beside_a_still_picture_macos() {
        val engine = AppleMediaEngine(video = true, events = RecordedEvents())
        val beside = VideoFrameCost.besideStill("macos", engine) { seconds, until -> spin(seconds, until) }
        beside.lines.forEach(::println)
        assertTrue(beside.video.frames > 0 && beside.copied.frames > 0, "the player gave pictures for both")
    }

}
