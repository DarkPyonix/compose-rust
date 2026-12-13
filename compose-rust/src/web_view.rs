//! A web page in the window: what the Host keeps for the `WebView` widget.
//!
//! The Renderer makes the web view, with the platform's own engine, and puts it in the
//! node's rectangle. The Host never sees the view. It sees the page's reports as events,
//! asks things of the page with commands, and answers the page's requests to the
//! application's own schemes. This module holds the three parts of that which outlive a
//! single call:
//!
//! - [`WebViewHandle`], what an application asks of a page with: a message, a script, a
//!   reload. Each call becomes one command record in the next batch.
//! - [`WebResourceResponder`], the answer owed to one request. It is `Send`, so the bytes
//!   can be read on a worker thread. A worker never calls the boundary: the answer is kept
//!   here, a frame is asked for, and the next batch on the UI thread carries it.
//! - The requests still open, so an answer to one the page already let go of is dropped
//!   here rather than sent.
//!
//! Everything here is behind the `webview` feature. The records and events themselves are
//! not: [`crate::protocol`] reads and writes them whatever the feature says, so there is
//! one schema and one schema hash.

use std::cell::{Cell, RefCell};
use std::fmt;
use std::rc::Rc;
use std::sync::Mutex;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};

use crate::protocol::{WebAnswerHead, WebResourceBody, WebTextBody};
use crate::runtime::Batch;
use crate::schema::{AssetKind, EventPayload, WebTextEvent, web_flags};

pub use crate::schema::{WebFocusDirection, WebViewOp};

// ----- what a page reports --------------------------------------------------------------

/// No web view could be made for a node, or making it failed: the platform has no web
/// view runtime, a library is missing, the session has no X server, or the browser has no
/// service worker for the application's schemes. The node draws its fallback content.
///
/// It arrives as an event, once per node, and not as a result of `WebView`, because a web
/// view is made after the node is, sometimes tens of milliseconds later.
#[derive(Clone, Debug, Eq, PartialEq)]
pub struct WebViewUnavailable {
    reason: String,
}

impl WebViewUnavailable {
    pub fn new(reason: impl Into<String>) -> Self {
        Self {
            reason: reason.into(),
        }
    }

    /// Why, as the platform said it: the name of what is missing, or what failed.
    pub fn reason(&self) -> &str {
        &self.reason
    }
}

impl fmt::Display for WebViewUnavailable {
    fn fmt(&self, formatter: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(formatter, "no web view: {}", self.reason)
    }
}

impl std::error::Error for WebViewUnavailable {}

/// The page's main frame is about to go to a URL. A handler that calls
/// [`WebNavigation::consume`] stops it there.
///
/// Without a handler, the Renderer lets the page go only to the application's own origins:
/// the origin of the URL the node loaded, the application's schemes and the allowed
/// origins.
#[derive(Clone, Debug)]
pub struct WebNavigation {
    url: String,
    user_initiated: bool,
    consumed: Rc<Cell<bool>>,
}

impl WebNavigation {
    pub fn url(&self) -> &str {
        &self.url
    }

    /// Whether the user started it, with a click or a key, rather than a script.
    pub fn user_initiated(&self) -> bool {
        self.user_initiated
    }

    /// Stops the navigation.
    pub fn consume(&self) {
        self.consumed.set(true);
    }

    pub fn consumed(&self) -> bool {
        self.consumed.get()
    }
}

/// A request a page made of one of the application's schemes, such as `app://`.
///
/// The URL is always in the scheme's own form (`app://host/path`), on every platform,
/// whatever address the platform had to show the page instead. Answer it through
/// [`WebResourceRequest::responder`], on this thread or on a worker.
#[derive(Debug)]
pub struct WebResourceRequest {
    pub request_id: u32,
    pub method: String,
    pub url: String,
    /// The request's headers, in the order the page sent them.
    pub headers: Vec<(String, String)>,
    pub body: Vec<u8>,
    /// The answer owed to the page. Dropping it unanswered ends the request as a network
    /// error.
    pub responder: WebResourceResponder,
}

