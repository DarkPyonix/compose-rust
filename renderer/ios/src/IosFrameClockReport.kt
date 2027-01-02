@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package dev.darkpyonix.composerust.ui.platform

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.withFrameNanos
import dev.darkpyonix.composerust.runtime.FRAME_PHASES
import dev.darkpyonix.composerust.runtime.framePhases
import kotlinx.cinterop.toKString
import platform.UIKit.UIScreen
import platform.posix.getenv

/**
 * Counts the screen's display link ticks against the Host frames, and says both once a second
 * on standard output, when `DXC_REPORT_FRAMES` is set in the application's environment.
 *
 * Compose on iOS runs its frame clock from a `CADisplayLink`, and a frame callback asked for
 * on every frame is called once per tick of it, which is what this counts. Asking on every
 * frame keeps the display link running for as long as the report is on, which is what the
 * check wants anyway: it measures an animation that never ends. The clock's name carries the
 * screen's `maximumFramesPerSecond`, so the log says what rate the ticks should come at.
 * Nothing is composed and nothing changes about how or when the Host is called.
 */
@Composable
internal fun IosFrameClockReport() {
    if (!enabled) return
    LaunchedEffect(Unit) {
        val hz = UIScreen.mainScreen.maximumFramesPerSecond
        val report = FrameClockReport(window = 1, emit = { println(it) }, clock = "cadisplaylink-${hz}hz")
        // A frame-phase record names the window the way this report does, so the two can be
        // held side by side.
        if (FRAME_PHASES) framePhases?.windowIdOverride = 1
        while (true) {
            withFrameNanos {
                report.tick()
                report.poll()
            }
        }
    }
}

private val enabled: Boolean = getenv("DXC_REPORT_FRAMES")?.toKString() != null
