package dev.darkpyonix.composerust.test

import dev.darkpyonix.composerust.foundation.MediaSystemCommands
import dev.darkpyonix.composerust.foundation.MediaTransportCalls
import dev.darkpyonix.composerust.foundation.MediaTransportControls
import dev.darkpyonix.composerust.foundation.WindowVisibility
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The C of the Windows media transport controls, recording what it was told. */
private class RecordingCalls : MediaTransportCalls {
    var window = false
    var starts = 0
    val updates = ArrayList<String>()
    var clears = 0
    val presses = ArrayDeque<Pair<Int, Long>>()

    override fun start(): Boolean {
        starts++
        return window
    }

    override fun update(title: String, playing: Boolean, positionMs: Long, durationMs: Long, rate: Double) {
        updates += "$title playing=$playing at=$positionMs of=$durationMs rate=$rate"
    }

    override fun clear() {
        clears++
    }

    override fun drain(onPress: (kind: Int, value: Long) -> Unit) {
        while (presses.isNotEmpty()) {
            val (kind, value) = presses.removeFirst()
            onPress(kind, value)
        }
    }
}

private class RecordingCommands : MediaSystemCommands {
    val heard = ArrayList<String>()
    override fun play() { heard += "play" }
    override fun pause() { heard += "pause" }
    override fun toggle() { heard += "toggle" }
    override fun seek(positionMs: Long) { heard += "seek $positionMs" }
    override fun skipBy(deltaMs: Long) { heard += "skip $deltaMs" }
}

class MediaTransportControlsTest {
    @Test
    fun fr96_media_keys_and_now_playing_attach_once_the_window_is_shown() {
        val calls = RecordingCalls()
        val controls = MediaTransportControls(calls)
        val owner = RecordingCommands()
        controls.claim(owner, "Episode", video = false)
        controls.update("Episode", true, 1000, 60_000, 1.5f)
        assertTrue(!controls.attached)
        assertTrue(calls.updates.isEmpty(), "nothing is said before there is a window to say it to")

        // Tried again on every turn; the window that is shown now is found.
        calls.window = true
        controls.windowShown()
        assertTrue(controls.attached)
        assertEquals(listOf("Episode playing=true at=1000 of=60000 rate=1.5"), calls.updates)

        // Attached once, it is not asked again.
        val starts = calls.starts
        controls.poll()
        controls.update("Episode", false, 2000, 60_000, 1f)
        assertEquals(starts, calls.starts)
        assertEquals("Episode playing=false at=2000 of=60000 rate=1.0", calls.updates.last())
    }

    @Test
    fun fr96_media_keys_and_now_playing_presses_reach_the_owner_in_order() {
        val calls = RecordingCalls().apply { window = true }
        val controls = MediaTransportControls(calls)
        val owner = RecordingCommands()
        controls.claim(owner, "Clip", video = true)
        calls.presses += listOf(
            MediaTransportControls.PRESS_PAUSE to 0L,
            MediaTransportControls.PRESS_PLAY to 0L,
            MediaTransportControls.PRESS_SEEK to 1500L,
            MediaTransportControls.PRESS_SEEK to -20L,
            MediaTransportControls.PRESS_SKIP to -15_000L,
            MediaTransportControls.PRESS_SKIP to 15_000L,
            MediaTransportControls.PRESS_TOGGLE to 0L,
            99 to 0L,
        )
        controls.poll()
        assertEquals(
            listOf("pause", "play", "seek 1500", "seek 0", "skip -15000", "skip 15000", "toggle"),
            owner.heard,
        )
        assertTrue(calls.presses.isEmpty(), "every waiting press is taken in one turn")
    }

    @Test
    fun fr96_media_keys_and_now_playing_stream_without_length_cannot_be_sought() {
        val calls = RecordingCalls().apply { window = true }
        val controls = MediaTransportControls(calls)
        controls.claim(RecordingCommands(), "Live", video = false)
        controls.update("Live", true, 0, -1, 1f)
        assertTrue(calls.updates.last().contains("of=-1"), "a length the player does not know is given as none")
    }

    @Test
    fun fr96_media_keys_and_now_playing_are_withdrawn_with_their_owner() {
        val calls = RecordingCalls().apply { window = true }
        val controls = MediaTransportControls(calls)
        val first = RecordingCommands()
        val second = RecordingCommands()
        controls.claim(first, "One", video = false)
        controls.claim(second, "Two", video = false)
        // The player that lost the keys going away clears nothing.
        controls.release(first)
        assertEquals(0, calls.clears)
        controls.release(second)
        assertEquals(1, calls.clears)
        // A press that arrives after has no one to go to.
        calls.presses += MediaTransportControls.PRESS_PLAY to 0L
        controls.poll()
        assertTrue(first.heard.isEmpty() && second.heard.isEmpty())
    }

    @Test
    fun fr96_media_keys_and_now_playing_without_a_player_do_not_attach() {
        val calls = RecordingCalls().apply { window = true }
        val controls = MediaTransportControls(calls)
        controls.poll()
        assertEquals(0, calls.starts, "the controls stay off until something plays")
    }

    @Test
    fun fr96_background_playback_is_opt_in_when_every_window_is_hidden() {
        val heard = ArrayList<String>()
        val visibility = WindowVisibility({ heard += "background" }, { heard += "foreground" })
        val main = Any()
        val second = Any()
        visibility.opened(main)
        visibility.opened(second)
        visibility.hidden(main)
        assertTrue(heard.isEmpty(), "one window still seen keeps the application in front")
        visibility.hidden(second)
        assertEquals(listOf("background"), heard)
        // A second reason while hidden says nothing new.
        visibility.hidden(second)
        assertEquals(listOf("background"), heard)
        visibility.shown(main)
        assertEquals(listOf("background", "foreground"), heard)
        // The seen window closing leaves only a hidden one.
        visibility.closed(main)
        assertEquals(listOf("background", "foreground", "background"), heard)
        visibility.closed(second)
        assertEquals(listOf("background", "foreground", "background", "foreground"), heard)
    }
}