/// What a `WebView`'s handlers hear. One variant per event, in event tag order.
///
/// `WebView!` reads these itself and calls the handler each is for. It is public for a
/// renderer of another declarative layer, which dispatches the events to handlers of its
/// own and reads them with [`WebEvent::from_payload`].
pub enum WebEvent {
    /// No web view can be made here, and why.
    Unavailable(WebViewUnavailable),
    /// The page is about to go somewhere; consuming it keeps the page where it is.
    Navigation(WebNavigation),
    /// The page asked for a new window at `url`.
    NewWindow {
        /// Where the new window would go.
        url: String,
        /// Whether a person's click or key asked for it, rather than a script alone.
        user_initiated: bool,
    },
    /// A load ended at `url`.
    LoadFinished {
        /// The page that was loading.
        url: String,
        /// Whether it loaded.
        success: bool,
    },
    /// The page's title changed to this.
    Title(String),
    /// A JSON message the page posted to its bridge.
    Message(String),
    /// A request for a resource under one of the application's schemes, with its answer owed.
    Resource(WebResourceRequest),
    /// The page let go of the resource request with this id before it was answered.
    Cancelled(u32),
    /// What the script evaluated with this request id gave: its result as JSON, or its error.
    ScriptResult(u32, Result<String, String>),
    /// Keyboard focus is leaving the page in this direction.
    FocusLeaving(WebFocusDirection),
    /// The page's process ended, and why.
    ProcessGone(String),
}

impl WebEvent {
    /// The report `payload` makes about `node`, or `None` for a payload that is not a web
    /// view's. A request opens here and a cancellation closes it, whatever handler hears
    /// them, so an answer to a request the page let go of is dropped.
    pub fn from_payload(node: u32, payload: &EventPayload<'_>) -> Option<Self> {
        match *payload {
            EventPayload::WebText {
                event,
                request_id,
                flags,
                text,
            } => Some(match event {
                WebTextEvent::Unavailable => Self::Unavailable(WebViewUnavailable::new(text)),
                WebTextEvent::NavigationStarting => Self::Navigation(WebNavigation {
                    url: text.to_owned(),
                    user_initiated: flags & web_flags::USER_INITIATED != 0,
                    consumed: Rc::new(Cell::new(false)),
                }),
                WebTextEvent::NewWindowRequested => Self::NewWindow {
                    url: text.to_owned(),
                    user_initiated: flags & web_flags::USER_INITIATED != 0,
                },
                WebTextEvent::LoadFinished => Self::LoadFinished {
                    url: text.to_owned(),
                    success: flags & web_flags::SUCCESS != 0,
                },
                WebTextEvent::TitleChanged => Self::Title(text.to_owned()),
                WebTextEvent::Message => Self::Message(text.to_owned()),
                WebTextEvent::ResourceCancelled => {
                    close_request(node, request_id);
                    Self::Cancelled(request_id)
                }
                WebTextEvent::ScriptResult => Self::ScriptResult(
                    request_id,
                    if flags & web_flags::ERROR != 0 {
                        Err(text.to_owned())
                    } else {
                        Ok(text.to_owned())
                    },
                ),
                WebTextEvent::FocusLeaving => {
                    Self::FocusLeaving(WebFocusDirection::try_from(flags).ok()?)
                }
                WebTextEvent::ProcessGone => Self::ProcessGone(text.to_owned()),
            }),
            EventPayload::WebResourceRequest {
                request_id,
                method,
                url,
                headers,
                body,
            } => {
                open_request(node, request_id);
                Some(Self::Resource(WebResourceRequest {
                    request_id,
                    method: method.to_owned(),
                    url: url.to_owned(),
                    headers: split_headers(headers),
                    body: body.to_vec(),
                    responder: WebResourceResponder {
                        host: current_host(),
                        node,
                        request_id,
                        done: false,
                    },
                }))
            }
            _ => None,
        }
    }
}

/// `name\0value\0` pairs as a list.
fn split_headers(headers: &str) -> Vec<(String, String)> {
    let mut parts = headers.split('\0');
    let mut pairs = Vec::new();
    while let (Some(name), Some(value)) = (parts.next(), parts.next()) {
        pairs.push((name.to_owned(), value.to_owned()));
    }
    pairs
}

/// A list of pairs as `name\0value\0`. A NUL inside a name or a value would end it early,
/// so it is dropped; no header may hold one.
fn join_headers(headers: &[(String, String)]) -> String {
    let mut joined = String::new();
    for (name, value) in headers {
        for part in [name, value] {
            joined.extend(part.chars().filter(|character| *character != '\0'));
            joined.push('\0');
        }
    }
    joined
}

