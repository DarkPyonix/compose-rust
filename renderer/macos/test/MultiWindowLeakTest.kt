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
        val windowCpuMs = ArrayList<Double>(windowCount)
        val windowWallMs = ArrayList<Double>(windowCount)
        var rssAfterWarmup = 0L

        for (i in 0 until windowCount) {
            val host = ComposeRustHost(StaticScrollHost(batch))
            host.start(FrameRequestSource())
            val frameNanos = ArrayList<Long>(WARM_FRAMES + STEADY_FRAMES)
            val cpuAtFrame = ArrayList<Long>(WARM_FRAMES + STEADY_FRAMES)
            val backend = MacosWindowBackend(scene = { _, window, _, _ ->
                window.onFrameRendered = { nanos ->
                    frameNanos += nanos
                    cpuAtFrame += processCpuMicros()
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
                var spins = 0
                while (frameNanos.size < WARM_FRAMES + STEADY_FRAMES && spins < 600) {
                    backend.requestFrameAll()
                    spinLoop(0.005)
                    spins++
                }
                assertTrue(
                    frameNanos.size >= WARM_FRAMES + MIN_STEADY_FRAMES,
                    "window $i rendered only ${frameNanos.size} frames",
                )
                // The first frames compose and lay the page out; the rest are steady frames.
                // A frame's cost is the CPU the process spent from the end of the frame before
                // it to the end of this one. Only this window is open, so that is this
                // window's frame and the loop's turns around it.
                val cpuPerFrame = (WARM_FRAMES until cpuAtFrame.size)
                    .map { cpuAtFrame[it] - cpuAtFrame[it - 1] }
                    .sorted()
                windowCpuMs += cpuPerFrame[cpuPerFrame.size / 2] / 1000.0
                val wall = frameNanos.drop(WARM_FRAMES).sorted()
                windowWallMs += wall[wall.size / 2] / 1_000_000.0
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
        val judged = windowCpuMs.subList(2, windowCount)
        // The cost of the first judged window and of the last, read off the line fitted
        // through all of them rather than off a few windows at each end.
        val slopeMs = theilSenSlope(judged)
        val earlyMs = median(judged.indices.map { judged[it] - slopeMs * it })
        val lateMs = earlyMs + slopeMs * (judged.size - 1)
        val rssGrowthMb = (rssAtEnd - rssAfterWarmup) / (1024.0 * 1024.0)

        println(
            "nfr9 20-window CPU per frame medians (ms): all=${windowCpuMs.map { hundredths(it) }} " +
                "wall from drawable to present (ms, not judged): ${windowWallMs.map { hundredths(it) }} " +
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

    private fun processCpuMicros(): Long = memScoped {
        val usage = alloc<rusage>()
        getrusage(RUSAGE_SELF, usage.ptr)
        (usage.ru_utime.tv_sec + usage.ru_stime.tv_sec) * 1_000_000L +
            usage.ru_utime.tv_usec.toLong() + usage.ru_stime.tv_usec.toLong()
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
        const val MIN_STEADY_FRAMES = 8
    }
}
