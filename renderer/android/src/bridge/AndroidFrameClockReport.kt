package dev.darkpyonix.composerust.ui.platform

import android.app.Activity
import android.content.Intent
import android.system.Os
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
object AndroidFrameClockReport {
    const val EXTRA = "DXC_REPORT_FRAMES"

    /** The extra that asks the application to open on an animation that never ends. */
    const val ANIMATE_EXTRA = "DXC_FRAME_CLOCK"

    /**
     * Passes [ANIMATE_EXTRA] on to the Host as the environment variable of the same name,
     * which an application reads to open on its frame clock screen. Called by the Activity
     * before the Host starts, because an application's process has no environment a launch
     * can set otherwise.
     */
    fun prepare(intent: Intent?) {
        for (extra in PASSED_ON) {
            if (intent?.getBooleanExtra(extra, false) == true) Os.setenv(extra, "1", true)
        }
    }

    /**
     * The boolean extras passed on as environment variables: the frame clock screen, and for
     * the accessibility check, the screen that animates without changing what it says
     * (`DXC_ACCESSIBILITY_STILL`), the report of what accessibility described and sent
     * (`DXC_REPORT_ACCESSIBILITY`), a reader counted as listening from the first frame
     * (`DXC_ACCESSIBILITY_READER`), and the control run whose screen changes its words once
     * (`DXC_ACCESSIBILITY_CONTROL`).
     */
    private val PASSED_ON = arrayOf(
        ANIMATE_EXTRA,
        "DXC_ACCESSIBILITY_STILL",
        "DXC_REPORT_ACCESSIBILITY",
        "DXC_ACCESSIBILITY_READER",
        "DXC_ACCESSIBILITY_CONTROL",
    )

    private var started = false

    /** Starts counting for [activity]'s display when its intent asks; does nothing otherwise. */
    internal fun startIfAsked(activity: Activity) {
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