// ----- answers, from any thread ---------------------------------------------------------

/// The answer owed to one request a page made of the application's schemes.
///
/// It is `Send`: read the file or fetch the bytes on a worker and answer there. The answer
/// does not cross the boundary from the worker. The Host keeps it, asks for a frame, and
/// writes it into the next batch on the UI thread.
///
/// Answer once, with [`answer`](Self::answer) or [`fail`](Self::fail). Dropping it
/// unanswered fails the request, which the page sees as a network error, the same as a
/// failure or the Renderer's 30 second timeout. An answer to a request the page already
/// let go of (it navigated away, or closed) is dropped without an error.
///
/// A body that fits in one record with the MIME type and the headers (a record holds up
/// to 65,532 bytes) rides in it. A longer one is registered as a `Bytes` asset for the one
/// batch that carries the answer, and the record names it. MIME type and headers too long
/// for a record go the same way, so an answer of any size reaches the page.
///
/// The answer belongs to the Host whose page asked. If that Host is replaced before the
/// answer is written, the answer is dropped: the new Renderer never heard of the request.
#[derive(Debug)]
pub struct WebResourceResponder {
    host: u64,
    node: u32,
    request_id: u32,
    done: bool,
}

impl WebResourceResponder {
    /// The request this answers.
    pub fn request_id(&self) -> u32 {
        self.request_id
    }

    /// Answers with an HTTP `status`, a MIME type, headers and the body.
    pub fn answer(
        mut self,
        status: u16,
        mime: impl Into<String>,
        headers: &[(String, String)],
        body: impl Into<Vec<u8>>,
    ) {
        self.done = true;
        stage(Staged {
            host: self.host,
            node: self.node,
            request_id: self.request_id,
            reply: Reply::Answer {
                status,
                mime: mime.into(),
                headers: join_headers(headers),
                body: body.into(),
            },
        });
    }

    /// Ends the request as a network error.
    pub fn fail(mut self) {
        self.done = true;
        stage(Staged {
            host: self.host,
            node: self.node,
            request_id: self.request_id,
            reply: Reply::Fail,
        });
    }
}

impl Drop for WebResourceResponder {
    fn drop(&mut self) {
        if !self.done {
            stage(Staged {
                host: self.host,
                node: self.node,
                request_id: self.request_id,
                reply: Reply::Fail,
            });
        }
    }
}

enum Reply {
    Answer {
        status: u16,
        mime: String,
        headers: String,
        body: Vec<u8>,
    },
    Fail,
}

struct Staged {
    host: u64,
    node: u32,
    request_id: u32,
    reply: Reply,
}

/// Answers kept for the next batch, from whichever thread gave them, each stamped with the
/// Host it belongs to. Several Hosts can run at once, one per UI thread (tests do), and each
/// takes only its own.
static STAGED: Mutex<Vec<Staged>> = Mutex::new(Vec::new());
/// Whether `STAGED` has anything, so a frame with no answer takes no lock.
static HAS_STAGED: AtomicBool = AtomicBool::new(false);
/// The requests pages are still waiting on, as `(host, node, request)`. Few at a time.
static OPEN: Mutex<Vec<(u64, u32, u32)>> = Mutex::new(Vec::new());
/// The last Host number handed out. 0 is no Host.
static LAST_HOST: AtomicU64 = AtomicU64::new(0);

thread_local! {
    /// The Host this UI thread runs, numbered by [`reset`] when it is made.
    static HOST: Cell<u64> = const { Cell::new(0) };
    /// The answers one [`drain`] writes, kept so their room is used again.
    static DRAINING_STAGED: RefCell<Vec<Staged>> = const { RefCell::new(Vec::new()) };
}

/// The Host running on this thread.
fn current_host() -> u64 {
    HOST.get()
}

fn lock<T>(mutex: &Mutex<T>) -> std::sync::MutexGuard<'_, T> {
    mutex.lock().unwrap_or_else(|poison| poison.into_inner())
}

fn stage(staged: Staged) {
    lock(&STAGED).push(staged);
    HAS_STAGED.store(true, Ordering::Release);
    // Inside a Host call the batch that call returns carries it already.
    if !crate::boundary::in_host_call() {
        crate::boundary::request_frame_from_worker();
    }
}

fn open_request(node: u32, request_id: u32) {
    let entry = (current_host(), node, request_id);
    let mut open = lock(&OPEN);
    if !open.contains(&entry) {
        open.push(entry);
    }
}

