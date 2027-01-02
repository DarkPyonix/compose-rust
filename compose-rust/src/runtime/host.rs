//! The slot table runtime as the boundary sees it, in two halves.
//!
//! [`Recomposer`] is the part that builds and changes the tree: it composes the root,
//! recomposes what a state change invalidated, and runs the handler an event names. It
//! writes the tree's records and nothing else, so it can sit behind any Host that owns
//! the rest of a batch. That is the same division the Dioxus adapter has, where a
//! `VirtualDom` builds the tree and the Host owns the theme, the window, assets, messages,
//! notifications and the frame clock.
//!
//! That rest is compose-rust's own [`Host`], which drives any [`Runtime`]; the Recomposer
//! is one. The window, the design system and the notification permission reach the
//! composition the way they reach a Dioxus hook, by subscribing to the modules the Host
//! publishes them to. [`ComposeHost`] is the Host with a Recomposer in it.

use super::Composition;
use super::composer::{Composer, EventCallback, ROOT};
use super::seam::{Batch, Runtime};
use super::{drain_graveyard, effects, state, with_composer};
use crate::boundary::{Host, request_frame_from_worker};
use crate::protocol::{HostEvent, ProtocolError};
use crate::schema::{EventPayload, Theme};
use crate::{KeyEvent, RangeRequest};
use std::any::Any;
use std::rc::Rc;
use std::sync::Arc;

/// The slot table runtime for one root: what composes the tree and runs its handlers.
///
/// Every method enters the composition for its own length, so it may be called from any
/// Host call on the UI thread. The tree's records go into the composer's `writer` batch,
/// between whatever the Host writes before and after them.
pub struct Recomposer {
    content: Rc<dyn Fn()>,
    composition: Rc<Composition>,
    /// What the Renderer reports, followed the way a Dioxus hook follows it, for as long
    /// as this composition lives.
    _subscriptions: Vec<Box<dyn Any>>,
}

impl Recomposer {
    /// A runtime for `content`, composed by [`Recomposer::rebuild`].
    pub fn new(content: impl Fn() + 'static) -> Self {
        let composition = Composition::new();
        let (window, design, permission, lifecycle, power, reduced_motion) = {
            let composer = composition.composer.borrow();
            (
                composer.ambient.window,
                composer.ambient.design,
                composer.ambient.permission,
                composer.ambient.lifecycle,
                composer.ambient.power,
                composer.ambient.reduced_motion,
            )
        };
        // The values themselves stay in the modules the Host publishes them to. A state
        // per value is what lets a composable read one and be run again when it moves,
        // and the subscription is what moves it.
        let owner = std::thread::current().id();
        let subscriptions: Vec<Box<dyn Any>> = vec![
            Box::new(crate::window::subscribe(Arc::new(move || {
                window.set(crate::window::window_size())
            }))),
            Box::new(crate::design::subscribe(Arc::new(move || {
                design.set(crate::design::design_system())
            }))),
            Box::new(crate::notification::subscribe_permission(Arc::new(
                move || permission.set(crate::notification::notification_permission()),
            ))),
            // These two are process-wide, because a worker thread reads them too. A
            // composition's states belong to the thread that composes it, so only a
            // report on that thread moves them.
            Box::new(crate::app_state::subscribe_app_lifecycle(Arc::new(
                move || {
                    if std::thread::current().id() == owner {
                        lifecycle.set(crate::app_state::app_lifecycle());
                    }
                },
            ))),
            Box::new(crate::app_state::subscribe_power_mode(Arc::new(
                move || {
                    if std::thread::current().id() == owner {
                        power.set(crate::app_state::power_mode());
                    }
                },
            ))),
            Box::new(crate::animation::subscribe_reduced_motion(Arc::new(
                move || reduced_motion.set(crate::animation::reduced_motion()),
            ))),
        ];
        Self {
            content: Rc::new(content),
            composition,
            _subscriptions: subscriptions,
        }
    }

    /// The batch arena.
    pub fn arena(&self) -> (*const u8, usize) {
        self.composition.composer.borrow().writer.arena()
    }

