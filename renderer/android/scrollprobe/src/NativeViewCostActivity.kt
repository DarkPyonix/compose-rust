package dev.darkpyonix.composerust.android

import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.FrameMetrics
import android.view.View
import android.view.Window
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import dev.darkpyonix.composerust.foundation.LocalNativeViewWindow
import dev.darkpyonix.composerust.foundation.NativeViewPlatform
import dev.darkpyonix.composerust.protocol.HostEvent
import dev.darkpyonix.composerust.protocol.Mutation
import dev.darkpyonix.composerust.runtime.ComposeRustContent
import dev.darkpyonix.composerust.runtime.HostConnection
import dev.darkpyonix.composerust.runtime.rememberComposeRustHost
import dev.darkpyonix.composerust.test.FRAMES_FOR_A_MEDIAN
import dev.darkpyonix.composerust.test.FRAME_BUDGET_PAIRS
import dev.darkpyonix.composerust.test.FramePair
import dev.darkpyonix.composerust.test.NativeViewPage
import dev.darkpyonix.composerust.test.SCROLL_PASS_MILLIS
import dev.darkpyonix.composerust.test.judgeFrameBudget
import dev.darkpyonix.composerust.test.medianMs
import dev.darkpyonix.composerust.test.needsAnotherPass
import dev.darkpyonix.composerust.test.printed
import dev.darkpyonix.composerust.test.scrollOfPass
import dev.darkpyonix.composerust.ui.platform.AndroidNativeViewWindow
import dev.darkpyonix.composerust.ui.platform.AndroidNativeViews
import dev.darkpyonix.composerust.ui.platform.FrameRequestSource
import dev.darkpyonix.composerust.ui.platform.LocalFrameRequests
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * What four native views cost a frame of a scrolling page on a device or emulator, against the
 * same page with plain boxes in their places.
 *
 * A frame's time is what the system reports for its work, on the UI thread and in handing the
 * drawing to the GPU (`FrameMetrics`), without the waits for the screen. The numbers go to
 * logcat as "nativeviewcost probe: ..." under DxcNativeViewCost, and the last line is
 * "nativeviewcost probe: ok" once they are recorded. The budget's verdict is printed with
 * them and does not decide that line: an emulator's frame times are not a device's.
 */
class NativeViewCostActivity : ComponentActivity() {
    private val scope = MainScope()
    private val metricsThread = HandlerThread("frame metrics").apply { start() }

    /** A Host that sends the batches queued on it, one a frame. */
    private class PageHost(private val initial: List<Mutation>) : HostConnection {
        val queued = ArrayDeque<Mutation>()

        override fun init(onMutation: (Mutation) -> Unit) = initial.forEach(onMutation)

        override fun dispatchEvent(event: HostEvent, onMutation: (Mutation) -> Unit): Long = 0L

        override fun renderFrame(frameTimeNanos: Long, onMutation: (Mutation) -> Unit) {
            queued.removeFirstOrNull()?.let(onMutation)
        }

        override fun shutdown() = Unit
    }

    private fun log(line: String) = Log.i(TAG, "nativeviewcost probe: $line")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        NativeViewPlatform.available = true
        scope.launch {
            try {
                val pairs = List(FRAME_BUDGET_PAIRS) { FramePair(measure(views = false), measure(views = true)) }
                val verdict = judgeFrameBudget(pairs)
                log("pairs (without views, with four) in ms of frame work: ${pairs.joinToString { it.printed() }}")
                log("${verdict.printed()}; ${verdict.budget.name.lowercase()}")
                log("ok")
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                log("FAIL: $error")
                log("1 failed")
            }
        }
    }

    override fun onDestroy() {
        scope.cancel()
        metricsThread.quitSafely()
        super.onDestroy()
    }

    private fun top(view: View): Int = IntArray(2).also { view.getLocationInWindow(it) }[1]

    /** The median frame time of the page with four native views in it, or four plain boxes. */
    private suspend fun measure(views: Boolean): Double {
        val compose = ComposeView(this)
        val slot = AndroidNativeViewWindow(compose)
        val hostViews = if (views) List(4) { View(this).apply { setBackgroundColor(0xFFFF0000.toInt()) } } else emptyList()
        val handles = if (views) hostViews.map { AndroidNativeViews.register(it) } else List(4) { 0L }
        val host = PageHost(NativeViewPage.timedPage(handles.first(), handles.drop(1)))
        val frames = FrameRequestSource()
        compose.setContent {
            CompositionLocalProvider(LocalFrameRequests provides frames, LocalNativeViewWindow provides slot) {
                ComposeRustContent(rememberComposeRustHost(remember { host }), Modifier.fillMaxSize())
            }
        }
        setContentView(compose)
        delay(500)
        hostViews.forEach { check(it.isAttachedToWindow) { "a native view is not in the window" } }

        val times = ArrayList<Long>()
        val listener = Window.OnFrameMetricsAvailableListener { _, metrics, _ ->
            val work = WORK.sumOf { metrics.getMetric(it) }
            synchronized(times) { times += work }
        }
        window.addOnFrameMetricsAvailableListener(listener, Handler(metricsThread.looper))
        try {
            val before = hostViews.firstOrNull()?.let(::top)
            var pass = 0
            while (needsAnotherPass(pass, synchronized(times) { times.size })) {
                host.queued.addLast(scrollOfPass(pass, slot.scale.toDouble()))
                frames.request()
                delay(SCROLL_PASS_MILLIS)
                if (pass == 0 && before != null) {
                    check(top(hostViews.first()) != before) { "the scroll moved no native view" }
                }
                pass++
            }
        } finally {
            window.removeOnFrameMetricsAvailableListener(listener)
            handles.forEach { AndroidNativeViews.unregister(it) }
        }
        val sorted = synchronized(times) { times.sorted() }
        check(sorted.size >= FRAMES_FOR_A_MEDIAN) { "frames drawn: ${sorted.size}" }
        return sorted.medianMs()
    }

    private companion object {
        const val TAG = "DxcNativeViewCost"

        /** The parts of a frame that are work, and not waiting for the screen or for a buffer. */
        val WORK = intArrayOf(
            FrameMetrics.INPUT_HANDLING_DURATION,
            FrameMetrics.ANIMATION_DURATION,
            FrameMetrics.LAYOUT_MEASURE_DURATION,
            FrameMetrics.DRAW_DURATION,
            FrameMetrics.SYNC_DURATION,
            FrameMetrics.COMMAND_ISSUE_DURATION,
        )
    }
}
