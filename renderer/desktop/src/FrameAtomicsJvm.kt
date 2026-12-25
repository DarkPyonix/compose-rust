package dev.darkpyonix.composerust.ui.platform

import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

// The frame loop's atomics on the JVM: the native image, the development shell, and Android,
// which links this file. They are java.util.concurrent's, because an Android application
// compiles the renderer with its own Gradle build and whatever Kotlin that build uses, which
// may be older than the Kotlin that brought kotlin.concurrent.atomics. Each one is made once,
// with what owns it; reading and changing it allocates nothing.

/** A number several threads read and change. */
internal class FrameAtomicLong(initial: Long) {
    private val value = AtomicLong(initial)

    fun load(): Long = value.get()

    fun store(new: Long) = value.set(new)

    fun compareAndSet(expected: Long, new: Long): Boolean = value.compareAndSet(expected, new)

    /** Adds one and gives the new value. */
    fun incrementAndGet(): Long = value.incrementAndGet()
}

/** A reference several threads read and change, compared by identity. */
internal class FrameAtomicReference<T>(initial: T) {
    private val value = AtomicReference(initial)

    fun load(): T = value.get()

    fun store(new: T) = value.set(new)

    fun compareAndSet(expected: T, new: T): Boolean = value.compareAndSet(expected, new)

    /** Sets [new] and gives what was there. */
    fun exchange(new: T): T = value.getAndSet(new)
}
