//! What scrolling costs the Host while it lasts: a finger's drag through two nested scroll
//! subscribers, and a trackpad's wheel through two wheel subscribers, each at 240 inputs a
//! second over 60 frames a second for two seconds.
//!
//! How many calls the Renderer makes in a frame is the Renderer's, and is counted on its side.
//! Here the Host is handed those calls, as many as the bound allows, and is measured: it may
//! not allocate, and the calls of one frame together have to fit in a tenth of the frame.
//!
//! The time is the wall clock's, so a machine that stops this process for a few milliseconds
//! would be read as the Host's cost. Every scene is therefore always played [`ROUNDS`] times,
//! each time by a new Host, so that a frame does the same work in every round, and a frame
//! counts with the shortest of its times ([`worst_frame`]). What this cannot find is a call
//! that is slow only now and then and not in every round, such as a wait for a lock: that
//! shows only in the slowest single time, which is printed and not judged. Allocations are
//! counted in every round.
//!
//! Each test prints the calls per frame, the p50 and p99 of one call, the frame that is judged
//! and the slowest single time, which are the numbers recorded for the budget.

mod support;

use compose_rust::protocol::{HostEvent, encode_event};
use compose_rust::runtime::*;
use compose_rust::schema::{
    EventPayload, NestedScrollPhase, NestedScrollPointer, NestedScrollSource, PointerKind,
    PointerType, PropertyKind, WheelDeltaMode,
};
use compose_rust::ui::*;
use compose_rust::{ComposeHost, PointerEvent, PointerKinds};
use std::alloc::{GlobalAlloc, Layout, System};
use std::cell::Cell;
use std::time::{Duration, Instant};
use support::Tree;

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

/// One frame at 60 frames a second.
const FRAME_NANOS: u64 = 16_666_667;

/// Inputs in one frame: 240 a second over 60 frames a second.
const INPUTS_PER_FRAME: usize = 4;

/// Two seconds of frames.
const FRAMES: usize = 120;

/// How often the same frames are played. Always all of them, whatever the first ones cost.
const ROUNDS: usize = 5;

/// The share of a frame the Host's calls may spend together.
fn budget() -> Duration {
    Duration::from_nanos(FRAME_NANOS / 10)
}

fn encoded(event: &HostEvent<'_>) -> Vec<u8> {
    let mut bytes = Vec::new();
    encode_event(event, &mut bytes).expect("the event encodes");
    bytes
}

/// The slowest frame, where a frame's time is the shortest it took in any round. `rounds` holds
/// the same frames in the same order each time.
fn worst_frame(rounds: &[Vec<Duration>]) -> Duration {
    let frames = rounds.first().map_or(0, Vec::len);
    (0..frames)
        .filter_map(|frame| rounds.iter().map(|round| round[frame]).min())
        .max()
        .unwrap_or_default()
}

/// Plays [`FRAMES`] frames into a new Host from `scene`, [`ROUNDS`] times, each time after one
/// frame to warm up, and checks what they cost. `scene` gives the Host and the calls of one
/// frame, the most the Renderer may make in this scene.
fn measure(what: &str, scene: impl Fn() -> (ComposeHost, Vec<Vec<u8>>)) {
    let mut every_call = Vec::new();
    let mut rounds = Vec::with_capacity(ROUNDS);
    let mut calls_per_frame = 0;
    for round in 1..=ROUNDS {
        let (mut host, per_frame) = scene();
        let (sums, calls, allocations) = play_round(&mut host, &per_frame);
        assert_eq!(
            allocations, 0,
            "{what}: the Host allocated {allocations} times in {FRAMES} frames of scrolling, in round {round}"
        );
        calls_per_frame = per_frame.len();
        every_call.extend(calls);
        rounds.push(sums);
    }

    every_call.sort_unstable();
    let p50 = every_call[every_call.len() / 2];
    let p99 = every_call[(every_call.len() * 99) / 100];
    let worst = worst_frame(&rounds);
    let slowest = rounds.iter().flatten().copied().max().unwrap_or_default();
    let total: Duration = rounds.iter().flatten().sum();
    println!("{what}: {calls_per_frame} calls a frame, one call p50 {p50:?} p99 {p99:?}");
    println!(
        "{what}: a frame's calls {:?} on average, {worst:?} in the worst frame, \
         {slowest:?} at the slowest single time, budget {:?}",
        total / (FRAMES * ROUNDS) as u32,
        budget()
    );
    assert!(
        worst <= budget(),
        "{what}: a frame took {worst:?} or more in all {ROUNDS} rounds, over a tenth of \
         the frame ({:?})",
        budget()
    );
}