/// Closes a request of `host`, returning whether it was open.
fn close_request_of(host: u64, node: u32, request_id: u32) -> bool {
    let mut open = lock(&OPEN);
    let before = open.len();
    open.retain(|entry| *entry != (host, node, request_id));
    open.len() != before
}

/// Closes a request of the Host on this thread.
fn close_request(node: u32, request_id: u32) -> bool {
    close_request_of(current_host(), node, request_id)
}

// ----- what an application asks of a page -----------------------------------------------

/// What a handle asked, waiting for the next batch.
enum Command {
    Action(WebViewOp, f32),
    Post(String),
    Evaluate(u32, String),
    Focus,
}

thread_local! {
    static COMMANDS: RefCell<Vec<(u32, Command)>> = const { RefCell::new(Vec::new()) };
    /// The commands one [`drain`] writes, kept so their room is used again.
    static DRAINING_COMMANDS: RefCell<Vec<(u32, Command)>> = const { RefCell::new(Vec::new()) };
    /// The nodes the create-only warning was given for, each once.
    static WARNED: RefCell<Vec<u32>> = const { RefCell::new(Vec::new()) };
}

/// What a handle and the composition share: the node the handle is bound to, 0 while it
/// is bound to none, and the last request number it handed out.
#[derive(Default)]
pub(crate) struct WebViewTarget {
    pub(crate) node: Cell<u32>,
    /// Whether the widget is in the composition. A handle called between Host calls, when
    /// no composer is current to ask, reads this instead.
    pub(crate) placed: Cell<bool>,
    last_request: Cell<u32>,
}

/// A way to ask things of the page of one `WebView`: a message for its bridge, a script,
/// a reload, a zoom, keyboard focus.
///
/// Make one with [`use_web_view_handle`] and give it to the widget with `handle = &handle`.
/// Each call writes one command for the page into the next batch. Cloning is cheap: every
/// clone is the same handle. It follows its widget's node across re-renders, and a call
/// made while the widget is not on screen does nothing and is not kept for later, as with
/// [`TextFieldHandle`](crate::ui::TextFieldHandle).
#[derive(Clone, Default)]
pub struct WebViewHandle {
    target: Rc<WebViewTarget>,
}

impl WebViewHandle {
    /// A handle bound to no web view yet.
    pub fn new() -> Self {
        Self::default()
    }

    /// Whether the handle is bound to a web view.
    pub fn is_bound(&self) -> bool {
        self.target.node.get() != 0
    }

    pub(crate) fn target(&self) -> Rc<WebViewTarget> {
        Rc::clone(&self.target)
    }

    /// Binds the handle to the `WebView` node `node`, which is on screen. `WebView!` does
    /// this for the handle it is given; a renderer of another declarative layer, which
    /// writes the node itself, calls it when it does.
    pub fn bind(&self, node: u32) {
        self.target.node.set(node);
        self.target.placed.set(true);
    }

    /// Lets go of the node: the web view left, or was given another handle. Calls made
    /// after it do nothing until the handle is bound again.
    pub fn unbind(&self) {
        self.target.node.set(0);
        self.target.placed.set(false);
    }

    /// Hands the JSON text `json` to the page, as a `message` event of the page's
    /// `window.darkpyonix`. Returns whether it was sent: not while the widget is off
    /// screen. A text longer than one record holds goes as a `Bytes` asset for the batch
    /// that carries it, and reaches the page whole.
    pub fn post_message(&self, json: impl AsRef<str>) -> bool {
        self.queue(Command::Post(json.as_ref().to_owned()))
    }

    /// Runs `script` in the page. The page's answer comes back to the widget's
    /// `on_script_result` with the number returned here. Returns `None`, and runs nothing,
    /// while the widget is off screen. A script of any length is sent, a long one as a
    /// `Bytes` asset, as for [`post_message`](Self::post_message).
    pub fn evaluate_javascript(&self, script: impl AsRef<str>) -> Option<u32> {
        let script = script.as_ref();
        // Never 0, which no request is, and counted per handle, which is per node.
        let request = match self.target.last_request.get().wrapping_add(1) {
            0 => 1,
            next => next,
        };
        if !self.queue(Command::Evaluate(request, script.to_owned())) {
            return None;
        }
        self.target.last_request.set(request);
        Some(request)
    }

