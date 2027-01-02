//! How long each frame spent in each phase, as the renderer measured it.
//!
//! A renderer built with its `framePhases` feature owns a ring of fixed 80-byte records,
//! one per frame of one window, and names the ring's address when the Host starts. At the
//! start of every `render_frame` the Host copies the records that are new since the last
//! one into a ring of its own, the same size, on the UI thread, and [`drain`] and
//! [`totals`] read that copy there. The renderer and the Host take turns on one thread, so
//! nothing here takes a lock. When a trace file is being written, the same records go to
//! the trace worker through a fixed single-producer, single-consumer queue: one atomic
//! index on each side, and a record that finds the queue full is counted in [`dropped`].
//!
//! Nothing here allocates once it is running: the rings and the queue are fixed arrays, and
//! handing a record out is a copy onto the stack.
//!
//! A phase the platform cannot measure (the browser's compositor, for one) is `None` from
//! [`FramePhases::phase`], never zero: zero means it was measured and took no time.

mod record;
mod trace;

pub use record::{FRAME_PHASE_RECORD_SIZE, FRAME_PHASE_RING_HEADER_SIZE, FramePhaseRecord};

use std::cell::{RefCell, UnsafeCell};
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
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
    reserved: [0; 8],
};

/// What the UI thread keeps: where the renderer's ring is, and its own copy of it.
struct State {
    ring: Option<RendererRing>,
    /// The renderer's `written` when the Host last read it.
    seen: u64,
    /// The Host's copy, indexed by `copied` modulo its size.
    copy: [FramePhaseRecord; CAPACITY],
    copied: u64,
    /// The next copied record `drain` hands out.
    drained: u64,
    totals: PhaseTotals,
}

thread_local! {
    // The Host's thread, which is the renderer's UI thread. Const-initialised, so the first
    // use allocates nothing either.
    static STATE: RefCell<State> = const {
        RefCell::new(State {
            ring: None,
            seen: 0,
            copy: [EMPTY_RECORD; CAPACITY],
            copied: 0,
            drained: 0,
            totals: PhaseTotals::EMPTY,
        })
    };
}

fn with_state<R>(f: impl FnOnce(&mut State) -> R) -> R {
    STATE.with(|state| f(&mut state.borrow_mut()))
}

/// Records lost: a ring went round before they were read, or the trace queue was full.
static DROPPED: AtomicU64 = AtomicU64::new(0);

/// A fixed queue from one producer thread to one consumer thread. The producer owns `head`
/// and the consumer `tail`; each publishes its index with Release and reads the other's with
/// Acquire, so a slot is written before the consumer can see it and read before the
/// producer can reuse it. No lock, and no allocation: the slots are a fixed array.
pub(crate) struct Spsc<const N: usize> {
    slots: [UnsafeCell<FramePhaseRecord>; N],
    head: AtomicU64,
    tail: AtomicU64,
}

// SAFETY: A slot is written only by the producer while it is outside [tail, head), and read
// only by the consumer while it is inside; the Acquire/Release pair on the indices orders
// the two. Used with one producer and one consumer only.
unsafe impl<const N: usize> Sync for Spsc<N> {}

impl<const N: usize> Spsc<N> {
    pub(crate) const fn new() -> Self {
        Self {
            slots: [const { UnsafeCell::new(EMPTY_RECORD) }; N],
            head: AtomicU64::new(0),
            tail: AtomicU64::new(0),
        }
    }

    /// From the producer: false when the queue is full and the record was not taken.
    pub(crate) fn push(&self, record: FramePhaseRecord) -> bool {
        let head = self.head.load(Ordering::Relaxed);
        let tail = self.tail.load(Ordering::Acquire);
        if head - tail >= N as u64 {
            return false;
        }
        // SAFETY: The slot is outside [tail, head), so the consumer is not reading it.
        unsafe { *self.slots[(head % N as u64) as usize].get() = record };
        self.head.store(head + 1, Ordering::Release);
        true
    }

