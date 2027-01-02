use crate::Selection;
use crate::measure::MeasureResult;
use crate::protocol::{HostEvent, Mutation, PropertyValue, ProtocolError, decode_event};
use crate::runtime::Runtime;
use crate::schema::{
    AssetKind, EventPayload, IconRole, LoopMode, PROTOCOL_VERSION, SCHEMA_HASH, Theme,
};
use std::cell::RefCell;
use std::ffi::c_int;
use std::panic::{AssertUnwindSafe, catch_unwind};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex, OnceLock};
use std::task::{Context, Wake, Waker};

pub const STATUS_OK: i32 = 0;
pub const STATUS_PROTOCOL_ERROR: i32 = -1;
pub const STATUS_NOT_INITIALIZED: i32 = -2;
pub const STATUS_ALREADY_INITIALIZED: i32 = -3;
pub const STATUS_PANIC: i32 = -4;
/// There is no renderer in this build to run. Returned by the loop entry point, never by
/// a boundary call: a call could not have got this far without a renderer to make it.
pub const STATUS_NO_RENDERER: i32 = -5;
/// The application identifier given to `LaunchBuilder::identifier` breaks the rules for one,
/// so nothing was started. Returned by the loop entry point, never by a boundary call, and
/// said in a sentence on the standard error first.
pub const STATUS_INVALID_IDENTIFIER: i32 = -6;

/// What the process exits with when the renderer loop does not finish successfully.
///
/// 1, not the status itself: exit codes are a single byte on Unix, so `STATUS_NO_RENDERER`
/// would reach the shell as 251 and read as a signal rather than an ordinary failure.
const EXIT_FAILURE: i32 = 1;

/// What a drawing without a window answers when the picture and its buffer do not fit.
pub(crate) const DRAW_BAD_ARGUMENT: i32 = -1;
/// What it answers when there is nothing to draw with.
pub(crate) const DRAW_UNAVAILABLE: i32 = -5;

#[repr(C)]
#[derive(Clone, Copy, Debug)]
pub struct MutationBatch {
    pub ptr: *const u8,
    pub len: u32,
    pub result: i64,
}

impl Default for MutationBatch {
    fn default() -> Self {
        Self {
            ptr: std::ptr::null(),
            len: 0,
            result: 0,
        }
    }
}

/// The Renderer's half of the boundary, as the Host calls it.
#[derive(Clone, Copy)]
pub struct RendererApi {
    pub run: extern "C" fn() -> c_int,
    pub request_frame: extern "C" fn(),
    /// Reads `count` request records from the buffer and writes `count` results. Only on
    /// the UI thread, and normally from inside a Host call the Renderer made.
    pub measure: unsafe extern "C" fn(*const u8, u32, u32, *mut MeasureResult) -> i32,
}

static RENDERER_API: OnceLock<RendererApi> = OnceLock::new();
static FRAME_REQUESTED: AtomicBool = AtomicBool::new(false);
static EVENT_DISPATCH_ACTIVE: AtomicBool = AtomicBool::new(false);
static DEFERRED_FRAME_REQUEST: AtomicBool = AtomicBool::new(false);
/// Set between a stop and the start that follows it. While it is set a worker's frame
/// request is remembered but not delivered, so a process that is not on screen is never
/// asked to draw.
static LIFECYCLE_SUPPRESSED: AtomicBool = AtomicBool::new(false);

/// Whether the Renderer stopped the UI and has not started it again.
pub(crate) fn lifecycle_suppressed() -> bool {
    LIFECYCLE_SUPPRESSED.load(Ordering::Acquire)
}

pub fn install_renderer_api(api: RendererApi) -> Result<(), RendererApi> {
    RENDERER_API.set(api)
}

// `renderer_linked` is set by the build script, and only when a renderer was really
// linked. That is not the same as the feature being on: a documentation build turns the
// feature on and links nothing, and the result has to behave like the build it is.
#[cfg(all(renderer_linked, not(any(test, feature = "mock-renderer"))))]
unsafe extern "C" {
    fn compose_rust_renderer_run() -> c_int;
    fn compose_rust_renderer_request_frame();
    fn compose_rust_renderer_measure(
        requests: *const u8,
        length: u32,
        count: u32,
        results: *mut MeasureResult,
    ) -> i32;
}

#[cfg(all(renderer_linked, not(any(test, feature = "mock-renderer"))))]
extern "C" fn native_run() -> c_int {
    // The Linux static renderer refers to the five Host functions weakly, so that its own
    // test executable links without a Host, and a weak reference does not make a linker
    // pull in the code it names. This one does: running the renderer keeps them linked,
    // whichever object file of this crate the compiler happened to put them in.
    std::hint::black_box(&BOUNDARY_EXPORTS);
    // SAFETY: The application links the Renderer implementation of this declared C ABI.
    unsafe { compose_rust_renderer_run() }
}

#[cfg(all(renderer_linked, not(any(test, feature = "mock-renderer"))))]
extern "C" fn native_request_frame() {
    // SAFETY: The Renderer contract makes request_frame thread-safe.
    unsafe { compose_rust_renderer_request_frame() }
}

/// Draws one tree into `rgba` without a window. Only the renderers of the desktop have this
/// entry point, so nowhere else may name it.
///
/// Answers the moment drawn in milliseconds, or a negative status. The buffers are borrowed
/// for the call, and their lengths are what the Renderer checks the size against.
#[cfg(all(
    renderer_linked,
    any(target_os = "macos", target_os = "linux", target_os = "windows"),
    not(any(test, feature = "mock-renderer"))
))]
pub(crate) fn renderer_draw_offscreen(
    batch: &[u8],
    width_px: i32,
    height_px: i32,
    scale: f32,
    at_ms: i64,
    rgba: &mut [u8],
) -> i32 {
    unsafe extern "C" {
        fn compose_rust_renderer_draw_offscreen(
            batch: *const u8,
            batch_len: u32,
            width_px: i32,
            height_px: i32,
            scale: f32,
            at_ms: i64,
            rgba: *mut u8,
            rgba_len: u32,
        ) -> i32;
    }
    let (Ok(batch_len), Ok(rgba_len)) = (u32::try_from(batch.len()), u32::try_from(rgba.len()))
    else {
        return DRAW_BAD_ARGUMENT;
    };
    // The Kotlin/Native renderers refer to the Host functions, so an executable that only
    // draws has to keep them linked, as one that runs a window does.
    std::hint::black_box(&BOUNDARY_EXPORTS);
    // SAFETY: both buffers are borrowed for the whole call and are as long as is said.
    unsafe {
        compose_rust_renderer_draw_offscreen(
            batch.as_ptr(),
            batch_len,
            width_px,
            height_px,
            scale,
            at_ms,
            rgba.as_mut_ptr(),
            rgba_len,
        )
    }
}

/// There is nothing to draw with: no renderer is linked, or this platform's has no such entry.
#[cfg(not(all(
    renderer_linked,
    any(target_os = "macos", target_os = "linux", target_os = "windows"),
    not(any(test, feature = "mock-renderer"))
)))]
pub(crate) fn renderer_draw_offscreen(
    _batch: &[u8],
    _width_px: i32,
    _height_px: i32,
    _scale: f32,
    _at_ms: i64,
    _rgba: &mut [u8],
) -> i32 {
    DRAW_UNAVAILABLE
}

/// # Safety
/// As `compose_rust_renderer_measure`: readable requests, writable results.
#[cfg(all(renderer_linked, not(any(test, feature = "mock-renderer"))))]
unsafe extern "C" fn native_measure(
    requests: *const u8,
    length: u32,
    count: u32,
    results: *mut MeasureResult,
) -> i32 {
    // SAFETY: The caller's promise is passed on unchanged, and the Renderer refuses a call
    // from the wrong thread rather than measuring on it.
    unsafe { compose_rust_renderer_measure(requests, length, count, results) }
}

// The mock renderer and the crate's own tests drive the boundary directly and never want
// a window, so doing nothing is the correct answer for them and always has been.
#[cfg(any(test, feature = "mock-renderer"))]
extern "C" fn native_run() -> c_int {
    STATUS_OK
}

#[cfg(any(test, feature = "mock-renderer"))]
extern "C" fn native_request_frame() {}

// The mock renderer answers by fixed rules, so a test of the Host can predict every size.
#[cfg(any(test, feature = "mock-renderer"))]
use crate::measure::fake_measure as native_measure;

// A real build with no renderer. This used to return success, so an application built
// this way opened no window, drew nothing, printed nothing and exited 0, and there was
// no way to tell that from a program that had simply finished.
#[cfg(all(not(renderer_linked), not(any(test, feature = "mock-renderer"))))]
extern "C" fn native_run() -> c_int {
    eprintln!("{}", no_renderer_message());
    STATUS_NO_RENDERER
}

#[cfg(all(not(renderer_linked), not(any(test, feature = "mock-renderer"))))]
extern "C" fn native_request_frame() {}

/// There is nothing to measure with, which the caller hears as a refusal and carries on
/// past with every size at zero.
#[cfg(all(not(renderer_linked), not(any(test, feature = "mock-renderer"))))]
unsafe extern "C" fn native_measure(
    _requests: *const u8,
    _length: u32,
    _count: u32,
    _results: *mut MeasureResult,
) -> i32 {
    crate::measure::MEASURE_UNAVAILABLE
}

/// What a build with no renderer says on its way out.
///
/// Compiled into every build, not only the one that prints it, so that a test can read it
/// whatever the build it is running in was configured with.
pub fn no_renderer_message() -> String {
    format!(
        "compose-rust: this application was built without a renderer, so there is nothing\n\
         to draw with and nothing to draw on. Exiting {EXIT_FAILURE} rather than looking like\n\
         a program that ran and finished.\n\
         \n\
         A default `cargo build` links the renderer for the platform it is building for and\n\
         downloads it if it has to. A build reaches this message by turning that off:\n\
         \n\
         \x20   default-features = false, without re-enabling `native-renderer`\n\
         \x20   a documentation build, which has no network to fetch a renderer with\n\
         \n\
         Building for a test or with the `mock-renderer` feature is a third way, and that\n\
         one is silent on purpose: those builds drive the boundary directly and want no\n\
         window."
    )
}

fn renderer_api() -> RendererApi {
    RENDERER_API.get().copied().unwrap_or(RendererApi {
        run: native_run,
        request_frame: native_request_frame,
        measure: native_measure,
    })
}

/// Asks the Renderer to measure, through whichever Renderer is installed.
///
/// Crate-internal: the safe way in is `measure::measurer`, which only hands out the right
/// to call this inside a Host call. The pointers come from slices that outlive the call.
pub(crate) fn renderer_measure(
    requests: *const u8,
    length: u32,
    count: u32,
    results: *mut MeasureResult,
) -> i32 {
    // SAFETY: the caller passes a readable buffer of `length` bytes and room for `count`
    // results, both borrowed for the length of this call.
    unsafe { (renderer_api().measure)(requests, length, count, results) }
}

/// Coalesced wake used internally by the runtime's scheduler waker.
///
/// The flag spans the moment of delivery, not the wait for the frame that answers it. The
/// Renderer folds requests into its own frame clock, so however many arrive between two
/// frames it draws once; holding the flag until the frame came back would instead mean
/// that one request the Renderer was not yet listening for silenced every later one. That
/// happens on a cold start, where the first composition can be seconds after the first
/// worker request, and it leaves the application frozen with nothing to unfreeze it.
pub fn request_frame_from_worker() {
    if !FRAME_REQUESTED.swap(true, Ordering::AcqRel) {
        if LIFECYCLE_SUPPRESSED.load(Ordering::Acquire)
            || EVENT_DISPATCH_ACTIVE.load(Ordering::Acquire)
        {
            DEFERRED_FRAME_REQUEST.store(true, Ordering::Release);
        } else {
            (renderer_api().request_frame)();
            FRAME_REQUESTED.store(false, Ordering::Release);
        }
    }
}

thread_local! {
    /// How deep this thread is inside a Host call. A notification posted from inside one is
    /// written into the batch that call returns, so it needs no frame of its own.
    static HOST_CALL_DEPTH: std::cell::Cell<u32> = const { std::cell::Cell::new(0) };
}

/// Whether this thread is inside `rebuild`, `dispatch` or `render_frame` right now.
pub(crate) fn in_host_call() -> bool {
    HOST_CALL_DEPTH.with(std::cell::Cell::get) > 0
}

/// Host processing time above which a debug build writes a warning to standard error.
///
/// A 120 Hz display gives 8.33 ms for the whole frame, so a Host call that spends more
/// than 1 ms on handler work, diffing and batch encoding leaves too little room for the
/// Renderer to decode, lay out and draw.
#[cfg(any(test, all(debug_assertions, not(target_family = "wasm"))))]
const HOST_FRAME_BUDGET: std::time::Duration = std::time::Duration::from_millis(1);

