//! Whether the application is in the foreground, and whether the platform is saving power,
//! as the Renderer reports them.
//!
//! Both are read by application code that decides how much work to do: a push loop that
//! stops while the application is in the background, a poll that slows down in Low Power
//! Mode. That code usually runs on a worker thread, so the values live in atomics that any
//! thread reads without going through the UI thread, and a subscription wakes a worker
//! that waits for a change.
//!
//! The Renderer reports the lifecycle with `LifecycleStop` and `LifecycleStart`: on
//! Android at `onStop` and `onStart`, on iOS when the application enters the background
//! and comes back, and on the web when the page is hidden and shown again. A desktop window
//! has no such boundary and never sends them. Being inactive while still visible (Control
//! Centre over an iOS application, an incoming call) is not the background: the
//! application keeps drawing, and the window's focus says that it lost the user's
//! attention.
//!
//! The Renderer reports the power mode once before the first frame and again whenever it
//! changes. It slows nothing down on its own account. What to defer is the application's
//! choice; what the platform already does (capping the display's refresh rate, for one)
//! it keeps doing.
//!
//! A change costs one atomic write and one call to each subscriber, and allocates nothing.

use crate::schema::PowerMode;
use std::sync::Arc;
use std::sync::Mutex;
use std::sync::atomic::{AtomicU16, AtomicU64, Ordering};

/// Whether the application is on screen, as the Renderer last reported it.
#[derive(Clone, Copy, Debug, Default, Eq, Hash, PartialEq)]
pub enum AppLifecycle {
    /// The application is drawing. What it is until the Renderer says otherwise.
    #[default]
    Foreground,
    /// The platform stopped the application's UI: timers and animations are suppressed
    /// until it comes back.
    Background,
}

type Notify = Arc<dyn Fn() + Send + Sync>;

struct Subscriber {
    id: u64,
    notify: Notify,
}

/// `PowerMode::Unknown` as a word, the value before the Renderer has reported one.
const POWER_MODE_UNKNOWN: u16 = 3;

static POWER_MODE: AtomicU16 = AtomicU16::new(POWER_MODE_UNKNOWN);
static NEXT_ID: AtomicU64 = AtomicU64::new(1);
static LIFECYCLE_SUBSCRIBERS: Mutex<Vec<Subscriber>> = Mutex::new(Vec::new());
static POWER_SUBSCRIBERS: Mutex<Vec<Subscriber>> = Mutex::new(Vec::new());

/// Whether the application is in the foreground, as the Renderer last reported it.
///
/// Free to call from any thread, a worker included, and outside a component. It does not
/// record a read; a component that should run again on a change uses
/// [`crate::runtime::use_app_lifecycle`].
pub fn app_lifecycle() -> AppLifecycle {
    if crate::boundary::lifecycle_suppressed() {
        AppLifecycle::Background
    } else {
        AppLifecycle::Foreground
    }
}

/// Whether the platform is saving power, as the Renderer last reported it, or
/// `PowerMode::Unknown` before it has or where the platform has no such setting.
///
/// Free to call from any thread, a worker included, and outside a component. It does not
/// record a read; a component that should run again on a change uses
/// [`crate::runtime::use_power_mode`].
pub fn power_mode() -> PowerMode {
    PowerMode::try_from(POWER_MODE.load(Ordering::Acquire)).unwrap_or(PowerMode::Unknown)
}

/// Wakes the lifecycle's subscribers after the Host recorded a change. The Host has
/// already moved the state [`app_lifecycle`] reads, so a subscriber reads the new value.
pub(crate) fn lifecycle_changed() -> bool {
    wake(&LIFECYCLE_SUBSCRIBERS)
}

/// Records the Renderer's report and wakes the subscribers. Returns whether any was woken.
/// A report of the value already held wakes nobody.
pub(crate) fn publish_power_mode(mode: PowerMode) -> bool {
    let word = u16::from(mode);
    if POWER_MODE.swap(word, Ordering::AcqRel) == word {
        return false;
    }
    wake(&POWER_SUBSCRIBERS)
}

fn wake(subscribers: &Mutex<Vec<Subscriber>>) -> bool {
    // Called under the lock, which is what keeps this free of allocation. A callback that
    // subscribed or dropped a subscription of the same kind from inside itself would wait
    // on that lock forever, which the subscription functions say.
    let subscribers = subscribers
        .lock()
        .unwrap_or_else(|poison| poison.into_inner());
    for subscriber in subscribers.iter() {
        (subscriber.notify)();
    }
    !subscribers.is_empty()
}

fn subscribe(subscribers: &'static Mutex<Vec<Subscriber>>, notify: Notify) -> u64 {
    let id = NEXT_ID.fetch_add(1, Ordering::Relaxed);
    subscribers
        .lock()
        .unwrap_or_else(|poison| poison.into_inner())
        .push(Subscriber { id, notify });
    id
}

fn unsubscribe(subscribers: &'static Mutex<Vec<Subscriber>>, id: u64) {
    subscribers
        .lock()
        .unwrap_or_else(|poison| poison.into_inner())
        .retain(|subscriber| subscriber.id != id);
}

/// A registration for changes of the lifecycle, ended by dropping it. It may be held and
/// dropped on any thread.
pub struct AppLifecycleSubscription {
    id: u64,
}

/// Registers `notify` to be called each time the application goes to the background or
/// comes back. It is called on the UI thread, right after the change, and reads
/// [`app_lifecycle`] for the new value.
///
/// A worker that waits for the change hands the callback something that wakes it, such as
/// a channel's sender or a condition variable. The callback must not subscribe or drop a
/// lifecycle subscription itself.
pub fn subscribe_app_lifecycle(notify: Arc<dyn Fn() + Send + Sync>) -> AppLifecycleSubscription {
    AppLifecycleSubscription {
        id: subscribe(&LIFECYCLE_SUBSCRIBERS, notify),
    }
}

impl Drop for AppLifecycleSubscription {
    fn drop(&mut self) {
        unsubscribe(&LIFECYCLE_SUBSCRIBERS, self.id);
    }
}

/// A registration for changes of the power mode, ended by dropping it. It may be held and
/// dropped on any thread.
pub struct PowerModeSubscription {
    id: u64,
}

/// Registers `notify` to be called each time the power mode changes. It is called on the
/// UI thread, right after the change, and reads [`power_mode`] for the new value.
///
/// A worker that waits for the change hands the callback something that wakes it, such as
/// a channel's sender or a condition variable. The callback must not subscribe or drop a
/// power mode subscription itself.
pub fn subscribe_power_mode(notify: Arc<dyn Fn() + Send + Sync>) -> PowerModeSubscription {
    PowerModeSubscription {
        id: subscribe(&POWER_SUBSCRIBERS, notify),
    }
}

impl Drop for PowerModeSubscription {
    fn drop(&mut self) {
        unsubscribe(&POWER_SUBSCRIBERS, self.id);
    }
}

/// Forgets the power mode. Used between tests. The lifecycle is the Host's and is reset
/// by starting it again.
#[doc(hidden)]
pub fn reset_power_mode() {
    POWER_MODE.store(POWER_MODE_UNKNOWN, Ordering::Release);
}
