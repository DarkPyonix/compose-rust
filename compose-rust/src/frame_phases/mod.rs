//! How long each frame spent in each phase, as the renderer measured it.
//!
//! A renderer built with its `framePhases` feature owns a ring of fixed 80-byte records,
//! one per frame of one window, and names the ring's address when the Host starts. At the
//! start of every `render_frame` the Host copies the records that are new since the last
//! one into a ring of its own, the same size, and everything here reads that copy. The
//! renderer and the Host take turns on one thread, so the renderer's ring needs no lock;
//! the copy has one because the trace writer reads it from a worker thread.
//!
//! Nothing here allocates once it is running: both rings are fixed arrays, and handing a
//! record out is a copy onto the stack.
//!
//! A phase the platform cannot measure (the browser's compositor, for one) is `None` from
//! [`FramePhases::phase`], never zero: zero means it was measured and took no time.

mod record;
mod trace;

pub use record::{FRAME_PHASE_RECORD_SIZE, FRAME_PHASE_RING_HEADER_SIZE, FramePhaseRecord};

use std::sync::Mutex;
use std::sync::atomic::{AtomicBool, Ordering};
use std::time::Duration;

/// Records the Host keeps, the same count the renderer's ring holds.
const CAPACITY: usize = 1024;

const RESIZE_DRAW: u32 = 1 << 0;
const FALLBACK_CLOCK: u32 = 1 << 1;
const ANDROID_FRAME_METRICS: u32 = 1 << 2;
/// Bit `NOT_MEASURED_SHIFT + phase` is set when the phase was not measured.
const NOT_MEASURED_SHIFT: u32 = 8;

/// One phase of a frame. The phases do not overlap: time spent in a phase opened inside
/// another counts only for the inner one.
#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash)]
pub enum Phase {
    /// The Host's `render_frame` and `dispatch_event` calls, less the `measure` calls the
    /// Host made from inside them.
    Host,
    /// Decoding a returned batch and applying it in one snapshot transaction.
    Apply,
    /// The renderer answering the Host's `measure` calls.
    Measure,
    /// Recomposition, less the host, apply and measure time inside it.
    Compose,
    /// Measuring and placing the scene.
    Layout,
    /// Recording the scene's drawing and submitting it to the GPU.
    Draw,
    /// Handing the buffer to the display, which includes waiting for vsync where the
    /// platform's present call waits for it. Wall time, not CPU time.
    Present,
}

impl Phase {
    /// Every phase, in the order a frame runs them and the record stores them.
    pub const ALL: [Phase; 7] = [
        Phase::Host,
        Phase::Apply,
        Phase::Measure,
        Phase::Compose,
        Phase::Layout,
        Phase::Draw,
        Phase::Present,
    ];

    /// The lowercase name the trace file and the summary lines use.
    pub fn name(self) -> &'static str {
        match self {
            Phase::Host => "host",
            Phase::Apply => "apply",
            Phase::Measure => "measure",
            Phase::Compose => "compose",
            Phase::Layout => "layout",
            Phase::Draw => "draw",
            Phase::Present => "present",
        }
    }

    fn index(self) -> usize {
        self as usize
    }
}

/// One frame of one window.
#[derive(Clone, Copy, Debug, Default)]
pub struct FramePhases {
    /// The window's clock tick number.
    pub frame: u64,
    /// Monotonic time at the start of the frame, on the renderer's clock.
    pub start_nanos: u64,
    /// The Window node ID, 0 for a single-window application.
    pub window_id: u32,
    /// `render_frame` and `dispatch_event` calls counted into this frame.
    pub host_calls: u32,
    /// `measure` calls in this frame.
    pub measure_calls: u32,
    /// Mutations applied in this frame.
    pub mutations: u32,
    pub host: Duration,
    pub apply: Duration,
    pub measure: Duration,
    pub compose: Duration,
    pub layout: Duration,
    pub draw: Duration,
    pub present: Duration,
    /// UI thread CPU time over the whole frame, zero where the platform has no thread
    /// CPU clock (the web).
    pub cpu: Duration,
    /// Drawn because the platform asked for it during a resize.
    pub resize_draw: bool,
    /// Drawn by the fallback path while the display clock was stopped.
    pub fallback_clock: bool,
    /// Layout, draw and present come from Android's FrameMetrics.
    pub android_frame_metrics: bool,
    not_measured: u32,
}

impl FramePhases {
    /// The phase's time, or `None` when this platform could not measure it.
    pub fn phase(&self, phase: Phase) -> Option<Duration> {
        if self.not_measured & (1 << phase.index()) != 0 {
            return None;
        }
        Some(match phase {
            Phase::Host => self.host,
            Phase::Apply => self.apply,
            Phase::Measure => self.measure,
            Phase::Compose => self.compose,
            Phase::Layout => self.layout,
            Phase::Draw => self.draw,
            Phase::Present => self.present,
        })
    }