/// One round: what each frame's calls took together, what each call took, and how often the
/// Host allocated.
fn play_round(
    host: &mut ComposeHost,
    per_frame: &[Vec<u8>],
) -> (Vec<Duration>, Vec<Duration>, usize) {
    let play = |host: &mut ComposeHost, frame: u64, calls: &mut Vec<Duration>| -> Duration {
        let mut sum = Duration::ZERO;
        for event in per_frame {
            let started = Instant::now();
            let (batch, result) = host.dispatch_event(event).expect("the event dispatches");
            let spent = started.elapsed();
            std::hint::black_box((batch.len(), result));
            calls.push(spent);
            sum += spent;
        }
        let batch = host
            .render_frame(frame * FRAME_NANOS)
            .expect("the frame encodes");
        std::hint::black_box(batch.len());
        sum
    };

    // Reserved before counting starts, so keeping the numbers allocates nothing.
    let mut calls = Vec::with_capacity(per_frame.len() * (FRAMES + 1));
    let mut sums = Vec::with_capacity(FRAMES);
    play(host, 1, &mut calls);
    calls.clear();

    ALLOCATIONS.with(|count| count.set(0));
    TRACKING.with(|tracking| tracking.set(true));
    for frame in 0..FRAMES {
        let sum = play(host, frame as u64 + 2, &mut calls);
        sums.push(sum);
    }
    TRACKING.with(|tracking| tracking.set(false));
    (sums, calls, ALLOCATIONS.with(Cell::get))
}

/// A pause of the machine falls on one frame of one round and is left out. A frame that is
/// slow every time it is played is the Host's, and is not.
#[test]
fn nfr9_a_pause_in_one_round_is_not_a_frames_cost() {
    let usual = Duration::from_micros(100);
    let slow = Duration::from_millis(4);
    let mut rounds = vec![vec![usual; FRAMES]; ROUNDS];
    for (round, sums) in rounds.iter_mut().enumerate() {
        sums[round * 7] = slow;
    }
    assert_eq!(worst_frame(&rounds), usual, "a pause was taken for a cost");

    for sums in &mut rounds {
        sums[70] = slow;
    }
    assert_eq!(
        worst_frame(&rounds),
        slow,
        "a frame slow in every round was missed"
    );
}

#[Composable]
fn NestedScreen() {
    Box!(
        on_nested_scroll = Some((
            NestedScrollKinds::PRE_SCROLL | NestedScrollKinds::POST_SCROLL,
            |event: NestedScroll| {
                // A tenth of what the column leaves, the way an edge effect of its own would.
                if event.phase() == NestedScrollPhase::PostScroll {
                    let (x, y) = event.available();
                    event.consume(x * 0.1, y * 0.1);
                }
            },
        )),
        {
            ScrollColumn!(
                on_nested_scroll = Some((
                    NestedScrollKinds::PRE_SCROLL | NestedScrollKinds::POST_SCROLL,
                    |event: NestedScroll| {
                        // A quarter of each step before the column, as a collapsing header does.
                        if event.phase() == NestedScrollPhase::PreScroll {
                            let (_, y) = event.available();
                            event.consume(0.0, y * 0.25);
                        }
                    },
                )),
                {
                    Text!("content");
                }
            );
        }
    );
}

fn step(
    (node, handler): (u32, u64),
    phase: NestedScrollPhase,
    available_y: f32,
    consumed_y: f32,
) -> Vec<u8> {
    encoded(&HostEvent::new(
        node,
        handler,
        EventPayload::NestedScroll {
            phase,
            source: NestedScrollSource::Drag,
            pointer_type: NestedScrollPointer::Touch,
            available_x: 0.0,
            available_y,
            consumed_x: 0.0,
            consumed_y,
        },
    ))
}

/// A drag at 240 inputs a second through a box and the column inside it, both subscribed to
/// both scroll phases: four inputs, two phases and two nodes, 16 calls a frame. The Host
/// allocates nothing and spends at most a tenth of the frame on them.
#[test]
fn fr80_nfr9_nested_scroll_calls_per_frame_are_bounded() {
    measure("nested scroll", || {
        let mut host = ComposeHost::with_content(NestedScreen);
        let mut tree = Tree::default();
        tree.apply(host.rebuild().expect("the first batch encodes"));
        let outer = tree.find("Box", None, 0, PropertyKind::OnNestedScroll);
        let inner = tree.find("ScrollColumn", None, 0, PropertyKind::OnNestedScroll);

        let mut per_frame = Vec::new();
        for input in 0..INPUTS_PER_FRAME {
            let dy = -6.0 - input as f32;
            // Outermost first before the column, innermost first after it, each handed what the
            // one before it left.
            per_frame.push(step(outer, NestedScrollPhase::PreScroll, dy, 0.0));
            per_frame.push(step(inner, NestedScrollPhase::PreScroll, dy, 0.0));
            per_frame.push(step(
                inner,
                NestedScrollPhase::PostScroll,
                dy * 0.25,
                dy * 0.75,
            ));
            per_frame.push(step(
                outer,
                NestedScrollPhase::PostScroll,
                dy * 0.25,
                dy * 0.75,
            ));
        }
        assert_eq!(per_frame.len(), INPUTS_PER_FRAME * 2 * 2);
        (host, per_frame)
    });
}

