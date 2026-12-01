@file:OptIn(kotlin.native.runtime.NativeRuntimeApi::class, kotlin.ExperimentalStdlibApi::class)

package dev.darkpyonix.composerust.ui.platform

import kotlin.native.runtime.GC

/*
 * The one file that reads and steers the Kotlin/Native collector to count the bytes a span
 * of frames allocates. `kotlin.native.runtime.GC` is an experimental API, so everything
 * that touches it for this measurement is here and nowhere else.
 *
 * The runtime has no per-thread allocation counter. What it has is the heap in use before
 * and after each collection. So a span starts with a collection, which leaves the heap at
 * what is live, and the collector is told not to run by itself until the span ends; the
 * collection that ends it reports, as its heap in use before collecting, what was live at
 * the start plus everything allocated since. Every thread's allocation is in that number,
 * which is why a measured scene runs no worker threads of its own.
 */

/** How large the heap may grow during a span before the collector runs by itself. */
private const val SPAN_HEAP_BYTES = 4L * 1024 * 1024 * 1024

/** A span's result: the bytes allocated, and whether no collection ran inside it. */
internal class AllocationSpan(val bytes: Long, val valid: Boolean, val collections: Long)

/** Counts the bytes allocated between [begin] and [end]. One span at a time. */
internal class AllocationCounter {
    private var liveAtStart = 0L
    private var epochAtStart = 0L
    private var autotune = true
    private var targetHeap = 0L

    /** Collects, notes what is live, and keeps the collector from running until [end]. */
    fun begin() {
        autotune = GC.autotune
        targetHeap = GC.targetHeapBytes
        GC.collect()
        val info = GC.lastGCInfo
        liveAtStart = info?.memoryUsageAfter?.values?.sumOf { it.totalObjectsSizeBytes } ?: 0L
        epochAtStart = info?.epoch ?: 0L
        GC.autotune = false
        GC.targetHeapBytes = SPAN_HEAP_BYTES
    }

    /**
     * Collects and returns what the span allocated. The span is not valid when a collection
     * ran inside it: the epoch moves by one for the closing collection and may move by one
     * more for a collection already under way at the start, and anything beyond that means
     * the heap in use was cut down part way through.
     */
    fun end(): AllocationSpan {
        GC.collect()
        val info = GC.lastGCInfo
        GC.targetHeapBytes = targetHeap
        GC.autotune = autotune
        if (info == null) return AllocationSpan(-1L, valid = false, collections = -1L)
        val before = info.memoryUsageBefore.values.sumOf { it.totalObjectsSizeBytes }
        val collections = info.epoch - epochAtStart
        return AllocationSpan(before - liveAtStart, valid = collections <= 2, collections = collections)
    }
}
