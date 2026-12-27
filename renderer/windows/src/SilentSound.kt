package dev.darkpyonix.composerust.ui.platform

import dev.darkpyonix.composerust.foundation.MediaEngineEvents
import kotlin.time.TimeSource

/**
 * A sound on a machine with nothing to play it on: time passes at the rate asked for, and the
 * sound ends or starts over as it does anywhere. Only nothing is heard.
 *
 * Media Foundation has no such player. Its engine makes a sound output for a sound even when it
 * is told to stay mute, and gives up on the whole file where it cannot.
 *
 * What it has to say is said from [poll], as the engine's own events are. [now] is a clock in
 * milliseconds that never goes back.
 */
internal class SilentSound(
    private val events: MediaEngineEvents,
    private val now: () -> Long = monotonicMillis(),
) {
    /** The length, once [opened] was told of it; negative for a sound without an end. */
    var durationMs = -1L
        private set
    private var open = false
    private var playing = false

    /** Playing or paused since the last [poll]. */
    private var changed = false
    private var looping = false
    private var rate = 1f

    /** Where the sound was at [since]. It has moved on from there only while it plays. */
    private var from = 0L
    private var since = 0L

    val positionMs: Long
        get() {
            val at = reached()
            return if (durationMs >= 0) at.coerceAtMost(durationMs) else at
        }

    private fun reached(): Long =
        if (open && playing) from + ((now() - since) * rate.toDouble()).toLong() else from

    private fun startFrom(positionMs: Long) {
        from = positionMs
        since = now()
    }

    /** The length is known, or that there is none, and the time can begin. */
    fun opened(durationMs: Long) {
        this.durationMs = durationMs
        open = true
        startFrom(if (durationMs >= 0) from.coerceAtMost(durationMs) else from)
    }

    fun play() {
        if (playing) return
        startFrom(if (durationMs in 0..from) 0L else from)
        playing = true
        changed = true
    }

    fun pause() {
        if (!playing) return
        startFrom(positionMs)
        playing = false
        changed = true
    }

    fun seek(positionMs: Long) {
        val target = positionMs.coerceAtLeast(0L)
        startFrom(if (durationMs >= 0) target.coerceAtMost(durationMs) else target)
    }

    fun setLooping(looping: Boolean) {
        this.looping = looping
    }

    fun setRate(rate: Float) {
        startFrom(positionMs)
        this.rate = rate.coerceAtLeast(0f)
    }

    fun poll() {
        if (!open) return
        if (changed) {
            changed = false
            if (playing) events.playing() else events.paused()
        }
        val at = reached()
        if (!playing || durationMs < 0 || at < durationMs) return
        if (looping && durationMs > 0) {
            startFrom(at % durationMs)
            return
        }
        startFrom(durationMs)
        playing = false
        events.ended()
    }
}

private fun monotonicMillis(): () -> Long {
    val start = TimeSource.Monotonic.markNow()
    return { start.elapsedNow().inWholeMilliseconds }
}