/// Reports a warning when a Host frame call exceeded [`HOST_FRAME_BUDGET`].
///
/// The warning is handed over as format arguments, not a `String`: a slow frame is still a
/// frame, and building the text on the heap would make it allocate where a fast one does not.
#[cfg(any(test, all(debug_assertions, not(target_family = "wasm"))))]
fn warn_if_slow_host_frame(
    operation: &str,
    elapsed: std::time::Duration,
    mut report: impl FnMut(std::fmt::Arguments<'_>),
) {
    if elapsed <= HOST_FRAME_BUDGET {
        return;
    }
    let elapsed_ms = elapsed.as_secs_f64() * 1_000.0;
    report(format_args!(
        "compose-rust: Host {operation} took {elapsed_ms:.2} ms (budget is 1.00 ms)"
    ));
}

#[cfg(all(debug_assertions, not(target_family = "wasm")))]
thread_local! {
    /// Prevents nested Host entry points (`dispatch_event` calling `dispatch`) from
    /// timing and warning twice for the same frame call.
    static FRAME_TIMING_ACTIVE: std::cell::Cell<bool> = const { std::cell::Cell::new(false) };
}

#[cfg(test)]
thread_local! {
    static FRAME_WARNING_SINK: RefCell<Option<Vec<String>>> = const { RefCell::new(None) };
    static FRAME_ELAPSED_OVERRIDE: std::cell::Cell<Option<std::time::Duration>> =
        const { std::cell::Cell::new(None) };
}

#[cfg(all(debug_assertions, not(target_family = "wasm")))]
fn emit_slow_frame_warning(message: std::fmt::Arguments<'_>) {
    #[cfg(test)]
    {
        let captured = FRAME_WARNING_SINK.with(|sink| {
            if let Some(messages) = sink.borrow_mut().as_mut() {
                messages.push(message.to_string());
                true
            } else {
                false
            }
        });
        if captured {
            return;
        }
    }
    // Write directly to standard error rather than through `eprintln!` so the test
    // harness's heap-backed output capture does not retain warnings across thousands of
    // frames in memory-stability tests.
    let _ = std::io::Write::write_fmt(&mut std::io::stderr().lock(), format_args!("{message}\n"));
}

/// Times one Host frame entry point in debug builds on platforms with a monotonic clock,
/// warning when it exceeds [`HOST_FRAME_BUDGET`]. Compiles to nothing in release builds
/// and on wasm targets where `std::time::Instant::now` is unavailable.
#[cfg(all(debug_assertions, not(target_family = "wasm")))]
struct FrameTimingGuard {
    active: Option<(&'static str, std::time::Instant)>,
}

#[cfg(all(debug_assertions, not(target_family = "wasm")))]
impl FrameTimingGuard {
    fn enter(operation: &'static str) -> Self {
        // Standard error's lock boxes its mutex the first time it is taken. Taking it here,
        // on the first Host call, keeps that allocation out of the frame whose warning would
        // otherwise be the first thing to write there.
        static STDERR_READY: std::sync::Once = std::sync::Once::new();
        STDERR_READY.call_once(|| drop(std::io::stderr().lock()));
        let already_active = FRAME_TIMING_ACTIVE.with(|flag| flag.replace(true));
        if already_active {
            Self { active: None }
        } else {
            Self {
                active: Some((operation, std::time::Instant::now())),
            }
        }
    }
}

#[cfg(all(debug_assertions, not(target_family = "wasm")))]
impl Drop for FrameTimingGuard {
    fn drop(&mut self) {
        let Some((operation, started)) = self.active.take() else {
            return;
        };
        FRAME_TIMING_ACTIVE.with(|flag| flag.set(false));
        #[cfg(test)]
        let elapsed = FRAME_ELAPSED_OVERRIDE
            .with(std::cell::Cell::get)
            .unwrap_or_else(|| started.elapsed());
        #[cfg(not(test))]
        let elapsed = started.elapsed();
        warn_if_slow_host_frame(operation, elapsed, emit_slow_frame_warning);
    }
}

#[cfg(not(all(debug_assertions, not(target_family = "wasm"))))]
struct FrameTimingGuard;

#[cfg(not(all(debug_assertions, not(target_family = "wasm"))))]
impl FrameTimingGuard {
    fn enter(_operation: &'static str) -> Self {
        Self
    }
}

/// Marks the span of one Host call on this thread.
struct HostCallGuard;

impl HostCallGuard {
    fn enter() -> Self {
        HOST_CALL_DEPTH.with(|depth| depth.set(depth.get() + 1));
        Self
    }
}

impl Drop for HostCallGuard {
    fn drop(&mut self) {
        HOST_CALL_DEPTH.with(|depth| depth.set(depth.get().saturating_sub(1)));
    }
}

/// Asks for the frame that carries a queued notification out.
///
/// The one request a stopped UI does not hold back. Holding requests while the platform
/// has the UI off screen is right for timers and animations, which nobody is watching, and
/// wrong for a notification, whose whole point is the moment nobody is watching. So while
/// stopped this goes to the Renderer directly, and the Renderer serves it outside its
/// stopped frame clock. Everything else stays held, and the frame it was waiting for is
/// still delivered on start.
pub(crate) fn request_frame_for_notifications() {
    if LIFECYCLE_SUPPRESSED.load(Ordering::Acquire) {
        (renderer_api().request_frame)();
        return;
    }
    request_frame_from_worker();
}

struct EventDispatchGuard;

impl EventDispatchGuard {
    fn enter() -> Self {
        EVENT_DISPATCH_ACTIVE.store(true, Ordering::Release);
        Self
    }
}

impl Drop for EventDispatchGuard {
    fn drop(&mut self) {
        EVENT_DISPATCH_ACTIVE.store(false, Ordering::Release);
        if LIFECYCLE_SUPPRESSED.load(Ordering::Acquire) {
            return;
        }
        if DEFERRED_FRAME_REQUEST.swap(false, Ordering::AcqRel) {
            (renderer_api().request_frame)();
            FRAME_REQUESTED.store(false, Ordering::Release);
        }
    }
}

struct FrameWake;

impl Wake for FrameWake {
    fn wake(self: Arc<Self>) {
        request_frame_from_worker();
    }

    fn wake_by_ref(self: &Arc<Self>) {
        request_frame_from_worker();
    }
}

/// One streaming Text node's tail, accumulated between frames.
struct PendingAppend {
    node_id: u32,
    text: String,
    dirty: bool,
}

/// Makes the runtime a Host drives. Called once per Host, and again on a resync, which
/// is the one thing a diff against a lost node table cannot answer.
///
/// Shared across threads because `launch` runs on the Rust main thread and the Host is
/// built on the Renderer's UI thread, which is a different one under
/// `LoopMode::Renderer`. The runtime it makes is not shared: it lives and dies on the UI
/// thread.
pub type RuntimeFactory = Arc<dyn Fn() -> Box<dyn Runtime> + Send + Sync>;

pub struct Host {
    /// Kept so the tree can be built again from nothing when the Renderer asks for a
    /// resync, which is the one thing a diff against a lost node table cannot answer.
    factory: RuntimeFactory,
    theme: Theme,
    window: crate::schema::Window,
    runtime: Box<dyn Runtime>,
    frame_waker: Waker,
    pending_appends: Vec<PendingAppend>,
}

impl Host {
    /// A Host for the runtime `factory` makes, in the theme the application launched with.
    pub fn new(factory: impl Fn() -> Box<dyn Runtime> + Send + Sync + 'static) -> Self {
        Self::from_factory(Arc::new(factory), launched_theme())
    }

    /// The theme the application chose. Choosing nothing follows the host platform, with
    /// Material 3 where the platform has no look of its own.
    pub fn with_theme(
        factory: impl Fn() -> Box<dyn Runtime> + Send + Sync + 'static,
        theme: Theme,
    ) -> Self {
        Self::from_factory(Arc::new(factory), theme)
    }

    fn from_factory(factory: RuntimeFactory, theme: Theme) -> Self {
        // A fresh Host has not been measured yet, and the Renderer that is about to drive
        // it starts from the same assumption. Leaving a previous Host's last measurement
        // behind would put the two sides out of step, because the Renderer reports only
        // differences.
        crate::window::reset_window_size();
        // Messages queued against a Host that is going away would otherwise be said by
        // the one replacing it, out of any context that made them make sense.
        //
        crate::message::reset_messages();
        // A clipboard write is the same: it belongs to the Host that asked for it.
        crate::clipboard::reset_clipboard();
        // A question about where a position is on screen was asked of the old Renderer.
        crate::code::reset_position_queries();
        // The Renderer reports its zoom again at start, and a level the last Host asked for
        // and never sent is that Host's business.
        crate::zoom::reset_zoom();
        crate::native_view::reset_native_parents();
        // A web view's open requests, answers and commands were the old Renderer's.
        #[cfg(feature = "webview")]
        crate::web_view::reset();
        // The density is reported again at start as well, before the first frame.
        crate::density::reset_density();
        // The windows' commands and registrations belong to the Host that queued them.
        crate::windows::reset_windows();
        // The assets do not go with them. The Renderer this Host is about to talk to has
        // an empty cache, so every registration has to be made again, which is what this
        // does: the ids stay as they were and the bytes are queued for the first batch.
        //
        // Forgetting them instead is what this used to do, and it was wrong in a way that
        // only showed on the screen. A theme names its fonts by id and a window names its
        // icon by id, and both are built by the caller before the Host is made out of
        // them, so the ids travelled and the bytes they named had been thrown away.
        crate::asset::requeue_all();
        // The theme a running application changes from, and nothing queued against the
        // Host this one replaces.
        crate::theme::install(theme);
        let runtime = factory();
        Self {
            factory,
            theme,
            window: launched_window(),
            runtime,
            frame_waker: Waker::from(Arc::new(FrameWake)),
            pending_appends: Vec::new(),
        }
    }

    /// Replaces the window settings this Host was made with, which are the launch's. For a
    /// test or a tool that builds a Host without launching an application, such as one
    /// that wants several windows: `Window::new().with_windows()`.
    pub fn set_window(&mut self, window: crate::schema::Window) {
        self.window = window;
    }

    fn batch(&mut self) -> &mut crate::runtime::Batch {
        self.runtime.batch_mut()
    }

    pub fn rebuild(&mut self) -> Result<&[u8], ProtocolError> {
        let _call = HostCallGuard::enter();
        self.batch().begin();
        // One record at the root, before any node exists. The Renderer resolves roles to
        // values, so switching theme or colour scheme costs this one record rather than a
        // SetProp for every node in the tree.
        let (theme, window) = (self.theme, self.window);
        self.batch().set_theme(theme);
        // Beside the theme, and for the same reason: it is about the window rather than
        // any node in it, and it is settled once rather than every frame. The Renderer
        // reads it out of this batch before it stands the window up.
        self.batch().set_window(window);
        self.runtime.rebuild();
        self.flush_messages();
        self.arm_scheduler_wake();
        self.runtime.batch_mut().finish()
    }

    pub fn dispatch_event(&mut self, bytes: &[u8]) -> Result<(&[u8], i64), ProtocolError> {
        let _timing = FrameTimingGuard::enter("dispatch_event");
        let event = decode_event(bytes)?;
        self.dispatch(event)
    }

    /// The batch arena, reported to the Renderer on every boundary call.
    pub fn arena(&self) -> (*const u8, usize) {
        self.runtime.batch().arena()
    }

    /// Answers with the whole tree, for a Renderer that no longer has a node table.
    ///
    /// The Host keeps no shadow of what it has already sent, so the only way to produce a
    /// full-tree batch is to build the application again, and that resets component state.
    /// A Renderer that keeps its node table across a configuration change never needs
    /// this call, which is what the Android host does.
    pub fn resync(&mut self) -> Result<(&[u8], i64), ProtocolError> {
        *self = Self::from_factory(self.factory.clone(), self.theme);
        Ok((self.rebuild()?, 0))
    }

    /// Suppresses timers and animations while the UI is off screen, and releases the
    /// request that arrived while it was, so nothing is lost by stopping.
    ///
    /// A change also reaches the application: a component reading the lifecycle runs
    /// again, and a worker that subscribed is woken. A repeat of the same report reaches
    /// nobody.
    fn set_lifecycle_running(&mut self, running: bool) -> Result<(&[u8], i64), ProtocolError> {
        let changed = LIFECYCLE_SUPPRESSED.swap(!running, Ordering::AcqRel) == running;
        if running {
            if DEFERRED_FRAME_REQUEST.swap(false, Ordering::AcqRel) {
                (renderer_api().request_frame)();
            }
            FRAME_REQUESTED.store(false, Ordering::Release);
        }
        // An empty batch, not a frame, when nothing reads the lifecycle: starting again
        // is the Renderer's cue to draw, and it asks for that frame itself.
        self.batch().begin();
        if changed && crate::app_state::lifecycle_changed() {
            self.runtime.render(None);
            self.flush_messages();
            self.arm_scheduler_wake();
        }
        Ok((self.runtime.batch_mut().finish()?, 0))
    }

    /// Renders what the runtime has waiting, writes the Host's own records after it, and
    /// closes the batch. The tail every call that renders shares.
    fn render_and_finish(&mut self, result: i64) -> Result<(&[u8], i64), ProtocolError> {
        self.batch().begin();
        self.runtime.render(None);
        self.flush_messages();
        self.arm_scheduler_wake();
        Ok((self.runtime.batch_mut().finish()?, result))
    }

    /// An empty batch, for an event that changed nothing anyone is reading.
    fn empty_batch(&mut self) -> Result<(&[u8], i64), ProtocolError> {
        self.batch().begin();
        Ok((self.runtime.batch_mut().finish()?, 0))
    }

    /// Hands a pressed notification to the components listening for one.
    ///
    /// No node and no handler: the notification is not in the tree, and the component that
    /// posted it may be long gone. What it carries is the key, which the application reads.
    fn notification_activated(
        &mut self,
        action: u32,
        key: &str,
    ) -> Result<(&[u8], i64), ProtocolError> {
        let woke = {
            let _dispatch_guard = EventDispatchGuard::enter();
            crate::notification::activate(crate::notification::NotificationActivation {
                key: key.to_owned(),
                action,
            })
        };
        self.batch().begin();
        if woke {
            self.runtime.render(None);
        }
        self.flush_messages();
        self.arm_scheduler_wake();
        Ok((self.runtime.batch_mut().finish()?, 0))
    }

    /// Records whether notifications may be shown, and renders the components that asked.
    ///
    /// The same shape as the resolved design system: sent once after start and again only
    /// when it changes, and a repeat wakes nobody.
    fn publish_notification_permission(
        &mut self,
        state: crate::schema::NotificationPermission,
    ) -> Result<(&[u8], i64), ProtocolError> {
        self.batch().begin();
        if crate::notification::publish_permission(state) {
            self.runtime.render(None);
        }
        self.flush_messages();
        self.arm_scheduler_wake();
        Ok((self.runtime.batch_mut().finish()?, 0))
    }

    /// Records which design system the Renderer resolved the theme to.
    ///
    /// The same shape as a size class arriving: it belongs to no node and no handler, and
    /// a repeat of the same answer wakes nothing, so an application that never asks pays
    /// a comparison once per change and nothing per frame.
    fn publish_design_system(
        &mut self,
        system: crate::schema::DesignSystem,
    ) -> Result<(&[u8], i64), ProtocolError> {
        if crate::design::publish(system) {
            return self.render_and_finish(0);
        }
        self.empty_batch()
    }

    /// Records how large the Renderer is drawing, and wakes the components that read it.
    ///
    /// The level the Renderer reports is also kept as the window's own, so a resync
    /// rebuilds the window at the level the reader is looking at rather than at one the
    /// application asked for before the reader changed it.
    fn publish_zoom(&mut self, k: f32, os: f32, level: i32) -> Result<(&[u8], i64), ProtocolError> {
        let level = i8::try_from(level).map_err(|_| ProtocolError::InvalidValueKind(0))?;
        if self.window.zoom_level.is_some() {
            self.window.zoom_level = Some(level);
        }
        if crate::zoom::publish(crate::zoom::Zoom { k, os, level }) {
            return self.render_and_finish(0);
        }
        self.empty_batch()
    }

    /// Records how large one window is drawing, and wakes the components in that window
    /// that read it.
    fn publish_window_zoom(
        &mut self,
        window: u32,
        k: f32,
        os: f32,
        level: i32,
    ) -> Result<(&[u8], i64), ProtocolError> {
        let level = i8::try_from(level).map_err(|_| ProtocolError::InvalidValueKind(0))?;
        if crate::zoom::publish_window(window, crate::zoom::Zoom { k, os, level }) {
            return self.render_and_finish(0);
        }
        self.empty_batch()
    }

    /// Records how many device pixels one dp covers, and wakes whoever reads it.
    fn publish_density(&mut self, scale: f32) -> Result<(&[u8], i64), ProtocolError> {
        if crate::density::publish(scale) {
            return self.render_and_finish(0);
        }
        self.empty_batch()
    }

    /// Records the density of one window, and wakes whoever reads it for that window.
    fn publish_window_density(
        &mut self,
        window: u32,
        scale: f32,
    ) -> Result<(&[u8], i64), ProtocolError> {
        if crate::density::publish_window(window, scale) {
            return self.render_and_finish(0);
        }
        self.empty_batch()
    }

    /// Hands a window nobody has a node for to the components that listen for one.
    fn window_requested(&mut self, key: &str, request: u32) -> Result<(&[u8], i64), ProtocolError> {
        let requested = crate::windows::WindowRequest {
            key: key.to_owned(),
            request,
        };
        let mut delivered = false;
        {
            let _dispatch_guard = EventDispatchGuard::enter();
            self.runtime
                .run_in_context(&mut || delivered = crate::windows::deliver_request(&requested));
        }
        if !delivered {
            return self.empty_batch();
        }
        self.render_and_finish(0)
    }

    /// Hands the end of a file dialog to the callback that asked for it.
    ///
    /// No node and no handler: a dialog is not in the tree, and the request number names the
    /// callback. An answer nobody is waiting for is dropped.
    fn file_dialog_result(
        &mut self,
        request: u32,
        status: crate::schema::FileDialogStatus,
        filter: u32,
        paths: &str,
    ) -> Result<(&[u8], i64), ProtocolError> {
        let mut delivered = false;
        {
            let _dispatch_guard = EventDispatchGuard::enter();
            self.runtime.run_in_context(&mut || {
                delivered = crate::file_dialog::deliver(request, status, filter, paths)
            });
        }
        if !delivered {
            return self.empty_batch();
        }
        self.render_and_finish(0)
    }

    /// Hands what a clipboard read found to the callback that asked for it.
    ///
    /// No node and no handler, like a file dialog's end: the request number names the
    /// callback, and an answer nobody is waiting for is dropped.
    fn clipboard_text(
        &mut self,
        request: u32,
        status: u32,
        len: u32,
        text: &str,
    ) -> Result<(&[u8], i64), ProtocolError> {
        let mut delivered = false;
        {
            let _dispatch_guard = EventDispatchGuard::enter();
            self.runtime.run_in_context(&mut || {
                delivered = crate::clipboard::deliver_read(request, status, len, text)
            });
        }
        if !delivered {
            return self.empty_batch();
        }
        self.render_and_finish(0)
    }

    /// Hands where a position of a code editor is to the query that asked. The callback
    /// runs like a handler, and what it changes is in the batch this call returns. An
    /// answer nobody is waiting for any more is dropped.
    fn position_rect(
        &mut self,
        request: u32,
        rect: Option<crate::code::CodeRect>,
    ) -> Result<(&[u8], i64), ProtocolError> {
        let mut delivered = false;
        {
            let _dispatch_guard = EventDispatchGuard::enter();
            self.runtime.run_in_context(&mut || {
                delivered = crate::code::deliver_position_rect(request, rect)
            });
        }
        if !delivered {
            return self.empty_batch();
        }
        self.render_and_finish(0)
    }

    /// Hands the Renderer's answer to whoever asked for it: an operation on a file picked on
    /// the web when the request number has its top bit set, a storage operation otherwise.
    ///
    /// The future that waits for it wakes here, and what the code awaiting it changes is
    /// in the batch this call returns. An answer nobody is waiting for any more is dropped.
    fn io_answer(
        &mut self,
        request: u32,
        status: crate::schema::IoStatus,
        data: &[u8],
    ) -> Result<(&[u8], i64), ProtocolError> {
        let mut awaited = false;
        {
            let _dispatch_guard = EventDispatchGuard::enter();
            self.runtime.run_in_context(&mut || {
                // File operations number their requests with the top bit set and storage
                // never does, so the number alone says whose answer this is.
                awaited = if request & crate::picked_file::REQUEST_BIT != 0 {
                    crate::picked_file::deliver_io(request, status, data)
                } else {
                    crate::storage::deliver_answer(request, status, data)
                }
            });
        }
        if !awaited {
            return self.empty_batch();
        }
        self.render_and_finish(0)
    }

    /// Hands files the Renderer now holds handles for to whoever asked: a folder's listing or
    /// child, or a file dialog, which receives them as `webfile:` references.
    #[allow(clippy::too_many_arguments)]
    fn file_handles(
        &mut self,
        request: u32,
        status: crate::schema::FileDialogStatus,
        filter: u32,
        delivery: crate::schema::FileDelivery,
        first_handle: u32,
        names: &str,
        kinds: &str,
    ) -> Result<(&[u8], i64), ProtocolError> {
        let mut delivered = false;
        {
            let _dispatch_guard = EventDispatchGuard::enter();
            self.runtime.run_in_context(&mut || {
                delivered = crate::picked_file::deliver_handles(
                    request,
                    status,
                    filter,
                    delivery,
                    first_handle,
                    names,
                    kinds,
                )
            });
        }
        if !delivered {
            return self.empty_batch();
        }
        self.render_and_finish(0)
    }

    /// Tells the components that listen that the application was opened with no window.
    fn application_reopen(&mut self) -> Result<(&[u8], i64), ProtocolError> {
        let mut delivered = false;
        {
            let _dispatch_guard = EventDispatchGuard::enter();
            self.runtime
                .run_in_context(&mut || delivered = crate::windows::deliver_reopen());
        }
        if !delivered {
            return self.empty_batch();
        }
        self.render_and_finish(0)
    }

    pub fn dispatch(&mut self, event: HostEvent<'_>) -> Result<(&[u8], i64), ProtocolError> {
        let _timing = FrameTimingGuard::enter("dispatch");
        let _call = HostCallGuard::enter();
        // These address the Host itself: no node, no handler, and an answer before
        // anything is looked up.
        match event.payload {
            EventPayload::Resync => return self.resync(),
            EventPayload::DesignSystemResolved(system) => {
                return self.publish_design_system(system);
            }
            EventPayload::LifecycleStart => return self.set_lifecycle_running(true),
            EventPayload::LifecycleStop => return self.set_lifecycle_running(false),
            EventPayload::NotificationActivated { action, key } => {
                if event.node_id != 0 || event.handler_id != 0 {
                    return Err(ProtocolError::InvalidValueKind(0));
                }
                return self.notification_activated(action, key);
            }
            EventPayload::NotificationPermissionChanged(state) => {
                if event.node_id != 0 || event.handler_id != 0 {
                    return Err(ProtocolError::InvalidValueKind(0));
                }
                return self.publish_notification_permission(state);
            }
            // About the platform, like the permission above: no node and no handler, and
            // a repeat of the same answer wakes nobody.
            EventPayload::ReducedMotionChanged(state) => {
                if event.node_id != 0 || event.handler_id != 0 {
                    return Err(ProtocolError::InvalidValueKind(0));
                }
                self.batch().begin();
                if crate::animation::publish_reduced_motion(state) {
                    self.runtime.render(None);
                }
                self.flush_messages();
                self.arm_scheduler_wake();
                return Ok((self.runtime.batch_mut().finish()?, 0));
            }
            // Whether the platform is saving power, the same kind of report: no node, no
            // handler, and only a change wakes anyone.
            EventPayload::PowerModeChanged(mode) => {
                if event.node_id != 0 || event.handler_id != 0 {
                    return Err(ProtocolError::InvalidValueKind(0));
                }
                self.batch().begin();
                if crate::app_state::publish_power_mode(mode) {
                    self.runtime.render(None);
                }
                self.flush_messages();
                self.arm_scheduler_wake();
                return Ok((self.runtime.batch_mut().finish()?, 0));
            }
            // The system's light or dark appearance, the same kind of report: no node, no
            // handler, and only a change wakes anyone.
            EventPayload::ColorSchemeChanged(scheme) => {
                if event.node_id != 0 || event.handler_id != 0 {
                    return Err(ProtocolError::InvalidValueKind(0));
                }
                self.batch().begin();
                if crate::theme::publish_system_color_scheme(scheme) {
                    self.runtime.render(None);
                }
                self.flush_messages();
                self.arm_scheduler_wake();
                return Ok((self.runtime.batch_mut().finish()?, 0));
            }
            // A moment in an animation the Renderer is playing. It names the node the
            // animation plays on but no handler: whoever registered for animation events
            // hears about it, and what they change is rendered in the same call, so a
            // handler that starts the next animation does not leave a frame between them.
            EventPayload::AnimationEvent {
                animation_id,
                kind,
                property,
                slot,
                iteration,
                elapsed_ms,
                time_nanos,
            } => {
                if event.handler_id != 0 {
                    return Err(ProtocolError::InvalidValueKind(0));
                }
                let moment = crate::animation::AnimationMoment {
                    node_id: event.node_id,
                    animation_id,
                    kind,
                    property,
                    slot,
                    iteration,
                    elapsed_ms,
                    time_nanos,
                };
                let _dispatch_guard = EventDispatchGuard::enter();
                let mut delivered = false;
                self.runtime
                    .run_in_context(&mut || delivered = crate::animation::deliver(moment));
                if !delivered {
                    return self.empty_batch();
                }
                return self.render_and_finish(0);
            }
            EventPayload::ZoomChanged { k, os, level } => {
                if event.handler_id != 0 {
                    return Err(ProtocolError::InvalidValueKind(0));
                }
                // In a multi-window application the report names the window it is about
                //; a single window's is node 0.
                if event.node_id != 0 {
                    if !self.runtime.is_window(event.node_id) {
                        return Err(ProtocolError::InvalidValueKind(0));
                    }
                    return self.publish_window_zoom(event.node_id, k, os, level);
                }
                return self.publish_zoom(k, os, level);
            }
            // The same kind of report as the zoom: no handler, the window it is about in
            // a multi-window application and node 0 otherwise. The record's decoder
            // refuses a scale that is not a positive number, and an event built in
            // process has not been through it, so it is refused here as well.
            EventPayload::DensityChanged { scale } => {
                if event.handler_id != 0 || scale.is_nan() || scale <= 0.0 {
                    return Err(ProtocolError::InvalidValueKind(0));
                }
                if event.node_id != 0 {
                    if !self.runtime.is_window(event.node_id) {
                        return Err(ProtocolError::InvalidValueKind(0));
                    }
                    return self.publish_window_density(event.node_id, scale);
                }
                return self.publish_density(scale);
            }
            // A font the Renderer needs the bytes of: no node and no handler. The answer is the
            // registration the application set aside, on the batch this call returns. An id
            // nothing was set aside under changes nothing and is refused, once, for this event.
            EventPayload::AssetWanted { asset_id } => {
                if event.node_id != 0 || event.handler_id != 0 {
                    return Err(ProtocolError::InvalidValueKind(0));
                }
                if !crate::asset::want(asset_id) {
                    return Err(ProtocolError::UnknownAsset(asset_id));
                }
                self.batch().begin();
                self.flush_messages();
                self.arm_scheduler_wake();
                return Ok((self.runtime.batch_mut().finish()?, 0));
            }
            // The two events that belong to the application and to no window: no node and
            // no handler, and an answer before anything is looked up.
            EventPayload::WindowRequested { key, request } => {
                if event.node_id != 0 || event.handler_id != 0 {
                    return Err(ProtocolError::InvalidValueKind(0));
                }
                return self.window_requested(key, request);
            }
            EventPayload::ApplicationReopen => {
                if event.node_id != 0 || event.handler_id != 0 {
                    return Err(ProtocolError::InvalidValueKind(0));
                }
                return self.application_reopen();
            }
            // The end of a file dialog: the Host's own business, found by request number.
            EventPayload::FileDialogResult {
                request,
                status,
                filter,
                paths,
            } => {
                if event.node_id != 0 || event.handler_id != 0 {
                    return Err(ProtocolError::InvalidValueKind(0));
                }
                return self.file_dialog_result(request, status, filter, paths);
            }
            // What a clipboard read found: the Host's own business, found by request number.
            EventPayload::ClipboardText {
                request,
                status,
                len,
                text,
            } => {
                if event.node_id != 0 || event.handler_id != 0 {
                    return Err(ProtocolError::InvalidValueKind(0));
                }
                return self.clipboard_text(request, status, len, text);
            }
            // The answer to a storage operation, or to an operation on a file picked on the
            // web, found by request number like a clipboard read.
            EventPayload::IoAnswer {
                request,
                status,
                data,
            } => {
                if event.node_id != 0 || event.handler_id != 0 {
                    return Err(ProtocolError::InvalidValueKind(0));
                }
                return self.io_answer(request, status, data);
            }
            // Files the Renderer holds handles for, for a dialog or a folder that asked.
            EventPayload::FileHandles {
                request,
                status,
                filter,
                delivery,
                first_handle,
                names,
                kinds,
            } => {
                if event.node_id != 0 || event.handler_id != 0 {
                    return Err(ProtocolError::InvalidValueKind(0));
                }
                return self.file_handles(
                    request,
                    status,
                    filter,
                    delivery,
                    first_handle,
                    names,
                    kinds,
                );
            }
            // Where a position of a code editor is on screen: the answer to a query an
            // application asked, found by request number. It names the editor it is about
            // and no handler.
            EventPayload::PositionRect { request, rect } => {
                if event.handler_id != 0 {
                    return Err(ProtocolError::InvalidValueKind(0));
                }
                return self.position_rect(request, rect);
            }
            // Where Android keeps the application's files. Operations that were waiting for
            // it go to the storage thread, which wakes them when they finish.
            // Where one window's platform views are made: the Host's own business, named by
            // the window it is about. Whoever subscribed is woken and the change rendered.
            EventPayload::NativeViewParent {
                handle,
                kind,
                scale,
            } => {
                if event.handler_id != 0
                    || (event.node_id != 0 && !self.runtime.is_window(event.node_id))
                {
                    return Err(ProtocolError::InvalidValueKind(0));
                }
                let parent = crate::native_view::NativeParent {
                    window: event.node_id,
                    handle,
                    kind,
                    scale,
                };
                if crate::native_view::publish(parent) {
                    return self.render_and_finish(0);
                }
                return self.empty_batch();
            }
            EventPayload::StorageLocation(path) => {
                if event.node_id != 0 || event.handler_id != 0 {
                    return Err(ProtocolError::InvalidValueKind(0));
                }
                crate::storage::set_android_files(path);
                return self.empty_batch();
            }
            _ => {}
        }
        // The window's size belongs to no node and no handler: the Renderer measures the
        // root content and reports it. It takes the same synchronous path as every other
        // event, so the batch it produces is applied in the frame that asked for it.
        if let EventPayload::WindowSizeChanged {
            width_dp,
            height_dp,
            class,
            height_class,
            safe_area_top,
            safe_area_leading,
            safe_area_trailing,
            safe_area_bottom,
        } = event.payload
        {
            // Node id zero is the window; anything else is one of its nodes. One event
            // for both, because they are the same fact measured at two scales and a
            // second way of saying it would be a second thing to keep in step.
            let size = crate::window::WindowSize::new(width_dp, height_dp, class, height_class)
                .with_safe_area(crate::window::WindowSafeArea {
                    top: safe_area_top,
                    leading: safe_area_leading,
                    trailing: safe_area_trailing,
                    bottom: safe_area_bottom,
                });
            // A window's report names the window's node, and that is not an
            // observed node: it is the same fact for a window of its own.
            if event.node_id != 0 && self.runtime.is_window(event.node_id) {
                if !crate::window::publish_window(event.node_id, size) {
                    return self.empty_batch();
                }
                return self.render_and_finish(0);
            }
            if event.node_id != 0 {
                let woke = self
                    .runtime
                    .size_token(event.node_id)
                    .is_some_and(|token| crate::window::publish_node(token, size));
                if !woke {
                    return self.empty_batch();
                }
                return self.render_and_finish(0);
            }
            crate::window::publish(size);
            return self.render_and_finish(0);
        }
        // The action on a transient message. It belongs to no node, because the message is
        // not in the tree, so it is found by its handler id alone and the event carries the
        // "no node" id the Renderer uses for anything the tree does not own.
        let message_action = match event.payload {
            EventPayload::Clicked => crate::message::take_action(event.handler_id),
            _ => None,
        };
        if let Some((mut action, context)) = message_action {
            if event.node_id != 0 {
                return Err(ProtocolError::InvalidValueKind(0));
            }
            let _dispatch_guard = EventDispatchGuard::enter();
            let mut ran = false;
            self.runtime
                .run_in_context(&mut || ran = context.run(&mut *action));
            // A context that is gone dropped the action, so nothing changed.
            if !ran {
                return self.empty_batch();
            }
            return self.render_and_finish(0);
        }
        // Everything else names a handler on a node, and handlers belong to the runtime.
        if let EventPayload::ProtocolError { .. } = event.payload {
            return Err(ProtocolError::InvalidValueKind(0));
        }
        let _dispatch_guard = EventDispatchGuard::enter();
        let result = match self.runtime.handle_event(&event) {
            Ok(result) => result,
            // A platform view that had the focus gives it back when its node is removed, and
            // by then the handler went with the node. Nobody is left to tell, which is no
            // fault of the Renderer's.
            Err(_)
                if matches!(
                    event.payload,
                    EventPayload::NativeViewFocus { focused: false }
                ) =>
            {
                return self.empty_batch();
            }
            Err(error) => return Err(error),
        };
        self.render_and_finish(result)
    }

    pub fn render_frame(&mut self, frame_time_nanos: u64) -> Result<&[u8], ProtocolError> {
        let _timing = FrameTimingGuard::enter("render_frame");
        let _call = HostCallGuard::enter();
        if LIFECYCLE_SUPPRESSED.load(Ordering::Acquire) {
            // The platform has the UI off screen and the Renderer called anyway, which it
            // does for one reason: a notification was queued, and a notification is what
            // has to get out while nobody is looking. Only that goes. The components are
            // not rendered and the held frame request is left held, so timers and
            // animations stay suppressed until start delivers it.
            // A web screen covers the application, so its end usually arrives here. What its
            // handler changes is drawn once the UI is back.
            self.batch().begin();
            self.deliver_web_screens();
            self.flush_notifications();
            return self.runtime.batch_mut().finish();
        }
        FRAME_REQUESTED.store(false, Ordering::Release);
        EVENT_DISPATCH_ACTIVE.store(false, Ordering::Release);
        DEFERRED_FRAME_REQUEST.store(false, Ordering::Release);
        // A browser has no thread to wait for midnight on, so the date is checked here,
        // before the components render, and a reader it wakes renders in this frame.
        #[cfg(target_family = "wasm")]
        crate::time::on_frame();
        self.batch().begin();
        self.deliver_web_screens();
        self.runtime.render(Some(frame_time_nanos));
        self.flush_pending_appends();
        self.flush_messages();
        self.arm_scheduler_wake();
        self.runtime.batch_mut().finish()
    }

    /// Tells the application about a web screen that ended or blocked something since the
    /// last frame.
    #[cfg(any(test, all(target_os = "android", feature = "webview")))]
    fn deliver_web_screens(&mut self) {
        if crate::web_screen::has_news() {
            self.runtime
                .run_in_context(&mut crate::web_screen::deliver_news);
        }
    }

    /// Only an Android application with web content has web screens.
    #[cfg(not(any(test, all(target_os = "android", feature = "webview"))))]
    fn deliver_web_screens(&mut self) {}

    /// Queues a streamed tail for the next frame. Tokens arriving inside one frame are
    /// merged into a single `AppendText` record, so a token never costs a batch of its own.
    pub fn append_text(&mut self, node_id: u32, tail: &str) {
        match self
            .pending_appends
            .iter_mut()
            .find(|pending| pending.node_id == node_id)
        {
            Some(pending) => {
                pending.text.push_str(tail);
                pending.dirty = true;
            }
            None => self.pending_appends.push(PendingAppend {
                node_id,
                text: tail.to_owned(),
                dirty: true,
            }),
        }
        // Repeated calls collapse into one frame request; see `request_frame_from_worker`.
        request_frame_from_worker();
    }

    /// Writes whatever the tree asked to say during this call into the batch it produced.
    ///
    /// A message therefore arrives in the same call as the change it is about, which is
    /// what makes "deleted" and the row disappearing one frame rather than two.
    fn flush_messages(&mut self) {
        // A theme the application changed during this call, one record for the whole
        // tree. Kept as the Host's own as well, so a resync rebuilds with it.
        if let Some(theme) = crate::theme::take_pending() {
            self.theme = theme;
            self.batch().set_theme(theme);
        }
        // A zoom level the application asked for, on the window record that carries it.
        if let Some(level) = crate::zoom::take_pending_level() {
            self.window.zoom_level = Some(level);
            let window = self.window;
            self.batch().set_window(window);
        }
        // What the application asked of a window that happens once: forward, a theme of its
        // own, a zoom level of its own.
        {
            let batch = self.runtime.batch_mut();
            crate::windows::drain_commands(|command| match command {
                crate::windows::Command::Focus(node_id) => {
                    batch.write(Mutation::FocusWindow { node_id });
                }
                crate::windows::Command::Theme(node_id, theme) => {
                    batch.write(Mutation::SetWindowTheme { node_id, theme });
                }
                crate::windows::Command::ZoomLevel(node_id, level) => {
                    batch.write(Mutation::SetProp {
                        node_id,
                        property: crate::schema::PropertyKind::WindowZoomLevel,
                        value: PropertyValue::Integer(i64::from(level)),
                    });
                }
            });
        }
        let batch = self.runtime.batch_mut();
        // Registrations first. Not because the Renderer needs them first, it applies the
        // whole batch before drawing any of it, but because a batch read by a person
        // debugging one reads in the order the screen was built.
        crate::asset::drain(|pending| match pending.font_in_place() {
            Some(font) => batch.register_static_font(pending.asset_id, font),
            None => batch.register_asset(pending.asset_id, pending.kind, &pending.bytes),
        });
        crate::asset::drain_releases(|asset_id| batch.release_asset(asset_id));
        crate::message::drain(|message| {
            batch.show_window_message(
                message.handler_id,
                &message.text,
                &message.action,
                message.duration,
                message.placement,
                message.offset_dp,
                message.window_id,
            );
        });
        self.flush_notifications();
        // Text the application asked to put on the clipboard, in the order it asked.
        let batch = self.runtime.batch_mut();
        crate::clipboard::drain(|text| batch.set_clipboard_text(text));
        // Clipboard reads, each answered later by one event with its number.
        let batch = self.runtime.batch_mut();
        crate::clipboard::drain_reads(|request| batch.read_clipboard(request));
        // Storage operations the Renderer carries out, on the web, in the order asked.
        let batch = self.runtime.batch_mut();
        crate::storage::drain_calls(|call| batch.storage_call(call));
        // File dialogs an application asked for, from a handler, a component or a worker.
        let batch = self.runtime.batch_mut();
        crate::file_dialog::drain(|request| batch.file_dialog(request));
        // Handles the Host let go of, then the operations asked of the files it holds.
        let batch = self.runtime.batch_mut();
        let calls = std::cell::RefCell::new(batch);
        crate::picked_file::drain(
            |handle| calls.borrow_mut().release_file_handle(handle),
            |call| calls.borrow_mut().file_call(call),
        );
        // Animations an application started from a handler, a component or a worker.
        let batch = self.runtime.batch_mut();
        crate::animation::drain(|mutation| batch.write(mutation));
        // What web view handles asked of their pages, and the answers to the pages'
        // requests, workers' answers among them.
        #[cfg(feature = "webview")]
        crate::web_view::drain(self.runtime.batch_mut());
    }

    /// Writes the notification commands waiting in the Host into this batch.
    ///
    /// Workers queue them from their own threads; this is the one place they leave, on the
    /// UI thread, inside a call. One atomic read when there are none.
    fn flush_notifications(&mut self) {
        let batch = self.runtime.batch_mut();
        let posts = crate::notification::drain(|command| batch.notification(command));
        crate::notification::note_posted(posts);
    }

    fn flush_pending_appends(&mut self) {
        let batch = self.runtime.batch_mut();
        for pending in &self.pending_appends {
            if pending.dirty {
                batch.append_text_node(pending.node_id, &pending.text);
            }
        }
        // Buffers are kept so steady-state streaming reuses their capacity and a streamed
        // token does not allocate.
        for pending in &mut self.pending_appends {
            pending.text.clear();
            pending.dirty = false;
        }
    }

    /// Registers one asset and returns the batch that carries it.
    ///
    /// The bytes are copied once here and once more by the Renderer into its cache. After
    /// that the id is all that travels, so drawing the same image every frame costs a
    /// fixed-layout property record and nothing else.
    pub fn register_asset(
        &mut self,
        asset_id: u32,
        kind: AssetKind,
        bytes: &[u8],
    ) -> Result<&[u8], ProtocolError> {
        let batch = self.runtime.batch_mut();
        batch.begin();
        batch.register_asset(asset_id, kind, bytes);
        batch.finish()
    }

    /// Registers an icon by the meaning it carries. The Renderer holds the artwork for
    /// every design system, so what crosses is the role and not a picture or a name.
    pub fn register_icon(&mut self, asset_id: u32, role: IconRole) -> Result<&[u8], ProtocolError> {
        self.register_asset(
            asset_id,
            AssetKind::VectorIcon,
            &(role as u16).to_le_bytes(),
        )
    }

    /// Drops the asset from the Renderer's cache. Using the id afterwards is a reported
    /// protocol error.
    pub fn release_asset(&mut self, asset_id: u32) -> Result<&[u8], ProtocolError> {
        let batch = self.runtime.batch_mut();
        batch.begin();
        batch.release_asset(asset_id);
        batch.finish()
    }

    pub fn set_text(
        &mut self,
        node_id: u32,
        text: &str,
        selection: Option<Selection>,
    ) -> Result<&[u8], ProtocolError> {
        let batch = self.runtime.batch_mut();
        batch.begin();
        batch.set_text_node(node_id, text, selection);
        batch.finish()
    }

    fn arm_scheduler_wake(&mut self) {
        let mut context = Context::from_waker(&self.frame_waker);
        if self.runtime.poll_work(&mut context).is_ready() {
            request_frame_from_worker();
        }
    }
}

/// Holds the thread's `Host` and, crucially, keeps it out of thread-local teardown.
///
/// Dropping a runtime can reach back into thread-locals of its own: a Dioxus
/// `VirtualDom` does. Thread-local destruction order is unspecified, so if the UI thread
/// ends without `compose_rust_host_shutdown`, that drop can run after those locals are
/// already gone and panic with "cannot access a TLS value during or after destruction".
/// A panic in a destructor is non-unwinding: it aborts the process, which
/// is exactly what must not happen: a protocol or teardown fault has to stay recoverable.
///
/// So the slot empties itself and leaks the `Host` when the thread is tearing down. An
/// orderly `shutdown` still drops it properly; only the unorderly path leaks, and that
/// path is a thread ending anyway.
///
/// The slot can still be borrowed at that moment: an application that calls
/// `std::process::exit` from inside a render callback ends the process with the `Host`
/// borrowed further up the stack, and the thread's locals are destroyed from there. Asking
/// for the borrow again would panic, and a panic there aborts. So the cell is never dropped
/// itself (`ManuallyDrop`), and a borrowed slot is left as it is: the frame holding the
/// borrow never resumes, and the `Host` inside is leaked with the rest of the process.
struct HostSlot(std::mem::ManuallyDrop<RefCell<Option<Host>>>);

impl Drop for HostSlot {
    fn drop(&mut self) {
        if let Ok(mut slot) = self.0.try_borrow_mut() {
            std::mem::forget(slot.take());
        }
    }
}

impl std::ops::Deref for HostSlot {
    type Target = RefCell<Option<Host>>;

    fn deref(&self) -> &Self::Target {
        &self.0
    }
}

/// The launched application, as the factory for its runtime.
///
/// The runtime and every `compose_rust_host_*` call run on the Renderer UI thread, and
/// that thread is not always the one that called `launch`: with `LoopMode::Renderer` on a
/// toolkit renderer the Rust main thread blocks inside `compose_rust_renderer_run` while
/// Compose composes on the toolkit's own thread, and on Windows the Host runs the loop on
/// a thread it makes for its stack (`run_renderer_loop`). So the factory, unlike the `Host` it builds, has to be reachable
/// across threads, which is why it is `Send + Sync` and the runtime it makes is not.
///
/// `shutdown` deliberately leaves this set: it belongs to `launch`, not to one UI thread's
/// `Host`. That is also what `LoopMode::Platform` needs, where the Renderer may tear the
/// Host down and initialize it again (Android recreates its surface on a configuration
/// change) without relaunching.
static APP: Mutex<Option<RuntimeFactory>> = Mutex::new(None);

/// Chosen by `LaunchBuilder::with_theme`, read once when the Host is built.
static THEME: Mutex<Theme> = Mutex::new(Theme::unified(crate::schema::DesignSystem::Material3));

/// Chosen by `LaunchBuilder::with_window`, read once when the Host is built.
static WINDOW: Mutex<crate::schema::Window> = Mutex::new(crate::schema::Window::new());

thread_local! {
    static HOST: HostSlot = const { HostSlot(std::mem::ManuallyDrop::new(RefCell::new(None))) };
}

fn launched_app() -> Option<RuntimeFactory> {
    APP.lock().map_or(None, |app| (*app).clone())
}

fn launched_window() -> crate::schema::Window {
    WINDOW
        .lock()
        .map_or_else(|error| *error.into_inner(), |window| *window)
}

fn launched_theme() -> Theme {
    THEME
        .lock()
        .map_or_else(|error| *error.into_inner(), |theme| *theme)
}

#[derive(Clone, Copy, Debug)]
pub struct LaunchBuilder {
    mode: LoopMode,
    theme: Theme,
    window: crate::schema::Window,
    /// Kept as a leaked string so the builder stays `Copy`. It is set once per launch.
    identifier: Option<&'static str>,
}

impl Default for LaunchBuilder {
    fn default() -> Self {
        Self {
            mode: LoopMode::Renderer,
            theme: Theme::default(),
            window: crate::schema::Window::new(),
            identifier: None,
        }
    }
}

impl LaunchBuilder {
    pub fn new() -> Self {
        Self::default()
    }

    pub fn with_mode(mut self, mode: LoopMode) -> Self {
        self.mode = mode;
        self
    }

    /// `Theme::unified` for one design system everywhere, `Theme::adaptive` to follow the
    /// host platform. Not calling this follows the host platform, falling back to
    /// Material 3.
    pub fn with_theme(mut self, theme: Theme) -> Self {
        self.theme = theme;
        self
    }

    /// What the application asks of its own window: its size, and whether it wears the
    /// platform's title bar or has content run into it.
    ///
    /// Not calling this gets a modern window that the Renderer sizes. The window belongs
    /// to the Renderer and most of what it looks like is the design system's, so what can
    /// be said here is short on purpose: nothing names a colour, a corner, or where the
    /// window buttons go.
    pub fn with_window(mut self, window: crate::schema::Window) -> Self {
        let (mode, policy) = (self.window.mode, self.window.last_window_closed);
        self.window = window;
        // A builder that already asked for windows keeps asking, whichever order the two
        // calls came in.
        if mode == crate::schema::WindowMode::Windows {
            self.window.mode = mode;
            self.window.last_window_closed = policy;
        }
        self
    }

    /// Runs several windows in one process: the root's children are `Window`
    /// nodes, each a platform window, and they share one composition and one set of
    /// states. Without this the root's content fills the one window.
    ///
    /// The window that closes last ends the application, except on macOS where the
    /// application stays; [`LaunchBuilder::on_last_window_closed`] chooses.
    ///
    /// On Android a window torn off the application is started by the system, in split
    /// screen or a desktop window, and the system starts it only for an application that
    /// declares it can run several instances. Turn on this crate's
    /// `android-multi-instance` feature to declare it:
    /// `compose-rust = { version = "...", features = ["android-multi-instance"] }`.
    /// The build cannot see this call, so it does not declare it on its own.
    pub fn windows(mut self) -> Self {
        self.window = self.window.with_windows();
        self
    }

    /// What happens when the last `Window` node is removed. Mobile platforms
    /// ignore it: the system decides how long the process lives.
    pub fn on_last_window_closed(mut self, policy: crate::schema::LastWindowClosed) -> Self {
        self.window = self.window.with_last_window_closed(policy);
        self
    }

    /// The application's identifier, which names its storage (`compose_rust::storage`).
    ///
    /// Use the same value as `[bundle] identifier` in the application's `Dioxus.toml`,
    /// such as `"dev.darkpyonix.composerust.samples.todo"`. It is not read from anywhere
    /// else: a bundle, a package name or an executable name would give the same program a
    /// different storage depending on how it was started, and the web has none of them.
    ///
    /// It is 1 to 255 bytes of ASCII letters, digits, `.` and `-`, because it names a
    /// directory and a browser database as it is. One that is not stops the launch before
    /// anything starts, with a sentence that says what is wrong and a failing exit status.
    /// An application that never uses storage does not need one.
    pub fn identifier(mut self, identifier: impl Into<String>) -> Self {
        self.identifier = Some(Box::leak(identifier.into().into_boxed_str()));
        self
    }

    /// Runs the application whose tree `runtime` builds. Does not return while it is
    /// running, and ends the process with a failing status if the renderer loop could
    /// not run at all.
    ///
    /// `runtime` is called on the Renderer's UI thread each time a Host is made: once at
    /// start, and again whenever the Renderer asks for the whole tree back.
    ///
    /// On Windows that thread is one this crate makes, named `compose-rust-ui`, with a
    /// 64 MB stack, and the calling thread waits for it: a program's main thread there has
    /// 1 MB unless its own link asked for more, which a screen of ordinary depth overflows.
    /// So what runs before this call is on the main thread and what runs inside it, the
    /// composables and their handlers, is not, and a thread-local set before launching is
    /// not the one the UI reads. That includes this crate's own: a handler registered or a
    /// request made before launching (`notification::on_activation`,
    /// `windows::on_window_request`, `clipboard::set_text`, `show_message`, `set_theme`,
    /// a storage read) is kept on the main thread and the UI never sees it, so make those
    /// from the root composable or later, on every platform. What may come before is state
    /// made with `mutable_state_of`, the builder's own choices, and the assets the theme
    /// and the window name, which keep their ids. On macOS and Linux the calling thread is the UI thread.
    /// An application that runs the renderer loop itself, without launching, has whatever
    /// stack its thread has, and on Windows has to ask its own link for more.
    ///
    /// Exiting rather than returning is the point. Launching is the last statement of
    /// `main` in every application that uses this crate, so returning from it means `main`
    /// returns, which means the process exits 0. A window that never opened would then be
    /// indistinguishable from a program that did its work and stopped.
    pub fn launch_runtime(self, runtime: impl Fn() -> Box<dyn Runtime> + Send + Sync + 'static) {
        let status = self.try_launch_runtime(runtime);
        if status != STATUS_OK {
            std::process::exit(EXIT_FAILURE);
        }
    }

    /// [`LaunchBuilder::launch_runtime`] without the exit: the status the renderer loop
    /// ended with, handed back for a caller that has its own idea of what to do with it.
    pub fn try_launch_runtime(
        self,
        runtime: impl Fn() -> Box<dyn Runtime> + Send + Sync + 'static,
    ) -> i32 {
        self.launch_through(runtime, renderer_api().run, HOST_MAKES_UI_THREAD)
    }

    /// The launch itself, with the renderer loop and where it runs said by the caller, so a
    /// test can drive the loop the way a renderer does on the thread the Host makes.
    fn launch_through(
        self,
        runtime: impl Fn() -> Box<dyn Runtime> + Send + Sync + 'static,
        run: extern "C" fn() -> c_int,
        on_ui_thread: bool,
    ) -> i32 {
        // Before anything starts: an identifier that cannot name a directory would only
        // fail later, at the first save, far from the line that set it.
        if let Some(Err(problem)) = self.identifier.map(crate::storage::validate_identifier) {
            eprintln!("compose-rust: {problem}");
            return STATUS_INVALID_IDENTIFIER;
        }
        crate::storage::set_identifier(self.identifier);
        let factory: RuntimeFactory = Arc::new(runtime);
        if let Ok(mut slot) = APP.lock() {
            *slot = Some(factory);
        }
        if let Ok(mut slot) = THEME.lock() {
            *slot = self.theme;
        }
        // A palette that leaves something unreadable is said once, at start, in a debug
        // build. It does not stop the launch: a screen whose contrast is a little short is
        // better than no screen, and what to do about it is the application's call.
        #[cfg(debug_assertions)]
        for line in palette_report(&self.theme) {
            eprintln!("{line}");
        }
        if let Ok(mut slot) = WINDOW.lock() {
            *slot = self.window;
        }
        // Under `LoopMode::Platform` the platform owns the loop and calls in through the
        // boundary when it is ready. There is nothing to run and nothing to fail.
        if self.mode != LoopMode::Renderer {
            return STATUS_OK;
        }
        run_renderer_loop(run, on_ui_thread)
    }
}

/// How much stack the UI thread gets where the Host is the one that makes it: 64 MB.
///
/// Compose composes, measures and draws a tree by recursion, one group of frames per level
/// of nesting and per modifier, and the Kotlin/Native renderer does all of it on the thread
/// its loop runs on. On Windows that was the thread that called `launch`, the program's
/// main thread, whose stack is whatever the executable's header says: 1 MB unless the
/// application's own link asked for more, where macOS and Linux give a main thread 8 MB.
/// An ordinary screen overflowed it in the first frames and the application ended with
/// "thread 'main' has overflowed its stack" right after its window opened.
///
/// The number is a reservation of address space and not memory. Windows commits a stack a
/// page at a time as it is first touched, so a screen that needs 300 KB still costs 300 KB,
/// and 64 MB out of a 64-bit address space is nothing. It is eight times what the other
/// desktop platforms give, because the Windows renderer's frames have been the largest of
/// the three, and far above what a tree anyone would write needs, so the limit a deep tree
/// meets is not this one.
const UI_THREAD_STACK_BYTES: usize = 64 * 1024 * 1024;

/// What the UI thread is called where the Host makes it. Rust says the name of the thread
/// whose stack overflowed or that panicked, so this is what such a line names.
const UI_THREAD_NAME: &str = "compose-rust-ui";

/// Overrides [`UI_THREAD_STACK_BYTES`], in bytes, where the Host makes the UI thread.
///
/// For finding out, not for shipping: a check sets it small to show how deep a tree a given
/// stack holds, and an application that meets the limit after all can raise it without a
/// new build. Anything that is not a whole number above zero is said on the standard error
/// and ignored.
const UI_THREAD_STACK_VARIABLE: &str = "COMPOSE_RUST_UI_STACK_BYTES";

/// Whether the Host makes the thread the renderer loop runs on, or runs it on the caller.
///
/// Windows only. The window there belongs to whichever thread makes it and pumps its
/// messages, and nothing asks for that to be the program's first thread, so the Host is
/// free to make one with the stack it wants.
///
/// macOS stays on the caller, always: AppKit runs on the process main thread and nowhere
/// else. Linux stays too. Its main thread has 8 MB by default and the limit is the user's
/// to raise (`ulimit -s`), nothing has overflowed there, and moving a working loop to
/// another thread for no measured reason would be a risk taken for nothing. Android, iOS
/// and the web never come here with a loop to run: the platform owns it.
const HOST_MAKES_UI_THREAD: bool = cfg!(windows);

/// Runs the renderer loop to its end and gives back the status it ended with.
///
/// With `on_ui_thread` the loop runs on a thread made here with a stack of its own, and the
/// caller waits for it. Everything the renderer does happens inside `run`: it starts, opens
/// its window, reads its messages, and calls the Host, which builds the runtime from the
/// launched factory on the thread that calls in. So the whole UI is on that one thread, and
/// all that crosses to it is `run` itself, a function pointer, and the assets the caller
/// registered for its theme and its window: static bytes, ids and kinds. The factory and
/// the launch choices were put in statics before this, and the factory is `Send + Sync` by
/// its type.
///
/// The caller sees what it saw before: the same status comes back, and a panic that ends
/// the UI thread is raised again here with its own payload. In practice a panic does not
/// get that far, as it did not before: the Host's exports catch one and answer
/// `STATUS_PANIC`, and one that would leave `run`, a C function, ends the process.
///
/// If the thread cannot be made at all the loop runs on the caller, which is what it did
/// before there was a thread, and the reason is said first.
fn run_renderer_loop(run: extern "C" fn() -> c_int, on_ui_thread: bool) -> i32 {
    if !on_ui_thread {
        return run();
    }
    let stack_bytes = ui_thread_stack_bytes(
        std::env::var(UI_THREAD_STACK_VARIABLE).ok().as_deref(),
        |problem| eprintln!("compose-rust: {problem}"),
    );
    // What the caller registered while it built its theme and its window goes with the
    // loop, so the ids those name are the same ids on the thread the Host starts on.
    let assets = crate::asset::registrations();
    let on_thread = move || {
        crate::asset::adopt(assets);
        run()
    };
    match run_on_ui_thread(stack_bytes, on_thread) {
        Ok(status) => status,
        Err(error) => {
            eprintln!(
                "compose-rust: could not start the UI thread with a {stack_bytes} byte stack \
                 ({error}). Running the renderer on the calling thread, whose stack may be too \
                 small for a deep screen."
            );
            run()
        }
    }
}

/// The stack size to make the UI thread with, given what the override variable holds.
fn ui_thread_stack_bytes(requested: Option<&str>, mut report: impl FnMut(String)) -> usize {
    let Some(requested) = requested else {
        return UI_THREAD_STACK_BYTES;
    };
    match requested.trim().parse::<usize>() {
        Ok(bytes) if bytes > 0 => bytes,
        _ => {
            report(format!(
                "{UI_THREAD_STACK_VARIABLE} is {requested:?}, which is not a number of bytes \
                 above zero. Using {UI_THREAD_STACK_BYTES}."
            ));
            UI_THREAD_STACK_BYTES
        }
    }
}

/// Runs `work` on a new thread named [`UI_THREAD_NAME`] with `stack_bytes` of stack, waits
/// for it, and returns what it returned. `Err` only when the thread could not be made, in
/// which case `work` never ran.
///
/// A panic in `work` is raised again on the calling thread with the same payload, so the
/// caller cannot tell it from one of its own. A stack overflow is not a panic: Rust's
/// overflow handler covers every thread the standard library makes, this one included, so
/// the process still ends with "thread 'compose-rust-ui' has overflowed its stack".
fn run_on_ui_thread<T: Send + 'static>(
    stack_bytes: usize,
    work: impl FnOnce() -> T + Send + 'static,
) -> std::io::Result<T> {
    let thread = std::thread::Builder::new()
        .name(UI_THREAD_NAME.to_owned())
        .stack_size(stack_bytes)
        .spawn(work)?;
    match thread.join() {
        Ok(value) => Ok(value),
        Err(payload) => std::panic::resume_unwind(payload),
    }
}

/// [`LaunchBuilder::launch_runtime`] with every choice left to its default.
pub fn launch_runtime(runtime: impl Fn() -> Box<dyn Runtime> + Send + Sync + 'static) {
    LaunchBuilder::new().launch_runtime(runtime);
}

/// What a theme's palette leaves short of contrast, as lines to print.
///
/// Every system an adaptive theme could land on is checked, because which one it lands on
/// is decided by the Renderer on a machine this code has not seen. A unified theme is
/// checked against the one system it names. Empty where there is no palette or nothing is
/// short.
pub fn palette_report(theme: &Theme) -> Vec<String> {
    let Some(palette) = theme.palette else {
        return Vec::new();
    };
    let systems: Vec<crate::schema::DesignSystem> = if theme.adaptive {
        crate::schema::DESIGN_SYSTEM_SCHEMA
            .iter()
            .filter_map(|variant| crate::schema::DesignSystem::try_from(variant.tag).ok())
            .collect()
    } else {
        vec![theme.design_system]
    };
    systems
        .into_iter()
        .flat_map(|system| {
            palette.check(system).into_iter().map(move |violation| {
                format!("compose-rust: palette under {system:?}: {violation}")
            })
        })
        .collect()
}

fn parse_handshake(bytes: &[u8]) -> Result<LoopMode, ProtocolError> {
    if bytes.len() < 12 {
        return Err(ProtocolError::Truncated);
    }
    let hash = u64::from_le_bytes(
        bytes[0..8]
            .try_into()
            .map_err(|_| ProtocolError::Truncated)?,
    );
    let version = u16::from_le_bytes(
        bytes[8..10]
            .try_into()
            .map_err(|_| ProtocolError::Truncated)?,
    );
    if hash != SCHEMA_HASH || version != PROTOCOL_VERSION {
        // Say what did not match, and say it here rather than leaving the status code to
        // carry it. A mismatch means the two halves were generated from different
        // versions of the schema, which on a desktop build means a renderer library
        // compiled before the last codegen run. The window still opens, because the
        // renderer stands it up before it asks, so the only thing on screen is an empty
        // page in the default theme: a symptom that looks like a blank application rather
        // than like a stale build, and one that cost a morning to read the first time.
        eprintln!(
            "compose-rust: the renderer was built from a different schema than this              program. It sent hash {hash:#x} version {version}, and this build expects              hash {SCHEMA_HASH:#x} version {PROTOCOL_VERSION}. Rebuild the renderer after              running codegen; if it was already rebuilt, its build directory is holding a              cached copy of the generated protocol and has to be cleared."
        );
        return Err(ProtocolError::InvalidEnvelope);
    }
    match bytes[10] {
        0 => Ok(LoopMode::Renderer),
        1 => Ok(LoopMode::Platform),
        other => Err(ProtocolError::InvalidValueKind(u16::from(other))),
    }
}

unsafe fn input_slice<'a>(ptr: *const u8, len: u32) -> Result<&'a [u8], ProtocolError> {
    if len == 0 {
        return Ok(&[]);
    }
    if ptr.is_null() {
        return Err(ProtocolError::Truncated);
    }
    // SAFETY: The C caller promises a readable buffer of `len` bytes for this call.
    Ok(unsafe { std::slice::from_raw_parts(ptr, len as usize) })
}

unsafe fn write_batch(
    out: *mut MutationBatch,
    bytes: &[u8],
    result: i64,
) -> Result<(), ProtocolError> {
    if out.is_null() {
        return Err(ProtocolError::Truncated);
    }
    let len = u32::try_from(bytes.len()).map_err(|_| ProtocolError::LengthOverflow)?;
    // SAFETY: Null was rejected and the C caller promises writable storage.
    unsafe {
        out.write(MutationBatch {
            ptr: bytes.as_ptr(),
            len,
            result,
        });
    }
    Ok(())
}

/// A call-order failure is not a malformed message: the boundary declares distinct statuses
/// so the Renderer can tell "you called me too early" from "your bytes were wrong". The
/// closures below therefore yield a status directly.
fn ffi_status(operation: impl FnOnce() -> Result<(), i32>) -> i32 {
    // There is no channel for the Host to raise a ProtocolError event back to the Renderer:
    // the boundary is a synchronous call that returns a status, and events only travel
    // Renderer to Host. Malformed calls therefore return STATUS_PROTOCOL_ERROR.
    match catch_unwind(AssertUnwindSafe(operation)) {
        Ok(Ok(())) => STATUS_OK,
        Ok(Err(status)) => status,
        Err(_) => STATUS_PANIC,
    }
}

/// Every `ProtocolError` leaving an export is reported as one status code.
fn protocol_error(_error: ProtocolError) -> i32 {
    STATUS_PROTOCOL_ERROR
}

#[unsafe(no_mangle)]
/// Initializes the UI-thread Host from the handshake and returns the initial batch.
///
/// # Safety
/// `handshake` must address `len` readable bytes and `out` must be writable.
pub unsafe extern "C" fn compose_rust_host_init(
    handshake: *const u8,
    len: u32,
    out: *mut MutationBatch,
) -> i32 {
    ffi_status(|| {
        // SAFETY: Validated according to the function's C ABI contract.
        let bytes = unsafe { input_slice(handshake, len) }.map_err(protocol_error)?;
        let _mode = parse_handshake(bytes).map_err(protocol_error)?;
        // The handshake does not carry the frame-phase ring yet. When it gains
        // `frame_phases_ptr: u64` and `frame_phases_capacity: u32`, parse_handshake returns
        // them and they are passed here in place of 0, 0. Until then every renderer reads as
        // one built without the feature.
        #[cfg(feature = "frame-phases")]
        crate::frame_phases::attach(0, 0);
        let factory = launched_app().ok_or(STATUS_NOT_INITIALIZED)?;
        HOST.with(|slot| {
            let mut host_slot = slot.borrow_mut();
            if host_slot.is_some() {
                return Err(STATUS_ALREADY_INITIALIZED);
            }
            let mut host = Host::from_factory(factory, launched_theme());
            let batch = host.rebuild().map_err(protocol_error)?;
            // SAFETY: `out` is checked before writing.
            unsafe { write_batch(out, batch, 0) }.map_err(protocol_error)?;
            *host_slot = Some(host);
            Ok(())
        })
    })
}

#[unsafe(no_mangle)]
/// Dispatches one encoded event synchronously and returns its diff batch.
///
/// # Safety
/// `event` must address `len` readable bytes and `out` must be writable.
pub unsafe extern "C" fn compose_rust_host_dispatch_event(
    event: *const u8,
    len: u32,
    out: *mut MutationBatch,
) -> i32 {
    ffi_status(|| {
        // SAFETY: Validated according to the function's C ABI contract.
        let bytes = unsafe { input_slice(event, len) }.map_err(protocol_error)?;
        HOST.with(|slot| {
            let mut host_slot = slot.borrow_mut();
            let host = host_slot.as_mut().ok_or(STATUS_NOT_INITIALIZED)?;
            let (batch, result) = host.dispatch_event(bytes).map_err(protocol_error)?;
            // SAFETY: `out` is checked before writing.
            unsafe { write_batch(out, batch, result) }.map_err(protocol_error)
        })
    })
}

#[unsafe(no_mangle)]
/// Renders work scheduled before the current platform frame.
///
/// # Safety
/// `out` must point to writable storage for one [`MutationBatch`].
pub unsafe extern "C" fn compose_rust_host_render_frame(
    frame_time_nanos: u64,
    out: *mut MutationBatch,
) -> i32 {
    ffi_status(|| {
        // What the renderer recorded for the frames before this one, read before this
        // frame's work so none of it is counted in it.
        #[cfg(feature = "frame-phases")]
        crate::frame_phases::pull();
        HOST.with(|slot| {
            let mut host_slot = slot.borrow_mut();
            let host = host_slot.as_mut().ok_or(STATUS_NOT_INITIALIZED)?;
            let batch = host
                .render_frame(frame_time_nanos)
                .map_err(protocol_error)?;
            // SAFETY: `out` is checked before writing.
            unsafe { write_batch(out, batch, 0) }.map_err(protocol_error)
        })
    })
}

#[unsafe(no_mangle)]
/// Releases a batch after the Renderer has applied it on the same call stack.
///
/// # Safety
/// `batch` must be null or point to writable storage for one [`MutationBatch`].
pub unsafe extern "C" fn compose_rust_host_release_batch(batch: *mut MutationBatch) {
    let _ = catch_unwind(AssertUnwindSafe(|| {
        if !batch.is_null() {
            // SAFETY: The caller supplied its own writable MutationBatch.
            unsafe { batch.write(MutationBatch::default()) };
        }
    }));
}

/// The UI thread's batch arena.
///
/// Not a boundary entry point: it is crate-internal, and the generated Android shims use
/// it to tell the Renderer where the arena is so it can map it once instead of per call.
pub fn current_arena() -> (*const u8, usize) {
    HOST.with(|slot| {
        slot.borrow()
            .as_ref()
            .map_or((std::ptr::null(), 0), Host::arena)
    })
}

#[unsafe(no_mangle)]
pub extern "C" fn compose_rust_host_shutdown() {
    let _ = catch_unwind(AssertUnwindSafe(|| {
        HOST.with(|slot| *slot.borrow_mut() = None);
        FRAME_REQUESTED.store(false, Ordering::Release);
        #[cfg(feature = "frame-phases")]
        crate::frame_phases::detach();
    }));
}

#[cfg(test)]
mod tests {
    use super::*;

    /// `APP` is process-global, as launching is, so two tests that launch at the same
    /// time would each see the other's. Poisoning is ignored: a failing test has already
    /// reported itself, and the rest still need the lock.
    static LAUNCH: Mutex<()> = Mutex::new(());

    fn launch_guard() -> std::sync::MutexGuard<'static, ()> {
        LAUNCH
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner())
    }

    #[test]
    fn malformed_ffi_input_returns_protocol_error() {
        let mut output = MutationBatch::default();
        // SAFETY: The test passes a valid output pointer and intentionally null input.
        let status = unsafe { compose_rust_host_dispatch_event(std::ptr::null(), 4, &mut output) };
        assert_eq!(status, STATUS_PROTOCOL_ERROR);
    }

    /// How much stack one level of `descend` is made to use.
    const LEVEL_BYTES: usize = 16 * 1024;

    /// Recurses `levels` deep, holding `LEVEL_BYTES` of stack at every level, and returns
    /// how many levels it went. Never inlined and never a tail call, so the stack is really
    /// used in an optimised build too.
    #[inline(never)]
    fn descend(levels: usize) -> usize {
        let mut block = [0u8; LEVEL_BYTES];
        block[levels % LEVEL_BYTES] = 1;
        let block = std::hint::black_box(&mut block);
        if levels == 0 {
            return usize::from(block[0]) - 1;
        }
        let below = descend(levels - 1);
        below + usize::from(block[levels % LEVEL_BYTES])
    }

    /// The thread a renderer loop under test found itself on.
    static LOOP_THREAD: Mutex<Option<(std::thread::ThreadId, Option<String>)>> = Mutex::new(None);

    /// A renderer loop that needs 12 MB of stack, notes its thread, and ends with a status
    /// no real loop uses.
    extern "C" fn deep_loop() -> c_int {
        let current = std::thread::current();
        *LOOP_THREAD.lock().unwrap() = Some((current.id(), current.name().map(str::to_owned)));
        let levels = 12 * 1024 * 1024 / LEVEL_BYTES;
        assert_eq!(descend(levels), levels);
        77
    }

    /// A renderer loop that only notes its thread.
    extern "C" fn shallow_loop() -> c_int {
        let current = std::thread::current();
        *LOOP_THREAD.lock().unwrap() = Some((current.id(), current.name().map(str::to_owned)));
        78
    }

    /// The crash this defends against: the renderer composed and drew on a 1 MB main thread
    /// and a screen of ordinary depth overflowed it. The loop here needs 12 MB, more than
    /// any thread gets by default (a test's thread has 2 MB, a Windows main thread 1 MB,
    /// the others 8 MB), so it only comes back at all if the Host really made the thread
    /// with the stack it promises.
    #[test]
    fn pr3_the_ui_thread_the_host_makes_holds_a_loop_that_needs_twelve_megabytes() {
        let _launch = launch_guard();
        const { assert!(UI_THREAD_STACK_BYTES >= 32 * 1024 * 1024) };
        let status = run_renderer_loop(deep_loop, true);
        assert_eq!(
            status, 77,
            "the loop's status did not come back to the caller"
        );
        let (thread, name) = LOOP_THREAD.lock().unwrap().take().unwrap();
        assert_ne!(
            thread,
            std::thread::current().id(),
            "the loop ran on the calling thread, whose stack is whatever it happened to be"
        );
        assert_eq!(
            name.as_deref(),
            Some("compose-rust-ui"),
            "an overflow or a panic on this thread would not say whose it was"
        );
    }

    #[test]
    fn nfr7_a_host_slot_still_borrowed_at_teardown_does_not_panic() {
        // An application that exits from inside a render callback tears the thread's locals
        // down while the slot is still borrowed up the stack. A panic there aborts the
        // process, so dropping such a slot must not ask for the borrow again.
        let slot = HostSlot(std::mem::ManuallyDrop::new(RefCell::new(None)));
        std::mem::forget(slot.borrow_mut());
        let dropped = std::panic::catch_unwind(std::panic::AssertUnwindSafe(move || drop(slot)));
        assert!(dropped.is_ok(), "dropping a borrowed host slot panicked");

        // An unborrowed slot is still emptied as before.
        let slot = HostSlot(std::mem::ManuallyDrop::new(RefCell::new(None)));
        drop(slot);
    }

    /// Where the Host makes no thread the loop runs on the caller, which on macOS has to be
    /// the process main thread and so must never be moved.
    #[test]
    fn pr3_without_a_ui_thread_the_loop_runs_on_the_caller() {
        let _launch = launch_guard();
        assert_eq!(run_renderer_loop(shallow_loop, false), 78);
        let (thread, _) = LOOP_THREAD.lock().unwrap().take().unwrap();
        assert_eq!(thread, std::thread::current().id());
    }

    /// Only Windows gets the thread. AppKit needs the main thread, and Linux has given no
    /// reason to move.
    #[test]
    fn pr3_the_host_makes_the_ui_thread_on_windows_only() {
        assert_eq!(HOST_MAKES_UI_THREAD, cfg!(windows));
    }

    /// The whole launch, through the entry every other one ends in: the same status as
    /// before on every platform, thread or no thread.
    #[test]
    fn pr3_launching_returns_the_loops_status() {
        let _launch = launch_guard();
        let status =
            LaunchBuilder::new().try_launch_runtime(|| -> Box<dyn Runtime> { unreachable!() });
        assert_eq!(status, STATUS_OK);
        // Nothing asked the factory for a runtime, and nothing after this test should.
        *APP.lock().unwrap() = None;
    }

    /// A panic on the UI thread reaches the caller as the same panic, not as a join error
    /// and not as silence.
    #[test]
    fn pr3_a_panic_on_the_ui_thread_is_raised_again_on_the_caller() {
        let caught = catch_unwind(|| {
            run_on_ui_thread(UI_THREAD_STACK_BYTES, || -> i32 {
                std::panic::panic_any("the UI thread's own payload")
            })
        });
        let payload = caught.expect_err("the panic stopped at the thread's edge");
        assert_eq!(
            payload.downcast_ref::<&str>().copied(),
            Some("the UI thread's own payload")
        );
    }

    /// A stack the system cannot give is an error the caller can act on, and the work has
    /// not run, so the caller may still run it itself.
    #[test]
    fn pr3_a_ui_thread_that_cannot_be_made_is_an_error_and_runs_nothing() {
        static RAN: AtomicBool = AtomicBool::new(false);
        let result = run_on_ui_thread(1 << 60, || RAN.store(true, Ordering::SeqCst));
        assert!(result.is_err(), "an exabyte was given as a stack");
        assert!(!RAN.load(Ordering::SeqCst));
    }

    /// A state the application made before launching, on the thread that launches.
    static BEFORE_LAUNCH: OnceLock<crate::runtime::MutableState<u32>> = OnceLock::new();
    /// How many times the root composable ran, and the value it last read.
    static COMPOSED: std::sync::atomic::AtomicU32 = std::sync::atomic::AtomicU32::new(0);
    static READ: std::sync::atomic::AtomicU32 = std::sync::atomic::AtomicU32::new(0);
    /// Frame requests that reached the renderer.
    static FRAMES_ASKED: std::sync::atomic::AtomicU32 = std::sync::atomic::AtomicU32::new(0);
    /// How the UI thread tells the worker to write, and hears that it has.
    type Baton = Mutex<Option<(std::sync::mpsc::Sender<()>, std::sync::mpsc::Receiver<()>)>>;
    static BATON: Baton = Mutex::new(None);

    extern "C" fn count_frame_request() {
        FRAMES_ASKED.fetch_add(1, Ordering::SeqCst);
    }

    /// The application: one text that shows the state made before launching.
    fn shows_the_state() {
        let value = BEFORE_LAUNCH.get().expect("made before launching").get();
        COMPOSED.fetch_add(1, Ordering::SeqCst);
        READ.store(value, Ordering::SeqCst);
        crate::ui::widgets::Text(format!("value {value}"));
    }

    /// Whether a batch the Host returned sets a text to `text`.
    fn batch_shows(batch: &MutationBatch, text: &str) -> bool {
        if batch.ptr.is_null() {
            return false;
        }
        // SAFETY: the Host returned this batch from the call just made on this thread, and
        // it stays readable until the next call.
        let bytes = unsafe { std::slice::from_raw_parts(batch.ptr, batch.len as usize) };
        crate::protocol::decode_batch(bytes).is_ok_and(|mutations| {
            mutations.iter().any(|mutation| {
                matches!(
                    mutation,
                    Mutation::SetProp { value: PropertyValue::String(shown), .. } if *shown == text
                )
            })
        })
    }

    /// The renderer's part, on the UI thread: start the Host, then use the state made on
    /// the launching thread in every way an application does. Returns 0, or the number of
    /// the step that failed, because a panic cannot leave a C function.
    extern "C" fn loop_using_state_made_before_launch() -> c_int {
        let Some(state) = BEFORE_LAUNCH.get().copied() else {
            return 1;
        };
        let mut handshake = Vec::with_capacity(12);
        handshake.extend_from_slice(&SCHEMA_HASH.to_le_bytes());
        handshake.extend_from_slice(&PROTOCOL_VERSION.to_le_bytes());
        handshake.extend_from_slice(&[LoopMode::Renderer as u8, 0]);
        let mut batch = MutationBatch::default();
        // SAFETY: both buffers are this function's own and live for the call.
        let status = unsafe {
            compose_rust_host_init(handshake.as_ptr(), handshake.len() as u32, &mut batch)
        };
        // The first composition reads the value the launching thread gave it.
        if status != STATUS_OK || !batch_shows(&batch, "value 1") {
            return 2;
        }
        if COMPOSED.load(Ordering::SeqCst) != 1 || READ.load(Ordering::SeqCst) != 1 {
            return 3;
        }
        // Read and written here, on the UI thread.
        if state.get_untracked() != 1 {
            return 4;
        }
        state.set(2);
        // SAFETY: `batch` is writable and this is the thread the Host was started on.
        let status = unsafe { compose_rust_host_render_frame(1, &mut batch) };
        // The composition that read it ran again, and the new value is in the frame.
        if status != STATUS_OK || !batch_shows(&batch, "value 2") {
            return 5;
        }
        if COMPOSED.load(Ordering::SeqCst) != 2 {
            return 6;
        }
        // Written by a worker the launching thread started: the write asks for a frame,
        // and the frame carries the value.
        let asked = FRAMES_ASKED.load(Ordering::SeqCst);
        let Some((go, done)) = BATON.lock().unwrap().take() else {
            return 7;
        };
        if go.send(()).is_err() || done.recv().is_err() {
            return 8;
        }
        if FRAMES_ASKED.load(Ordering::SeqCst) == asked {
            return 9;
        }
        // SAFETY: as above.
        let status = unsafe { compose_rust_host_render_frame(2, &mut batch) };
        if status != STATUS_OK || !batch_shows(&batch, "value 3") {
            return 10;
        }
        if COMPOSED.load(Ordering::SeqCst) != 3 || READ.load(Ordering::SeqCst) != 3 {
            return 11;
        }
        // A frame with nothing written composes nothing.
        // SAFETY: as above.
        let status = unsafe { compose_rust_host_render_frame(3, &mut batch) };
        if status != STATUS_OK || COMPOSED.load(Ordering::SeqCst) != 3 {
            return 12;
        }
        compose_rust_host_shutdown();
        0
    }

    /// An application builds its shared state before it launches, on its main thread, and
    /// on Windows the UI then runs on another thread. A `MutableState` has to be the same
    /// state on both: its value is in a table of the process and not of the thread that
    /// made it, and who observes it is recorded when a composition reads it, not when it
    /// is made. So the UI thread reads what was put there, a write on the UI thread runs
    /// the composable that read it again, and a write from a worker asks for a frame that
    /// carries it.
    #[test]
    fn pr3_state_made_before_launch_is_the_same_state_on_the_ui_thread() {
        let _launch = launch_guard();
        // The renderer the rest of these tests use, with frame requests counted. Installed
        // for the process, which is all there is, and no different for any other test.
        let _ = install_renderer_api(RendererApi {
            run: native_run,
            request_frame: count_frame_request,
            measure: native_measure,
        });
        let state = *BEFORE_LAUNCH.get_or_init(|| crate::runtime::mutable_state_of(1));
        let (go, wait_for_go) = std::sync::mpsc::channel();
        let (done, wait_for_done) = std::sync::mpsc::channel();
        *BATON.lock().unwrap() = Some((go, wait_for_done));
        let worker = std::thread::spawn(move || {
            if wait_for_go.recv().is_ok() {
                state.set(3);
                let _ = done.send(());
            }
        });
        let launching = std::thread::current().id();
        let step = LaunchBuilder::new().launch_through(
            crate::runtime::recomposer_for(shows_the_state),
            loop_using_state_made_before_launch,
            true,
        );
        // Nothing is left waiting if the loop gave up early.
        drop(BATON.lock().unwrap().take());
        worker.join().unwrap();
        *APP.lock().unwrap() = None;
        assert_eq!(step, 0, "the loop on the UI thread stopped at step {step}");
        assert_eq!(std::thread::current().id(), launching);
        // And back on the launching thread it is still the one state.
        assert_eq!(state.get_untracked(), 3);
    }

    static ICON: &[u8] = b"an icon registered before launching";
    static LATER: &[u8] = b"a picture the UI registers itself";
    static ICON_ID: std::sync::atomic::AtomicU32 = std::sync::atomic::AtomicU32::new(0);

    fn draws_nothing() {}

    /// The renderer's part: start the Host and see which assets it is told about.
    extern "C" fn loop_expecting_the_icon() -> c_int {
        let icon = ICON_ID.load(Ordering::SeqCst);
        let mut handshake = Vec::with_capacity(12);
        handshake.extend_from_slice(&SCHEMA_HASH.to_le_bytes());
        handshake.extend_from_slice(&PROTOCOL_VERSION.to_le_bytes());
        handshake.extend_from_slice(&[LoopMode::Renderer as u8, 0]);
        let mut batch = MutationBatch::default();
        // SAFETY: both buffers are this function's own and live for the call.
        let status = unsafe {
            compose_rust_host_init(handshake.as_ptr(), handshake.len() as u32, &mut batch)
        };
        if status != STATUS_OK || batch.ptr.is_null() {
            return 1;
        }
        // SAFETY: the Host returned this batch from the call just made on this thread.
        let bytes = unsafe { std::slice::from_raw_parts(batch.ptr, batch.len as usize) };
        let told = crate::protocol::decode_batch(bytes).is_ok_and(|mutations| {
            mutations.iter().any(|mutation| {
                matches!(
                    mutation,
                    Mutation::RegisterAsset { asset_id, bytes, .. }
                        if *asset_id == icon && *bytes == ICON
                )
            })
        });
        // The Renderer is told the icon under the id the window names it by.
        if !told {
            return 2;
        }
        // The same bytes are the same id here, and a new picture does not take it.
        if crate::asset::asset(AssetKind::Png, ICON) != icon {
            return 3;
        }
        if crate::asset::asset(AssetKind::Png, LATER) == icon {
            return 4;
        }
        compose_rust_host_shutdown();
        0
    }

    /// An application registers its window's icon and its theme's fonts while it builds
    /// its `LaunchBuilder`, before there is a UI, and the window and the theme name them
    /// by id. On the thread the Host makes those ids have to name the same bytes, or the
    /// window has no icon and the first picture the UI registers takes the icon's id.
    #[test]
    fn pr3_an_asset_registered_before_launch_keeps_its_id_on_the_ui_thread() {
        let _launch = launch_guard();
        crate::asset::reset_assets();
        let icon = crate::asset::asset(AssetKind::Png, ICON);
        ICON_ID.store(icon, Ordering::SeqCst);
        let step = LaunchBuilder::new().launch_through(
            crate::runtime::recomposer_for(draws_nothing),
            loop_expecting_the_icon,
            true,
        );
        *APP.lock().unwrap() = None;
        crate::asset::reset_assets();
        assert_eq!(step, 0, "the loop on the UI thread stopped at step {step}");
    }

    #[test]
    fn pr3_the_stack_override_is_bytes_and_anything_else_is_said_and_ignored() {
        let mut said = Vec::new();
        let mut size = |value: Option<&str>| ui_thread_stack_bytes(value, |line| said.push(line));
        assert_eq!(size(None), UI_THREAD_STACK_BYTES);
        assert_eq!(size(Some("1048576")), 1_048_576);
        assert_eq!(size(Some(" 2097152\n")), 2_097_152);
        for nonsense in ["", "0", "-1", "64MB", "lots"] {
            assert_eq!(size(Some(nonsense)), UI_THREAD_STACK_BYTES, "{nonsense:?}");
        }
        assert_eq!(said.len(), 5, "{said:?}");
        assert!(
            said.iter()
                .all(|line| line.contains("COMPOSE_RUST_UI_STACK_BYTES")),
            "{said:?}"
        );
    }

    #[test]
    fn nfr9_dev_build_warns_when_host_frame_exceeds_one_ms() {
        let mut warnings = Vec::new();
        for within_budget in [
            std::time::Duration::ZERO,
            std::time::Duration::from_micros(999),
            HOST_FRAME_BUDGET,
        ] {
            warn_if_slow_host_frame("render_frame", within_budget, |line| {
                warnings.push(line.to_string())
            });
        }
        assert!(
            warnings.is_empty(),
            "frames within the 1 ms budget should stay silent, got {warnings:?}"
        );

        warn_if_slow_host_frame(
            "render_frame",
            std::time::Duration::from_nanos(1_000_001),
            |line| warnings.push(line.to_string()),
        );
        warn_if_slow_host_frame(
            "dispatch_event",
            std::time::Duration::from_micros(2_500),
            |line| warnings.push(line.to_string()),
        );
        assert_eq!(
            warnings.len(),
            2,
            "expected two slow-frame warnings: {warnings:?}"
        );
        assert!(
            warnings[0].contains("render_frame") && warnings[0].contains("1.00 ms"),
            "unexpected render_frame warning: {}",
            warnings[0]
        );
        assert!(
            warnings[1].contains("dispatch_event") && warnings[1].contains("2.50 ms"),
            "unexpected dispatch_event warning: {}",
            warnings[1]
        );

        // Verify the real Host::dispatch_event and Host::render_frame paths wire up the
        // debug-build frame timer and stay silent at or below 1 ms.
        let mut host = Host::new(crate::runtime::recomposer_for(draws_nothing));
        host.rebuild().expect("initial rebuild");
        let mut encoded = Vec::new();
        crate::protocol::encode_event(
            &HostEvent {
                node_id: 0,
                handler_id: 0,
                payload: EventPayload::LifecycleStart,
            },
            &mut encoded,
        )
        .expect("encode event");

        struct SinkReset;
        impl Drop for SinkReset {
            fn drop(&mut self) {
                FRAME_WARNING_SINK.with(|sink| *sink.borrow_mut() = None);
                FRAME_ELAPSED_OVERRIDE.with(|elapsed| elapsed.set(None));
            }
        }
        let _reset = SinkReset;

        FRAME_WARNING_SINK.with(|sink| *sink.borrow_mut() = Some(Vec::new()));
        FRAME_ELAPSED_OVERRIDE.with(|elapsed| elapsed.set(Some(HOST_FRAME_BUDGET)));
        host.dispatch_event(&encoded)
            .expect("dispatch within budget");
        host.render_frame(16_000_000).expect("render within budget");
        let captured = FRAME_WARNING_SINK.with(|sink| sink.borrow_mut().take().unwrap());
        assert!(
            captured.is_empty(),
            "Host calls at or below 1 ms should not warn, got {captured:?}"
        );

        FRAME_WARNING_SINK.with(|sink| *sink.borrow_mut() = Some(Vec::new()));
        FRAME_ELAPSED_OVERRIDE
            .with(|elapsed| elapsed.set(Some(std::time::Duration::from_micros(1_500))));
        host.dispatch_event(&encoded).expect("slow dispatch");
        host.render_frame(32_000_000).expect("slow render");
        let captured = FRAME_WARNING_SINK.with(|sink| sink.borrow_mut().take().unwrap());
        if cfg!(all(debug_assertions, not(target_family = "wasm"))) {
            assert_eq!(
                captured.len(),
                2,
                "expected warnings from both dispatch_event and render_frame, got {captured:?}"
            );
            assert!(
                captured[0].contains("dispatch_event") && captured[0].contains("1.50 ms"),
                "unexpected dispatch_event warning: {}",
                captured[0]
            );
            assert!(
                captured[1].contains("render_frame") && captured[1].contains("1.50 ms"),
                "unexpected render_frame warning: {}",
                captured[1]
            );
        }
    }

    #[test]
    fn all_exports_isolate_invalid_calls() {
        let _launch = launch_guard();
        let mut output = MutationBatch::default();
        // SAFETY: Each call uses null or valid test-owned pointers as documented.
        unsafe {
            assert_eq!(
                compose_rust_host_init(std::ptr::null(), 1, &mut output),
                STATUS_PROTOCOL_ERROR
            );
            // No handshake has run on this thread, so this is a call-order error.
            assert_eq!(
                compose_rust_host_render_frame(0, &mut output),
                STATUS_NOT_INITIALIZED
            );
            compose_rust_host_release_batch(std::ptr::null_mut());
        }
        compose_rust_host_shutdown();
    }
}

