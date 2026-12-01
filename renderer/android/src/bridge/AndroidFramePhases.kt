package dev.darkpyonix.composerust.runtime

import android.app.Activity
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.FrameMetrics
import android.view.Window

/**
 * Android's frames, from the window's FrameMetrics. Android draws through Jetpack Compose and
 * the platform's RenderThread, which the renderer cannot see into, so compose, layout, draw
 * and present come from the metrics the platform reports after each frame, and the frame is
 * written when they arrive. Host, apply and measure are the renderer's own.
 *
 * The listener runs on the main thread, the thread the recorder belongs to, and one listener
 * and one set of values serve every frame.
 */
internal object AndroidFramePhases {
    private val values = FrameMetricsValues()
    private var window: Window? = null
    private var listener: Window.OnFrameMetricsAvailableListener? = null

    /** Listens to [activity]'s window, and to no other. Needs API 24; before it, nothing is recorded. */
    fun attach(activity: Activity) {
        if (!FRAME_PHASES) return
        val recorder = framePhases ?: return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return
        val next = activity.window
        if (next === window) return
        detach()
        // The frame is written here, after the platform has drawn and presented it, rather
        // than at the next tick.
        recorder.windowMarksFrames = true
        val heard = Window.OnFrameMetricsAvailableListener { _, metrics, _ ->
            values.animationDuration = metrics.getMetric(FrameMetrics.ANIMATION_DURATION)
            values.layoutMeasureDuration = metrics.getMetric(FrameMetrics.LAYOUT_MEASURE_DURATION)
            values.drawDuration = metrics.getMetric(FrameMetrics.DRAW_DURATION)
            values.syncDuration = metrics.getMetric(FrameMetrics.SYNC_DURATION)
            values.commandIssueDuration = metrics.getMetric(FrameMetrics.COMMAND_ISSUE_DURATION)
            values.swapBuffersDuration = metrics.getMetric(FrameMetrics.SWAP_BUFFERS_DURATION)
            recorder.recordAndroidFrameMetrics(values)
        }
        next.addOnFrameMetricsAvailableListener(heard, Handler(Looper.getMainLooper()))
        window = next
        listener = heard
    }

    fun detach() {
        if (!FRAME_PHASES) return
        val current = window ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            listener?.let { runCatching { current.removeOnFrameMetricsAvailableListener(it) } }
        }
        window = null
        listener = null
    }
}
