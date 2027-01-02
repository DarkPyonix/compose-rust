//! Frame-phase timing as the Host sees it: the Renderer owns a ring of fixed 80-byte
//! records and names its address in the handshake, the Host copies new records into its
//! own ring when a frame starts, and the API hands them out without allocating.
//!
//! The ring here is a test-owned buffer standing in for the Renderer's, written the way
//! the Renderer writes it: the record first, then the `written` counter in the header.
//! Nothing in this file exists without the `frame-phases` feature.
#![cfg(feature = "frame-phases")]

use compose_rust::boundary::{
    MutationBatch, STATUS_OK, compose_rust_host_init, compose_rust_host_release_batch,
    compose_rust_host_render_frame, compose_rust_host_shutdown,
};
use compose_rust::frame_phases::{self, FramePhases, Phase};
use compose_rust::protocol::{
    FRAME_PHASE_RECORD_SIZE, FRAME_PHASE_RING_HEADER_SIZE, FramePhaseRecord,
};
use compose_rust::protocol::{HostEvent, ProtocolError};
use compose_rust::schema::{LoopMode, PROTOCOL_VERSION, SCHEMA_HASH};
use compose_rust::{Batch, LaunchBuilder, Runtime};
use std::alloc::{GlobalAlloc, Layout, System};
use std::cell::Cell;
use std::process::Command;
use std::sync::{Mutex, MutexGuard};
use std::time::Duration;

const CAPACITY: u32 = 1024;

/// Flag bits, as the record layout defines them.
const RESIZE_DRAW: u32 = 1 << 0;
const FALLBACK_CLOCK: u32 = 1 << 1;
const ANDROID_FRAME_METRICS: u32 = 1 << 2;
const NOT_MEASURED_SHIFT: u32 = 8;
const PHASES: [Phase; 7] = [
    Phase::Host,
    Phase::Apply,
    Phase::Measure,
    Phase::Compose,
    Phase::Layout,
    Phase::Draw,
    Phase::Present,
];

/// Set in a child process this file starts, to run one scenario with its own environment
/// and standard error.
const CHILD: &str = "DXC_FRAME_PHASES_TEST_CHILD";

// ---- allocation counting, per thread ----

struct CountingAllocator;

thread_local! {
    static TRACKING: Cell<bool> = const { Cell::new(false) };
    static ALLOCATIONS: Cell<usize> = const { Cell::new(0) };
}

fn record_allocation() {
    let _ = TRACKING.try_with(|tracking| {
        if tracking.get() {
            let _ = ALLOCATIONS.try_with(|count| count.set(count.get() + 1));
        }
    });
}

// SAFETY: Every operation delegates to the process System allocator unchanged.
unsafe impl GlobalAlloc for CountingAllocator {
    unsafe fn alloc(&self, layout: Layout) -> *mut u8 {
        record_allocation();
        // SAFETY: Delegating the caller-provided layout to System.
        unsafe { System.alloc(layout) }
    }

    unsafe fn dealloc(&self, ptr: *mut u8, layout: Layout) {
        // SAFETY: Delegating the original pointer and layout to System.
        unsafe { System.dealloc(ptr, layout) };
    }

    unsafe fn realloc(&self, ptr: *mut u8, layout: Layout, size: usize) -> *mut u8 {
        record_allocation();
        // SAFETY: Delegating the original allocation and requested size to System.
        unsafe { System.realloc(ptr, layout, size) }
    }
}

#[global_allocator]
static GLOBAL: CountingAllocator = CountingAllocator;

fn count_allocations(f: impl FnOnce()) -> usize {
    ALLOCATIONS.with(|count| count.set(0));
    TRACKING.with(|tracking| tracking.set(true));
    f();
    TRACKING.with(|tracking| tracking.set(false));
    ALLOCATIONS.with(|count| count.get())
}

// ---- a Host with nothing to show ----

static LAUNCH: Mutex<()> = Mutex::new(());

fn launch_guard() -> MutexGuard<'static, ()> {
    LAUNCH
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner())
}

struct Idle {
    batch: Batch,
}