    /// Whether `node_id` is a `Window` node.
    pub fn is_window(&self, node_id: u32) -> bool {
        self.composition.composer.borrow().writer.is_window(node_id)
    }

    /// The application's name for a node it asked to have measured, if it asked.
    pub fn size_token(&self, node_id: u32) -> Option<u32> {
        self.composition
            .composer
            .borrow()
            .writer
            .size_token(node_id)
    }

    /// Every node the composition asked to have measured, with the application's name
    /// for it, as `(node_id, token)` in `node_id` order: the other direction of
    /// [`Recomposer::size_token`]. A node that left the tree is not listed after the
    /// frame that removed it.
    ///
    /// A runtime that wraps this one and writes a tree of its own under a composable's
    /// node finds that node here, by the token the composable gave
    /// `Modifier.observe_size`. That works under three conditions:
    ///
    /// - the composable emits no children under that node in any recomposition, because
    ///   the composition counts only its own children when it places an `Insert` or a
    ///   `Move`, and children of another writer there would shift its indices;
    /// - the other writer uses node ids the composition never allocates;
    /// - when the composition removes the node, the Renderer drops the other writer's
    ///   subtree with it and nobody tells that writer, which notices by the node going
    ///   missing from this list.
    pub fn observed_nodes(&self) -> Vec<(u32, u32)> {
        self.composition.composer.borrow().writer.observed_nodes()
    }

    /// Composes the whole tree. Called once, on a fresh runtime.
    pub fn rebuild(&mut self) {
        let _composition = self.composition.enter();
        with_composer(|composer| {
            composer.abandon_composition();
            composer.begin_root();
        });
        (self.content)();
        with_composer(Composer::end_root);
        self.after_composition();
    }

    /// Writes whatever changed since the last call: a frame's time to whatever waits for
    /// one, the futures that woke, and the scopes the states written since invalidated.
    pub fn render(&mut self, frame_time_nanos: Option<u64>) {
        let _composition = self.composition.enter();
        if let Some(now) = frame_time_nanos {
            with_composer(|composer| composer.executor.deliver_frame(now));
        }
        effects::poll_woken();
        self.recompose();
    }

    /// Runs the handler an event names, and nothing else; the caller renders afterwards.
    ///
    /// Returns what the boundary hands back as the call's result, which is how a key
    /// handler says it consumed the key. An event naming a handler or node this
    /// composition does not have is an error, and so is a payload no handler can take.
    pub fn handle_event(&mut self, event: &HostEvent<'_>) -> Result<i64, ProtocolError> {
        let _composition = self.composition.enter();
        let Some((node, callback)) = with_composer(|composer| {
            composer
                .handlers
                .get(&event.handler_id)
                .map(|entry| (entry.node, entry.callback.clone()))
        })
        .flatten() else {
            return Err(ProtocolError::InvalidValueKind(0));
        };
        if node != event.node_id {
            return Err(ProtocolError::InvalidValueKind(0));
        }
        // A call to `window_size()` or `zoom()` from the handler means the window the
        // handler's node is in.
        let window = with_composer(|composer| composer.writer.window_of(node)).unwrap_or(0);
        let _window = crate::windows::DispatchWindow::enter(window);
        deliver(&callback, node, &event.payload)
    }

    /// Runs code the application handed to the Host, a message's action for one, with
    /// this composition current, so the states it writes are picked up by the next
    /// render.
    pub fn run_in_context(&mut self, action: &mut dyn FnMut()) {
        let _composition = self.composition.enter();
        action();
    }

    /// One round of recomposition: the states written since the last round mark their
    /// readers, and the readers run, outermost first.
    ///
    /// A state written while this round composes is left for the next frame, which the
    /// write asks for: composing describes the screen, and a description that changes
    /// what it describes is a loop the frame clock should pace, not this call.
    fn recompose(&mut self) {
        with_composer(Composer::abandon_composition);
        state::apply_state_changes();
        let root = with_composer(|composer| composer.root_invalid()).unwrap_or(false);
        if root {
            with_composer(Composer::begin_root);
            (self.content)();
            with_composer(Composer::end_root);
        }
        let invalid = with_composer(Composer::take_invalid).unwrap_or_default();
        for group in invalid {
            if group == ROOT {
                continue;
            }
            let restart = with_composer(|composer| composer.prepare_restart(group)).flatten();
            if let Some(restart) = restart {
                restart();
                with_composer(Composer::finish_restart);
            }
        }
        self.after_composition();
    }

