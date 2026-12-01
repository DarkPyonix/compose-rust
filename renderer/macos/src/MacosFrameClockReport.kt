package dev.darkpyonix.composerust.ui.platform

import java.lang.System
import kotlin.concurrent.AtomicLong
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.StableRef
import kotlinx.cinterop.alloc
import kotlinx.cinterop.asStableRef
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.staticCFunction
import kotlinx.cinterop.toKString
import kotlinx.cinterop.value
import platform.AppKit.NSWindow
import platform.CoreVideo.CVDisplayLinkCreateWithCGDisplay
import platform.CoreVideo.CVDisplayLinkRef
import platform.CoreVideo.CVDisplayLinkRefVar
import platform.CoreVideo.CVDisplayLinkSetCurrentCGDisplay
import platform.CoreVideo.CVDisplayLinkSetOutputCallback
import platform.CoreVideo.CVDisplayLinkStart
import platform.CoreVideo.CVOptionFlags
import platform.CoreVideo.CVOptionFlagsVar
import platform.CoreVideo.CVTimeStamp
import platform.CoreVideo.kCVReturnSuccess
import platform.Foundation.NSNumber
import platform.Foundation.NSRunLoop
import platform.Foundation.NSRunLoopCommonModes
import platform.Foundation.NSTimer
import platform.posix.getenv

/**
 * Counts, for one window, how often its display refreshed and how often the Host was asked
 * for a frame, and says both on standard error once a second.
 *
 * A window should give the Host one frame per refresh of the display it is on, and never
 * more: two frames inside one refresh cost the Host a frame nobody sees. This is what lets a
 * check compare the two. The display's refreshes are counted with a display link of their own
 * that draws nothing and asks for nothing, so counting changes nothing about how the window
 * draws. The link follows the window when it moves to another display.
 *
 * Off unless `DXC_REPORT_FRAMES` is set. Each line reads
 * `compose-rust: frame clock window=<n> host_frames=<H> display_ticks=<D> millis=<t>`. The
 * ticks and the time count from when the report started and the Host frames from the start of
 * the process, so a check takes the difference between two lines, which leaves the start out.
 * With several windows the Host frames are the ones made for this window's own frames.
 */
@OptIn(ExperimentalForeignApi::class)
internal class MacosFrameClockReport private constructor(
    private val index: Int,
    private val window: NSWindow,
    private val frameKey: () -> Any?,
) {
    private val ticks = AtomicLong(0L)
    private val self = StableRef.create(this)
    private var link: CVDisplayLinkRef? = null
    private var display: UInt = 0u
    private val startedMillis = nowMillis()

    private fun start() {
        val id = displayOf(window) ?: MAIN_DISPLAY
        memScoped {
            val out = alloc<CVDisplayLinkRefVar>()
            if (CVDisplayLinkCreateWithCGDisplay(id, out.ptr) != kCVReturnSuccess) {
                System.err.println("compose-rust: frame clock window=$index has no display link for display $id")
                return
            }
            link = out.value
        }
        display = id
        CVDisplayLinkSetOutputCallback(link, onTick, self.asCPointer())
        CVDisplayLinkStart(link)
        val timer = NSTimer.timerWithTimeInterval(interval = 1.0, repeats = true) { _: NSTimer? -> report() }
        NSRunLoop.mainRunLoop.addTimer(timer, forMode = NSRunLoopCommonModes)
    }

    private fun report() {
        // A window moved to another display refreshes at that display's rate from then on.
        val now = displayOf(window)
        if (now != null && now != display) {
            CVDisplayLinkSetCurrentCGDisplay(link, now)
            display = now
        }
        System.err.println(
            "compose-rust: frame clock window=$index" +
                " host_frames=${HostFrameCount.callsFor(frameKey())}" +
                " display_ticks=${ticks.value}" +
                " millis=${nowMillis() - startedMillis}",
        )
    }

    companion object {
        /** The display a window that is on no screen yet is counted against. */
        private const val MAIN_DISPLAY: UInt = 1u

        private val enabled: Boolean = getenv("DXC_REPORT_FRAMES")?.toKString() != null

        private var opened = 0

        /**
         * Starts counting for [window] when frames are being reported; does nothing otherwise.
         *
         * [frameKey] names the window the shared driver counts this window's Host frames
         * under, when there are several windows; null, the default, counts every Host frame,
         * which is right for the one window of a single-window application.
         */
        fun startFor(window: NSWindow, frameKey: () -> Any? = { null }) {
            if (!enabled) return
            opened += 1
            MacosFrameClockReport(opened, window, frameKey).start()
        }

        private val onTick = staticCFunction {
                _: CVDisplayLinkRef?, _: CPointer<CVTimeStamp>?, _: CPointer<CVTimeStamp>?, _: CVOptionFlags,
                _: CPointer<CVOptionFlagsVar>?, info: COpaquePointer? ->
            info?.asStableRef<MacosFrameClockReport>()?.get()?.ticks?.incrementAndGet()
            kCVReturnSuccess
        }

        private fun displayOf(window: NSWindow): UInt? =
            (window.screen?.deviceDescription?.get("NSScreenNumber") as? NSNumber)?.unsignedIntValue

        private fun nowMillis(): Long =
            (platform.Foundation.NSProcessInfo.processInfo.systemUptime * 1000.0).toLong()
    }
}