impl Runtime for Idle {
    fn batch(&self) -> &Batch {
        &self.batch
    }
    fn batch_mut(&mut self) -> &mut Batch {
        &mut self.batch
    }
    fn rebuild(&mut self) {}
    fn render(&mut self, _frame_time_nanos: Option<u64>) {}
    fn handle_event(&mut self, _event: &HostEvent<'_>) -> Result<i64, ProtocolError> {
        Ok(0)
    }
}

/// The Renderer's ring: a 16-byte header (`written: u64`, `capacity: u32`,
/// `record_size: u32`) and `capacity` records. Backed by `u64`s so it is 8-byte aligned.
struct FakeRing {
    words: Vec<u64>,
    capacity: u32,
}

impl FakeRing {
    fn new(capacity: u32) -> Self {
        let bytes = FRAME_PHASE_RING_HEADER_SIZE + capacity as usize * FRAME_PHASE_RECORD_SIZE;
        let mut ring = Self {
            words: vec![0; bytes.div_ceil(8)],
            capacity,
        };
        let header = ring.bytes_mut();
        header[8..12].copy_from_slice(&capacity.to_le_bytes());
        header[12..16].copy_from_slice(&(FRAME_PHASE_RECORD_SIZE as u32).to_le_bytes());
        ring
    }

    fn bytes_mut(&mut self) -> &mut [u8] {
        let len = self.words.len() * 8;
        // SAFETY: The u64 storage is `len` bytes long and owned by this ring.
        unsafe { std::slice::from_raw_parts_mut(self.words.as_mut_ptr().cast(), len) }
    }

    fn address(&mut self) -> u64 {
        self.words.as_mut_ptr() as u64
    }

    fn written(&mut self) -> u64 {
        u64::from_le_bytes(self.bytes_mut()[0..8].try_into().unwrap())
    }

    /// Writes the record into the next slot, then raises `written`, in that order.
    fn push(&mut self, record: &FramePhaseRecord) {
        let written = self.written();
        let slot = (written % self.capacity as u64) as usize;
        let at = FRAME_PHASE_RING_HEADER_SIZE + slot * FRAME_PHASE_RECORD_SIZE;
        let mut encoded = [0u8; FRAME_PHASE_RECORD_SIZE];
        record.encode(&mut encoded);
        self.bytes_mut()[at..at + FRAME_PHASE_RECORD_SIZE].copy_from_slice(&encoded);
        self.bytes_mut()[0..8].copy_from_slice(&(written + 1).to_le_bytes());
    }
}

fn record(frame: u64) -> FramePhaseRecord {
    FramePhaseRecord {
        frame,
        start_nanos: 1_000_000 * frame,
        cpu_nanos: 4_000_000,
        window_id: 0,
        host_calls: 1,
        measure_calls: 2,
        mutations: 3,
        host_nanos: 100,
        apply_nanos: 200,
        measure_nanos: 300,
        compose_nanos: 400,
        layout_nanos: 500,
        draw_nanos: 600,
        present_nanos: 700,
        flags: 0,
        reserved: [0; 8],
    }
}

/// The handshake with the two ring fields after the existing twelve bytes.
fn handshake(ring_ptr: u64, ring_capacity: u32) -> Vec<u8> {
    let mut bytes = Vec::with_capacity(24);
    bytes.extend_from_slice(&SCHEMA_HASH.to_le_bytes());
    bytes.extend_from_slice(&PROTOCOL_VERSION.to_le_bytes());
    bytes.extend_from_slice(&[LoopMode::Platform as u8, 0]);
    bytes.extend_from_slice(&ring_ptr.to_le_bytes());
    bytes.extend_from_slice(&ring_capacity.to_le_bytes());
    bytes
}

fn start(ring_ptr: u64, ring_capacity: u32) {
    LaunchBuilder::new()
        .with_mode(LoopMode::Platform)
        .try_launch_runtime(|| {
            Box::new(Idle {
                batch: Batch::new(),
            }) as Box<dyn Runtime>
        });
    let bytes = handshake(ring_ptr, ring_capacity);
    let mut first = MutationBatch::default();
    // SAFETY: The handshake buffer and `first` are live test-owned storage.
    let status = unsafe { compose_rust_host_init(bytes.as_ptr(), bytes.len() as u32, &mut first) };
    assert_eq!(status, STATUS_OK, "the handshake was refused");
    // SAFETY: `first` is this test's own storage.
    unsafe { compose_rust_host_release_batch(&mut first) };
}

