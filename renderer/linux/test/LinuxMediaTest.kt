package dev.darkpyonix.composerust.test

import androidx.compose.ui.graphics.ImageBitmap
import dev.darkpyonix.composerust.foundation.MediaSourceSpec
import dev.darkpyonix.composerust.ui.platform.GStreamerMediaEngine
import dev.darkpyonix.composerust.ui.platform.GStreamer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.TimeSource

private fun spin(seconds: Double, step: () -> Boolean) {
    val start = TimeSource.Monotonic.markNow()
    while (!step() && start.elapsedNow().inWholeMilliseconds < seconds * 1000) platform.posix.usleep(20_000u)
}

/**
 * The platform player as the renderer drives it, on the two fixtures, polled the way the
 * shared player polls it.
 */
class LinuxMediaTest {
    @Test
    fun fr96_linux_player_reports_ready_length_and_frames() {
        if (!GStreamer.load()) {
            println("fr96: no platform media library on this machine; the player is Unavailable here")
            return
        }
        val events = RecordedEvents()
        val engine = GStreamerMediaEngine(video = true, events = events)
        engine.open(MediaSourceSpec.Bytes(MediaFixtures.clip))
        spin(5.0) { engine.poll(); "ready" in events.said || events.failure != null }
        assertTrue("ready" in events.said, "said ${events.said}")
        assertTrue(kotlin.math.abs(engine.durationMs - MediaFixtures.CLIP_DURATION_MS) < 150, "length ${engine.durationMs}")
        engine.play()
        var frame: ImageBitmap? = null
        spin(3.0) { engine.poll(); frame = frame ?: engine.frame(); frame != null }
        assertNotNull(frame, "a frame came out")
        assertEquals(MediaFixtures.CLIP_WIDTH, frame!!.width)
        assertEquals(MediaFixtures.CLIP_HEIGHT, frame!!.height)
        spin(3.0) { engine.poll(); "ended" in events.said }
        assertTrue("ended" in events.said, "said ${events.said}")
        engine.release()
    }

    @Test
    fun fr96_linux_sound_player_plays_to_the_end() {
        if (!GStreamer.load()) return
        val events = RecordedEvents()
        val engine = GStreamerMediaEngine(video = false, events = events)
        engine.open(MediaSourceSpec.Bytes(MediaFixtures.tone))
        spin(5.0) { engine.poll(); "ready" in events.said }
        engine.setMuted(true)
        engine.play()
        spin(3.0) { engine.poll(); "ended" in events.said }
        assertTrue("ended" in events.said, "said ${events.said}")
        engine.release()
    }
}