    /// From the consumer: the oldest record, or none.
    pub(crate) fn pop(&self) -> Option<FramePhaseRecord> {
        let tail = self.tail.load(Ordering::Relaxed);
        let head = self.head.load(Ordering::Acquire);
        if tail == head {
            return None;
        }
        // SAFETY: The slot is inside [tail, head), so the producer has finished writing it
        // and will not write it again until tail moves past it.
        let record = unsafe { *self.slots[(tail % N as u64) as usize].get() };
        self.tail.store(tail + 1, Ordering::Release);
        Some(record)
    }

    /// From the producer: hands the record on, or counts it in `dropped` when it is full.
    pub(crate) fn offer(&self, record: FramePhaseRecord, dropped: &AtomicU64) {
        if !self.push(record) {
            dropped.fetch_add(1, Ordering::Relaxed);
        }
    }
}

/// The records the UI thread hands to the trace worker, when a trace is being written.
static TRACE_QUEUE: Spsc<CAPACITY> = Spsc::new();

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
    with_state(|state| {
        state.ring = ring;
        state.seen = ring.map_or(0, RendererRing::written);
    });
    trace::start();
}

/// Copies what the renderer wrote since the last frame into the Host's ring, and hands it
/// to the trace worker when one is running. Called on the UI thread when `render_frame`
/// starts, and once more at shutdown.
pub(crate) fn pull() {
    let tracing = trace::active();
    with_state(|state| {
        let Some(ring) = state.ring else { return };
        let written = ring.written();
        if written < state.seen {
            // The renderer started its count again; read from the start of it.
            state.seen = 0;
        }
        let new = written - state.seen;
        let lost = new.saturating_sub(u64::from(ring.capacity));
        if lost > 0 {
            DROPPED.fetch_add(lost, Ordering::Relaxed);
        }
        for index in state.seen + lost..written {
            let record = ring.record(index);
            let slot = (state.copied % CAPACITY as u64) as usize;
            state.copy[slot] = record;
            state.copied += 1;
            state.totals.add(&record);
            if tracing {
                TRACE_QUEUE.offer(record, &DROPPED);
            }
        }
        state.seen = written;
        let behind = state.copied - state.drained;
        if behind > CAPACITY as u64 {
            DROPPED.fetch_add(behind - CAPACITY as u64, Ordering::Relaxed);
            state.drained = state.copied - CAPACITY as u64;
        }
    });
}

/// Reads what is left, finishes the trace file, and lets go of the renderer's ring.
pub(crate) fn detach() {
    pull();
    trace::finish();
    with_state(|state| state.ring = None);
}

/// Hands every frame record that arrived since the last call to `f`, oldest first. Reads
/// the UI thread's copy, so it is called on the Host's thread. Does not allocate.
pub fn drain(mut f: impl FnMut(&FramePhases)) {
    loop {
        // One record at a time, so `f` runs without the state borrowed and may call
        // anything here.
        let next = with_state(|state| {
            (state.drained != state.copied).then(|| {
                let record = state.copy[(state.drained % CAPACITY as u64) as usize];
                state.drained += 1;
                FramePhases::from_record(&record)
            })
        });
        match next {
            Some(phases) => f(&phases),
            None => return,
        }
    }
}

/// Per phase, the sum, the largest and the count of every frame read so far on the Host's
/// thread. Does not allocate.
pub fn totals() -> PhaseTotals {
    with_state(|state| state.totals)
}

/// Records lost because a ring went round before they were read, or because the trace
/// worker's queue was full.
pub fn dropped() -> u64 {
    DROPPED.load(Ordering::Relaxed)
}

/// Whether the renderer named a ring. False when it was built without `framePhases`.
pub fn available() -> bool {
    with_state(|state| state.ring.is_some())
}