/// One Host frame, which is when the Host copies new records out of the Renderer's ring.
fn frame(time: u64) {
    let mut batch = MutationBatch::default();
    // SAFETY: `batch` is this test's own storage.
    let status = unsafe { compose_rust_host_render_frame(time, &mut batch) };
    assert_eq!(status, STATUS_OK);
    // SAFETY: `batch` is this test's own storage.
    unsafe { compose_rust_host_release_batch(&mut batch) };
}

fn drained() -> Vec<FramePhases> {
    let mut out = Vec::new();
    frame_phases::drain(|phases| out.push(*phases));
    out
}

fn child(scenario: &str, extra_env: &[(&str, &str)]) -> std::process::Output {
    let mut command = Command::new(std::env::current_exe().unwrap());
    command
        .args(["--exact", scenario, "--nocapture", "--test-threads=1"])
        .env(CHILD, "1");
    for (key, value) in extra_env {
        command.env(key, value);
    }
    command
        .output()
        .expect("the child test process did not start")
}

// ---- the record ----

#[test]
fn nfr9_frame_phases_record_layout_matches_vectors() {
    let vector = std::fs::read(concat!(
        env!("CARGO_MANIFEST_DIR"),
        "/tests/vectors/frame-phase-record.bin"
    ))
    .expect("the protocol vectors have no frame-phase record");
    assert_eq!(vector.len(), FRAME_PHASE_RECORD_SIZE);
    assert_eq!(FRAME_PHASE_RECORD_SIZE, 80);
    assert_eq!(FRAME_PHASE_RING_HEADER_SIZE, 16);

    // The values the vector was generated from: every field distinct, so a swapped or
    // shifted field cannot match by accident.
    let expected = FramePhaseRecord {
        frame: 0x0102_0304_0506_0708,
        start_nanos: 0x1112_1314_1516_1718,
        cpu_nanos: 0x2122_2324_2526_2728,
        window_id: 0x3132_3334,
        host_calls: 0x4142_4344,
        measure_calls: 0x5152_5354,
        mutations: 0x6162_6364,
        host_nanos: 0x7172_7374,
        apply_nanos: 0x8182_8384,
        measure_nanos: 0x9192_9394,
        compose_nanos: 0xa1a2_a3a4,
        layout_nanos: 0xb1b2_b3b4,
        draw_nanos: 0xc1c2_c3c4,
        present_nanos: 0xd1d2_d3d4,
        flags: 0x0000_7f07,
        reserved: [0; 8],
    };
    let mut encoded = [0u8; FRAME_PHASE_RECORD_SIZE];
    expected.encode(&mut encoded);
    assert_eq!(
        encoded.as_slice(),
        vector.as_slice(),
        "the Rust encoding differs from the vector"
    );
    let decoded = FramePhaseRecord::decode(vector.as_slice().try_into().unwrap());
    assert_eq!(
        decoded, expected,
        "the vector does not decode to the values it was made from"
    );
}

#[test]
fn nfr9_frame_phases_record_decodes_into_durations_and_flags() {
    let _guard = launch_guard();
    let mut ring = FakeRing::new(CAPACITY);
    start(ring.address(), CAPACITY);
    let mut first = record(1);
    first.window_id = 7;
    first.flags = RESIZE_DRAW | FALLBACK_CLOCK | ANDROID_FRAME_METRICS;
    ring.push(&first);
    frame(1);
    let got = drained();
    assert_eq!(got.len(), 1);
    let phases = got[0];
    assert_eq!(phases.frame, 1);
    assert_eq!(phases.start_nanos, 1_000_000);
    assert_eq!(phases.window_id, 7);
    assert_eq!(
        (phases.host_calls, phases.measure_calls, phases.mutations),
        (1, 2, 3)
    );
    assert_eq!(phases.host, Duration::from_nanos(100));
    assert_eq!(phases.apply, Duration::from_nanos(200));
    assert_eq!(phases.measure, Duration::from_nanos(300));
    assert_eq!(phases.compose, Duration::from_nanos(400));
    assert_eq!(phases.layout, Duration::from_nanos(500));
    assert_eq!(phases.draw, Duration::from_nanos(600));
    assert_eq!(phases.present, Duration::from_nanos(700));
    assert_eq!(phases.cpu, Duration::from_nanos(4_000_000));
    assert!(phases.resize_draw && phases.fallback_clock && phases.android_frame_metrics);
    compose_rust_host_shutdown();
}

