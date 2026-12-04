package dev.darkpyonix.composerust.test

import dev.darkpyonix.composerust.foundation.MediaEngineEvents
import dev.darkpyonix.composerust.foundation.MediaSourceSpec
import dev.darkpyonix.composerust.protocol.MediaErrorCode
import dev.darkpyonix.composerust.ui.platform.AppleMediaEngine
import platform.Foundation.NSDate
import platform.Foundation.NSRunLoop
import platform.Foundation.dateWithTimeIntervalSinceNow
import platform.Foundation.runUntilDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.TimeSource

private fun spin(seconds: Double, until: () -> Boolean) {
    val start = TimeSource.Monotonic.markNow()
    while (!until() && start.elapsedNow().inWholeMilliseconds < seconds * 1000) {
        NSRunLoop.mainRunLoop.runUntilDate(NSDate.dateWithTimeIntervalSinceNow(0.02))
    }
}

/** AVPlayer as the renderer drives it, on the two fixtures. */
class AppleMediaTest {
    @Test
    fun fr96_apple_player_reports_ready_length_and_frames() {
        val events = RecordedEvents()
        val engine = AppleMediaEngine(video = true, events = events)
        engine.open(MediaSourceSpec.Bytes(MediaFixtures.clip))
        spin(5.0) { "ready" in events.said || events.failure != null }
        assertTrue("ready" in events.said, "said ${events.said}")
        assertTrue(kotlin.math.abs(engine.durationMs - MediaFixtures.CLIP_DURATION_MS) < 150, "length ${engine.durationMs}")
        engine.play()
        var frame: androidx.compose.ui.graphics.ImageBitmap? = null
        spin(3.0) { engine.poll(); frame = frame ?: engine.frame(); frame != null }
        assertNotNull(frame, "a frame came out")
        assertEquals(MediaFixtures.CLIP_WIDTH, frame!!.width)
        assertEquals(MediaFixtures.CLIP_HEIGHT, frame!!.height)
        spin(3.0) { "ended" in events.said }
        assertTrue("ended" in events.said, "said ${events.said}")
        engine.release()
    }

    @Test
    fun fr96_apple_sound_player_plays_to_the_end() {
        val events = RecordedEvents()
        val engine = AppleMediaEngine(video = false, events = events)
        engine.open(MediaSourceSpec.Bytes(MediaFixtures.tone))
        spin(5.0) { "ready" in events.said }
        engine.setMuted(true)
        engine.play()
        spin(3.0) { "ended" in events.said }
        assertTrue("ended" in events.said, "said ${events.said}")
        engine.release()
    }

    @Test
    fun fr96_apple_unreachable_url_fails_without_stopping() {
        val events = RecordedEvents()
        val engine = AppleMediaEngine(video = true, events = events)
        engine.open(MediaSourceSpec.Url("file:///nonexistent/compose-rust-missing.mp4"))
        spin(5.0) { events.failure != null }
        assertNotNull(events.failure)
        engine.release()
    }
}
