@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package dev.darkpyonix.composerust.test

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asComposeCanvas
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import dev.darkpyonix.composerust.foundation.MediaSourceSpec
import dev.darkpyonix.composerust.foundation.drawVideoFrame
import dev.darkpyonix.composerust.protocol.ContentScale
import dev.darkpyonix.composerust.protocol.MediaErrorCode
import dev.darkpyonix.composerust.ui.platform.MediaFoundation
import dev.darkpyonix.composerust.ui.platform.WindowsMediaEngine
import dev.darkpyonix.composerust.ui.platform.mediaErrorCode
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.TimeSource

private fun spin(seconds: Double, step: () -> Boolean) {
    val start = TimeSource.Monotonic.markNow()
    while (!step() && start.elapsedNow().inWholeMilliseconds < seconds * 1000) platform.windows.Sleep(20u)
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
 * where the machine has no Media Foundation the player is Unavailable, which
 * `fr96_no_player_draws_the_fallback_and_reports_unavailable` checks, and these say so and stop.
 */
class WindowsMediaTest {
    private fun available(): Boolean {
        if (MediaFoundation.load()) return true
        println("fr96: no Media Foundation on this machine; the player is Unavailable here")
        return false
    }

    /** What the player said, why it failed, and whether the machine has anything to play sound on. */
    private fun said(events: RecordedEvents) =
        "said ${events.said}, ${events.failureMessage}; ${platform.windows.waveOutGetNumDevs()} sound outputs"

    private fun opened(video: Boolean, source: MediaSourceSpec, events: RecordedEvents): WindowsMediaEngine {
        val engine = WindowsMediaEngine(video = video, events = events)
        engine.open(source)
        spin(5.0) { engine.poll(); "ready" in events.said || events.failure != null }
        return engine
    }

    private fun opened(video: Boolean, bytes: ByteArray, events: RecordedEvents) =
        opened(video, MediaSourceSpec.Bytes(bytes), events)

    @Test
    fun fr96_video_reports_ready_and_duration_windows() {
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
    fun fr96_video_draws_decoded_frames_windows() {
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
    fun fr96_video_ends_or_loops_windows() {
        if (!available()) return
        val ends = RecordedEvents()
        val once = opened(video = true, bytes = MediaFixtures.clip, events = ends)
        once.setMuted(true)
        once.play()
        spin(4.0) { once.poll(); "ended" in ends.said }
        assertTrue("ended" in ends.said, said(ends))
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
     * Media Foundation's engine moves on only as it is asked, so that has to be enough for a
     * 30 fps video to end when it should.
     */
    @Test
    fun fr96_a_video_out_of_view_ends_on_time_windows() {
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
            platform.windows.Sleep(100u)
            engine.poll()
        }
        val took = moving.elapsedNow().inWholeMilliseconds
        assertTrue("ended" in events.said, said(events))
        val left = MediaFixtures.CLIP_DURATION_MS - from
        assertTrue(took in left - 200..left + 500, "$left ms were left, and it took $took ms")
        engine.release()
    }

    @Test
    fun fr96_seek_moves_the_position_windows() {
        if (!available()) return
        val events = RecordedEvents()
        val engine = opened(video = true, bytes = MediaFixtures.clip, events = events)
        engine.seek(1500)
        // Longer than a seek takes, so this is the engine's own position and not the one asked for.
        spin(1.0) { engine.poll(); false }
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
    fun fr96_audio_player_plays_and_is_named_windows() {
        if (!available()) return
        val events = RecordedEvents()
        val engine = opened(video = false, bytes = MediaFixtures.sound, events = events)
        assertTrue("ready" in events.said, said(events))
        assertTrue(abs(engine.durationMs - MediaFixtures.SOUND_DURATION_MS) <= 80, "length ${engine.durationMs}")
        engine.seek(1500)
        // Longer than a seek takes, so this is the engine's own position and not the one asked for.
        spin(1.0) { engine.poll(); false }
        assertTrue(abs(engine.positionMs - 1500) <= 100, "position ${engine.positionMs}")
        println("fr96 sound windows: ready with silent=${engine.silent}")
        engine.setMuted(true)
        engine.play()
        spin(3.0) { engine.poll(); "ended" in events.said }
        assertTrue("ended" in events.said, said(events))
        engine.release()
    }

    /** A video with sound plays to its end, on a machine with nothing to play the sound on too. */
    @Test
    fun fr96_a_video_with_sound_plays_to_its_end_windows() {
        if (!available()) return
        val events = RecordedEvents()
        val engine = opened(video = true, bytes = MediaFixtures.clipWithSound, events = events)
        assertTrue("ready" in events.said, said(events))
        assertEquals(1, events.said.count { it == "ready" }, said(events))
        println("fr96 video with sound windows: ready with silent=${engine.silent}")
        assertEquals(MediaFixtures.CLIP_WIDTH, events.width)
        engine.play()
        spin(4.0) { engine.poll(); "ended" in events.said }
        assertTrue("ended" in events.said, said(events))
        engine.release()
    }

    /**
     * A position asked for as the media opens holds, on a machine with no sound output too,
     * where a clock takes the engine's place.
     */
    @Test
    fun fr96_a_seek_before_ready_holds_windows() {
        if (!available()) return
        val events = RecordedEvents()
        val engine = WindowsMediaEngine(video = false, events = events)
        engine.open(MediaSourceSpec.Bytes(MediaFixtures.sound))
        engine.seek(1500)
        spin(5.0) { engine.poll(); "ready" in events.said || events.failure != null }
        assertTrue("ready" in events.said, said(events))
        // Longer than a seek takes, so this is the engine's own position and not the one asked for.
        spin(1.0) { engine.poll(); false }
        assertTrue(abs(engine.positionMs - 1500) <= 100, "position ${engine.positionMs}")
        engine.release()
    }

    /** A sound that loses its output goes on from where it was, and is ready only once. */
    @Test
    fun fr96_a_sound_without_an_output_goes_on_where_it_was_windows() {
        if (!available()) return
        val events = RecordedEvents()
        val engine = opened(video = false, bytes = MediaFixtures.sound, events = events)
        assertTrue("ready" in events.said, said(events))
        engine.setMuted(true)
        engine.seek(1200)
        spin(1.0) { engine.poll(); false }
        engine.play()
        spin(2.0) { engine.poll(); "playing" in events.said }
        assertTrue("playing" in events.said, said(events))

        engine.goOnSilently()
        var earliest = Long.MAX_VALUE
        spin(5.0) {
            engine.poll()
            earliest = minOf(earliest, engine.positionMs)
            "ended" in events.said || events.failure != null
        }
        assertTrue("ended" in events.said, said(events))
        assertTrue(engine.silent, "the clock kept the time")
        assertTrue(earliest >= 1100, "the position went back to $earliest")
        assertEquals(1, events.said.count { it == "ready" }, said(events))
        engine.release()
    }

    /** The engine calls a missing file and unknown bytes the same; the HRESULT beside it does not. */
    @Test
    fun fr96_errors_are_told_apart_by_their_result_windows() {
        assertEquals(MediaErrorCode.Network, mediaErrorCode(4, 0x80070003u.toInt()))
        assertEquals(MediaErrorCode.Network, mediaErrorCode(4, 0x80072EE7u.toInt()))
        assertEquals(MediaErrorCode.Network, mediaErrorCode(2, 0))
        assertEquals(MediaErrorCode.Decode, mediaErrorCode(4, 0xC00D36C4u.toInt()))
        assertEquals(MediaErrorCode.Decode, mediaErrorCode(3, 0))
        assertEquals(MediaErrorCode.Unsupported, mediaErrorCode(4, 0xC00D5212u.toInt()))
        assertEquals(MediaErrorCode.NotAllowed, mediaErrorCode(5, 0))
        // No sound output is the machine's lack, not the media's.
        assertEquals(MediaErrorCode.Unavailable, mediaErrorCode(4, 0xC00D36FAu.toInt()))
    }

    @Test
    fun fr96_errors_are_events_not_aborts_windows() {
        if (!available()) return
        val missing = RecordedEvents()
        val nowhere = opened(video = true, source = MediaSourceSpec.Url("file:///C:/compose-rust-missing/clip.mp4"), events = missing)
        spin(5.0) { nowhere.poll(); missing.failure != null }
        assertEquals(MediaErrorCode.Network, missing.failure, said(missing))
        nowhere.release()

        val broken = RecordedEvents()
        val garbage = opened(video = true, bytes = MediaFixtures.garbage, events = broken)
        spin(5.0) { garbage.poll(); broken.failure != null }
        assertEquals(MediaErrorCode.Decode, broken.failure, said(broken))
        garbage.release()

        // Still here, and a player made afterwards still plays.
        val after = RecordedEvents()
        val next = opened(video = false, bytes = MediaFixtures.tone, events = after)
        assertTrue("ready" in after.said, said(after))
        next.release()
    }

    /**
     * The window's thread plays, pauses, seeks and lets go of players at every moment of their
     * lives while another thread owns them. A crash or a hang ends the run here; after it a
     * player still shows the right picture.
     */
    @Test
    fun fr96_two_hundred_players_are_used_and_let_go_at_any_moment_windows() {
        if (!available()) return
        val start = TimeSource.Monotonic.markNow()
        var pictures = 0
        repeat(200) { round ->
            val engine = WindowsMediaEngine(video = true, events = RecordedEvents())
            engine.setMuted(true)
            engine.open(MediaSourceSpec.Bytes(MediaFixtures.clip))
            // From not opened yet, through opening, to playing.
            val steps = round % 40
            repeat(steps) { step ->
                engine.poll()
                if (engine.frame() != null) pictures++
                when (step % 4) {
                    0 -> engine.play()
                    1 -> engine.seek((step * 137L) % 1900)
                    2 -> if (step % 8 == 2) engine.pause()
                }
                platform.windows.Sleep(5u)
            }
            engine.release()
            // Nothing may come of a released player.
            engine.play()
            assertEquals(null, engine.frame())
            engine.release()
        }
        println("fr96 two hundred players windows: $pictures pictures in ${start.elapsedNow()}")
        assertTrue(pictures > 0, "some of them lived long enough to show a picture")

        val events = RecordedEvents()
        val engine = opened(video = true, bytes = MediaFixtures.clip, events = events)
        engine.setMuted(true)
        engine.seek(1500)
        engine.play()
        var shown: ImageBitmap? = null
        spin(5.0) { engine.poll(); engine.frame()?.let { shown = it.toImageBitmap() }; shown != null }
        val colour = centre(assertNotNull(shown, "a picture came; ${said(events)}"))
        assertTrue(near(colour, MediaFixtures.CLIP_SECOND_COLOUR), "after a seek to 1.5 s it is green, got ${colour.toString(16)}")
        engine.release()
    }

    /**
     * What is drawn from a picture keeps it: the memory is written again only once nothing
     * draws it. The clip's first second is red, so a red picture that turns green was
     * overwritten.
     */
    @OptIn(androidx.compose.ui.InternalComposeUiApi::class)
    @Test
    fun fr96_a_drawn_picture_keeps_its_pixels_windows() {
        if (!available()) return
        androidx.compose.ui.platform.registerSkikoComposeImplementation()
        val events = RecordedEvents()
        val engine = opened(video = true, bytes = MediaFixtures.clip, events = events)
        engine.setMuted(true)
        engine.play()
        val width = MediaFixtures.CLIP_WIDTH.toFloat()
        val height = MediaFixtures.CLIP_HEIGHT.toFloat()
        val recorder = org.jetbrains.skia.PictureRecorder()
        var kept: org.jetbrains.skia.Picture? = null
        var after = 0
        var last = 0
        spin(6.0) {
            engine.poll()
            engine.frame()?.let { frame ->
                if (kept == null) {
                    val canvas = recorder.beginRecording(org.jetbrains.skia.Rect.makeWH(width, height)).asComposeCanvas()
                    CanvasDrawScope().draw(Density(1f), LayoutDirection.Ltr, canvas, Size(width, height)) {
                        drawVideoFrame(frame, ContentScale.Fit)
                    }
                    kept = recorder.finishRecordingAsPicture()
                } else {
                    after++
                }
                last = centre(frame.toImageBitmap())
            }
            after >= 6 && near(last, MediaFixtures.CLIP_SECOND_COLOUR)
        }
        val picture = assertNotNull(kept, "a picture came; ${said(events)}")
        assertTrue(after >= 6, "six newer pictures came, got $after")
        assertTrue(near(last, MediaFixtures.CLIP_SECOND_COLOUR), "and the newest is green, got ${last.toString(16)}")
        val target = ImageBitmap(MediaFixtures.CLIP_WIDTH, MediaFixtures.CLIP_HEIGHT)
        androidx.compose.ui.graphics.Canvas(target).nativeCanvas.drawPicture(picture)
        val colour = centre(target)
        assertTrue(near(colour, MediaFixtures.CLIP_FIRST_COLOUR), "the kept picture is still red, got ${colour.toString(16)}")
        picture.close()
        recorder.close()
        engine.release()
    }

    private fun spread(nanos: List<Long>): String {
        val sorted = nanos.sorted()
        fun ms(value: Double) = ((value / 1000).toLong() / 1000.0).toString()
        return "mean ${ms(nanos.average())} ms, median ${ms(sorted[sorted.size / 2].toDouble())} ms, " +
            "95th percentile ${ms(sorted[(sorted.size * 95 / 100).coerceAtMost(sorted.size - 1)].toDouble())} ms"
    }

    /** The 1080p30 frame cost on this target's player; the printed line is the record. */
    @Test
    fun fr96_video_frame_cost_is_recorded_windows() {
        if (!available()) return
        val engine = WindowsMediaEngine(video = true, events = RecordedEvents())
        val converting = mutableListOf<Long>()
        engine.onPictureTaken = { convert -> converting += convert }
        val result = VideoFrameCost.measure("windows", engine) { seconds, until -> spin(seconds, until) }
        println(result.line)
        // The last pictures are the counted ones; a few were taken before the counting began.
        assertTrue(converting.size >= result.frames, "${converting.size} pictures timed of ${result.frames} counted")
        println("fr96 frame cost windows: converting it, on the media thread, ${spread(converting.takeLast(result.frames))}")
        assertTrue(result.overheadMs <= VideoFrameCost.BUDGET_MS, result.line)
    }

}
