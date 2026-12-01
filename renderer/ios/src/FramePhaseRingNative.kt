package dev.darkpyonix.composerust.runtime

import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.LongVar
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.nativeHeap
import kotlinx.cinterop.plus
import kotlinx.cinterop.pointed
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.set
import kotlinx.cinterop.toLong
import kotlinx.cinterop.value

/** The ring on Kotlin/Native: on the native heap, once, where the Host reads it by address. */
internal fun allocateFramePhaseRing(bytes: Int): FramePhaseRingMemory = NativeRingMemory(bytes)

private class NativeRingMemory(bytes: Int) : FramePhaseRingMemory {
    private val base: CPointer<ByteVar> = nativeHeap.allocArray<ByteVar>(bytes).also { memory ->
        for (index in 0 until bytes) memory[index] = 0
    }

    override val address: Long get() = base.toLong()

    override fun putLong(at: Int, value: Long) {
        (base + at)!!.reinterpret<LongVar>().pointed.value = value
    }

    override fun putInt(at: Int, value: Int) {
        (base + at)!!.reinterpret<IntVar>().pointed.value = value
    }

    override fun getLong(at: Int): Long = (base + at)!!.reinterpret<LongVar>().pointed.value

    override fun getInt(at: Int): Int = (base + at)!!.reinterpret<IntVar>().pointed.value
}
