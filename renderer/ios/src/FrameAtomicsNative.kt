@file:OptIn(ExperimentalAtomicApi::class)

package dev.darkpyonix.composerust.ui.platform

import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

// The frame loop's atomics on Kotlin/Native, which has no java.util.concurrent. The native
// renderers are compiled with the repository's own Kotlin, so kotlin.concurrent.atomics is
// there. Each one is made once, with what owns it; reading and changing it allocates nothing.

/** A number several threads read and change. */
internal class FrameAtomicLong(initial: Long) {
    private val value = AtomicLong(initial)

    fun load(): Long = value.load()

    fun store(new: Long) = value.store(new)

    fun compareAndSet(expected: Long, new: Long): Boolean = value.compareAndSet(expected, new)

    /** Adds one and gives the new value, through `load` and `compareAndSet` alone. */
    fun incrementAndGet(): Long {
        while (true) {
            val old = value.load()
            if (value.compareAndSet(old, old + 1)) return old + 1
        }
    }
}

/** A reference several threads read and change, compared by identity. */
internal class FrameAtomicReference<T>(initial: T) {
    private val value = AtomicReference(initial)

    fun load(): T = value.load()

    fun store(new: T) = value.store(new)

    fun compareAndSet(expected: T, new: T): Boolean = value.compareAndSet(expected, new)

    /** Sets [new] and gives what was there. */
    fun exchange(new: T): T = value.exchange(new)
}