    pub fn reload(&self) {
        self.queue(Command::Action(WebViewOp::Reload, 0.0));
    }

    pub fn stop(&self) {
        self.queue(Command::Action(WebViewOp::Stop, 0.0));
    }

    pub fn go_back(&self) {
        self.queue(Command::Action(WebViewOp::GoBack, 0.0));
    }

    pub fn go_forward(&self) {
        self.queue(Command::Action(WebViewOp::GoForward, 0.0));
    }

    /// Zooms the page; 1.0 is its own size.
    pub fn set_zoom(&self, zoom: f32) {
        self.queue(Command::Action(WebViewOp::SetZoom, zoom));
    }

    /// Gives the page keyboard focus. The widget's `on_focus_change` hears it arrive.
    pub fn focus(&self) {
        self.queue(Command::Focus);
    }

    /// Keeps `command` for the next batch if the handle's widget is on screen.
    fn queue(&self, command: Command) -> bool {
        let node = self.target.node.get();
        let placed = node != 0
            && crate::runtime::with_composer_if_idle(|composer| composer.writer.is_placed(node))
                .unwrap_or_else(|| self.target.placed.get());
        if !placed {
            return false;
        }
        COMMANDS.with_borrow_mut(|commands| commands.push((node, command)));
        if !crate::boundary::in_host_call() {
            crate::boundary::request_frame_from_worker();
        }
        true
    }
}

impl fmt::Debug for WebViewHandle {
    fn fmt(&self, formatter: &mut fmt::Formatter<'_>) -> fmt::Result {
        formatter
            .debug_struct("WebViewHandle")
            .field("node", &self.target.node.get())
            .finish()
    }
}

impl PartialEq for WebViewHandle {
    fn eq(&self, other: &Self) -> bool {
        Rc::ptr_eq(&self.target, &other.target)
    }
}

/// A web view handle this call site keeps across compositions.
#[track_caller]
pub fn use_web_view_handle() -> WebViewHandle {
    crate::runtime::remember(WebViewHandle::new)
}

// ----- the batch ------------------------------------------------------------------------

/// Writes what handles asked and the answers kept since the last batch into this one.
/// Called on the UI thread, inside a Host call, for every batch the Host closes. It takes
/// only this Host's answers; another Host's stay for that Host's own batch.
pub(crate) fn drain(batch: &mut Batch) {
    DRAINING_COMMANDS.with_borrow_mut(|draining| {
        COMMANDS.with_borrow_mut(|commands| draining.extend(commands.drain(..)));
        for (node, command) in draining.drain(..) {
            match command {
                Command::Action(op, value) => batch.web_view_action(node, op, value),
                Command::Post(json) => write_text(batch, false, &json, |batch, text| {
                    batch.web_post_message(node, text);
                }),
                Command::Evaluate(request, script) => {
                    write_text(batch, true, &script, |batch, text| {
                        batch.web_evaluate_javascript(node, request, text);
                    });
                }
                Command::Focus => batch.focus_native_view(node, true),
            }
        }
    });
    if !HAS_STAGED.load(Ordering::Acquire) {
        return;
    }
    let host = current_host();
    DRAINING_STAGED.with_borrow_mut(|draining| {
        {
            let mut staged = lock(&STAGED);
            let mut at = 0;
            while at < staged.len() {
                if staged[at].host == host {
                    draining.push(staged.remove(at));
                } else {
                    at += 1;
                }
            }
            HAS_STAGED.store(!staged.is_empty(), Ordering::Release);
        }
        for Staged {
            host,
            node,
            request_id,
            reply,
        } in draining.drain(..)
        {
            // A request the page let go of has nobody waiting for it.
            if !close_request_of(host, node, request_id) {
                continue;
            }
            match reply {
                Reply::Fail => batch.web_fail_resource(node, request_id),
                Reply::Answer {
                    status,
                    mime,
                    headers,
                    body,
                } => write_answer(batch, node, request_id, status, &mime, &headers, &body),
            }
        }
    });
}

