@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package dev.darkpyonix.composerust.test

import dev.darkpyonix.composerust.protocol.HostEvent
import dev.darkpyonix.composerust.protocol.Modifier as ProtocolModifier
import dev.darkpyonix.composerust.protocol.Mutation
import dev.darkpyonix.composerust.protocol.PropertyKind
import dev.darkpyonix.composerust.protocol.PropertyValue
import dev.darkpyonix.composerust.protocol.WidgetKind
import dev.darkpyonix.composerust.runtime.ComposeRustContent
import dev.darkpyonix.composerust.runtime.ComposeRustHost
import dev.darkpyonix.composerust.runtime.HostConnection
import dev.darkpyonix.composerust.ui.platform.FrameRequestSource
import dev.darkpyonix.composerust.ui.platform.MacosWindowBackend
import dev.darkpyonix.composerust.ui.platform.PlatformWindowConfig
import dev.darkpyonix.composerust.ui.platform.PlatformWindowListener
import dev.darkpyonix.composerust.ui.platform.ScreenBounds
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import org.jetbrains.skia.PictureRecorder
import org.jetbrains.skia.Rect
import org.thisisthepy.compose.window.macos.MacosWindow
import platform.AppKit.NSApplication
import platform.Foundation.NSDate
import platform.Foundation.NSRunLoop
import platform.Foundation.dateWithTimeIntervalSinceNow
import platform.Foundation.runUntilDate
import platform.posix.RUSAGE_SELF
import platform.posix.getrusage
import platform.posix.rusage
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.TimeSource

private class StaticScrollHost(private val batch: List<Mutation>) : HostConnection {
    override fun init(onMutation: (Mutation) -> Unit) {
        batch.forEach(onMutation)
    }

    override fun dispatchEvent(event: HostEvent, onMutation: (Mutation) -> Unit): Long = 0

    override fun renderFrame(frameTimeNanos: Long, onMutation: (Mutation) -> Unit) {}

    override fun shutdown() {}
}

private object MultiWindowNoopListener : PlatformWindowListener {
    override fun onCloseRequested() {}
    override fun onFocusChanged(focused: Boolean) {}
    override fun onMoved(bounds: ScreenBounds) {}
    override fun onFollowEnded(cancelled: Boolean) {}
}

/**
 * Opening and closing 20 windows in one process must not leak per-window GPU/Skia contexts
 * or slow down later windows relative to early ones.
 */
class MultiWindowLeakTest {
    private fun spinLoop(seconds: Double = 0.02) {
        NSRunLoop.mainRunLoop.runUntilDate(NSDate.dateWithTimeIntervalSinceNow(seconds))
    }

    private fun peakRssBytes(): Long = memScoped {
        val usage = alloc<rusage>()
        getrusage(RUSAGE_SELF, usage.ptr)
        usage.ru_maxrss
    }

    private fun scrollingPageBatch(): List<Mutation> = buildList {
        add(Mutation.Create(1, WidgetKind.ScrollColumn))
        add(Mutation.SetModifier(1, 0, ProtocolModifier.FillMaxWidth))
        add(Mutation.SetModifier(1, 1, ProtocolModifier.FillMaxHeight))
        add(Mutation.Insert(0, 1, -1))
        for (i in 0 until 30) {
            val id = 10 + i
            add(Mutation.Create(id, WidgetKind.Text))
            add(Mutation.SetProp(id, PropertyKind.Text, PropertyValue.Text("Row $i in scrolling page")))
            add(Mutation.Insert(1, id, -1))
        }
    }