#[test]
fn nfr9_frame_phases_not_measured_bit_reads_as_none() {
    let _guard = launch_guard();
    let mut ring = FakeRing::new(CAPACITY);
    start(ring.address(), CAPACITY);
    for (index, phase) in PHASES.into_iter().enumerate() {
        let mut r = record(index as u64 + 1);
        r.flags = 1 << (NOT_MEASURED_SHIFT + index as u32);
        ring.push(&r);
        frame(index as u64 + 1);
        let got = drained();
        assert_eq!(got.len(), 1);
        assert_eq!(
            got[0].phase(phase),
            None,
            "{phase:?} was marked not measured"
        );
        for other in PHASES.into_iter().filter(|other| *other != phase) {
            assert!(got[0].phase(other).is_some(), "{other:?} was measured");
        }
    }
    // Zero measured is a measurement, not an absence.
    let mut zero = record(100);
    zero.present_nanos = 0;
    ring.push(&zero);
    frame(100);
    assert_eq!(drained()[0].phase(Phase::Present), Some(Duration::ZERO));
    compose_rust_host_shutdown();
}

// ---- the handshake ----

#[test]
fn nfr9_frame_phases_handshake_carries_ring_address() {
    let _guard = launch_guard();
    let mut ring = FakeRing::new(CAPACITY);
    start(ring.address(), CAPACITY);
    assert!(
        frame_phases::available(),
        "a ring named in the handshake was not taken up"
    );
    compose_rust_host_shutdown();

    // A Renderer built without the feature sends 0, 0, and the handshake is still 24
    // bytes and still accepted.
    start(0, 0);
    assert!(!frame_phases::available());
    compose_rust_host_shutdown();
}

#[test]
fn nfr9_frame_phases_unavailable_without_renderer_support() {
    if std::env::var_os(CHILD).is_some() {
        let _guard = launch_guard();
        start(0, 0);
        frame(1);
        assert!(!frame_phases::available());
        assert!(drained().is_empty());
        assert_eq!(frame_phases::dropped(), 0);
        assert_eq!(frame_phases::totals().frames, 0);
        compose_rust_host_shutdown();
        return;
    }
    let output = child(
        "nfr9_frame_phases_unavailable_without_renderer_support",
        &[],
    );
    assert!(output.status.success(), "the Host stopped: {output:?}");
    let stderr = String::from_utf8_lossy(&output.stderr);
    let lines = stderr
        .lines()
        .filter(|line| line.contains("frame-phases"))
        .count();
    assert_eq!(
        lines, 1,
        "expected one line about the missing ring on stderr:\n{stderr}"
    );
}

// ---- reading ----

#[test]
fn nfr9_frame_phases_host_reads_new_records_once() {
    let _guard = launch_guard();
    let mut next = 1u64;
    let mut time = 1u64;
    for k in [1u64, 7, CAPACITY as u64 + 3] {
        let mut ring = FakeRing::new(CAPACITY);
        start(ring.address(), CAPACITY);
        let dropped_before = frame_phases::dropped();
        let first = next;
        for _ in 0..k {
            ring.push(&record(next));
            next += 1;
        }
        frame(time);
        time += 1;
        let got = drained();
        let lost = k.saturating_sub(CAPACITY as u64);
        assert_eq!(got.len() as u64, k - lost, "{k} records written");
        for (offset, phases) in got.iter().enumerate() {
            assert_eq!(
                phases.frame,
                first + lost + offset as u64,
                "out of order after {k}"
            );
        }
        assert_eq!(
            frame_phases::dropped() - dropped_before,
            lost,
            "dropped after {k}"
        );
        // Read once: a second frame with nothing new hands out nothing.
        frame(time);
        time += 1;
        assert!(
            drained().is_empty(),
            "records were handed out twice after {k}"
        );
        compose_rust_host_shutdown();
    }
}