/// One message or script: in its record when it fits, and otherwise as a `Bytes` asset
/// registered, named and released in the same batch. The Renderer applies the records in
/// order and takes its copy of the bytes when it applies the command.
fn write_text(
    batch: &mut Batch,
    script: bool,
    text: &str,
    write: impl FnOnce(&mut Batch, WebTextBody<'_>),
) {
    if crate::protocol::web_text_command_len(text, script).is_ok() {
        write(batch, WebTextBody::Inline(text));
    } else {
        let asset_id = crate::asset::transient_id();
        batch.register_asset(asset_id, AssetKind::Bytes, text.as_bytes());
        write(batch, WebTextBody::Asset(asset_id));
        batch.release_asset(asset_id);
    }
}

/// One answer. The MIME type and the headers ride in the record when they fit with the
/// body or with an asset id in the body's place, and otherwise go as one `Bytes` asset (the
/// MIME type, a zero byte, the header pairs). The body rides in the record when it fits
/// beside them, and otherwise goes as an asset too. Each asset is registered, named and
/// released in the same batch: the Renderer applies the records in order and takes its
/// copy of the bytes when it applies the answer.
fn write_answer(
    batch: &mut Batch,
    node: u32,
    request_id: u32,
    status: u16,
    mime: &str,
    headers: &str,
    body: &[u8],
) {
    use crate::protocol::web_answer_record_len;
    // An asset id stands in for the MIME type and the headers as four header bytes.
    let head_inline = web_answer_record_len(mime, headers, 4).is_ok();
    let body_inline = if head_inline {
        web_answer_record_len(mime, headers, body.len()).is_ok()
    } else {
        web_answer_record_len("", "\0\0\0\0", body.len()).is_ok()
    };
    let head_asset = if head_inline {
        None
    } else {
        let asset_id = crate::asset::transient_id();
        let mut bytes = Vec::with_capacity(mime.len() + 1 + headers.len());
        bytes.extend_from_slice(mime.as_bytes());
        bytes.push(0);
        bytes.extend_from_slice(headers.as_bytes());
        batch.register_asset(asset_id, AssetKind::Bytes, &bytes);
        Some(asset_id)
    };
    let body_asset = if body_inline {
        None
    } else {
        let asset_id = crate::asset::transient_id();
        batch.register_asset(asset_id, AssetKind::Bytes, body);
        Some(asset_id)
    };
    batch.web_answer_resource(
        node,
        request_id,
        status,
        head_asset.map_or(
            WebAnswerHead::Inline { mime, headers },
            WebAnswerHead::Asset,
        ),
        body_asset.map_or(WebResourceBody::Inline(body), WebResourceBody::Asset),
    );
    for asset_id in head_asset.into_iter().chain(body_asset) {
        batch.release_asset(asset_id);
    }
}

/// Forgets everything kept for the Host this one replaces on this thread: its commands, its
/// answers and its open requests, which the new Renderer never heard of. Hosts on other
/// threads keep theirs. The new Host gets a number of its own, so an answer still owed to
/// the old one is dropped when it arrives.
pub(crate) fn reset() {
    let old = HOST.replace(LAST_HOST.fetch_add(1, Ordering::Relaxed) + 1);
    COMMANDS.with_borrow_mut(Vec::clear);
    WARNED.with_borrow_mut(Vec::clear);
    if old == 0 {
        return;
    }
    {
        let mut staged = lock(&STAGED);
        staged.retain(|staged| staged.host != old);
        HAS_STAGED.store(!staged.is_empty(), Ordering::Release);
    }
    lock(&OPEN).retain(|(host, _, _)| *host != old);
}

// ----- create-only properties -----------------------------------------------------------

/// Says once per node that a property read only when the view is made changed, so the
/// Renderer makes the view again and the page loses its state. `WebView!` calls it for its
/// own node; a renderer of another declarative layer calls it for the nodes it writes.
pub fn note_create_only_change(node: u32) {
    let first = WARNED.with_borrow_mut(|warned| {
        if warned.contains(&node) {
            false
        } else {
            warned.push(node);
            true
        }
    });
    #[cfg(debug_assertions)]
    if first {
        eprintln!(
            "compose-rust: a property of the WebView node {node} that is read only when the \
             view is made changed (dev_tools, profile, document_start_scripts, \
             user_agent_suffix, schemes, allowed_origins or file_root), so the view is made \
             again and the page loses its state"
        );
    }
    #[cfg(not(debug_assertions))]
    let _ = first;
}

/// The nodes the create-only warning has been given for, in order. For tests.
#[doc(hidden)]
pub fn create_only_warnings() -> Vec<u32> {
    WARNED.with_borrow(Clone::clone)
}
