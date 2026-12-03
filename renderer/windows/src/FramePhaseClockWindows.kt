package dev.darkpyonix.composerust.runtime

import kotlinx.cinterop.allocArray
import kotlinx.cinterop.get
import kotlinx.cinterop.nativeHeap
import kotlinx.cinterop.ptr
import platform.windows.FILETIME
import platform.windows.GetCurrentThread
import platform.windows.GetThreadTimes

// Creation, exit, kernel and user time, kept for the life of the process.
private val times = nativeHeap.allocArray<FILETIME>(4)

/** UI thread CPU time, nanoseconds: kernel plus user time, which Windows counts in 100ns. */
internal fun framePhaseThreadCpuNanos(): Long {
    GetThreadTimes(GetCurrentThread(), times[0].ptr, times[1].ptr, times[2].ptr, times[3].ptr)
    val kernel = (times[2].dwHighDateTime.toLong() shl 32) or times[2].dwLowDateTime.toLong()
    val user = (times[3].dwHighDateTime.toLong() shl 32) or times[3].dwLowDateTime.toLong()
    return (kernel + user) * 100L
}