    fn after_composition(&mut self) {
        // What the composition kept for a window that closed goes with it. The entries are
        // buried and dropped below, with the composer free.
        with_composer(|composer| {
            for window in composer.writer.take_forgotten_windows() {
                if let Some(entry) = composer.ambient.windows.remove(&window) {
                    composer.graveyard.push(Box::new(entry));
                }
            }
        });
        drain_graveyard();
        effects::apply_effects();
        drain_graveyard();
        effects::poll_woken();
        // A text given to a field and focus asked for by the handlers, the composition or
        // its effects go out last, once every node they may name has been placed.
        with_composer(Composer::flush_text_requests);
        with_composer(Composer::flush_focus_requests);
        // Formatting asked of rich text fields goes out with it, for the same reason.
        with_composer(Composer::flush_rich_requests);
        // So do requests to scroll a lazy list, which may name a list composed this round.
        with_composer(Composer::flush_scroll_requests);
        // So do commands to a media player, which may name a player composed this round.
        with_composer(Composer::flush_media_requests);
        // Whatever was written during this round, by the composition, an effect or a
        // future, is the next frame's.
        let pending = with_composer(|composer| {
            !composer
                .signal
                .dirty
                .lock()
                .unwrap_or_else(|poison| poison.into_inner())
                .is_empty()
                || !composer.invalid.is_empty()
        })
        .unwrap_or(false);
        if pending {
            request_frame_from_worker();
        }
    }
}

/// The Host of a composable application: compose-rust's [`Host`] driving a
/// [`Recomposer`].
///
/// The boundary builds one on the UI thread for an application launched with
/// [`launch`]. Tests and benchmarks build one directly, which is why it is public; it
/// derefs to the [`Host`], whose calls are the boundary's.
pub struct ComposeHost(Host);

impl ComposeHost {
    /// The Host for `content`, in the theme the application launched with.
    pub fn new(content: fn()) -> Self {
        Self(Host::new(recomposer_for(content)))
    }

    /// The same, in the given theme.
    pub fn with_theme(content: fn(), theme: Theme) -> Self {
        Self(Host::with_theme(recomposer_for(content), theme))
    }

    /// The same Host with other window settings than the launch's, such as
    /// `Window::new().with_windows()` for an application of several windows.
    pub fn with_window(mut self, window: crate::schema::Window) -> Self {
        self.0.set_window(window);
        self
    }

    /// A Host for a closure rather than a function, for tests that compose something
    /// built at run time. The closure is shared with the factory a resync calls, so it
    /// has to be `Send` and `Sync` like any other root.
    pub fn with_content(content: impl Fn() + Send + Sync + 'static) -> Self {
        let content = Arc::new(content);
        Self(Host::new(move || {
            let content = Arc::clone(&content);
            Box::new(Recomposer::new(move || content())) as Box<dyn Runtime>
        }))
    }

    /// A Host for a closure in the given theme (used by offscreen preview rendering).
    pub fn with_content_and_theme(
        content: impl Fn() + Send + Sync + 'static,
        theme: Theme,
    ) -> Self {
        let content = Arc::new(content);
        Self(Host::with_theme(
            move || {
                let content = Arc::clone(&content);
                Box::new(Recomposer::new(move || content())) as Box<dyn Runtime>
            },
            theme,
        ))
    }
}

impl std::ops::Deref for ComposeHost {
    type Target = Host;

    fn deref(&self) -> &Host {
        &self.0
    }
}

impl std::ops::DerefMut for ComposeHost {
    fn deref_mut(&mut self) -> &mut Host {
        &mut self.0
    }
}

