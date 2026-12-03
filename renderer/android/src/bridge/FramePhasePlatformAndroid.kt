package dev.darkpyonix.composerust.runtime

import android.os.Debug
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** UI thread CPU time, nanoseconds. */
internal fun framePhaseThreadCpuNanos(): Long = Debug.threadCpuTimeNanos()

/**
 * The ring in a direct buffer, outside the managed heap, so native code can read it in
 * place. Its address is known to native code only (JNI's GetDirectBufferAddress), so
 * [FramePhaseRingMemory.address] is 0 here and the generated JNI shim names the buffer.
 */
internal fun allocateFramePhaseRing(bytes: Int): FramePhaseRingMemory = DirectBufferRingMemory(bytes)

internal class DirectBufferRingMemory(bytes: Int) : FramePhaseRingMemory {
    val buffer: ByteBuffer = ByteBuffer.allocateDirect(bytes).order(ByteOrder.LITTLE_ENDIAN)
    override val address: Long get() = 0L
    override fun putLong(at: Int, value: Long) { buffer.putLong(at, value) }
    override fun putInt(at: Int, value: Int) { buffer.putInt(at, value) }
    override fun getLong(at: Int): Long = buffer.getLong(at)
    override fun getInt(at: Int): Int = buffer.getInt(at)
}
