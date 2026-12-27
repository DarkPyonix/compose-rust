package dev.darkpyonix.composerust.ui.platform

import androidx.compose.ui.graphics.ImageBitmap
import dev.darkpyonix.composerust.foundation.MediaEngineEvents
import dev.darkpyonix.composerust.foundation.MediaEngineFactory
import dev.darkpyonix.composerust.foundation.MediaPlatform
import dev.darkpyonix.composerust.foundation.MediaPlayback
import dev.darkpyonix.composerust.foundation.MediaSourceSpec
import dev.darkpyonix.composerust.foundation.MediaSystemCommands
import dev.darkpyonix.composerust.foundation.MediaSystemControls
import dev.darkpyonix.composerust.protocol.HostEvent
import dev.darkpyonix.composerust.protocol.MediaState
import dev.darkpyonix.composerust.protocol.PropertyKind
import dev.darkpyonix.composerust.protocol.PropertyValue
import dev.darkpyonix.composerust.protocol.WidgetKind
import dev.darkpyonix.composerust.runtime.EventDispatcher
import dev.darkpyonix.composerust.ui.node.Node
import dev.darkpyonix.composerust.protocol.MediaErrorCode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** A MediaPlayer stand-in: records what it was asked and lets the test answer for it. */
private class FakePlayer : AndroidPlayer {
    // What the machine set, kept under the names the player's own setters have. The setters
    // are private so that the JVM sees one `setVolume`, the interface's, and not a second
    // one generated for the property.
    lateinit var listener: AndroidPlayerListener
        private set
    var source: MediaSourceSpec? = null
        private set
    var refuseSource = false
    var preparing = false
    override var isPlaying = false
    override var isLooping = false
        private set
    var volume = 1f
        private set
    var speed = 1f
        private set
    val seeks = ArrayList<Long>()
    override var currentPositionMs = 0
    override var durationMs = 4000
    var released = false
    var seen: Boolean? = null

    override fun setListener(listener: AndroidPlayerListener) { this.listener = listener }
    override fun setSource(source: MediaSourceSpec) {
        if (refuseSource) throw IllegalArgumentException("refused")
        this.source = source
    }
    override fun prepareAsync() { preparing = true }
    override fun start() { isPlaying = true }
    override fun pause() { isPlaying = false }
    override fun seekTo(positionMs: Long) { seeks += positionMs }
    override fun setVolume(volume: Float) { this.volume = volume }
    override fun setLooping(looping: Boolean) { isLooping = looping }
    override fun setSpeed(rate: Float) { speed = rate }
    override fun frame(): ImageBitmap? = null
    override fun setInView(inView: Boolean) { seen = inView }
    override fun release() { released = true }
}

private class Said : MediaEngineEvents {
    val said = ArrayList<String>()
    var failure: MediaErrorCode? = null
    var size = 0 to 0
    override fun ready() { said += "ready" }
    override fun playing() { said += "playing" }
    override fun paused() { said += "paused" }
    override fun ended() { said += "ended" }
    override fun buffering() { said += "buffering" }
    override fun failed(code: MediaErrorCode, message: String) { said += "failed"; failure = code }
    override fun videoSize(width: Int, height: Int) { size = width to height }
}

/** The Android playback state machine, against a stand-in MediaPlayer, on the JVM. */
class AndroidPlaybackMachineTest {
    private val player = FakePlayer()
    private val said = Said()
    private val machine = AndroidPlaybackMachine(player, said)

    /** Its pictures have to be let go while nobody asks for them, or the decoder stops. */
    @Test
    fun fr96_the_player_is_told_when_it_is_out_of_view() {
        val player = FakePlayer()
        val machine = AndroidPlaybackMachine(player, Said())
        machine.setInView(false)
        assertEquals(false, player.seen)
        machine.setInView(true)
        assertEquals(true, player.seen)
    }

    @Test
    fun fr96_video_reports_ready_and_duration_android() {
        machine.open(MediaSourceSpec.Url("https://example.com/clip.mp4"))
        assertTrue(player.preparing)
        assertEquals(-1L, machine.durationMs, "no length before it is prepared")
        player.listener.prepared()
        assertEquals(listOf("ready"), said.said)
        assertEquals(4000L, machine.durationMs)
        player.listener.videoSize(64, 36)
        assertEquals(64 to 36, said.size)
    }

    @Test
    fun fr96_android_commands_before_prepared_wait() {
        machine.open(MediaSourceSpec.Url("https://example.com/a.mp3"))
        machine.play()
        machine.seek(500)
        assertFalse(player.isPlaying)
        assertTrue(player.seeks.isEmpty())
    }

