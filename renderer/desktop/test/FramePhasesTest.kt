package dev.darkpyonix.composerust.test

import androidx.compose.foundation.Canvas
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asComposeCanvas
import androidx.compose.ui.layout.layout
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.IntSize
import dev.darkpyonix.composerust.protocol.FRAME_PHASE_RECORD_SIZE
import dev.darkpyonix.composerust.protocol.FramePhaseRecord
import dev.darkpyonix.composerust.protocol.HostEvent
import dev.darkpyonix.composerust.protocol.Mutation
import dev.darkpyonix.composerust.protocol.PropertyKind
import dev.darkpyonix.composerust.protocol.PropertyValue
import dev.darkpyonix.composerust.protocol.WidgetKind
import dev.darkpyonix.composerust.runtime.ComposeRustContent
import dev.darkpyonix.composerust.runtime.FRAME_PHASES
import dev.darkpyonix.composerust.runtime.FrameMetricsValues
import dev.darkpyonix.composerust.runtime.FramePhase
import dev.darkpyonix.composerust.runtime.FramePhaseFlags
import dev.darkpyonix.composerust.runtime.FramePhaseRecorder
import dev.darkpyonix.composerust.runtime.HostConnection
import dev.darkpyonix.composerust.runtime.LocalFramePhaseRecorder
import dev.darkpyonix.composerust.runtime.ScenePhaseObserver
import dev.darkpyonix.composerust.runtime.ScenePhaseSource
import dev.darkpyonix.composerust.runtime.activeFramePhases
import dev.darkpyonix.composerust.runtime.attachScenePhases
import dev.darkpyonix.composerust.runtime.rememberComposeRustHost
import dev.darkpyonix.composerust.ui.SceneFrames
import dev.darkpyonix.composerust.ui.platform.FrameRequestSource
import dev.darkpyonix.composerust.ui.platform.LocalFrameRequests
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.jetbrains.skia.Surface

/**
 * The renderer's frame-phase recorder, shared by every renderer that uses the interpreter.
 *
 * The clocks are fakes the test moves by hand, so every duration is exact: a phase's time is
 * what the clock moved while it was open, less the time of any phase opened inside it. The
 * ring is read back through the same record layout the Host decodes.
 */
class FramePhasesTest {
    @BeforeTest
    fun shipped() = ShippedTags.off()

    @AfterTest
    fun restoreTags() = ShippedTags.restore()

    /** A monotonic clock and a thread CPU clock that move only when told. */
    private class Clocks {
        var now = 1_000_000L
        var cpu = 0L
        fun advance(nanos: Long, cpuNanos: Long = nanos) {
            now += nanos
            cpu += cpuNanos
        }
    }

    private fun recorder(clocks: Clocks, capacity: Int = 1024) =
        FramePhaseRecorder(capacity = capacity, monotonicNanos = { clocks.now }, threadCpuNanos = { clocks.cpu })

    private fun FramePhaseRecorder.last(): FramePhaseRecord = record(written - 1)

    @Test
    fun nfr9_frame_phases_nested_host_time_is_excluded_from_compose() {
        val clocks = Clocks()
        val recorder = recorder(clocks)
        recorder.beginFrame(windowId = 0)
        recorder.begin(FramePhase.Compose)
        clocks.advance(1_000)
        // render_frame called from inside withFrameNanos, inside recomposition.
        recorder.begin(FramePhase.Host)
        clocks.advance(5_000)
        recorder.end(FramePhase.Host)
        recorder.begin(FramePhase.Apply)
        clocks.advance(2_000)
        recorder.end(FramePhase.Apply)
        clocks.advance(500)
        recorder.end(FramePhase.Compose)
        recorder.endFrame()

        val record = recorder.last()
        assertEquals(5_000, record.hostNanos.toLong(), "host")
        assertEquals(2_000, record.applyNanos.toLong(), "apply")
        assertEquals(1_500, record.composeNanos.toLong(), "compose keeps only its own time")
        assertEquals(1, record.hostCalls)
    }

