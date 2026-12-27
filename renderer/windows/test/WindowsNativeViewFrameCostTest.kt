@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package dev.darkpyonix.composerust.ui.platform

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import dev.darkpyonix.composerust.foundation.LocalNativeViewWindow
import dev.darkpyonix.composerust.foundation.NativeHole
import dev.darkpyonix.composerust.foundation.NativeRect
import dev.darkpyonix.composerust.foundation.NativeViewPlatform
import dev.darkpyonix.composerust.foundation.NativeViewWindow
import dev.darkpyonix.composerust.protocol.Chrome
import dev.darkpyonix.composerust.runtime.ComposeRustContent
import dev.darkpyonix.composerust.runtime.ComposeRustHost
import dev.darkpyonix.composerust.test.FRAME_BUDGET_PAIRS
import dev.darkpyonix.composerust.test.FramePair
import dev.darkpyonix.composerust.test.NativeViewPage
import dev.darkpyonix.composerust.test.medianScrollingFrameMs
import dev.darkpyonix.composerust.test.recordFrameBudget
import dev.darkpyonix.composerust.tooling.FakeHostConnection
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.TimeSource
import kotlinx.cinterop.ULongVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.toLong
import kotlinx.cinterop.value
import org.thisisthepy.compose.window.windows.Win32Loop
import platform.posix.getenv
import platform.windows.CreateWindowExW
import platform.windows.GetCurrentThread
import platform.windows.QueryThreadCycleTime
import platform.windows.WS_CHILD

/**
 * What four native views cost a frame of a scrolling page in a real window, against the same
 * page with plain boxes in their places.
 *
 * A frame's time is the processor time of the window's thread in the turn that drew it, not
 * the time on the clock: the turn places the views and then waits for the desktop's next
 * composition, and on the clock that wait hides whatever the views cost before it.
 */
class WindowsNativeViewFrameCostTest {
    private class NoListener : PlatformWindowListener {
        override fun onCloseRequested() {}
        override fun onFocusChanged(focused: Boolean) {}
        override fun onMoved(bounds: ScreenBounds) {}
        override fun onFollowEnded(cancelled: Boolean) {}
        override fun onZoomChanged(k: Float, os: Float, level: Int) {}
    }

    /** The window's slot, counting how often the page moved a view. */
    private class CountingSlot(private val inner: NativeViewWindow) : NativeViewWindow by inner {
        var placed = 0

        override fun setFrameAndVisibleRegion(id: Int, frame: NativeRect, clip: NativeRect?, holes: List<NativeHole>) {
            placed++
            inner.setFrameAndVisibleRegion(id, frame, clip, holes)
        }
    }

    /** The processor cycles this thread has used. A wait uses none. */
    private fun threadCycles(): ULong = memScoped {
        val cycles = alloc<ULongVar>()
        assertTrue(QueryThreadCycleTime(GetCurrentThread(), cycles.ptr) != 0, "the thread's cycles cannot be read")
        cycles.value
    }

    /** How many cycles a millisecond of work is, from 200 ms of doing nothing else. */
    private fun cyclesPerMilli(): Double {
        val from = threadCycles()
        val begun = TimeSource.Monotonic.markNow()
        while (begun.elapsedNow().inWholeMilliseconds < 200) Unit
        return (threadCycles() - from).toDouble() / (begun.elapsedNow().inWholeNanoseconds / 1e6)
    }

    /** The median frame time of the page with four native views in it, or four plain boxes. */
    private fun measure(views: Boolean, cyclesPerMilli: Double): Double {
        lateinit var window: Win32Window
        lateinit var slot: CountingSlot
        lateinit var host: ComposeRustHost
        lateinit var connection: FakeHostConnection
        val backend = WindowsWindowBackend { _, opened ->
            window = opened
            slot = CountingSlot(opened.nativeViews)
            // A Windows view is made as a child of the window it goes in, so the page is known
            // only now.
            val handles = List(4) {
                if (!views) return@List 0L
                val made = CreateWindowExW(
                    0u, "STATIC", "view", WS_CHILD.toUInt(), 0, 0, 10, 10, opened.handle.reinterpret(), null, null, null,
                )
                assertNotNull(made, "the native view could not be made").toLong()
            }
            connection = FakeHostConnection(NativeViewPage.timedPage(handles.first(), handles.drop(1)))
            host = ComposeRustHost(connection)
            host.start()
            val content: @Composable () -> Unit = {
                CompositionLocalProvider(LocalNativeViewWindow provides slot) { ComposeRustContent(host) }
            }
            content
        }
        val config = PlatformWindowConfig(nodeId = 1, title = "fr81 frame cost", width = 480f, height = 320f, chrome = Chrome.System)
        assertNotNull(backend.open(config, NoListener()), "the window did not open: there is no Direct3D 12 adapter")
        try {
            /** One turn of the loop; how long this thread worked in it if it drew. */
            fun turn(): Long? {
                Win32Loop.pump(0.0)
                val drawn = window.framesDrawn
                val from = threadCycles()
                backend.turn()
                val spent = threadCycles() - from
                if (window.framesDrawn > drawn) return (spent.toDouble() / cyclesPerMilli * 1e6).toLong()
                Win32Loop.pump(FRAME_WAIT_SECONDS)
                return null
            }
            repeat(40) { turn() }
            slot.placed = 0
            val median = medianScrollingFrameMs(
                scale = window.pixelsPerPoint().toDouble(),
                send = { mutation ->
                    connection.scheduleFrame(listOf(mutation))
                    host.renderFrame(0L)
                },
                turn = ::turn,
            )
            if (views) assertTrue(slot.placed > 0, "the scroll moved no native view")
            return median
        } finally {
            backend.closeAll()
            host.shutdown()
        }
    }

    @Test
    fun fr81_native_views_stay_inside_the_frame_budget_windows() {
        NativeViewPlatform.available = true
        try {
            val cycles = cyclesPerMilli()
            val pairs = List(FRAME_BUDGET_PAIRS) { FramePair(measure(false, cycles), measure(true, cycles)) }
            recordFrameBudget("windows", "the window thread's processor time", pairs, judged = getenv("CI") == null)
        } finally {
            NativeViewPlatform.available = false
        }
    }
}

/** The longest a turn with nothing to draw waits for a message, in seconds. */
private const val FRAME_WAIT_SECONDS = 0.016