    fn from_record(record: &FramePhaseRecord) -> Self {
        let nanos = |value: u32| Duration::from_nanos(u64::from(value));
        Self {
            frame: record.frame,
            start_nanos: record.start_nanos,
            window_id: record.window_id,
            host_calls: record.host_calls,
            measure_calls: record.measure_calls,
            mutations: record.mutations,
            host: nanos(record.host_nanos),
            apply: nanos(record.apply_nanos),
            measure: nanos(record.measure_nanos),
            compose: nanos(record.compose_nanos),
            layout: nanos(record.layout_nanos),
            draw: nanos(record.draw_nanos),
            present: nanos(record.present_nanos),
            cpu: Duration::from_nanos(record.cpu_nanos),
            resize_draw: record.flags & RESIZE_DRAW != 0,
            fallback_clock: record.flags & FALLBACK_CLOCK != 0,
            android_frame_metrics: record.flags & ANDROID_FRAME_METRICS != 0,
            not_measured: (record.flags >> NOT_MEASURED_SHIFT) & 0x7f,
        }
    }
}

/// Whether the record marks phase `index` as not measured.
fn measured(record: &FramePhaseRecord, index: usize) -> bool {
    record.flags & (1 << (NOT_MEASURED_SHIFT + index as u32)) == 0
}

/// Per phase, the sum and the largest of every measured frame read so far.
#[derive(Clone, Copy, Debug, Default)]
pub struct PhaseTotals {
    /// Frames read.
    pub frames: u64,
    sums: [u64; 7],
    maxes: [u64; 7],
    measured: [u64; 7],
}

impl PhaseTotals {
    const EMPTY: Self = Self {
        frames: 0,
        sums: [0; 7],
        maxes: [0; 7],
        measured: [0; 7],
    };

    /// The phase's time summed over every frame that measured it.
    pub fn sum(&self, phase: Phase) -> Duration {
        Duration::from_nanos(self.sums[phase.index()])
    }

    /// The phase's longest time in one frame.
    pub fn max(&self, phase: Phase) -> Duration {
        Duration::from_nanos(self.maxes[phase.index()])
    }

    /// How many frames measured the phase.
    pub fn measured_frames(&self, phase: Phase) -> u64 {
        self.measured[phase.index()]
    }

    /// The phase's mean over the frames that measured it, `None` when none did.
    pub fn mean(&self, phase: Phase) -> Option<Duration> {
        let count = self.measured[phase.index()];
        (count > 0).then(|| Duration::from_nanos(self.sums[phase.index()] / count))
    }

    fn add(&mut self, record: &FramePhaseRecord) {
        self.frames += 1;
        for index in 0..7 {
            if measured(record, index) {
                let nanos = u64::from(record.phase_nanos(index));
                self.sums[index] += nanos;
                self.maxes[index] = self.maxes[index].max(nanos);
                self.measured[index] += 1;
            }
        }
    }
}

/// Where the renderer's ring is. An address in this process, which on the web is an
/// offset into the one memory both modules share.
#[derive(Clone, Copy)]
struct RendererRing {
    base: usize,
    capacity: u32,
}

impl RendererRing {
    fn written(self) -> u64 {
        // SAFETY: The renderer named this ring for the life of the Host and keeps the
        // header's sixteen bytes at `base`; the read is unaligned-safe.
        u64::from_le(unsafe { (self.base as *const u64).read_unaligned() })
    }

    fn header_u32(self, at: usize) -> u32 {
        // SAFETY: As in `written`, within the header.
        u32::from_le(unsafe { ((self.base + at) as *const u32).read_unaligned() })
    }

    fn record(self, index: u64) -> FramePhaseRecord {
        let slot = (index % u64::from(self.capacity)) as usize;
        let at = self.base + FRAME_PHASE_RING_HEADER_SIZE + slot * FRAME_PHASE_RECORD_SIZE;
        let mut bytes = [0u8; FRAME_PHASE_RECORD_SIZE];
        // SAFETY: `slot` is below the capacity the header states, so the record lies
        // inside the ring the renderer allocated.
        unsafe {
            std::ptr::copy_nonoverlapping(at as *const u8, bytes.as_mut_ptr(), bytes.len());
        }
        FramePhaseRecord::decode(&bytes)
    }
}

const EMPTY_RECORD: FramePhaseRecord = FramePhaseRecord {
    frame: 0,
    start_nanos: 0,
    cpu_nanos: 0,
    window_id: 0,
    host_calls: 0,
    measure_calls: 0,
    mutations: 0,
    host_nanos: 0,
    apply_nanos: 0,
    measure_nanos: 0,
    compose_nanos: 0,
    layout_nanos: 0,
    draw_nanos: 0,
    present_nanos: 0,
    flags: 0,
};

