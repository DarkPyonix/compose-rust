package dev.darkpyonix.composerust.test

import dev.darkpyonix.composerust.ui.platform.SilentSound
import kotlin.test.Test
import kotlin.test.assertEquals

/** The player of a sound on a machine without a sound output, on a clock the test turns. */
class SilentSoundTest {
    private var time = 5_000L
    private val events = RecordedEvents()
    private val sound = SilentSound(events) { time }

    private fun after(millis: Long) {
        time += millis
        sound.poll()
    }

    @Test
    fun fr96_a_silent_sound_moves_only_while_it_plays_windows() {
        sound.opened(2_000)
        after(300)
        assertEquals(0, sound.positionMs)
        sound.play()
        after(300)
        assertEquals(300, sound.positionMs)
        sound.pause()
        after(500)
        assertEquals(300, sound.positionMs)
        sound.setRate(2f)
        sound.play()
        after(400)
        assertEquals(1_100, sound.positionMs)
        assertEquals(listOf("playing", "paused", "playing"), events.said)
    }

    @Test
    fun fr96_a_silent_sound_ends_once_and_plays_again_from_the_start_windows() {
        sound.opened(2_000)
        sound.seek(1_500)
        sound.play()
        after(499)
        assertEquals(listOf("playing"), events.said)
        after(200)
        after(200)
        assertEquals(listOf("playing", "ended"), events.said)
        assertEquals(2_000, sound.positionMs)
        sound.play()
        after(100)
        assertEquals(100, sound.positionMs)
    }

    @Test
    fun fr96_a_silent_sound_that_loops_does_not_end_windows() {
        sound.opened(2_000)
        sound.setLooping(true)
        sound.play()
        after(4_500)
        assertEquals(500, sound.positionMs)
        assertEquals(listOf("playing"), events.said)
    }

    /** What was asked before the length was known holds, and the wait for it does not count. */
    @Test
    fun fr96_a_silent_sound_keeps_what_was_asked_before_it_opened_windows() {
        sound.seek(1_200)
        sound.play()
        after(3_000)
        assertEquals(1_200, sound.positionMs)
        assertEquals(emptyList<String>(), events.said)
        sound.opened(2_000)
        after(100)
        assertEquals(1_300, sound.positionMs)
        assertEquals(listOf("playing"), events.said)
    }

    /** A live stream has no length: it goes on. */
    @Test
    fun fr96_a_silent_sound_without_a_length_goes_on_windows() {
        sound.opened(-1)
        sound.play()
        after(60_000)
        assertEquals(60_000, sound.positionMs)
        assertEquals(listOf("playing"), events.said)
    }
}
