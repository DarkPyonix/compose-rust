//! Whether the application is in the foreground and whether the platform is saving power,
//! as the Renderer reports them: the power mode event on the wire, and how application
//! code and a worker thread read both.
//!
//! Both values are process-wide, so the tests here take one lock and run one at a time.

mod support;

use compose_rust::protocol::{HostEvent, ProtocolError, decode_event, encode_event};
use compose_rust::runtime::*;
use compose_rust::schema::{EVENT_SCHEMA, EventPayload, EventPayloadType};
use compose_rust::ui::*;
use compose_rust::{
    AppLifecycle, ComposeHost, PowerMode, app_lifecycle, power_mode, subscribe_app_lifecycle,
    subscribe_power_mode,
};
use std::alloc::{GlobalAlloc, Layout, System};
use std::cell::Cell;
use std::sync::atomic::{AtomicUsize, Ordering};
use std::sync::{Arc, Mutex, MutexGuard, mpsc};
use std::time::Duration;
use support::Tree;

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

/// Where the power mode report sits in the event vector, after every older record.
const POWER_AT: usize = 2858;
const POWER_LEN: usize = 20;

static ONE_AT_A_TIME: Mutex<()> = Mutex::new(());

fn one_at_a_time() -> MutexGuard<'static, ()> {
    ONE_AT_A_TIME
        .lock()
        .unwrap_or_else(|poison| poison.into_inner())
}

fn power(mode: PowerMode) -> HostEvent<'static> {
    HostEvent::new(0, 0, EventPayload::PowerModeChanged(mode))
}

fn lifecycle(running: bool) -> HostEvent<'static> {
    let payload = if running {
        EventPayload::LifecycleStart
    } else {
        EventPayload::LifecycleStop
    };
    HostEvent::new(0, 0, payload)
}

/// Starts a Host for `content` with the power mode forgotten and the UI running.
fn start(content: impl Fn() + Send + Sync + 'static) -> (ComposeHost, Tree) {
    compose_rust::app_state::reset_power_mode();
    let mut host = ComposeHost::with_content(content);
    let mut tree = Tree::default();
    tree.apply(host.rebuild().expect("the first batch encodes"));
    host.dispatch(lifecycle(true)).expect("the UI runs");
    (host, tree)
}

/// The record is 20 bytes under tag 85, the header and one mode word, and every mode comes
/// back as it went. The vector carries the low power report, with only the paste request
/// after it.
#[test]
fn fr93_power_mode_event_round_trips() {
    let schema = EVENT_SCHEMA
        .iter()
        .find(|event| event.name == "PowerModeChanged")
        .expect("PowerModeChanged is in the event schema");
    assert_eq!(schema.tag, 85);
    assert_eq!(schema.payload, EventPayloadType::PowerMode);
    let at = EVENT_SCHEMA
        .iter()
        .position(|event| event.name == "PowerModeChanged")
        .unwrap();
    assert_eq!(
        EVENT_SCHEMA[at + 1..]
            .iter()
            .map(|event| event.name)
            .collect::<Vec<_>>(),
        ["TextInput", "PasteRequested", "ImageError"],
        "the event table is append only: only the events added since follow it"
    );
    assert_eq!(
        [PowerMode::Normal, PowerMode::Low, PowerMode::Unknown].map(u16::from),
        [1, 2, 3]
    );

    for mode in [PowerMode::Normal, PowerMode::Low, PowerMode::Unknown] {
        let event = power(mode);
        let mut bytes = Vec::new();
        encode_event(&event, &mut bytes).unwrap();
        assert_eq!(bytes.len(), POWER_LEN);
        assert_eq!(&bytes[0..2], &85_u16.to_le_bytes());
        assert_eq!(&bytes[2..4], &20_u16.to_le_bytes());
        assert_eq!(&bytes[4..8], &0_u32.to_le_bytes());
        assert_eq!(&bytes[8..16], &0_u64.to_le_bytes());
        assert_eq!(&bytes[16..20], &u32::from(u16::from(mode)).to_le_bytes());
        assert_eq!(decode_event(&bytes), Ok(event));
    }

    let events = include_bytes!("vectors/events.bin");
    // Only the paste request's 47 bytes and the image error's 43 follow it.
    assert_eq!(events.len(), POWER_AT + POWER_LEN + 47 + 43);
    assert_eq!(
        decode_event(&events[POWER_AT..POWER_AT + POWER_LEN]),
        Ok(power(PowerMode::Low))
    );
    let mut encoded = Vec::new();
    encode_event(&power(PowerMode::Low), &mut encoded).unwrap();
    assert_eq!(encoded, &events[POWER_AT..POWER_AT + POWER_LEN]);
}

