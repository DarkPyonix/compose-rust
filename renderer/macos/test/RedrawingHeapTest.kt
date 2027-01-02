@file:OptIn(
    kotlinx.cinterop.ExperimentalForeignApi::class,
    kotlin.native.runtime.NativeRuntimeApi::class,
    ExperimentalStdlibApi::class,
)

package dev.darkpyonix.composerust.test

import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.snapshots.Snapshot
import dev.darkpyonix.composerust.protocol.Modifier as ProtocolModifier
import dev.darkpyonix.composerust.protocol.Mutation
import dev.darkpyonix.composerust.protocol.PropertyKind
import dev.darkpyonix.composerust.protocol.PropertyValue
import dev.darkpyonix.composerust.protocol.WidgetKind
import dev.darkpyonix.composerust.runtime.ComposeRustContent
import dev.darkpyonix.composerust.runtime.ComposeRustHost
import dev.darkpyonix.composerust.tooling.FakeHostConnection
import dev.darkpyonix.composerust.ui.platform.FrameRequestSource
import dev.darkpyonix.composerust.ui.platform.IdleHeapTrimmer
import dev.darkpyonix.composerust.ui.platform.MacosWindowBackend
import dev.darkpyonix.composerust.ui.platform.PlatformWindowConfig
import dev.darkpyonix.composerust.ui.platform.PlatformWindowListener
import dev.darkpyonix.composerust.ui.platform.ScreenBounds
import dev.darkpyonix.composerust.ui.platform.hostSymbol
import dev.darkpyonix.composerust.ui.platform.trimRendererHeap
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CFunction
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.LongVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.get
import kotlinx.cinterop.invoke
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.value
import org.jetbrains.skia.PictureRecorder
import org.jetbrains.skia.Rect
import org.thisisthepy.compose.window.macos.MacosWindow
import platform.AppKit.NSApplication
import platform.Foundation.NSDate
import platform.Foundation.NSRunLoop
import platform.Foundation.dateWithTimeIntervalSinceNow
import platform.Foundation.runUntilDate
import kotlin.native.runtime.GC
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.TimeSource
import kotlin.time.measureTime

/**
 * What a window that never stops redrawing does to memory (#1429). Such a window never has the
 * quiet seconds the idle trim waits for.
 */
class RedrawingHeapTest {
    private var garbage: List<ByteArray>? = null

    /**
     * A screen's worth of objects is dropped while the window redraws twice a second. Their pages
     * have to go back to the system without the idle trim, which does not run here. The line it
     * prints says what a trim gives back on top, and how long it holds the thread that draws.
     */
    @Test
    fun nfr3_a_window_that_keeps_redrawing_gives_its_garbage_back() {
        NSApplication.sharedApplication()
        val tick = mutableIntStateOf(0)
        var frames = 0
        var idleTrims = 0
        val trimmer = IdleHeapTrimmer(onTrim = { idleTrims++ })
        val backend = MacosWindowBackend(
            scene = { _, window, _, _ ->
                val previous = window.onFrameDrawn
                window.onFrameDrawn = { width, height ->
                    previous?.invoke(width, height)
                    frames++
                }
                { BasicText("sample ${tick.intValue}") }
            },
            frameDrawn = trimmer::noteActivity,
        )
        val opened = assertNotNull(
            backend.open(PlatformWindowConfig(nodeId = 0, title = "redrawing", width = 320f, height = 240f), NoEvents),
        )
        try {
            fun redraw() {
                tick.intValue++
                turn(0.5)
            }
            repeat(4) { redraw() }
            GC.collect()
            GC.collect()
            val empty = footprint()
            garbage = List(GARBAGE_OBJECTS) { ByteArray(GARBAGE_BYTES) }
            val full = footprint()
            assertTrue(full - empty > 24 * MIB, "the garbage took ${mib(full - empty)} MiB, too little to judge by")
            garbage = null

            val epoch = epoch()
            val framesFrom = frames
            val started = TimeSource.Monotonic.markNow()
            val course = ArrayList<String>()
            while (started.elapsedNow().inWholeSeconds < REDRAW_SECONDS) {
                redraw()
                val second = started.elapsedNow().inWholeSeconds
                if (second % 5 == 0L && course.size <= second / 5) course += "${second}s=${mib(footprint())}"
            }
            val byItself = footprint()
            val collections = epoch() - epoch
            val drawn = frames - framesFrom
            val held = measureTime { trimRendererHeap() }
            val trimmed = footprint()
            println(
                "redrawing heap, MiB: empty=${mib(empty)} full=${mib(full)} redrawing=$course by_itself=${mib(byItself)} " +
                    "after_a_trim=${mib(trimmed)} trim_held_ms=${held.inWholeMicroseconds / 1000.0} " +
                    "collections=$collections frames=$drawn",
            )
            assertTrue(drawn >= REDRAW_SECONDS, "$drawn frames in $REDRAW_SECONDS s: the window did not keep redrawing")
            assertEquals(0, idleTrims, "the idle trim ran, so this does not show what happens without it")
            assertTrue(
                byItself - empty < (full - empty) / 4,
                "${mib(byItself - empty)} of ${mib(full - empty)} MiB were still held after $REDRAW_SECONDS s of redrawing " +
                    "($collections collections), and a trim left ${mib(trimmed - empty)}",
            )
        } finally {
            garbage = null
            trimmer.cancel()
            opened.close()
        }
    }