/// The runtime factory for one composable root: what [`crate::LaunchBuilder::launch_runtime`]
/// and the browser's start take.
pub fn recomposer_for(content: fn()) -> impl Fn() -> Box<dyn Runtime> + Send + Sync + 'static {
    move || Box::new(Recomposer::new(content)) as Box<dyn Runtime>
}

impl crate::LaunchBuilder {
    /// Runs a composable as the application. Does not return while it is running, and
    /// ends the process with a failing status if the renderer loop could not run at all.
    ///
    /// ```ignore
    /// #[Composable]
    /// fn app() {
    ///     Text!("Hello");
    /// }
    ///
    /// fn main() {
    ///     compose_rust::LaunchBuilder::new().launch(app);
    /// }
    /// ```
    pub fn launch(self, content: fn()) {
        self.launch_runtime(recomposer_for(content));
    }

    /// [`crate::LaunchBuilder::launch`] without the exit: the status the renderer loop
    /// ended with.
    pub fn try_launch(self, content: fn()) -> i32 {
        self.try_launch_runtime(recomposer_for(content))
    }

    /// The same as `launch`, under Compose Desktop's name for it.
    pub fn application(self, content: fn()) {
        self.launch(content);
    }
}

/// Runs a composable as the application, with every launch choice left to its default.
///
/// ```ignore
/// #[Composable]
/// fn counter() {
///     let count = remember(|| mutable_state_of(0));
///     let more = count.clone();
///     Button!(format!("{}", count.get()), move || more.update(|count| *count += 1));
/// }
///
/// fn main() {
///     compose_rust::launch(counter);
/// }
/// ```
pub fn launch(content: fn()) {
    crate::LaunchBuilder::new().launch(content);
}

/// The same as [`launch`], under Compose Desktop's name for it.
pub fn application(content: fn()) {
    launch(content);
}

/// What a nested scroll handler took, as the one `i64` a `dispatch_event` returns: the bits
/// of `x` in the low 32 bits and those of `y` in the high 32, the way the schema packs two
/// `f32` into a `u64` elsewhere. Nothing taken is 0, the answer of a Host that never answers.
pub(crate) fn nested_scroll_answer((x, y): (f32, f32)) -> i64 {
    ((u64::from(y.to_bits()) << 32) | u64::from(x.to_bits())) as i64
}

