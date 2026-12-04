package dev.darkpyonix.composerust.ui.platform

import androidx.compose.ui.graphics.ImageBitmap
import dev.darkpyonix.composerust.foundation.MediaEngineEvents
import dev.darkpyonix.composerust.foundation.MediaSourceSpec
import dev.darkpyonix.composerust.protocol.MediaErrorCode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** A MediaPlayer stand-in: records what it was asked and lets the test answer for it. */
private class FakePlayer : AndroidPlayer {
    lateinit var listener: AndroidPlayerListener
    var source: MediaSourceSpec? = null
    var refuseSource = false
    var preparing = false
    override var isPlaying = false
    override var isLooping = false
    var volume = 1f
    var speed = 1f
    val seeks = ArrayList<Long>()
    override var currentPositionMs = 0
    override var durationMs = 4000
    var released = false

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

    @Test
    fun fr96_android_player_prepares_then_reports_ready_and_length() {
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
    fun fr96_android_play_pause_seek_rate_and_mute() {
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
    fun fr96_android_end_reports_ended_unless_looping() {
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
    fun fr96_android_errors_map_to_codes() {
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
}