    @Test
    fun nfr9_frame_phases_measure_inside_host_is_excluded_from_host() {
        val clocks = Clocks()
        val recorder = recorder(clocks)
        recorder.beginFrame(windowId = 0)
        recorder.begin(FramePhase.Host)
        clocks.advance(700)
        repeat(3) {
            recorder.begin(FramePhase.Measure)
            clocks.advance(1_000)
            recorder.end(FramePhase.Measure)
        }
        clocks.advance(300)
        recorder.end(FramePhase.Host)
        recorder.endFrame()

        val record = recorder.last()
        assertEquals(1_000, record.hostNanos.toLong(), "host without the measure calls it made")
        assertEquals(3_000, record.measureNanos.toLong())
        assertEquals(3, record.measureCalls)
    }

    @Test
    fun nfr9_frame_phases_phases_in_frame_order_are_recorded_exclusively() {
        val clocks = Clocks()
        val recorder = recorder(clocks)
        recorder.beginFrame(windowId = 3)
        val start = clocks.now
        val order = listOf(
            FramePhase.Host to 10L, FramePhase.Apply to 20L, FramePhase.Compose to 30L,
            FramePhase.Layout to 40L, FramePhase.Draw to 50L, FramePhase.Present to 60L,
        )
        for ((phase, nanos) in order) {
            recorder.begin(phase)
            clocks.advance(nanos)
            recorder.end(phase)
        }
        recorder.countMutations(12)
        recorder.endFrame()

        val record = recorder.last()
        assertEquals(start, record.startNanos)
        assertEquals(3, record.windowId)
        assertEquals(12, record.mutations)
        assertEquals(10, record.hostNanos.toLong())
        assertEquals(20, record.applyNanos.toLong())
        assertEquals(0, record.measureNanos.toLong())
        assertEquals(30, record.composeNanos.toLong())
        assertEquals(40, record.layoutNanos.toLong())
        assertEquals(50, record.drawNanos.toLong())
        assertEquals(60, record.presentNanos.toLong())
    }

    @Test
    fun nfr9_frame_phases_dispatch_between_ticks_adds_to_next_frame() {
        val clocks = Clocks()
        val recorder = recorder(clocks)
        // Two input events before the tick: their host and apply go to the next frame.
        repeat(2) {
            recorder.begin(FramePhase.Host)
            clocks.advance(100)
            recorder.end(FramePhase.Host)
            recorder.begin(FramePhase.Apply)
            clocks.advance(10)
            recorder.end(FramePhase.Apply)
        }
        recorder.beginFrame(windowId = 0)
        recorder.begin(FramePhase.Host)
        clocks.advance(100)
        recorder.end(FramePhase.Host)
        recorder.endFrame()

        val record = recorder.last()
        assertEquals(300, record.hostNanos.toLong())
        assertEquals(20, record.applyNanos.toLong())
        assertEquals(3, record.hostCalls)
    }

    @Test
    fun nfr9_frame_phases_cpu_time_is_one_pair_per_frame() {
        val clocks = Clocks()
        var cpuReads = 0
        val recorder = FramePhaseRecorder(
            capacity = 1024,
            monotonicNanos = { clocks.now },
            threadCpuNanos = { cpuReads++; clocks.cpu },
        )
        recorder.beginFrame(windowId = 0)
        for (phase in FramePhase.entries) {
            recorder.begin(phase)
            clocks.advance(1_000, cpuNanos = 400)
            recorder.end(phase)
        }
        recorder.endFrame()

        assertEquals(2, cpuReads, "the thread CPU clock is read at the tick and before the record, not per phase")
        assertEquals(7 * 400L, recorder.last().cpuNanos)
    }

    @Test
    fun nfr9_frame_phases_flags_mark_resize_fallback_and_not_measured() {
        val clocks = Clocks()
        val recorder = recorder(clocks)
        recorder.beginFrame(windowId = 0)
        recorder.markResizeDraw()
        recorder.markFallbackClock()
        recorder.notMeasured(FramePhase.Present)
        recorder.endFrame()
        val flags = recorder.last().flags
        assertTrue(flags and FramePhaseFlags.RESIZE_DRAW != 0)
        assertTrue(flags and FramePhaseFlags.FALLBACK_CLOCK != 0)
        assertEquals(0, flags and FramePhaseFlags.ANDROID_FRAME_METRICS)
        for (phase in FramePhase.entries) {
            val bit = 1 shl (8 + phase.ordinal)
            if (phase == FramePhase.Present) assertTrue(flags and bit != 0, "present not measured")
            else assertEquals(0, flags and bit, "$phase is measured")
        }
        assertEquals(listOf("Host", "Apply", "Measure", "Compose", "Layout", "Draw", "Present"), FramePhase.entries.map { it.name })

        // Flags belong to one frame.
        recorder.beginFrame(windowId = 0)
        recorder.endFrame()
        assertEquals(0, recorder.last().flags)
    }