/// The design system a demonstration should start in.
///
/// An application picks its own theme and never needs this. The samples do, because the
/// point of a sample is to show what one declaration looks like under each system, and on
/// any given machine the adaptive default can only ever show you one of them. Material 3
/// and Fluent went unseen for weeks for exactly that reason: everything was checked on a
/// Mac, so everything was Cupertino.
///
/// `DXC_DESIGN` names the system. Anything else, including nothing, adapts to the host.
/// `DXC_SCHEME` names `light` or `dark`; anything else leaves the reader's own setting
/// alone.
pub fn demo_theme() -> Theme {
    demo_theme_for(Theme::adaptive(crate::schema::DesignSystem::Material3))
}

/// The same, for a demonstration that has a theme of its own to start from.
///
/// A sample whose design is one particular design system in one particular colour scheme
/// says so, and that declaration is the sample. But the machine it is being looked at on
/// can only draw one of the seven at a time, so without a way to point it somewhere else
/// the other six are never seen. This keeps the sample's own theme as the answer and lets
/// the two variables override the part they name, so what is on screen is either the
/// design the sample chose or exactly the one that was asked for.
pub fn demo_theme_for(theme: Theme) -> Theme {
    use crate::schema::DesignSystem;
    let theme = match std::env::var("DXC_DESIGN").as_deref().map(str::trim) {
        Ok("material3") => Theme::unified(DesignSystem::Material3),
        Ok("cupertino") => Theme::unified(DesignSystem::Cupertino),
        Ok("fluent") => Theme::unified(DesignSystem::Fluent),
        Ok("gnome") => Theme::unified(DesignSystem::Gnome),
        Ok("breeze") => Theme::unified(DesignSystem::Breeze),
        Ok("deepin") => Theme::unified(DesignSystem::Deepin),
        // Spelled both ways, because the name is two words everywhere it is written down
        // and nobody remembers which one a shell variable wants.
        Ok("liquidglass") | Ok("liquid-glass") => Theme::unified(DesignSystem::LiquidGlass),
        // Naming a system replaces the sample's design system but keeps its colour
        // scheme, so asking to see one design does not also change how light it is.
        _ => return with_scheme_override(theme),
    }
    .with_color_scheme(theme.color_scheme);
    with_scheme_override(theme)
}