/// A mode word nobody named, and a record of another length, are protocol errors. So is a
/// report that names a node or a handler, because it is about the platform.
#[test]
fn fr93_unknown_power_mode_is_a_protocol_error() {
    let mut bytes = Vec::new();
    encode_event(&power(PowerMode::Low), &mut bytes).unwrap();
    for unknown in [0_u32, 4, 0xffff, 0x1_0002, u32::MAX] {
        let mut patched = bytes.clone();
        patched[16..20].copy_from_slice(&unknown.to_le_bytes());
        assert!(
            matches!(
                decode_event(&patched),
                Err(ProtocolError::InvalidValueKind(_))
            ),
            "{unknown} decoded as {:?}",
            decode_event(&patched)
        );
    }
    let mut long = bytes.clone();
    long[2..4].copy_from_slice(&24_u16.to_le_bytes());
    long.extend_from_slice(&[0; 4]);
    assert_eq!(decode_event(&long), Err(ProtocolError::InvalidRecordLength));
    let mut short = bytes[..16].to_vec();
    short[2..4].copy_from_slice(&16_u16.to_le_bytes());
    assert_eq!(
        decode_event(&short),
        Err(ProtocolError::InvalidRecordLength)
    );

    let _serial = one_at_a_time();
    let (mut host, _tree) = start(|| {});
    let mut named = power(PowerMode::Low);
    named.node_id = 3;
    assert!(matches!(
        host.dispatch(named),
        Err(ProtocolError::InvalidValueKind(_))
    ));
    let mut handled = power(PowerMode::Low);
    handled.handler_id = 9;
    assert!(matches!(
        host.dispatch(handled),
        Err(ProtocolError::InvalidValueKind(_))
    ));
    assert_eq!(power_mode(), PowerMode::Unknown);
}

static READER_RUNS: AtomicUsize = AtomicUsize::new(0);
static SIBLING_RUNS: AtomicUsize = AtomicUsize::new(0);

#[Composable]
fn LifecycleReader() {
    READER_RUNS.fetch_add(1, Ordering::SeqCst);
    Text!(format!("{:?}", use_app_lifecycle()));
}

#[Composable]
fn Sibling() {
    SIBLING_RUNS.fetch_add(1, Ordering::SeqCst);
    Text!("sibling");
}

#[Composable]
fn LifecycleApp() {
    Column!({
        LifecycleReader();
        Sibling();
    });
}

/// A stop moves `app_lifecycle()` to the background and runs again only the composable
/// that reads it; a start brings it back. A repeat of either changes nothing, and the stop
/// still holds a worker's frame request back the way it did before anyone could read it.
#[test]
fn fr93_lifecycle_events_reach_the_app_api() {
    let _serial = one_at_a_time();
    let (mut host, mut tree) = start(LifecycleApp);
    assert_eq!(app_lifecycle(), AppLifecycle::Foreground);
    assert_eq!(tree.texts(), vec!["Foreground", "sibling"]);
    let reader = READER_RUNS.load(Ordering::SeqCst);
    let sibling = SIBLING_RUNS.load(Ordering::SeqCst);

    let (batch, _) = host.dispatch(lifecycle(false)).unwrap();
    tree.apply(batch);
    assert_eq!(app_lifecycle(), AppLifecycle::Background);
    assert_eq!(tree.texts(), vec!["Background", "sibling"]);
    assert_eq!(READER_RUNS.load(Ordering::SeqCst), reader + 1);
    assert_eq!(
        SIBLING_RUNS.load(Ordering::SeqCst),
        sibling,
        "a composable that does not read the lifecycle is not run again"
    );

    // Timers stay suppressed: a worker's request is remembered, not delivered.
    compose_rust::request_frame_from_worker();

    let (batch, _) = host.dispatch(lifecycle(false)).unwrap();
    tree.apply(batch);
    assert_eq!(
        READER_RUNS.load(Ordering::SeqCst),
        reader + 1,
        "a repeat of the stop runs nobody"
    );

    let (batch, _) = host.dispatch(lifecycle(true)).unwrap();
    tree.apply(batch);
    assert_eq!(app_lifecycle(), AppLifecycle::Foreground);
    assert_eq!(tree.texts(), vec!["Foreground", "sibling"]);
    assert_eq!(READER_RUNS.load(Ordering::SeqCst), reader + 2);
    assert_eq!(SIBLING_RUNS.load(Ordering::SeqCst), sibling);
}

