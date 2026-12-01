package dev.darkpyonix.composerust.protocol

import dev.darkpyonix.composerust.runtime.FramePhase

// The frame-phase record, written by hand to the layout the Host reads. When the schema's
// codegen emits it, the generated record takes this file's place under the same names.

/** Bytes in one record. */
internal const val FRAME_PHASE_RECORD_SIZE = 80

/** Bytes before the first record: `written: u64`, `capacity: u32`, `record_size: u32`. */
internal const val FRAME_PHASE_RING_HEADER_SIZE = 16

/** Records the renderer's ring holds: about 8.5 seconds at 120Hz. */
internal const val FRAME_PHASE_RING_CAPACITY = 1024

/**
 * One frame of one window. Little endian, 80 bytes: `frame`, `startNanos` and `cpuNanos` as
 * u64, the twelve fields after them as u32 (read here as `Int`, the same bits), and
 * `reserved`, eight bytes written as zero.
 */
internal data class FramePhaseRecord(
    val frame: Long,
    val startNanos: Long,
    val cpuNanos: Long,
    val windowId: Int,
    val hostCalls: Int,
    val measureCalls: Int,
    val mutations: Int,
    val hostNanos: Int,
    val applyNanos: Int,
    val measureNanos: Int,
    val composeNanos: Int,
    val layoutNanos: Int,
    val drawNanos: Int,
    val presentNanos: Int,
    val flags: Int,
    /** The record's last eight bytes, `reserved[8]`, written as zero: read here as one u64. */
    val reserved: Long = 0L,
) {
    /** The phase's exclusive nanoseconds, read as the unsigned value the Host reads. */
    fun phaseNanos(phase: FramePhase): Long = when (phase) {
        FramePhase.Host -> hostNanos
        FramePhase.Apply -> applyNanos
        FramePhase.Measure -> measureNanos
        FramePhase.Compose -> composeNanos
        FramePhase.Layout -> layoutNanos
        FramePhase.Draw -> drawNanos
        FramePhase.Present -> presentNanos
    }.toLong() and 0xFFFF_FFFFL

    companion object {
        /** Byte offset of each u32 field after the three u64s. */
        const val U32_FIELDS_AT = 24
    }
}