/// Applies `DXC_SCHEME` if it names one of the two schemes.
fn with_scheme_override(theme: Theme) -> Theme {
    match std::env::var("DXC_SCHEME").as_deref().map(str::trim) {
        Ok("light") => theme.with_color_scheme(crate::schema::ColorScheme::Light),
        Ok("dark") => theme.with_color_scheme(crate::schema::ColorScheme::Dark),
        _ => theme,
    }
}

#[cfg(test)]
mod demo_theme_tests {
    use super::*;
    use crate::schema::{ColorScheme, DESIGN_SYSTEM_SCHEMA, DesignSystem};
    use std::sync::{Mutex, MutexGuard};

    /// Held for the length of any test that sets one of the variables.
    ///
    /// The variables belong to the process, not to the test, so two of these running at
    /// once read each other's settings and fail on a value neither of them asked for.
    static ENVIRONMENT: Mutex<()> = Mutex::new(());

    /// Clears both variables and keeps everyone else out until the guard is dropped.
    fn exclusive_environment() -> MutexGuard<'static, ()> {
        let guard = ENVIRONMENT
            .lock()
            .unwrap_or_else(|error| error.into_inner());
        // SAFETY: the lock makes this the only thread touching the environment, and the
        // variables are read only by the functions called under the same lock.
        unsafe {
            std::env::remove_var("DXC_DESIGN");
            std::env::remove_var("DXC_SCHEME");
        }
        guard
    }

    /// Named for what it defends: a sample that cannot be pointed at a design system
    /// leaves five of the six unseen on any one machine.
    #[test]
    fn fr14_a_named_design_system_is_unified_and_anything_else_adapts() {
        let _environment = exclusive_environment();
        // SAFETY: `exclusive_environment` holds the lock, so nothing else is reading or
        // writing these while this runs.
        for (name, system) in [
            ("material3", DesignSystem::Material3),
            ("cupertino", DesignSystem::Cupertino),
            ("fluent", DesignSystem::Fluent),
            ("gnome", DesignSystem::Gnome),
            ("breeze", DesignSystem::Breeze),
            ("deepin", DesignSystem::Deepin),
            ("liquidglass", DesignSystem::LiquidGlass),
            ("liquid-glass", DesignSystem::LiquidGlass),
        ] {
            unsafe { std::env::set_var("DXC_DESIGN", name) };
            assert_eq!(
                demo_theme(),
                Theme::unified(system),
                "{name} is not selectable"
            );
        }
        assert_eq!(
            DESIGN_SYSTEM_SCHEMA.len(),
            7,
            "a system nobody can select goes unseen"
        );

        unsafe { std::env::set_var("DXC_DESIGN", "nonsense") };
        assert_eq!(demo_theme(), Theme::adaptive(DesignSystem::Material3));

        unsafe { std::env::remove_var("DXC_DESIGN") };
        assert_eq!(demo_theme(), Theme::adaptive(DesignSystem::Material3));
    }

    /// Named for what it defends: a machine set to dark draws every sample dark, so a
    /// design that is meant to be read light cannot be looked at at all without this.
    #[test]
    fn fr14_a_named_colour_scheme_is_pinned_and_anything_else_is_left_alone() {
        let _environment = exclusive_environment();
        // SAFETY: as above.
        for (name, scheme) in [("light", ColorScheme::Light), ("dark", ColorScheme::Dark)] {
            unsafe { std::env::set_var("DXC_SCHEME", name) };
            assert_eq!(
                demo_theme().color_scheme,
                scheme,
                "{name} is not selectable"
            );
        }

        unsafe { std::env::set_var("DXC_SCHEME", "nonsense") };
        assert_eq!(demo_theme().color_scheme, ColorScheme::FollowSystem);

        unsafe { std::env::remove_var("DXC_SCHEME") };
        assert_eq!(demo_theme().color_scheme, ColorScheme::FollowSystem);
    }

    /// A sample that names its own theme keeps it, and each variable overrides only the
    /// half it names. Asking to see Liquid Glass must not also throw away the colour
    /// scheme the design was drawn for.
    #[test]
    fn fr14_a_samples_own_theme_survives_everything_the_variables_do_not_name() {
        let _environment = exclusive_environment();
        let sample = Theme::unified(DesignSystem::Cupertino).with_color_scheme(ColorScheme::Light);
        assert_eq!(demo_theme_for(sample), sample);

        unsafe { std::env::set_var("DXC_DESIGN", "liquidglass") };
        assert_eq!(
            demo_theme_for(sample),
            Theme::unified(DesignSystem::LiquidGlass).with_color_scheme(ColorScheme::Light)
        );

        unsafe { std::env::set_var("DXC_SCHEME", "dark") };
        assert_eq!(
            demo_theme_for(sample),
            Theme::unified(DesignSystem::LiquidGlass).with_color_scheme(ColorScheme::Dark)
        );

        unsafe {
            std::env::remove_var("DXC_DESIGN");
            std::env::remove_var("DXC_SCHEME");
        };
    }
    /// A renderer built from a different schema is refused, and says so.
    ///
    /// The refusal already worked. What did not was finding out why: the renderer stands
    /// its window up before it asks the Host anything, so a mismatch leaves an empty page
    /// in the default theme and a status code, which reads as an application that draws
    /// nothing rather than as a build that is out of date. It cost a morning once.
    #[test]
    fn pr2_a_handshake_from_another_schema_is_refused() {
        let mut wrong = Vec::with_capacity(12);
        wrong.extend_from_slice(&SCHEMA_HASH.wrapping_add(1).to_le_bytes());
        wrong.extend_from_slice(&PROTOCOL_VERSION.to_le_bytes());
        wrong.extend_from_slice(&[LoopMode::Renderer as u8, 0]);
        assert!(
            matches!(
                parse_handshake(&wrong),
                Err(crate::protocol::ProtocolError::InvalidEnvelope)
            ),
            "a handshake carrying another schema's hash was accepted, so the two halves \
             would go on to disagree about what every record means"
        );

        let mut right = Vec::with_capacity(12);
        right.extend_from_slice(&SCHEMA_HASH.to_le_bytes());
        right.extend_from_slice(&PROTOCOL_VERSION.to_le_bytes());
        right.extend_from_slice(&[LoopMode::Renderer as u8, 0]);
        assert!(
            parse_handshake(&right).is_ok(),
            "the handshake this build generates is not one it accepts"
        );
    }
}

