package dev.darkpyonix.composerust.runtime

import java.lang.management.ManagementFactory
import org.graalvm.nativeimage.UnmanagedMemory
import org.graalvm.word.Pointer
import org.graalvm.word.WordFactory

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

/**
 * The ring in unmanaged memory. A word (a `Pointer`) cannot be a field of an object in a native
 * image, so the address is kept as a number and made a pointer again where it is used; the
 * conversion is free there.
 */
private class UnmanagedRingMemory(bytes: Int) : FramePhaseRingMemory {
    override val address: Long = allocate(bytes)

    override fun putLong(at: Int, value: Long) = WordFactory.pointer<Pointer>(address).writeLong(at, value)
    override fun putInt(at: Int, value: Int) = WordFactory.pointer<Pointer>(address).writeInt(at, value)
    override fun getLong(at: Int): Long = WordFactory.pointer<Pointer>(address).readLong(at)
    override fun getInt(at: Int): Int = WordFactory.pointer<Pointer>(address).readInt(at)

    private companion object {
        fun allocate(bytes: Int): Long = UnmanagedMemory.calloc<Pointer>(bytes).rawValue()
    }
}
