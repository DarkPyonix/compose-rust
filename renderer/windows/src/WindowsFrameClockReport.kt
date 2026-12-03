@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package dev.darkpyonix.composerust.ui.platform

import java.lang.System
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlinx.cinterop.CFunction
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.invoke
import kotlinx.cinterop.nativeHeap
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.sizeOf
import platform.windows.DWM_TIMING_INFO
import platform.windows.GetProcAddress
import platform.windows.LoadLibraryW

/**
 * Counts how often the display refreshed against how often the Host was asked for a frame,
 * and says both on standard error once a second, for the one window of a single-window
 * application.
 *
 * The window should give the Host one frame per refresh and never more. The refreshes are
 * DWM's own count, `cRefresh` from `DwmGetCompositionTimingInfo`, which the compositor keeps
 * whether or not anyone is waiting on it. Both numbers are read in [poll], on the UI thread,
 * between two turns of the window's loop, so the Host frames and the refreshes of one line are
 * taken at the same moment and no frame is in flight between them.
 *
 * Counting `DwmFlush` returns on a thread of its own did not give that: the Host count was
 * read on another thread from the one that counted, and a wait that started late missed a
 * composition, so the two drifted apart by more than a frame over a few seconds.
 *
 * A session where the compositor does not answer (no `dwmapi.dll`, or the call failing
 * because nothing is being composed) is held to the clock it should have there instead: a
 * 60 Hz timer, whose ticks are derived from the time passed.
 *
 * Off unless `DXC_REPORT_FRAMES` is set. The line is the one [frameClockLine] makes. When off,
 * [poll] is one null check.
 */
internal object WindowsFrameClockReport {
    private var report: Sampler? = null

    /** Starts counting when frames are being reported; does nothing otherwise. */
    fun startIfAsked() {
        if (System.getenv("DXC_REPORT_FRAMES") == null) return
        report = Sampler()
    }

    /** Prints a line when a second has passed. Called on the UI thread after each turn. */
    fun poll() {
        report?.poll()
    }

    private class Sampler {
        private val started: TimeMark = TimeSource.Monotonic.markNow()
        private val timing = nativeHeap.alloc<DWM_TIMING_INFO>()
        private val query = dwmGetCompositionTimingInfo

        /** The refresh count when counting began, or -1 when the compositor did not answer. */
        private val firstRefresh: Long = refreshes()
        private val composed = firstRefresh >= 0L
        private val clock = if (composed) "dwm-refresh" else FrameClockReport.fallbackName(FrameClockReport.FALLBACK_HZ)
        private var reportedAt = 0L

        /** DWM's refresh count now, or -1 when it cannot be had. */
        private fun refreshes(): Long {
            val call = query ?: return -1L
            timing.cbSize = sizeOf<DWM_TIMING_INFO>().convert()
            if (call.invoke(null, timing.ptr) != S_OK) return -1L
            return timing.cRefresh.toLong()
        }

        fun poll() {
            val millis = started.elapsedNow().inWholeMilliseconds
            if (millis - reportedAt < 1000L) return
            reportedAt = millis
            val hostFrames = HostFrameCount.calls
            val clockTicks = if (composed) {
                val now = refreshes()
                if (now < 0L) return
                now - firstRefresh
            } else {
                (millis * FrameClockReport.FALLBACK_HZ / 1000.0).toLong()
            }
            System.err.println(frameClockLine(1, hostFrames, clockTicks, millis, clock))
        }
    }

    private const val S_OK = 0
}

// Looked up at run time, as DwmFlush is: the renderer then links nothing new, and a system
// without dwmapi.dll answers null here rather than failing to load.
private val dwmGetCompositionTimingInfo:
    CPointer<CFunction<(COpaquePointer?, CPointer<DWM_TIMING_INFO>?) -> Int>>? by lazy {
        val module = LoadLibraryW("dwmapi.dll") ?: return@lazy null
        GetProcAddress(module, "DwmGetCompositionTimingInfo")?.reinterpret()
    }
