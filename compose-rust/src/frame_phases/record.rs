//! The frame-phase record and the header of the ring that holds them, as bytes.
//!
//! Written by hand to the layout the renderer writes. When the schema's codegen emits
//! these records, the generated `FramePhaseRecord` takes this file's place, under the same
//! names, so nothing that uses them changes.

/// Bytes in one record. Fixed: the renderer and the Host both index the ring by it.
pub const FRAME_PHASE_RECORD_SIZE: usize = 80;

/// Bytes before the first record: `written: u64`, `capacity: u32`, `record_size: u32`.
pub const FRAME_PHASE_RING_HEADER_SIZE: usize = 16;

/// One frame of one window, as the renderer recorded it. Little endian, 80 bytes: three
/// `u64`s, twelve `u32`s, and `reserved`, eight bytes written as zero.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct FramePhaseRecord {
    /// The window's clock tick number.
    pub frame: u64,
    /// Monotonic time at the clock tick callback's entry.
    pub start_nanos: u64,
    /// UI thread CPU time over the whole frame.
    pub cpu_nanos: u64,
    /// The Window node ID, 0 for a single-window application.
    pub window_id: u32,
    /// `render_frame` and `dispatch_event` calls added to this frame.
    pub host_calls: u32,
    /// `measure` calls in this frame.
    pub measure_calls: u32,
    /// Mutations applied in this frame.
    pub mutations: u32,
    /// Exclusive time of each phase, in nanoseconds.
    pub host_nanos: u32,
    pub apply_nanos: u32,
    pub measure_nanos: u32,
    pub compose_nanos: u32,
    pub layout_nanos: u32,
    pub draw_nanos: u32,
    pub present_nanos: u32,
    /// bit 0 resize draw, bit 1 fallback clock, bit 2 Android FrameMetrics; bits 8 to 14
    /// mark host, apply, measure, compose, layout, draw and present as not measured.
    pub flags: u32,
    /// The last eight bytes of the record, written as zero.
    pub reserved: [u8; 8],
}

impl FramePhaseRecord {
    /// Writes the record in the ring's layout.
    pub fn encode(&self, out: &mut [u8; FRAME_PHASE_RECORD_SIZE]) {
        out[0..8].copy_from_slice(&self.frame.to_le_bytes());
        out[8..16].copy_from_slice(&self.start_nanos.to_le_bytes());
        out[16..24].copy_from_slice(&self.cpu_nanos.to_le_bytes());
        let words = [
            self.window_id,
            self.host_calls,
            self.measure_calls,
            self.mutations,
            self.host_nanos,
            self.apply_nanos,
            self.measure_nanos,
            self.compose_nanos,
            self.layout_nanos,
            self.draw_nanos,
            self.present_nanos,
            self.flags,
        ];
        for (index, word) in words.iter().enumerate() {
            let at = 24 + index * 4;
            out[at..at + 4].copy_from_slice(&word.to_le_bytes());
        }
        out[72..80].copy_from_slice(&self.reserved);
    }

    /// Reads a record written in the ring's layout.
    pub fn decode(bytes: &[u8; FRAME_PHASE_RECORD_SIZE]) -> Self {
        let u64_at = |at: usize| {
            let mut word = [0u8; 8];
            word.copy_from_slice(&bytes[at..at + 8]);
            u64::from_le_bytes(word)
        };
        let u32_at = |index: usize| {
            let at = 24 + index * 4;
            let mut word = [0u8; 4];
            word.copy_from_slice(&bytes[at..at + 4]);
            u32::from_le_bytes(word)
        };
        Self {
            frame: u64_at(0),
            start_nanos: u64_at(8),
            cpu_nanos: u64_at(16),
            window_id: u32_at(0),
            host_calls: u32_at(1),
            measure_calls: u32_at(2),
            mutations: u32_at(3),
            host_nanos: u32_at(4),
            apply_nanos: u32_at(5),
            measure_nanos: u32_at(6),
            compose_nanos: u32_at(7),
            layout_nanos: u32_at(8),
            draw_nanos: u32_at(9),
            present_nanos: u32_at(10),
            flags: u32_at(11),
            reserved: bytes[72..80].try_into().unwrap_or([0; 8]),
        }
    }

    /// The exclusive nanoseconds of phase `index`, in the order host, apply, measure,
    /// compose, layout, draw, present.
    pub(crate) fn phase_nanos(&self, index: usize) -> u32 {
        [
            self.host_nanos,
            self.apply_nanos,
            self.measure_nanos,
            self.compose_nanos,
            self.layout_nanos,
            self.draw_nanos,
            self.present_nanos,
        ][index]
    }
}