    @Test
    fun nfr9_frame_phases_ring_wraps_and_counts_written() {
        val clocks = Clocks()
        val recorder = recorder(clocks, capacity = 8)
        assertEquals(80, FRAME_PHASE_RECORD_SIZE)
        repeat(11) {
            recorder.beginFrame(windowId = 0)
            clocks.advance(16_000_000)
            recorder.endFrame()
        }
        assertEquals(11L, recorder.written)
        assertEquals(8, recorder.capacity)
        // The newest eight are in the ring, frame numbers rising by one per tick.
        val frames = (3L until 11L).map { recorder.record(it).frame }
        assertEquals((frames.first() until frames.first() + 8).toList(), frames)
    }

    @Test
    fun nfr9_frame_phases_android_maps_frame_metrics() {
        val clocks = Clocks()
        val recorder = recorder(clocks)
        recorder.beginFrame(windowId = 0)
        recorder.begin(FramePhase.Host)
        clocks.advance(1_000)
        recorder.begin(FramePhase.Measure)
        clocks.advance(300)
        recorder.end(FramePhase.Measure)
        recorder.end(FramePhase.Host)
        recorder.begin(FramePhase.Apply)
        clocks.advance(200)
        recorder.end(FramePhase.Apply)
        recorder.recordAndroidFrameMetrics(
            FrameMetricsValues(
                animationDuration = 10_000,
                layoutMeasureDuration = 2_000,
                drawDuration = 3_000,
                syncDuration = 400,
                commandIssueDuration = 5_000,
                swapBuffersDuration = 600,
            ),
        )

        val record = recorder.last()
        // compose is the animation callback less the host, apply and measure inside it. Host
        // is exclusive: the 1000 before measure began, not the 300 measure took inside it.
        assertEquals(10_000L - 1_000 - 200 - 300, record.composeNanos.toLong())
        assertEquals(2_000, record.layoutNanos.toLong())
        assertEquals(3_400, record.drawNanos.toLong())
        assertEquals(5_600, record.presentNanos.toLong())
        assertEquals(1_000, record.hostNanos.toLong())
        assertEquals(300, record.measureNanos.toLong())
        assertEquals(200, record.applyNanos.toLong())
        assertTrue(record.flags and FramePhaseFlags.ANDROID_FRAME_METRICS != 0)
    }

    /** Stands in for the fork's scene: holds the observer and calls it as render would. */
    private class FakeScenePhases : ScenePhaseSource {
        var observer: ScenePhaseObserver? = null
        override fun setScenePhaseObserver(observer: ScenePhaseObserver?) {
            this.observer = observer
        }
    }

    @Test
    fun nfr9_frame_phases_scene_callback_reaches_adapter() {
        val clocks = Clocks()
        val recorder = recorder(clocks)
        val scene = FakeScenePhases()
        val detach = attachScenePhases(scene, recorder)
        val observer = checkNotNull(scene.observer) { "the adapter registered no observer" }

        recorder.beginFrame(windowId = 0)
        observer.onComposeStart(); clocks.advance(100); observer.onComposeEnd()
        observer.onLayoutStart(); clocks.advance(200); observer.onLayoutEnd()
        observer.onDrawStart(); clocks.advance(300); observer.onDrawEnd()
        recorder.endFrame()

        val record = recorder.last()
        assertEquals(100, record.composeNanos.toLong())
        assertEquals(200, record.layoutNanos.toLong())
        assertEquals(300, record.drawNanos.toLong())
        assertEquals(0, record.flags and ((1 shl (8 + FramePhase.Compose.ordinal)) or (1 shl (8 + FramePhase.Layout.ordinal)) or (1 shl (8 + FramePhase.Draw.ordinal))))

        detach()
        assertEquals(null, scene.observer, "detaching left the observer on the scene")
    }