/// Keeps the five exported boundary functions in the final executable.
///
/// The Renderer resolves them by name once it is loaded, which means nothing in the
/// application ever refers to them and the linker is free to conclude they are dead. It
/// does exactly that in any binary whose own code happens not to reach them, a test
/// harness for an application being the ordinary case, and the result is a process that
/// dies on startup with the dynamic loader unable to bind a symbol that should have been
/// right there in the executable.
///
/// Taking their addresses in a static the compiler is told to keep marks them as roots
/// for the dead-code pass, which is the whole job. It costs five pointers.
#[used]
static BOUNDARY_EXPORTS: BoundaryExports = BoundaryExports([
    compose_rust_host_init as *const (),
    compose_rust_host_dispatch_event as *const (),
    compose_rust_host_render_frame as *const (),
    compose_rust_host_release_batch as *const (),
    compose_rust_host_shutdown as *const (),
]);

// The same five names, as a linker directive the object file carries.
//
// The Renderer finds these with GetProcAddress against the running executable, which
// reads the PE export table, and an executable has no export table unless the link is
// told to make one. The build script asks for that with `/EXPORT:` arguments, and those
// reach the binaries of this package and no further: Cargo does not pass a dependency's
// link arguments on to whatever depends on it.
//
// So every application built on this crate linked without an export table, the Renderer
// could not reach back into it, and the window came up empty. It looked like it worked
// because the only Windows binaries anyone had run were this package's own examples.
//
// `.drectve` is how an object file carries linker arguments of its own. The MSVC linker
// reads that section out of every object it links, so the directive travels inside the
// rlib and applies wherever the rlib ends up.
#[cfg(all(target_os = "windows", target_env = "msvc"))]
core::arch::global_asm!(
    // A section of directives and nothing else, in the COFF flags the MSVC linker reads
    // them from: information only ("i") and dropped from the image ("n").
    //
    // Assembled rather than written as a `static` placed in the section. A static is a
    // symbol, and a crate's own DLL asks for every symbol it keeps by name; the LLVM linker
    // takes the section's bytes as directives, keeps no symbol for them, and the DLL then
    // fails to link on a symbol nobody can define.
    ".section .drectve,\"yni\"",
    ".ascii \" /EXPORT:compose_rust_host_init\"",
    ".ascii \" /EXPORT:compose_rust_host_dispatch_event\"",
    ".ascii \" /EXPORT:compose_rust_host_render_frame\"",
    ".ascii \" /EXPORT:compose_rust_host_release_batch\"",
    ".ascii \" /EXPORT:compose_rust_host_shutdown\"",
    ".text",
);