/// Calls a handler with an event's payload, converted to what the handler takes.
fn deliver(
    callback: &EventCallback,
    node: u32,
    payload: &EventPayload<'_>,
) -> Result<i64, ProtocolError> {
    // Only a web view's reports need the node: a request and its answer are numbered per
    // node.
    #[cfg(not(feature = "webview"))]
    let _ = node;
    match (callback, payload) {
        (
            EventCallback::Unit(handler),
            EventPayload::Clicked
            | EventPayload::FocusLost
            | EventPayload::FocusGained
            | EventPayload::FilesEntered
            | EventPayload::FilesLeft,
        ) => (*handler.borrow_mut())(),
        (EventCallback::Text(handler), EventPayload::TextChanged(text))
        | (EventCallback::Text(handler), EventPayload::TextSubmitted(text)) => {
            (*handler.borrow_mut())((*text).to_owned())
        }
        (
            EventCallback::Key(handler),
            EventPayload::KeyDown {
                key,
                shift_key,
                ctrl_key,
                alt_key,
                meta_key,
                repeat,
                code,
                text,
            }
            | EventPayload::KeyUp {
                key,
                shift_key,
                ctrl_key,
                alt_key,
                meta_key,
                repeat,
                code,
                text,
            },
        ) => {
            let event = KeyEvent::new(*key, *shift_key, *ctrl_key, *alt_key, *meta_key)
                .with_details(*repeat, *code, text);
            (*handler.borrow_mut())(event.clone());
            return Ok(i64::from(event.consumed()));
        }
        (
            EventCallback::Pointer(handler),
            EventPayload::Pointer {
                kind,
                pointer_id,
                pointer_type,
                x,
                y,
                buttons,
                button,
                modifiers,
                click_count,
                delta_x,
                delta_y,
                delta_mode,
                timestamp_nanos,
            },
        ) => {
            let event = crate::PointerEvent::new(
                *kind,
                *pointer_id,
                *pointer_type,
                *x,
                *y,
                *buttons,
                *button,
                *modifiers,
                *click_count,
                *delta_x,
                *delta_y,
                *delta_mode,
                *timestamp_nanos,
            );
            (*handler.borrow_mut())(event.clone());
            return Ok(i64::from(event.consumed()));
        }
        (EventCallback::Value(handler), EventPayload::ValueChanged(value)) => {
            (*handler.borrow_mut())(*value)
        }
        (EventCallback::Value(handler), EventPayload::CompositionChanged { composing }) => {
            (*handler.borrow_mut())(if *composing { 1.0 } else { 0.0 })
        }
        // A platform view's focus is a yes or a no, carried the way a composition's is.
        (EventCallback::Value(handler), EventPayload::NativeViewFocus { focused }) => {
            (*handler.borrow_mut())(if *focused { 1.0 } else { 0.0 })
        }
        (
            EventCallback::Range(handler),
            EventPayload::RangeRequested {
                start,
                count,
                first_visible,
                focused,
            },
        ) => (*handler.borrow_mut())(RangeRequest::new(*start, *count, *first_visible, *focused)),
        (EventCallback::Files(handler), EventPayload::FilesDropped(paths)) => {
            (*handler.borrow_mut())(crate::FileDrop::new(paths))
        }
        (
            EventCallback::Motion(handler),
            EventPayload::MotionFinished {
                width_dp,
                height_dp,
            },
        ) => (*handler.borrow_mut())(crate::MotionFinished {
            width_dp: *width_dp,
            height_dp: *height_dp,
        }),
        (EventCallback::TextFormat(handler), EventPayload::TextFormatAtSelection(format)) => {
            (*handler.borrow_mut())(*format)
        }
        (
            EventCallback::RichText(handler),
            EventPayload::RichTextChanged {
                text,
                characters,
                paragraphs,
            },
        ) => {
            let document = crate::rich_text::RichDocument::from_wire(text, characters, paragraphs)
                .map_err(ProtocolError::InvalidRichText)?;
            (*handler.borrow_mut())(document)
        }
        (
            EventCallback::Scroll(handler),
            EventPayload::ScrollChanged {
                item,
                can_scroll_backward,
                can_scroll_forward,
                x_px,
                y_px,
                max_x_px,
                max_y_px,
                viewport_width_px,
                viewport_height_px,
                ..
            },
        ) => (*handler.borrow_mut())(super::composer::ScrollReport {
            item: *item,
            can_scroll_backward: *can_scroll_backward,
            can_scroll_forward: *can_scroll_forward,
            x_px: *x_px,
            y_px: *y_px,
            max_x_px: *max_x_px,
            max_y_px: *max_y_px,
            viewport_width_px: *viewport_width_px,
            viewport_height_px: *viewport_height_px,
        }),
        (
            EventCallback::Media(handler),
            payload @ (EventPayload::MediaStateChanged { .. } | EventPayload::MediaPosition { .. }),
        ) => {
            if let Some(event) = crate::ui::MediaEvent::from_payload(payload) {
                (*handler.borrow_mut())(event);
            }
        }
        (EventCallback::MediaError(handler), payload @ EventPayload::MediaError { .. }) => {
            if let Some(failure) = crate::ui::MediaFailure::from_payload(payload) {
                (*handler.borrow_mut())(failure);
            }
        }
        (EventCallback::ImageError(handler), payload @ EventPayload::ImageError { .. }) => {
            if let Some(failure) = crate::ui::ImageFailure::from_payload(payload) {
                (*handler.borrow_mut())(failure);
            }
        }
        (EventCallback::TextInput(handler), EventPayload::TextInput { phase, text }) => {
            // The decoder refuses a phase no variant has, but an event built in process has
            // not been through it.
            let phase = crate::TextInputPhase::from_wire(*phase).ok_or(
                ProtocolError::InvalidValueKind((*phase).min(u32::from(u16::MAX)) as u16),
            )?;
            (*handler.borrow_mut())(crate::TextInput::new(phase, *text))
        }
        (EventCallback::Back(handler), EventPayload::BackRequested { source }) => {
            let event = crate::BackRequested::new(*source);
            (*handler.borrow_mut())(event.clone());
            return Ok(i64::from(event.consumed()));
        }
        (
            EventCallback::NestedScroll(handler),
            EventPayload::NestedScroll {
                phase,
                source,
                pointer_type,
                available_x,
                available_y,
                consumed_x,
                consumed_y,
            },
        ) => {
            let event = crate::NestedScroll::new(
                *phase,
                *source,
                *pointer_type,
                (*available_x, *available_y),
                (*consumed_x, *consumed_y),
            );
            (*handler.borrow_mut())(event.clone());
            return Ok(nested_scroll_answer(event.consumed()));
        }
        // A web view's report, turned into what its handler takes. Only a navigation
        // about to start reads the answer: a consumed one does not happen.
        #[cfg(feature = "webview")]
        (EventCallback::Web(handler), payload) => {
            let Some(event) = crate::web_view::WebEvent::from_payload(node, payload) else {
                return Err(ProtocolError::InvalidValueKind(0));
            };
            let consumed = (*handler.borrow_mut())(event);
            return Ok(i64::from(consumed));
        }
        (EventCallback::Paste(handler), EventPayload::PasteRequested { status, len, text }) => {
            let event = match *status {
                crate::clipboard::read_status::TEXT => crate::PasteRequest::new(text),
                crate::clipboard::read_status::TOO_LONG => {
                    crate::PasteRequest::too_long(*len as usize)
                }
                // A paste is asked about only when there is text, so any other word is a
                // newer or a broken Renderer, and a guess could insert what nobody saw.
                other => {
                    return Err(ProtocolError::InvalidValueKind(
                        other.min(u32::from(u16::MAX)) as u16,
                    ));
                }
            };
            (*handler.borrow_mut())(event.clone());
            return Ok(i64::from(event.consumed()));
        }
        (EventCallback::Window(handler), payload) => {
            let Some(event) = crate::windows::WindowEvent::from_payload(payload) else {
                return Err(ProtocolError::InvalidValueKind(0));
            };
            (*handler.borrow_mut())(event)
        }
        _ => return Err(ProtocolError::InvalidValueKind(0)),
    }
    Ok(0)
}