    /** A window the renderer draws itself records the scene's three phases on its own. */
    @Test
    fun nfr9_frame_phases_own_window_records_the_scene() {
        // Compiled out of a renderer built without frame phases.
        if (!FRAME_PHASES) return
        val clocks = Clocks()
        val recorder = recorder(clocks)
        val before = activeFramePhases
        activeFramePhases = recorder
        val frames = SceneFrames(size = IntSize(20, 20))
        val surface = Surface.makeRasterN32Premul(20, 20)
        try {
            var animated = false
            frames.scene.setContent {
                LaunchedEffect(Unit) { withFrameNanos { clocks.advance(100); animated = true } }
                Canvas(
                    Modifier.layout { measurable, constraints ->
                        clocks.advance(200)
                        val placeable = measurable.measure(constraints)
                        layout(placeable.width, placeable.height) { placeable.place(0, 0) }
                    },
                ) { clocks.advance(300) }
            }
            recorder.beginFrame(windowId = 0)
            frames.render(surface.canvas.asComposeCanvas(), 0L)
            recorder.endFrame()

            assertTrue(animated, "the frame clock ran")
            val record = recorder.last()
            assertEquals(100, record.composeNanos.toLong(), "compose")
            assertEquals(200, record.layoutNanos.toLong(), "layout")
            assertEquals(300, record.drawNanos.toLong(), "draw")
        } finally {
            frames.close()
            surface.close()
            activeFramePhases = before
        }
    }
}

/**
 * The JVM development shell records one frame per Compose frame, on Compose's test clock,
 * with every phase either measured or marked as not measured.
 */
@OptIn(ExperimentalTestApi::class)
class DevShellFramePhasesTest {
    @BeforeTest
    fun shipped() = ShippedTags.off()

    @AfterTest
    fun restoreTags() = ShippedTags.restore()

    private val frames = FrameRequestSource()

    private inner class AnimatingHost : HostConnection {
        var renderFrames = 0
            private set

        override fun init(onMutation: (Mutation) -> Unit) {
            onMutation(Mutation.Create(LABEL, WidgetKind.Text))
            onMutation(Mutation.SetProp(LABEL, PropertyKind.Text, PropertyValue.Text("frame 0")))
        }

        override fun dispatchEvent(event: HostEvent, onMutation: (Mutation) -> Unit): Long = 0

        override fun renderFrame(frameTimeNanos: Long, onMutation: (Mutation) -> Unit) {
            renderFrames++
            onMutation(Mutation.SetProp(LABEL, PropertyKind.Text, PropertyValue.Text("frame $renderFrames")))
            frames.request()
        }

        override fun shutdown() {}
    }

    @Test
    fun nfr9_frame_phases_devshell_records_every_frame() = runComposeUiTest {
        val host = AnimatingHost()
        val recorder = FramePhaseRecorder(capacity = 1024)
        var composeFrames = 0
        mainClock.autoAdvance = false
        setContent {
            CompositionLocalProvider(LocalFrameRequests provides frames, LocalFramePhaseRecorder provides recorder) {
                ComposeRustContent(rememberComposeRustHost(host))
            }
            LaunchedEffect(Unit) {
                while (true) withFrameNanos { composeFrames++ }
            }
        }
        repeat(WARM_UP) { mainClock.advanceTimeByFrame() }
        frames.request()
        repeat(WARM_UP) { mainClock.advanceTimeByFrame() }
        val writtenBefore = recorder.written
        val composeBefore = composeFrames
        repeat(MEASURED) { mainClock.advanceTimeByFrame() }
        val records = recorder.written - writtenBefore
        assertEquals((composeFrames - composeBefore).toLong(), records, "one record per Compose frame")
        for (index in writtenBefore until recorder.written) {
            val record = recorder.record(index)
            for (phase in FramePhase.entries) {
                val notMeasured = record.flags and (1 shl (8 + phase.ordinal)) != 0
                val nanos = record.phaseNanos(phase)
                assertTrue(notMeasured || nanos >= 0, "$phase in frame ${record.frame}")
            }
            assertTrue(record.hostCalls >= 1, "frame ${record.frame} called no Host")
        }
    }

    private companion object {
        const val LABEL = 1
        const val WARM_UP = 5
        const val MEASURED = 120
    }
}
