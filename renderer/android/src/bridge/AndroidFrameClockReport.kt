package dev.darkpyonix.composerust.ui.platform

import android.app.Activity
import android.util.Log
import android.view.Choreographer

/**
 * Counts the display's vsync ticks against the Host frames, and says both once a second in
 * the log, when the Activity was started with the boolean extra `DXC_REPORT_FRAMES`
 * (`adb shell am start --ez DXC_REPORT_FRAMES true ...`). An application's process has no
 * environment a launcher sets, so the extra stands in for the variable the desktop reads.
 *
 * Compose on Android runs its frame clock from `Choreographer`, so a frame callback posted
 * again from inside itself is called once per tick of the same clock, which is what this
 * counts. Posting on every tick keeps vsync delivered for as long as the report is on, which
 * the check wants anyway: it measures an animation that never ends. The clock's name carries
 * the display's refresh rate, so the log says what rate the ticks should come at. Nothing is
 * drawn and nothing changes about how or when the Host is called.
 *
 * Each line is logged under the tag `compose-rust` in the format `frameClockLine` makes, so
 * `.github/scripts/frame-clock-check.sh --log` reads it from `adb logcat` as it is.
 */
internal object AndroidFrameClockReport {
    const val EXTRA = "DXC_REPORT_FRAMES"

    private var started = false

    /** Starts counting for [activity]'s display when its intent asks; does nothing otherwise. */
    fun startIfAsked(activity: Activity) {
        if (started || !activity.intent.getBooleanExtra(EXTRA, false)) return
        started = true
        @Suppress("DEPRECATION")
        val hz = activity.windowManager.defaultDisplay.refreshRate
        val report = FrameClockReport(
            window = 1,
            emit = { Log.i(TAG, it) },
            clock = "choreographer-${hz.toInt()}hz",
        )
        val choreographer = Choreographer.getInstance()
        val callback = object : Choreographer.FrameCallback {
            override fun doFrame(frameTimeNanos: Long) {
                report.tick()
                report.poll()
                choreographer.postFrameCallback(this)
            }
        }
        choreographer.postFrameCallback(callback)
    }

    private const val TAG = "compose-rust"
}
