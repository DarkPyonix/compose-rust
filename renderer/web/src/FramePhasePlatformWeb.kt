package dev.darkpyonix.composerust.runtime

/** The browser has no thread CPU clock, so a web frame's CPU time is 0. */
internal fun framePhaseThreadCpuNanos(): Long = 0L

/**
 * The ring in an array. The Host reads the web renderer's ring in the one memory both modules
 * share, which needs an allocation there that outlives a call; until the handshake names one,
 * nothing reads it.
 */
internal fun allocateFramePhaseRing(bytes: Int): FramePhaseRingMemory = ArrayRingMemory(bytes)
