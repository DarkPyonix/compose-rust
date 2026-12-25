package dev.darkpyonix.composerust.ui.platform

// The frame loop's atomics in the browser. Kotlin/Wasm runs on one thread, so nothing else
// can change a value between a read and a write, and plain fields are enough.

/** A number the frame loop reads and changes. */
internal class FrameAtomicLong(initial: Long) {
    private var value = initial

    fun load(): Long = value

    fun store(new: Long) {
        value = new
    }

    fun compareAndSet(expected: Long, new: Long): Boolean {
        if (value != expected) return false
        value = new
        return true
    }

    /** Adds one and gives the new value. */
    fun incrementAndGet(): Long {
        value += 1
        return value
    }
}

/** A reference the frame loop reads and changes, compared by identity. */
internal class FrameAtomicReference<T>(initial: T) {
    private var value = initial

    fun load(): T = value

    fun store(new: T) {
        value = new
    }

    fun compareAndSet(expected: T, new: T): Boolean {
        if (value !== expected) return false
        value = new
        return true
    }

    /** Sets [new] and gives what was there. */
    fun exchange(new: T): T {
        val old = value
        value = new
        return old
    }
}
