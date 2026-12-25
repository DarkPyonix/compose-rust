@file:OptIn(
    kotlin.native.concurrent.ObsoleteWorkersApi::class,
    kotlinx.cinterop.ExperimentalForeignApi::class,
)

package dev.darkpyonix.composerust.ui.platform

import java.lang.System
import kotlin.concurrent.AtomicLong
import kotlin.native.concurrent.Worker
import kotlin.time.TimeSource
import kotlinx.cinterop.invoke
import platform.windows.Sleep

/**
 * Counts how often the desktop's compositor presented a frame against how often the Host was
 * asked for one, and says both on standard error once a second, for the one window of a
 * single-window application.
 *
 * The window should give the Host one frame per vertical blank and never more. The blanks are
 * counted on a thread of their own that waits in `DwmFlush`, which returns once per composed
 * frame of the desktop. That thread draws nothing and asks for nothing, so counting changes
 * nothing about how the window draws. A session where the compositor does not answer (no
 * `dwmapi.dll`, or `DwmFlush` failing because nothing is being composed) is held to the clock
 * it should have there instead: a 60 Hz timer, whose ticks are derived from the time passed.
 *
 * Off unless `DXC_REPORT_FRAMES` is set. The line is the one [frameClockLine] makes. The Host
 * frames are counted on the UI thread and read here on the counting thread; a count that is a
 * frame behind is the most that can cost, which a check over seconds does not notice.
 */
internal object WindowsFrameClockReport {
    private val ticks = AtomicLong(0L)

    /** Starts counting when frames are being reported; does nothing otherwise. */
    fun startIfAsked() {
        if (System.getenv("DXC_REPORT_FRAMES") == null) return
        val worker = Worker.start(name = "compose-rust-frame-clock")
        worker.executeAfter(0L) { observe() }
    }

    private fun observe() {
        val started = TimeSource.Monotonic.markNow()
        val flush = dwmFlush
        // Asked once: a compositor that answers the first call is the clock for the whole run.
        val composed = flush != null && flush.invoke() == S_OK
        val clock = if (composed) "dwmflush" else FrameClockReport.fallbackName(FrameClockReport.FALLBACK_HZ)
        var reportedAt = 0L
        while (true) {
            if (composed) {
                if (flush!!.invoke() == S_OK) ticks.incrementAndGet() else Sleep(1u)
            } else {
                Sleep(FALLBACK_WAIT_MILLIS)
            }
            val millis = started.elapsedNow().inWholeMilliseconds
            if (millis - reportedAt < 1000L) continue
            reportedAt = millis
            val clockTicks = if (composed) ticks.value else (millis * FrameClockReport.FALLBACK_HZ / 1000.0).toLong()
            System.err.println(frameClockLine(1, HostFrameCount.calls, clockTicks, millis, clock))
        }
    }

    private const val S_OK = 0

    /** How long the fallback clock's thread rests between looks at the time. */
    private const val FALLBACK_WAIT_MILLIS: UInt = 16u
}