impl Composer {
    /// Drops any walk a panic left half done, so the next call starts from a clean stack.
    pub(crate) fn abandon_composition(&mut self) {
        self.clear_walk();
    }
}

impl Runtime for Recomposer {
    fn batch(&self) -> &Batch {
        let composer = self.composition.composer.as_ptr();
        // SAFETY: the composer is only borrowed inside this runtime's own calls, which take
        // `&mut self`, so no borrow is alive while the Host holds this reference, and the
        // reference borrows `self`, so no runtime call can start while it lives.
        unsafe { (*composer).writer.batch() }
    }

    fn batch_mut(&mut self) -> &mut Batch {
        let composer = self.composition.composer.as_ptr();
        // SAFETY: as for `batch`, with `&mut self` making this the only reference.
        unsafe { (*composer).writer.batch_mut() }
    }

    fn rebuild(&mut self) {
        Recomposer::rebuild(self);
    }

    fn render(&mut self, frame_time_nanos: Option<u64>) {
        Recomposer::render(self, frame_time_nanos);
    }

    fn handle_event(&mut self, event: &HostEvent<'_>) -> Result<i64, ProtocolError> {
        Recomposer::handle_event(self, event)
    }

    fn size_token(&self, node_id: u32) -> Option<u32> {
        Recomposer::size_token(self, node_id)
    }

    fn is_window(&self, node_id: u32) -> bool {
        Recomposer::is_window(self, node_id)
    }

    fn run_in_context(&mut self, action: &mut dyn FnMut()) {
        Recomposer::run_in_context(self, action);
    }
}
