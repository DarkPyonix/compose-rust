package dev.darkpyonix.composerust.runtime

import java.lang.management.ManagementFactory
import org.graalvm.nativeimage.UnmanagedMemory
import org.graalvm.word.Pointer

// The frame-phase clock and ring on the JVM: the native image and the development shell.

private val threads = ManagementFactory.getThreadMXBean()

/** UI thread CPU time, nanoseconds. */
internal fun framePhaseThreadCpuNanos(): Long = threads.currentThreadCpuTime

/**
 * The ring in unmanaged memory in a native image, where the Host reads it by address. The
 * development shell keeps it in an array: no Host reads it there. The image is told apart by
 * the property the image builder sets, which needs nothing from the image API on the JVM.
 */
internal fun allocateFramePhaseRing(bytes: Int): FramePhaseRingMemory =
    if (System.getProperty("org.graalvm.nativeimage.imagecode") != null) UnmanagedRingMemory(bytes) else ArrayRingMemory(bytes)

private class UnmanagedRingMemory(bytes: Int) : FramePhaseRingMemory {
    private val base: Pointer = UnmanagedMemory.calloc(bytes)
    override val address: Long get() = base.rawValue()
    override fun putLong(at: Int, value: Long) = base.writeLong(at, value)
    override fun putInt(at: Int, value: Int) = base.writeInt(at, value)
    override fun getLong(at: Int): Long = base.readLong(at)
    override fun getInt(at: Int): Int = base.readInt(at)
}