/// A worker that subscribed is woken on its own thread by a change of either value, reads
/// the new value without the UI thread, and is not woken by a repeat.
#[test]
fn fr93_power_mode_wakes_a_worker_subscription() {
    let _serial = one_at_a_time();
    let (mut host, _tree) = start(|| {});
    assert_eq!(power_mode(), PowerMode::Unknown);

    let (power_tx, power_rx) = mpsc::channel::<()>();
    let (lifecycle_tx, lifecycle_rx) = mpsc::channel::<()>();
    let power_tx = Mutex::new(power_tx);
    let lifecycle_tx = Mutex::new(lifecycle_tx);
    let power_subscription = subscribe_power_mode(Arc::new(move || {
        let _ = power_tx.lock().unwrap().send(());
    }));
    let lifecycle_subscription = subscribe_app_lifecycle(Arc::new(move || {
        let _ = lifecycle_tx.lock().unwrap().send(());
    }));
    let (seen_tx, seen_rx) = mpsc::channel();
    let worker = std::thread::spawn(move || {
        power_rx
            .recv_timeout(Duration::from_secs(10))
            .expect("the worker is woken by the power mode");
        let mode = power_mode();
        lifecycle_rx
            .recv_timeout(Duration::from_secs(10))
            .expect("the worker is woken by the lifecycle");
        let state = app_lifecycle();
        seen_tx.send((mode, state)).unwrap();
        // Nothing more arrives for the repeats.
        (
            power_rx.recv_timeout(Duration::from_millis(200)).is_err(),
            lifecycle_rx
                .recv_timeout(Duration::from_millis(200))
                .is_err(),
        )
    });

    host.dispatch(power(PowerMode::Low)).unwrap();
    assert_eq!(power_mode(), PowerMode::Low);
    host.dispatch(power(PowerMode::Low)).unwrap();
    host.dispatch(lifecycle(false)).unwrap();
    host.dispatch(lifecycle(false)).unwrap();

    let seen = seen_rx
        .recv_timeout(Duration::from_secs(10))
        .expect("the worker reports what it read");
    assert_eq!(seen, (PowerMode::Low, AppLifecycle::Background));
    let (no_power_repeat, no_lifecycle_repeat) = worker.join().unwrap();
    assert!(no_power_repeat, "a repeat of the power mode wakes nobody");
    assert!(no_lifecycle_repeat, "a repeat of the stop wakes nobody");

    drop(power_subscription);
    drop(lifecycle_subscription);
    host.dispatch(lifecycle(true)).unwrap();
    assert_eq!(app_lifecycle(), AppLifecycle::Foreground);
}

static POWER_READS: AtomicUsize = AtomicUsize::new(0);

#[Composable]
fn PowerReader() {
    POWER_READS.fetch_add(1, Ordering::SeqCst);
    Text!(format!("{:?}", use_power_mode()));
}

/// A component reading the power mode runs again on a change, and once the Host is warm a
/// change reaches a subscriber without touching the allocator.
#[test]
fn fr93_power_mode_event_allocates_nothing() {
    let _serial = one_at_a_time();
    let (mut host, mut tree) = start(PowerReader);
    assert_eq!(tree.texts(), vec!["Unknown"]);
    let (batch, _) = host.dispatch(power(PowerMode::Low)).unwrap();
    tree.apply(batch);
    assert_eq!(tree.texts(), vec!["Low"]);

    // The rest of this test is about the Host's own path: no composable reads the mode.
    drop(host);
    let (mut host, _tree) = start(|| {});
    let woken = Arc::new(AtomicUsize::new(0));
    let counter = woken.clone();
    let _subscription = subscribe_power_mode(Arc::new(move || {
        counter.fetch_add(1, Ordering::Relaxed);
    }));
    let modes = [PowerMode::Low, PowerMode::Normal];
    for round in 0..8 {
        host.dispatch(power(modes[round % 2])).unwrap();
    }
    let before = woken.load(Ordering::Relaxed);

    ALLOCATIONS.with(|count| count.set(0));
    TRACKING.with(|tracking| tracking.set(true));
    for round in 0..100 {
        std::hint::black_box(host.dispatch(power(modes[round % 2])).unwrap());
    }
    TRACKING.with(|tracking| tracking.set(false));
    let allocations = ALLOCATIONS.with(Cell::get);

    assert_eq!(woken.load(Ordering::Relaxed), before + 100);
    assert_eq!(
        allocations, 0,
        "a power mode change allocated {allocations} times in 100 reports"
    );
}
