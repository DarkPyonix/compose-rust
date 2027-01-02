@file:OptIn(
    kotlin.native.runtime.NativeRuntimeApi::class,
    kotlinx.cinterop.ExperimentalForeignApi::class,
)

package dev.darkpyonix.composerust.ui.platform

import java.lang.System
import kotlin.native.runtime.GC
import kotlinx.cinterop.toKString
import org.jetbrains.skia.DirectContext
import org.jetbrains.skia.Graphics
import org.thisisthepy.compose.window.windows.Win32Loop

/** What a memory report lets go of, one thing at a time. */
internal enum class MemoryHolder(val label: String) {
    GpuCache("skia-gpu-cache"),
    FontCache("skia-font-cache"),
    PictureCache("skia-picture-cache"),
    KotlinHeap("kotlin-heap"),

    /** What the Kotlin objects collected above held outside the Kotlin heap is let go of a moment later. */
    KotlinHeapAgain("kotlin-heap-again"),
}

/**
 * Says who in this process holds its memory, asked for with DXC_METRICS=memory.
 *
 * A line every ten seconds has what Skia's caches and the Kotlin heap count for themselves,
 * beside the line the window prints of the whole process. With DXC_MEMORY_RELEASE_AT set to a
 * number of seconds, the report then lets go of one holder after another, [BETWEEN_MILLIS]
 * apart, and prints both lines after each, so that the difference between two lines is what
 * that holder kept. An application that is not being measured never does any of it.
 */
internal class MemoryReport(
    private val releaseAtSeconds: Long?,
    private val elapsedMillis: () -> Long,
    private val say: (String) -> Unit,
    private val release: (MemoryHolder) -> Unit,
) {
    private var nextLine = 0L
    private var released = 0
    private var nextRelease = (releaseAtSeconds ?: 0L) * 1_000L

    /** One turn of the window's loop. */
    fun turn() {
        val now = elapsedMillis()
        val releasing = releaseAtSeconds != null && now >= nextRelease
        if (releasing && released <= MemoryHolder.entries.size) {
            if (released == 0) {
                say("before-release")
            } else {
                val holder = MemoryHolder.entries[released - 1]
                release(holder)
                say("released-${holder.label}")
            }
            released++
            nextRelease = now + BETWEEN_MILLIS
        } else if (now >= nextLine) {
            say("at-${now / 1_000L}s")
            nextLine = now + LINE_MILLIS
        }
    }

    companion object {
        private const val LINE_MILLIS = 10_000L
        private const val BETWEEN_MILLIS = 2_000L

        /** The report of a window that draws with [context], or null when none was asked for. */
        fun ofProcess(context: DirectContext): MemoryReport? {
            if (platform.posix.getenv("DXC_METRICS")?.toKString() != "memory") return null
            val started = kotlin.time.TimeSource.Monotonic.markNow()
            return MemoryReport(
                releaseAtSeconds = platform.posix.getenv("DXC_MEMORY_RELEASE_AT")?.toKString()?.toLongOrNull(),
                elapsedMillis = { started.elapsedNow().inWholeMilliseconds },
                say = { where ->
                    System.err.println("compose-rust: memory-holders $where ${held(context)}")
                    Win32Loop.reportMetrics(where)
                },
                release = { holder -> letGo(holder, context) },
            )
        }

        private fun held(context: DirectContext): String {
            val heap = GC.lastGCInfo?.memoryUsageAfter?.values?.sumOf { it.totalObjectsSizeBytes } ?: -1L
            return "kotlin_live_kb=${heap / 1_024} skia_font_kb=${Graphics.fontCacheUsed / 1_024} " +
                "skia_picture_kb=${Graphics.resourceCacheTotalUsed / 1_024} " +
                "skia_gpu_limit_kb=${context.resourceCacheLimit / 1_024}"
        }

        private fun letGo(holder: MemoryHolder, context: DirectContext) {
            when (holder) {
                MemoryHolder.GpuCache -> {
                    val limit = context.resourceCacheLimit
                    context.resourceCacheLimit = 0L
                    // The graphics device lets go of a resource once its last use has ended.
                    context.submit(syncCpu = true)
                    context.resourceCacheLimit = limit
                }
                MemoryHolder.FontCache -> Graphics.purgeFontCache()
                MemoryHolder.PictureCache -> Graphics.purgeResourceCache()
                MemoryHolder.KotlinHeap, MemoryHolder.KotlinHeapAgain -> GC.collect()
            }
        }
    }
}
