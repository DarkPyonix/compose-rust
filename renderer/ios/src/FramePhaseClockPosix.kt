package dev.darkpyonix.composerust.runtime

import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.nativeHeap
import kotlinx.cinterop.ptr
import platform.posix.CLOCK_THREAD_CPUTIME_ID
import platform.posix.clock_gettime
import platform.posix.timespec

// Kept for the life of the process, so reading the clock allocates nothing.
private val cpuTime: timespec = nativeHeap.alloc()

/** UI thread CPU time, nanoseconds, from the thread CPU clock (macOS, iOS and Linux alike). */
internal fun framePhaseThreadCpuNanos(): Long {
    clock_gettime(CLOCK_THREAD_CPUTIME_ID.convert(), cpuTime.ptr)
    return cpuTime.tv_sec.convert<Long>() * 1_000_000_000L + cpuTime.tv_nsec.convert<Long>()
}