struct State {
    ring: Option<RendererRing>,
    /// The renderer's `written` when the Host last read it.
    seen: u64,
    /// The Host's copy, indexed by `copied` modulo its size.
    copy: [FramePhaseRecord; CAPACITY],
    copied: u64,
    /// The next copied record `drain` hands out.
    drained: u64,
    dropped: u64,
    totals: PhaseTotals,
}

static STATE: Mutex<State> = Mutex::new(State {
    ring: None,
    seen: 0,
    copy: [EMPTY_RECORD; CAPACITY],
    copied: 0,
    drained: 0,
    dropped: 0,
    totals: PhaseTotals::EMPTY,
});

fn state() -> std::sync::MutexGuard<'static, State> {
    STATE
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner())
}

static MISMATCH_REPORTED: AtomicBool = AtomicBool::new(false);

fn report_missing_ring(reason: &str) {
    if !MISMATCH_REPORTED.swap(true, Ordering::Relaxed) {
        eprintln!(
            "compose-rust: this program was built with frame-phases, but {reason}, so frame \
             phase timing reports nothing. Use a renderer built with its framePhases build \
             feature, which the development renderer assets have."
        );
    }
}

/// Takes up the ring the renderer named when the Host started: `ring_ptr` and
/// `ring_capacity` as the handshake carries them, 0 and 0 from a renderer built without
/// the feature. Starts the trace writer when `DXC_FRAME_PHASES_TRACE` is set.
pub(crate) fn attach(ring_ptr: u64, ring_capacity: u32) {
    let ring = (ring_ptr != 0 && ring_capacity != 0).then_some(RendererRing {
        base: ring_ptr as usize,
        capacity: ring_capacity,
    });
    let ring = match ring {
        None => {
            report_missing_ring("the renderer named no frame-phase ring when it started");
            None
        }
        Some(ring)
            if ring.header_u32(8) != ring_capacity
                || ring.header_u32(12) as usize != FRAME_PHASE_RECORD_SIZE =>
        {
            report_missing_ring(
                "the renderer's frame-phase ring has a layout this build does not read",
            );
            None
        }
        Some(ring) => Some(ring),
    };
    {
        let mut state = state();
        state.ring = ring;
        state.seen = ring.map_or(0, RendererRing::written);
    }
    trace::start();
}

/// Copies what the renderer wrote since the last frame into the Host's ring. Called on
/// the UI thread when `render_frame` starts, and once more at shutdown.
pub(crate) fn pull() {
    let mut state = state();
    let Some(ring) = state.ring else { return };
    let written = ring.written();
    if written < state.seen {
        // The renderer started its count again; read from the start of it.
        state.seen = 0;
    }
    let new = written - state.seen;
    let lost = new.saturating_sub(u64::from(ring.capacity));
    state.dropped += lost;
    for index in state.seen + lost..written {
        let record = ring.record(index);
        let slot = (state.copied % CAPACITY as u64) as usize;
        state.copy[slot] = record;
        state.copied += 1;
        state.totals.add(&record);
    }
    state.seen = written;
    let behind = state.copied - state.drained;
    if behind > CAPACITY as u64 {
        state.dropped += behind - CAPACITY as u64;
        state.drained = state.copied - CAPACITY as u64;
    }
}

/// Reads what is left, finishes the trace file, and lets go of the renderer's ring.
pub(crate) fn detach() {
    pull();
    trace::finish();
    state().ring = None;
}

/// Hands every frame record that arrived since the last call to `f`, oldest first.
/// Off the UI thread it reads the Host's copy as of the last frame. Does not allocate.
pub fn drain(mut f: impl FnMut(&FramePhases)) {
    loop {
        // One record at a time, so `f` runs without the lock and may call anything here.
        let next = {
            let mut state = state();
            if state.drained == state.copied {
                None
            } else {
                let record = state.copy[(state.drained % CAPACITY as u64) as usize];
                state.drained += 1;
                Some(FramePhases::from_record(&record))
            }
        };
        match next {
            Some(phases) => f(&phases),
            None => return,
        }
    }
}

/// Per phase, the sum, the largest and the count of every frame read so far. Does not
/// allocate.
pub fn totals() -> PhaseTotals {
    state().totals
}

/// Records lost because a ring went round before they were read.
pub fn dropped() -> u64 {
    state().dropped
}

/// Whether the renderer named a ring. False when it was built without `framePhases`.
pub fn available() -> bool {
    state().ring.is_some()
}

/// The copied records from `from` on, at most the Host ring's size, for the trace writer.
/// Returns the index after the last one given and how many were lost before `from` could
/// be read.
fn copy_since(from: u64, mut f: impl FnMut(&FramePhaseRecord)) -> (u64, u64) {
    let state = state();
    let oldest = state.copied.saturating_sub(CAPACITY as u64);
    let start = from.max(oldest);
    for index in start..state.copied {
        f(&state.copy[(index % CAPACITY as u64) as usize]);
    }
    (state.copied, start - from)
}