    /**
     * An hour of a screen that takes a sample every three seconds, drawn as fast as it goes:
     * three pictures are let go and registered again, and twelve texts change. What a collection
     * leaves may not grow from the 200th sample to the 1,200th.
     *
     * Only the Kotlin heap is judged. Skia's memory shares the system's allocator with everything
     * else in the process, so what is in use there is printed.
     */
    @Test
    fun nfr3_an_hour_of_samples_leaves_nothing_behind() {
        NSApplication.sharedApplication()
        val connection = FakeHostConnection(monitor())
        val host = ComposeRustHost(connection)
        host.start(FrameRequestSource())
        var shown: MacosWindow? = null
        var drawn = 0
        var pixels = 0 to 0
        val backend = MacosWindowBackend(scene = { _, window, _, _ ->
            shown = window
            val previous = window.onFrameDrawn
            window.onFrameDrawn = { width, height ->
                previous?.invoke(width, height)
                drawn++
                pixels = width to height
            }
            { ComposeRustContent(host) }
        })
        val opened = assertNotNull(
            backend.open(PlatformWindowConfig(nodeId = 0, title = "samples", width = 420f, height = 360f), NoEvents),
        )
        try {
            var turns = 0
            while (drawn < 2 && turns++ < 400) {
                backend.requestFrameAll()
                turn(0.005)
            }
            assertTrue(drawn >= 2, "the window drew $drawn frames")
            val window = assertNotNull(shown)
            val scene = assertNotNull(window.host, "the window has no scene")
            val scale = window.window.backingScaleFactor.toFloat()
            val (width, height) = pixels
            val bounds = Rect.makeWH(width.toFloat(), height.toFloat())
            val live = ArrayList<Long>()
            val native = ArrayList<Long>()
            for (sample in 1..SAMPLES) {
                connection.scheduleFrame(sample(sample))
                host.renderFrame(sample * 16_000_000L)
                Snapshot.sendApplyNotifications()
                val recorder = PictureRecorder()
                scene.renderTo(recorder.beginRecording(bounds), width, height, scale)
                recorder.finishRecordingAsPicture().close()
                recorder.close()
                turn(0.001)
                if (sample % JUDGED_EVERY == 0) {
                    GC.collect()
                    GC.collect()
                    live += liveBytes()
                    native += mallocInUse()
                }
            }
            val grown = live.last() - live.first()
            println(
                "samples every $JUDGED_EVERY: kotlin_live_kib=${live.map { it / 1024 }} " +
                    "malloc_in_use_kib=${native.map { it / 1024 }} " +
                    "kotlin_bytes_per_sample=${grown / (SAMPLES - JUDGED_EVERY)} " +
                    "malloc_bytes_per_sample=${(native.last() - native.first()) / (SAMPLES - JUDGED_EVERY)}",
            )
            assertTrue(
                grown < GROWTH_LIMIT,
                "$grown bytes more were alive after $SAMPLES samples than after $JUDGED_EVERY: " +
                    "${grown / (SAMPLES - JUDGED_EVERY)} bytes of every sample are kept",
            )
        } finally {
            opened.close()
            turn(0.05)
        }
    }