#[Composable]
fn WheelScreen() {
    Box!(
        on_pointer = Some((PointerKinds::WHEEL, |_: PointerEvent| {})),
        {
            Column!(
                on_pointer = Some((PointerKinds::WHEEL, |event: PointerEvent| {
                    // A sideways wheel is the inner node's; the rest goes on out.
                    if event.delta_x().abs() > event.delta_y().abs() {
                        event.consume();
                    }
                })),
                {
                    Text!("content");
                }
            );
        }
    );
}

fn wheel((node, handler): (u32, u64), delta_y: f32) -> Vec<u8> {
    encoded(&HostEvent::new(
        node,
        handler,
        EventPayload::Pointer {
            kind: PointerKind::Wheel,
            pointer_id: 0,
            pointer_type: PointerType::Mouse,
            x: 20.0,
            y: 20.0,
            buttons: 0,
            button: 0,
            modifiers: 0,
            click_count: 0,
            delta_x: 0.0,
            delta_y,
            delta_mode: WheelDeltaMode::Pixel,
            timestamp_nanos: 0,
        },
    ))
}

/// A trackpad's wheel at 240 a second through two wheel subscribers, each wheel sent once to
/// each: four wheels and two nodes, 8 calls a frame. The Host allocates nothing and spends at
/// most a tenth of the frame on them.
#[test]
fn fr46_nfr9_trackpad_wheel_calls_per_frame_are_bounded() {
    measure("trackpad wheel", || {
        let mut host = ComposeHost::with_content(WheelScreen);
        let mut tree = Tree::default();
        tree.apply(host.rebuild().expect("the first batch encodes"));
        let outer = tree.find("Box", None, 0, PropertyKind::OnPointer);
        let inner = tree.find("Column", None, 0, PropertyKind::OnPointer);

        let mut per_frame = Vec::new();
        for input in 0..INPUTS_PER_FRAME {
            let dy = 3.0 + input as f32;
            // Innermost first; the inner node leaves a wheel down the page to the outer one.
            per_frame.push(wheel(inner, dy));
            per_frame.push(wheel(outer, dy));
        }
        assert_eq!(per_frame.len(), INPUTS_PER_FRAME * 2);
        (host, per_frame)
    });
}

#[Composable]
fn SlowWheelScreen() {
    Box!(
        on_pointer = Some((PointerKinds::WHEEL, |_: PointerEvent| {
            // The first call is fast and warms the Host up; every one after it runs over the
            // Host's 1 ms budget, so the call writes its slow-frame warning.
            thread_local! { static CALLS: Cell<u32> = const { Cell::new(0) }; }
            if CALLS.with(|calls| calls.replace(calls.get() + 1)) > 0 {
                std::thread::sleep(Duration::from_millis(2));
            }
        })),
        {
            Text!("content");
        }
    );
}

/// A frame that runs over budget is still a frame: the warning it writes to standard error
/// allocates nothing, not even the first time anything is written there. A runner that
/// stalls once in a scroll measurement made the Host appear to allocate.
#[test]
fn nfr9_a_slow_frame_warning_allocates_nothing() {
    let mut host = ComposeHost::with_content(SlowWheelScreen);
    let mut tree = Tree::default();
    tree.apply(host.rebuild().expect("the first batch encodes"));
    let node = tree.find("Box", None, 0, PropertyKind::OnPointer);
    let event = wheel(node, 3.0);
    let (batch, result) = host.dispatch_event(&event).expect("the warm-up dispatches");
    std::hint::black_box((batch.len(), result));

    ALLOCATIONS.with(|count| count.set(0));
    TRACKING.with(|tracking| tracking.set(true));
    let started = Instant::now();
    let (batch, result) = host.dispatch_event(&event).expect("the event dispatches");
    let spent = started.elapsed();
    std::hint::black_box((batch.len(), result));
    TRACKING.with(|tracking| tracking.set(false));
    let allocations = ALLOCATIONS.with(Cell::get);

    assert!(
        spent > Duration::from_millis(1),
        "the call took {spent:?}, under the budget"
    );
    assert_eq!(
        allocations, 0,
        "a slow call allocated {allocations} times writing its warning"
    );
}
