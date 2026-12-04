package dev.darkpyonix.composerust.test

import androidx.compose.ui.graphics.ImageBitmap
import dev.darkpyonix.composerust.foundation.MediaSourceSpec
import dev.darkpyonix.composerust.ui.platform.GStreamerMediaEngine
import dev.darkpyonix.composerust.ui.platform.GStreamer
import dev.darkpyonix.composerust.foundation.MediaPlatform
import dev.darkpyonix.composerust.foundation.MediaPlayback
import dev.darkpyonix.composerust.protocol.HostEvent
import dev.darkpyonix.composerust.protocol.MediaErrorCode
import dev.darkpyonix.composerust.protocol.MediaState
import dev.darkpyonix.composerust.protocol.PropertyKind
import dev.darkpyonix.composerust.protocol.PropertyValue
import dev.darkpyonix.composerust.protocol.WidgetKind
import dev.darkpyonix.composerust.runtime.EventDispatcher
import dev.darkpyonix.composerust.ui.node.Node
import dev.darkpyonix.composerust.ui.platform.installLinuxMedia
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
}