    private fun monitor(): List<Mutation> = buildList {
        add(Mutation.Create(PAGE, WidgetKind.Column))
        add(Mutation.SetModifier(PAGE, 0, ProtocolModifier.FillMaxWidth))
        add(Mutation.Insert(0, PAGE, -1))
        for (at in 0 until PICTURES) {
            add(Mutation.RegisterAsset(asset(0, at), PNG, ImageFixtures.PNG))
            add(Mutation.Create(FIRST_PICTURE + at, WidgetKind.Image))
            add(Mutation.SetModifier(FIRST_PICTURE + at, 0, ProtocolModifier.Size(16f, 16f)))
            add(Mutation.SetProp(FIRST_PICTURE + at, PropertyKind.Asset, PropertyValue.Integer(asset(0, at).toLong())))
            add(Mutation.Insert(PAGE, FIRST_PICTURE + at, -1))
        }
        for (at in 0 until TEXTS) {
            add(Mutation.Create(FIRST_TEXT + at, WidgetKind.Text))
            add(Mutation.SetProp(FIRST_TEXT + at, PropertyKind.Text, PropertyValue.Text("value $at")))
            add(Mutation.Insert(PAGE, FIRST_TEXT + at, -1))
        }
    }

    /** One sample: every picture under a new id, the old one let go, and every text another number. */
    private fun sample(number: Int): List<Mutation> = buildList {
        for (at in 0 until PICTURES) {
            add(Mutation.RegisterAsset(asset(number, at), PNG, ImageFixtures.PNG))
            add(Mutation.SetProp(FIRST_PICTURE + at, PropertyKind.Asset, PropertyValue.Integer(asset(number, at).toLong())))
            add(Mutation.ReleaseAsset(asset(number - 1, at)))
        }
        for (at in 0 until TEXTS) {
            val value = (number * 7919 + at * 104729) % 100_000
            add(Mutation.SetProp(FIRST_TEXT + at, PropertyKind.Text, PropertyValue.Text("value $at ${value / 100}.${value % 100} MB")))
        }
    }

    private fun asset(sample: Int, at: Int): Int = FIRST_ASSET + sample * PICTURES + at

    private fun turn(seconds: Double) =
        NSRunLoop.mainRunLoop.runUntilDate(NSDate.dateWithTimeIntervalSinceNow(seconds))

    private fun epoch(): Long = GC.lastGCInfo?.epoch ?: 0L

    private fun liveBytes(): Long =
        assertNotNull(GC.lastGCInfo, "no collection ran").memoryUsageAfter.values.sumOf { it.totalObjectsSizeBytes }

    private fun mib(bytes: Long): Double = bytes * 10 / MIB / 10.0

    /** What the system counts as this process's memory. */
    private fun footprint(): Long = memScoped {
        val info = alloc<platform.darwin.task_vm_info_data_t>()
        val count = alloc<platform.darwin.mach_msg_type_number_tVar>()
        count.value = (sizeOf<platform.darwin.task_vm_info_data_t>() / 4).toUInt()
        // 22 is TASK_VM_INFO.
        val answer = platform.darwin.task_info(platform.darwin.mach_task_self_, 22u, info.ptr.reinterpret(), count.ptr)
        assertEquals(0, answer, "the system did not say how much memory the process uses")
        info.phys_footprint.toLong()
    }

    /**
     * The bytes the process has from malloc and not given back. `malloc_statistics_t` is a 32-bit
     * count, which the next field's alignment makes 8 bytes, and three sizes, the first in use.
     */
    private fun mallocInUse(): Long = memScoped {
        val statistics = assertNotNull(hostSymbol("malloc_zone_statistics"), "the system has no malloc_zone_statistics")
            .reinterpret<CFunction<(CPointer<ByteVar>?, CPointer<LongVar>?) -> Unit>>()
        val answer = allocArray<LongVar>(4)
        statistics(null, answer)
        answer[1]
    }

    private object NoEvents : PlatformWindowListener {
        override fun onCloseRequested() {}
        override fun onFocusChanged(focused: Boolean) {}
        override fun onMoved(bounds: ScreenBounds) {}
        override fun onFollowEnded(cancelled: Boolean) {}
    }

    private companion object {
        const val MIB = 1024L * 1024L

        /** 32 MiB in objects small enough to share pages, as a screen's are. */
        const val GARBAGE_OBJECTS = 32 * 1024
        const val GARBAGE_BYTES = 1024

        /** Twice the 20 seconds within which the collector's own timer runs, and a little. */
        const val REDRAW_SECONDS = 45

        const val SAMPLES = 1_200
        const val JUDGED_EVERY = 200

        /** A quarter of a KiB for each of the 1,000 samples judged. */
        const val GROWTH_LIMIT = 256L * 1024L

        const val PNG = 1
        const val PAGE = 1
        const val PICTURES = 3
        const val FIRST_PICTURE = 10
        const val TEXTS = 12
        const val FIRST_TEXT = 20
        const val FIRST_ASSET = 1_000
    }
}
