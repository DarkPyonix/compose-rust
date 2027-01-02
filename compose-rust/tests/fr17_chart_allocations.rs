//! A chart drawn with paths on the Host: what an unchanged frame costs, and what
//! rebuilding the list costs when the data does change.
//!
//! Its own test binary because it installs a counting allocator.

use compose_rust::ComposeHost;
use compose_rust::drawing::{DrawList, Path, Stroke};
use compose_rust::runtime::*;
use compose_rust::ui::*;
use std::alloc::{GlobalAlloc, Layout, System};
use std::cell::Cell;
use std::time::{Duration, Instant};

struct CountingAllocator;

// Counting is per thread, not per process: the test harness runs tests concurrently, so a
// global counter would attribute other tests' allocations to whichever measurement is open.
thread_local! {
    static TRACKING: Cell<bool> = const { Cell::new(false) };
    static ALLOCATIONS: Cell<usize> = const { Cell::new(0) };
}

fn record_allocation() {
    // `try_with` because a thread tearing down its locals must not re-enter them.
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

const SERIES: usize = 3;
const POINTS: usize = 240;
const LABELS: usize = 12;

/// Three series of 240 samples, each a monotone curve filled underneath and stroked, and
/// twelve axis labels, in a fractional view box. `phase` moves the data.
fn chart(phase: f32) -> DrawList {
    let mut builder = DrawList::builder()
        .fractional()
        .reserve_paths(SERIES * (POINTS * 3 + 3), SERIES * (POINTS + 3));
    let mut samples = Vec::with_capacity(POINTS);
    for series in 0..SERIES {
        samples.clear();
        for index in 0..POINTS {
            let x = index as f32 / (POINTS - 1) as f32;
            let wave = ((index as f32 * 0.07 + phase + series as f32).sin() + 1.0) / 2.0;
            samples.push((x, 0.1 + 0.8 * wave));
        }
        let line = Path::monotone_cubic_through(&samples);
        let area = line.clone().line_to(1.0, 1.0).line_to(0.0, 1.0).close();
        builder = builder
            .fill_path(&area, Paint::Role(ColorRole::PrimaryContainer))
            .stroke_path(
                &line,
                Paint::Role(ColorRole::Primary),
                Stroke::new(1.5).round(),
            );
    }
    for label in 0..LABELS {
        let y = label as f32 / (LABELS - 1) as f32;
        builder = builder.text(
            Paint::Role(ColorRole::OnSurfaceVariant),
            "100",
            0.0,
            y,
            TypeRole::Caption,
            Alignment::CenterEnd,
        );
    }
    builder.build()
}

fn measure(work: impl FnOnce()) -> usize {
    ALLOCATIONS.with(|count| count.set(0));
    TRACKING.with(|tracking| tracking.set(true));
    work();
    TRACKING.with(|tracking| tracking.set(false));
    ALLOCATIONS.with(|count| count.get())
}

#[test]
fn fr17_unchanged_chart_list_allocates_nothing_on_the_host() {
    let mut host = ComposeHost::with_content(|| {
        let list = remember(|| chart(0.0));
        Column!({
            Canvas!(list);
        });
    });
    host.rebuild().unwrap();
    // Warm: the first frames size the scratch buffers the later ones reuse.
    for frame in 0..4 {
        host.render_frame(frame).unwrap();
    }

    let allocations = measure(|| {
        for frame in 4..124 {
            host.render_frame(frame).unwrap();
        }
    });

    assert_eq!(
        allocations, 0,
        "120 frames over an unchanged chart allocated {allocations} times"
    );
}

/// What it costs the Host to rebuild the chart's list on a frame where the data moved.
/// The budget is the streaming frame's 1 ms. Timing is only meaningful in an optimised
/// build on a quiet machine, so this runs on request:
/// `cargo test --release -p compose-rust --test fr17_chart_allocations -- --ignored --nocapture`.
#[test]
#[ignore = "a timing; run in release on a quiet machine and record the number"]
fn fr17_chart_list_rebuild() {
    for phase in 0..50 {
        std::hint::black_box(chart(phase as f32));
    }
    let mut times: Vec<Duration> = (0..400)
        .map(|phase| {
            let started = Instant::now();
            std::hint::black_box(chart(phase as f32 * 0.1));
            started.elapsed()
        })
        .collect();
    times.sort();
    let median = times[times.len() / 2];
    let p99 = times[times.len() * 99 / 100];
    println!(
        "fr17 chart list rebuild ({SERIES} series x {POINTS} points, fill and stroke, {LABELS} labels, {} bytes): median {median:?}, p99 {p99:?}",
        chart(0.0).as_bytes().len(),
    );
    assert!(
        median < Duration::from_millis(1),
        "rebuilding the chart list took {median:?}, over the 1 ms streaming frame budget"
    );
}
