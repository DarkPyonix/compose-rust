package dev.darkpyonix.composerust.runtime

import android.app.Activity
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.system.Os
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
object AndroidFramePhases {
    private val values = FrameMetricsValues()
    private var window: Window? = null
    private var listener: Window.OnFrameMetricsAvailableListener? = null

    /** The boolean extra that asks for a trace, and the file in the app's own storage it goes to. */
    internal const val TRACE_EXTRA = "DXC_FRAME_PHASES_TRACE"
    internal const val TRACE_FILE = "frame-phases.trace.json"

    /**
     * Points the Host's trace writer at [TRACE_FILE] when the launch asked for it. An Android
     * application gets no environment from its launcher, so the extra is turned into the
     * variable the Host reads. Called by the Activity before it starts the Host; a renderer
     * built without frame phases does nothing here.
     */
    fun prepare(activity: Activity) {
        if (!FRAME_PHASES) return
        if (!activity.intent.getBooleanExtra(TRACE_EXTRA, false)) return
        Os.setenv(TRACE_EXTRA, activity.filesDir.resolve(TRACE_FILE).path, true)
    }

    /** Listens to [activity]'s window, and to no other. Needs API 24; before it, nothing is recorded. */
    internal fun attach(activity: Activity) {
        if (!FRAME_PHASES) return
        val recorder = framePhases ?: return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return
        val next = activity.window
        if (next === window) return
        detach()
        // The frame is written here, after the platform has drawn and presented it, rather
        // than at the next tick.
        recorder.windowMarksFrames = true
        // The frame clock report names the Activity's window 1, and a record names the window
        // the same way, so the two can be held side by side.
        recorder.windowIdOverride = 1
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

    internal fun detach() {
        if (!FRAME_PHASES) return
        val current = window ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            listener?.let { runCatching { current.removeOnFrameMetricsAvailableListener(it) } }
        }
        window = null
        listener = null
    }
}