    @Test
    fun fr96_seek_moves_the_position_android() {
        machine.open(MediaSourceSpec.Bytes(ByteArray(8)))
        player.listener.prepared()
        machine.setRate(1.5f)
        machine.play()
        assertTrue(player.isPlaying)
        assertEquals(1.5f, player.speed)
        machine.seek(1200)
        assertEquals(listOf(1200L), player.seeks)
        machine.setVolume(0.5f)
        machine.setMuted(true)
        assertEquals(0f, player.volume)
        machine.setMuted(false)
        assertEquals(0.5f, player.volume, "unmuting goes back to the volume")
        machine.pause()
        assertEquals(listOf("ready", "playing", "paused"), said.said)
    }

    @Test
    fun fr96_video_ends_or_loops_android() {
        machine.open(MediaSourceSpec.Url("https://example.com/a.mp3"))
        player.listener.prepared()
        machine.play()
        machine.setLooping(true)
        player.listener.completed()
        assertFalse("ended" in said.said)
        machine.setLooping(false)
        player.listener.completed()
        assertEquals("ended", said.said.last())
    }

    @Test
    fun fr96_errors_are_events_not_aborts_android() {
        machine.open(MediaSourceSpec.Url("https://example.com/a.mp3"))
        player.listener.error(1, -1004)
        assertEquals(MediaErrorCode.Network, said.failure)
        player.listener.error(1, -1010)
        assertEquals(MediaErrorCode.Unsupported, said.failure)
        player.listener.error(100, 0)
        assertEquals(MediaErrorCode.Decode, said.failure)
    }

    @Test
    fun fr96_android_refused_source_is_unsupported() {
        player.refuseSource = true
        machine.open(MediaSourceSpec.Url("bogus"))
        assertEquals(MediaErrorCode.Unsupported, said.failure)
    }

    @Test
    fun fr96_android_buffering_and_release() {
        machine.open(MediaSourceSpec.Url("https://example.com/a.mp3"))
        player.listener.prepared()
        machine.play()
        player.listener.bufferingStarted()
        player.listener.bufferingEnded()
        assertEquals(listOf("ready", "playing", "buffering", "playing"), said.said)
        machine.release()
        assertTrue(player.released)
    }

    /**
     * The UI leaving the screen (what `ComposeRustRuntime.stop` tells the players) with
     * Android's state machine under each player: one that did not ask pauses and reports
     * Paused, one that asked goes on while the application declares the playback service,
     * and pauses with NotAllowed where it does not. The service and the manifest lookup are
     * `AndroidMediaSystem`'s, which needs a device and is checked by hand.
     */
    @Test
    fun fr96_background_playback_is_opt_in_android() {
        val players = ArrayList<FakePlayer>()
        val heard = ArrayList<HostEvent>()
        val factory = MediaEngineFactory { _, events -> AndroidPlaybackMachine(FakePlayer().also { players += it }, events) }
        fun playing(id: Int, background: Boolean): MediaPlayback {
            val node = Node(id, WidgetKind.AudioPlayer)
            node.props[PropertyKind.OnMediaError] = PropertyValue.Integer(41)
            node.props[PropertyKind.OnMediaStateChanged] = PropertyValue.Integer(42)
            val playback = MediaPlayback(node, video = false, dispatcher = EventDispatcher { heard += it; true }, factory = factory)
            playback.open(MediaSourceSpec.Url("https://example.com/$id.mp3"), "url:$id")
            players.last().listener.prepared()
            playback.follow(playing = true, muted = false, volume = 1f, looping = false, rate = 1f, title = "$id", background = background)
            return playback
        }
        val declared = ServiceDeclared(true)
        MediaPlatform.system = declared
        try {
            val plain = playing(1, background = false)
            val opted = playing(2, background = true)
            assertTrue(players.all { it.isPlaying })
            assertTrue(declared.keptAlive, "a player that asked starts the playback service")
            MediaPlatform.enteredBackground()
            assertFalse(players[0].isPlaying, "a player that did not ask pauses")
            assertEquals(MediaState.Paused, plain.state)
            assertTrue(players[1].isPlaying, "a player that asked goes on")
            assertEquals(MediaState.Playing, opted.state)
            MediaPlatform.enteredForeground()

            MediaPlatform.system = ServiceDeclared(false)
            MediaPlatform.enteredBackground()
            assertFalse(players[1].isPlaying, "without the service declared it pauses too")
            assertEquals(MediaErrorCode.NotAllowed, heard.filterIsInstance<HostEvent.MediaError>().last().code)
            plain.release()
            opted.release()
        } finally {
            MediaPlatform.enteredForeground()
            MediaPlatform.system = null
        }
    }
}

/** The manifest's answer, as `AndroidMediaSystem.backgroundAllowed` reads it on a device. */
private class ServiceDeclared(private val declared: Boolean) : MediaSystemControls {
    var keptAlive = false
    override fun claim(commands: MediaSystemCommands, title: String, video: Boolean) {}
    override fun update(title: String, playing: Boolean, positionMs: Long, durationMs: Long, rate: Float) {}
    override fun release(commands: MediaSystemCommands) {}
    override fun backgroundAllowed() = declared
    override fun keepAlive(playing: Boolean) { if (playing) keptAlive = true }
}