#[test]
fn nfr9_frame_phases_totals_sum_and_max_every_phase() {
    let _guard = launch_guard();
    let mut ring = FakeRing::new(CAPACITY);
    start(ring.address(), CAPACITY);
    let before = frame_phases::totals();
    let mut slow = record(2);
    slow.draw_nanos = 9_000;
    ring.push(&record(1));
    ring.push(&slow);
    frame(1);
    let after = frame_phases::totals();
    assert_eq!(after.frames - before.frames, 2);
    assert_eq!(
        after.sum(Phase::Draw) - before.sum(Phase::Draw),
        Duration::from_nanos(9_600)
    );
    assert!(after.max(Phase::Draw) >= Duration::from_nanos(9_000));
    compose_rust_host_shutdown();
}

#[test]
fn nfr9_frame_phases_zero_steady_state_allocation_when_on() {
    let _guard = launch_guard();
    let mut ring = FakeRing::new(CAPACITY);
    start(ring.address(), CAPACITY);
    // Warm up: the first frames may size what they keep.
    for time in 1..=8 {
        ring.push(&record(time));
        frame(time);
        frame_phases::drain(|phases| {
            std::hint::black_box(phases);
        });
    }
    let mut seen = 0u64;
    let allocations = count_allocations(|| {
        for time in 9..=200 {
            ring.push(&record(time));
            frame(time);
            frame_phases::drain(|phases| seen += phases.frame);
            std::hint::black_box(frame_phases::totals());
            std::hint::black_box(frame_phases::dropped());
            std::hint::black_box(frame_phases::available());
        }
    });
    assert!(seen > 0);
    assert_eq!(
        allocations, 0,
        "reading frame phases allocated in the steady state"
    );
    compose_rust_host_shutdown();
}

// ---- the trace file ----

#[test]
fn nfr9_frame_phases_chrome_trace_is_valid_json() {
    if std::env::var_os(CHILD).is_some() {
        let _guard = launch_guard();
        let mut ring = FakeRing::new(CAPACITY);
        start(ring.address(), CAPACITY);
        for time in 1..=3 {
            ring.push(&record(time));
            frame(time);
        }
        compose_rust_host_shutdown();
        return;
    }
    let dir = std::path::Path::new(env!("CARGO_TARGET_TMPDIR")).join("frame-phases-trace");
    std::fs::create_dir_all(&dir).unwrap();
    let path = dir.join("trace.json");
    let _ = std::fs::remove_file(&path);
    let output = child(
        "nfr9_frame_phases_chrome_trace_is_valid_json",
        &[("DXC_FRAME_PHASES_TRACE", path.to_str().unwrap())],
    );
    assert!(output.status.success(), "{output:?}");
    let text = std::fs::read_to_string(&path).expect("no trace file was written");
    let trimmed = text.trim();
    assert!(
        trimmed.starts_with('[') && trimmed.ends_with(']'),
        "not a closed JSON array:\n{text}"
    );
    // Every phase has events, and below, every frame has one of each.
    for name in [
        "host", "apply", "measure", "compose", "layout", "draw", "present",
    ] {
        let event = format!("\"name\":\"{name}\"");
        assert_eq!(
            text.matches(&event).count(),
            3,
            "{name} events for three frames"
        );
    }
    let complete_events = text.matches("\"ph\":\"X\"").count();
    assert_eq!(
        complete_events,
        3 * 7,
        "one complete event per phase per frame:\n{text}"
    );
    let stderr = String::from_utf8_lossy(&output.stderr);
    for name in [
        "host", "apply", "measure", "compose", "layout", "draw", "present",
    ] {
        assert!(
            stderr.lines().any(
                |line| line.starts_with(&format!("frame-phases {name} p50="))
                    && line.contains(" p99=")
                    && line.contains(" mean=")
            ),
            "no summary line for {name}:\n{stderr}"
        );
    }
}