// Which C runtime an application linking the Kotlin/Native Windows renderer gets, said
// where the linker reads it from every object: the build script cannot say it, for the
// same reason it cannot ask for the exports above.
//
// Set by the build script when it links that renderer and the application asked for
// nothing (`build/windows_crt.rs` says why each of these is here). The Universal C Runtime
// stays the DLL that is part of Windows; vcruntime and the C++ standard library are linked
// in, so the executable needs no Visual C++ runtime DLL beside it. An application that asked
// for `+crt-static` links all of it statically and needs none of these.
#[cfg(all(target_os = "windows", target_env = "msvc", windows_crt_linked_in))]
core::arch::global_asm!(
    ".section .drectve,\"yni\"",
    ".ascii \" /NODEFAULTLIB:vcruntime.lib\"",
    ".ascii \" /DEFAULTLIB:libvcruntime.lib\"",
    ".ascii \" /NODEFAULTLIB:msvcprt.lib\"",
    ".ascii \" /NODEFAULTLIB:libcpmt.lib\"",
    ".ascii \" /NODEFAULTLIB:libcmt.lib\"",
    ".ascii \" /INCLUDE:longjmp\"",
    ".text",
);

// The same for an application that asked for vcruntime from its DLL
// (`DXC_WINDOWS_CRT=dynamic`): the stock static C++ library and C runtime that a prebuilt
// object may still name as defaults would define, a second time, what the build script's
// blanked copy and the DLLs' import libraries already do.
#[cfg(all(target_os = "windows", target_env = "msvc", windows_crt_dynamic))]
core::arch::global_asm!(
    ".section .drectve,\"yni\"",
    ".ascii \" /NODEFAULTLIB:libcpmt.lib\"",
    ".ascii \" /NODEFAULTLIB:libcmt.lib\"",
    ".text",
);

// Never read. Being referenced is the entire contract.
struct BoundaryExports(#[allow(dead_code)] [*const (); 5]);

// SAFETY: The addresses are written once, at compile time, and never read. A static has
// to be Sync to exist at all, and raw pointers decline to be only because of what they
// might point at; these point at code.
unsafe impl Sync for BoundaryExports {}