#[cfg(test)]
mod tests {
    use super::{EMPTY_RECORD, FramePhaseRecord, Spsc};
    use std::alloc::{GlobalAlloc, Layout, System};
    use std::cell::Cell;
    use std::sync::atomic::{AtomicU64, Ordering};

    struct CountingAllocator;

    thread_local! {
        static COUNTING: Cell<bool> = const { Cell::new(false) };
        static ALLOCATIONS: Cell<usize> = const { Cell::new(0) };
    }

    // SAFETY: Every operation delegates to the System allocator unchanged.
    unsafe impl GlobalAlloc for CountingAllocator {
        unsafe fn alloc(&self, layout: Layout) -> *mut u8 {
            let _ = COUNTING.try_with(|on| {
                if on.get() {
                    let _ = ALLOCATIONS.try_with(|count| count.set(count.get() + 1));
                }
            });
            // SAFETY: The caller's layout, passed on.
            unsafe { System.alloc(layout) }
        }

        unsafe fn dealloc(&self, ptr: *mut u8, layout: Layout) {
            // SAFETY: The original pointer and layout, passed on.
            unsafe { System.dealloc(ptr, layout) }
        }
    }

    #[global_allocator]
    static GLOBAL: CountingAllocator = CountingAllocator;

    fn frame(frame: u64) -> FramePhaseRecord {
        FramePhaseRecord {
            frame,
            ..EMPTY_RECORD
        }
    }

    #[test]
    fn nfr9_frame_phases_trace_queue_wraps_in_order() {
        let queue = Spsc::<4>::new();
        let mut next = 0;
        // Ten rounds of three in, three out: the indices go round the four slots twice over.
        for round in 0..10u64 {
            for k in 0..3 {
                assert!(
                    queue.push(frame(round * 3 + k)),
                    "a queue with room refused a record"
                );
            }
            for _ in 0..3 {
                assert_eq!(queue.pop().map(|record| record.frame), Some(next));
                next += 1;
            }
            assert!(queue.pop().is_none());
        }
    }

    #[test]
    fn nfr9_frame_phases_full_trace_queue_counts_dropped() {
        let queue = Spsc::<4>::new();
        let dropped = AtomicU64::new(0);
        for k in 0..6 {
            queue.offer(frame(k), &dropped);
        }
        assert_eq!(
            dropped.load(Ordering::Relaxed),
            2,
            "two records found the queue full"
        );
        let kept: Vec<u64> = std::iter::from_fn(|| queue.pop())
            .map(|record| record.frame)
            .collect();
        assert_eq!(kept, vec![0, 1, 2, 3], "the queue kept the oldest four");
    }

    #[test]
    fn nfr9_frame_phases_trace_queue_does_not_allocate() {
        let queue = Spsc::<8>::new();
        let dropped = AtomicU64::new(0);
        ALLOCATIONS.with(|count| count.set(0));
        COUNTING.with(|on| on.set(true));
        let mut seen = 0;
        for k in 0..1000 {
            queue.offer(frame(k), &dropped);
            if k % 3 == 0 {
                while let Some(record) = queue.pop() {
                    seen += record.frame;
                }
            }
        }
        COUNTING.with(|on| on.set(false));
        std::hint::black_box(seen);
        assert_eq!(
            ALLOCATIONS.with(Cell::get),
            0,
            "the queue allocated after it was made"
        );
    }

    #[test]
    fn nfr9_frame_phases_trace_queue_crosses_threads_in_order() {
        static QUEUE: Spsc<16> = Spsc::new();
        let consumer = std::thread::spawn(|| {
            let mut next = 0u64;
            while next < 10_000 {
                if let Some(record) = QUEUE.pop() {
                    assert_eq!(record.frame, next);
                    next += 1;
                }
            }
        });
        let mut k = 0;
        while k < 10_000 {
            if QUEUE.push(frame(k)) {
                k += 1;
            }
        }
        consumer.join().unwrap();
    }
}