    @Test
    fun nfr9_twenty_windows_keep_frame_time_and_memory_bounded() {
        NSApplication.sharedApplication()
        val windowCount = 20
        val batch = scrollingPageBatch()
        val windowFrameMs = ArrayList<Double>(windowCount)
        var rssAfterWarmup = 0L

        for (i in 0 until windowCount) {
            val host = ComposeRustHost(StaticScrollHost(batch))
            host.start(FrameRequestSource())
            var shown: MacosWindow? = null
            var drawnFrames = 0
            var pixels = 0 to 0
            val backend = MacosWindowBackend(scene = { _, window, _, _ ->
                shown = window
                val previous = window.onFrameDrawn
                window.onFrameDrawn = { width, height ->
                    previous?.invoke(width, height)
                    drawnFrames++
                    pixels = width to height
                }
                { ComposeRustContent(host) }
            })
            val opened = assertNotNull(
                backend.open(
                    PlatformWindowConfig(nodeId = 0, title = "leak-check-$i", width = 420f, height = 360f),
                    MultiWindowNoopListener,
                ),
            )
            try {
                // The window composes, lays the page out and puts its first frames on screen.
                var spins = 0
                while (drawnFrames < WARM_FRAMES && spins < 400) {
                    backend.requestFrameAll()
                    spinLoop(0.005)
                    spins++
                }
                assertTrue(drawnFrames >= WARM_FRAMES, "window $i drew only $drawnFrames frames")
                val window = assertNotNull(shown)
                val scene = assertNotNull(window.host, "window $i has no scene")
                val scale = window.window.backingScaleFactor.toFloat()
                val (width, height) = pixels
                // A frame's time is the scene's frame and nothing around it: what it heard,
                // recomposition, layout and drawing, recorded into a picture at the window's
                // own size and scale. The wait for a drawable and the present belong to the
                // display, not to the frame. One turn of the loop between frames lets the
                // window's own work run, as it does between frames on screen.
                val frameNanos = ArrayList<Long>(STEADY_FRAMES)
                val bounds = Rect.makeWH(width.toFloat(), height.toFloat())
                repeat(STEADY_FRAMES) {
                    spinLoop(0.005)
                    val recorder = PictureRecorder()
                    val canvas = recorder.beginRecording(bounds)
                    val begun = TimeSource.Monotonic.markNow()
                    scene.renderTo(canvas, width, height, scale)
                    frameNanos += begun.elapsedNow().inWholeNanoseconds
                    recorder.finishRecordingAsPicture().close()
                    recorder.close()
                }
                windowFrameMs += median(frameNanos.map { it / 1_000_000.0 })
            } finally {
                opened.close()
                // Pump the main queue so the deferred window.host?.close() and window.close() run.
                spinLoop(0.03)
            }
            if (i == 3) {
                rssAfterWarmup = peakRssBytes()
            }
        }

        val rssAtEnd = peakRssBytes()
        // The first two windows pay for what the process sets up once.
        val judged = windowFrameMs.subList(2, windowCount)
        // The cost of the first judged window and of the last, read off the line fitted
        // through all of them rather than off a few windows at each end.
        val slopeMs = theilSenSlope(judged)
        val earlyMs = median(judged.indices.map { judged[it] - slopeMs * it })
        val lateMs = earlyMs + slopeMs * (judged.size - 1)
        val rssGrowthMb = (rssAtEnd - rssAfterWarmup) / (1024.0 * 1024.0)

        println(
            "nfr9 20-window frame time medians (ms): all=${windowFrameMs.map { hundredths(it) }} " +
                "early=${earlyMs}ms slope=${slopeMs}ms/window late=${lateMs}ms " +
                "rssWarmup=${rssAfterWarmup / (1024 * 1024)}MB rssEnd=${rssAtEnd / (1024 * 1024)}MB " +
                "growth=${rssGrowthMb}MB",
        )

        val frameCeilingMs = maxOf(earlyMs * 1.5, earlyMs + 1.5)
        assertTrue(
            lateMs <= frameCeilingMs,
            "later windows slowed down: early=${earlyMs}ms, trend reaches ${lateMs}ms by the last window " +
                "(${slopeMs}ms more each window; ceiling=${frameCeilingMs}ms)",
        )
        assertTrue(
            rssGrowthMb < 120.0,
            "resident memory grew by ${rssGrowthMb}MB across windows 4..20 (expected < 120MB)",
        )
    }

    private fun hundredths(value: Double): Double = (value * 100).toInt() / 100.0

    /**
     * The median of the slopes between every pair of windows: how much a window's frame costs
     * more than the window before it. One slow window on a shared machine moves only the
     * pairs it is in, so it does not read as a trend the way it does in a small sample.
     */
    private fun theilSenSlope(values: List<Double>): Double {
        val slopes = ArrayList<Double>(values.size * values.size / 2)
        for (a in values.indices) {
            for (b in a + 1 until values.size) slopes += (values[b] - values[a]) / (b - a)
        }
        return median(slopes)
    }

    private fun median(values: List<Double>): Double {
        val sorted = values.sorted()
        val mid = sorted.size / 2
        return if (sorted.size % 2 == 1) sorted[mid] else (sorted[mid - 1] + sorted[mid]) / 2
    }

    private companion object {
        const val WARM_FRAMES = 2
        const val STEADY_FRAMES = 24
            }
}
