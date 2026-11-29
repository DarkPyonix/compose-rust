//! Callbacks the Renderer answers later run in the context that registered them.
//!
//! A runtime that holds several UI trees installs a capture. Every API that keeps a
//! callback for the Renderer's answer calls it at registration and runs the callback inside
//! what it captured when the answer arrives. The fake context here stands in for a tree: it
//! marks itself current while it runs a callback, refuses to run one once it is gone, and
//! the callbacks note which tree was current when they ran.
//!
//! The capture is per thread and outlives a Host, so every test that installs one holds a
//! `Hook`, which takes it away again when the test ends, panic or not.

mod support;

use compose_rust::ComposeHost;
use compose_rust::animation::{AnimationMoment, on_animation_event};
use compose_rust::clipboard::{self, read_status};
use compose_rust::code::position_query;
use compose_rust::notification::{NotificationActivation, on_activation};
use compose_rust::protocol::{HostEvent, Mutation, decode_batch};
use compose_rust::runtime::*;
use compose_rust::schema::{
    AnimatedProperty, AnimationEventKind, DesignSystem, EventPayload, FileDialogStatus, IoStatus,
    PropertyKind, Theme,
};
use compose_rust::storage::{self, Backend, testing};
use compose_rust::ui::*;
use compose_rust::windows::{WindowRequest, on_application_reopen_handler, on_window_request};
use compose_rust::{FileDialog, FileDialogResult};
use std::cell::{Cell, RefCell};
use std::future::Future;
use std::pin::Pin;
use std::rc::Rc;
use std::sync::{Arc, Mutex, MutexGuard};
use std::task::{Context, Poll, Wake, Waker};
use support::Tree;

const ID: &str = "dev.darkpyonix.composerust.samples.todo";

/// File dialogs and storage keep process-wide queues and settings, so the tests take turns.
static SERIAL: Mutex<()> = Mutex::new(());

fn serial() -> MutexGuard<'static, ()> {
    SERIAL.lock().unwrap_or_else(|poison| poison.into_inner())
}

type Write = Pin<Box<dyn Future<Output = Result<(), storage::StorageError>>>>;

thread_local! {
    /// The fake tree that is current, as a runtime's current scope would be.
    static CURRENT: Cell<&'static str> = const { Cell::new("none") };
    /// Fake trees that were torn down.
    static GONE: RefCell<Vec<&'static str>> = const { RefCell::new(Vec::new()) };
    /// Every time a fake tree was entered, gone or not.
    static ENTERED: RefCell<Vec<&'static str>> = const { RefCell::new(Vec::new()) };
    /// Each callback that ran, with the tree that was current when it did.
    static SEEN: RefCell<Vec<(&'static str, &'static str)>> = const { RefCell::new(Vec::new()) };
    /// A storage write a press started, polled by the test.
    static WRITE: RefCell<Option<Write>> = const { RefCell::new(None) };
}

/// The tree each storage wake happened in. A waker is `Send`, so it reports here.
static WOKEN: Mutex<Vec<&'static str>> = Mutex::new(Vec::new());

fn current(tree: &'static str) {
    CURRENT.with(|current| current.set(tree));
}

fn saw(kind: &'static str) {
    let tree = CURRENT.with(Cell::get);
    SEEN.with_borrow_mut(|seen| seen.push((kind, tree)));
}

fn seen() -> Vec<(&'static str, &'static str)> {
    SEEN.with_borrow(Clone::clone)
}

fn entered() -> Vec<&'static str> {
    ENTERED.with_borrow(Clone::clone)
}

fn tear_down(tree: &'static str) {
    GONE.with_borrow_mut(|gone| gone.push(tree));
}

/// A UI tree, as far as a callback can tell.
struct FakeTree(&'static str);

impl CallbackContext for FakeTree {
    fn enter(&self, f: &mut dyn FnMut()) {
        ENTERED.with_borrow_mut(|entered| entered.push(self.0));
        if GONE.with_borrow(|gone| gone.contains(&self.0)) {
            return;
        }
        let previous = CURRENT.with(|current| current.replace(self.0));
        f();
        current(previous);
    }
}

fn capture_current_tree() -> Option<Box<dyn CallbackContext>> {
    Some(Box::new(FakeTree(CURRENT.with(Cell::get))))
}

fn capture_nothing() -> Option<Box<dyn CallbackContext>> {
    None
}

/// An installed capture, taken away again when dropped.
struct Hook;

impl Hook {
    fn install(capture: fn() -> Option<Box<dyn CallbackContext>>) -> Self {
        set_callback_context(capture);
        Hook
    }
}

impl Drop for Hook {
    fn drop(&mut self) {
        clear_callback_context();
    }
}

struct RecordWake;

impl Wake for RecordWake {
    fn wake(self: Arc<Self>) {
        let tree = CURRENT.with(Cell::get);
        WOKEN.lock().unwrap().push(tree);
    }
}

#[Composable]
fn Registrars() {
    let pasted = remember(|| mutable_state_of(String::new()));
    Text!(format!("pasted: {}", pasted.get()));
    Button!("paste", move || {
        clipboard::read_text(move |result| {
            saw("clipboard");
            if let Ok(Some(text)) = result {
                pasted.set(text);
            }
        })
    });
    Button!("open", || {
        FileDialog::open_file().show(|result: FileDialogResult| {
            assert_eq!(result, FileDialogResult::Cancelled);
            saw("file dialog");
        })
    });
    Button!("save", || {
        let write = storage::write("draft", "v");
        WRITE.with_borrow_mut(|slot| *slot = Some(Box::pin(write)));
    });
    Button!("message", || {
        Message::new("Deleted")
            .with_action("Undo", |()| saw("message action"))
            .show();
    });
}

/// What a press asked the Renderer for, by request number.
#[derive(Debug, Default)]
struct Asked {
    clipboard: Vec<u32>,
    dialogs: Vec<u32>,
    storage: Vec<u32>,
    message_actions: Vec<u64>,
}

fn asked(batch: &[u8]) -> Asked {
    let mut asked = Asked::default();
    for mutation in decode_batch(batch).expect("the batch decodes") {
        match mutation {
            Mutation::ReadClipboard { request } => asked.clipboard.push(request),
            Mutation::ShowFileDialog { request, .. } => asked.dialogs.push(request),
            Mutation::StorageCall { request, .. } => asked.storage.push(request),
            Mutation::ShowMessage { handler_id, .. } if handler_id != 0 => {
                asked.message_actions.push(handler_id)
            }
            _ => {}
        }
    }
    asked
}

struct Session {
    host: ComposeHost,
    tree: Tree,
}

impl Session {
    fn start() -> Self {
        SEEN.with_borrow_mut(Vec::clear);
        ENTERED.with_borrow_mut(Vec::clear);
        GONE.with_borrow_mut(Vec::clear);
        WOKEN.lock().unwrap().clear();
        current("none");
        let mut host = ComposeHost::with_theme(Registrars, Theme::unified(DesignSystem::Material3));
        let mut tree = Tree::default();
        let first = host.rebuild().expect("the first batch encodes").to_vec();
        tree.apply(&first);
        Self { host, tree }
    }

    fn press(&mut self, label: &str) -> Asked {
        let (node_id, handler_id) = self
            .tree
            .find("Button", Some(label), 0, PropertyKind::OnClick);
        let (batch, _) = self
            .host
            .dispatch(HostEvent::new(node_id, handler_id, EventPayload::Clicked))
            .expect("the press dispatches");
        let batch = batch.to_vec();
        self.tree.apply(&batch);
        asked(&batch)
    }

    /// Dispatches an answer and returns the batch it produced.
    fn answer(&mut self, event: HostEvent<'_>) -> Vec<u8> {
        let (batch, _) = self.host.dispatch(event).expect("the answer dispatches");
        let batch = batch.to_vec();
        self.tree.apply(&batch);
        batch
    }

    fn paste(&mut self, request: u32, text: &str) -> Vec<u8> {
        self.answer(HostEvent::new(
            0,
            0,
            EventPayload::ClipboardText {
                request,
                status: read_status::TEXT,
                len: text.len() as u32,
                text,
            },
        ))
    }
}

fn one(requests: Vec<u32>) -> u32 {
    assert_eq!(requests.len(), 1, "one press, one request: {requests:?}");
    requests[0]
}

fn moment() -> EventPayload<'static> {
    EventPayload::AnimationEvent {
        animation_id: 7,
        kind: AnimationEventKind::End,
        property: AnimatedProperty::Alpha,
        slot: 0,
        iteration: 0,
        elapsed_ms: 300.0,
        time_nanos: 5,
    }
}

/// A read asked for while tree A was current and answered while tree B is runs inside A,
/// and B is current again afterwards.
#[test]
fn fr53_callback_runs_in_the_context_that_registered_it() {
    let _serial = serial();
    let mut session = Session::start();
    let _hook = Hook::install(capture_current_tree);

    current("A");
    let request = one(session.press("paste").clipboard);
    current("B");
    session.paste(request, "from A");

    assert_eq!(seen(), vec![("clipboard", "A")]);
    assert_eq!(entered(), vec!["A"]);
    assert_eq!(CURRENT.with(Cell::get), "B", "the delivery left B current");
    assert!(
        session.tree.texts().contains(&"pasted: from A".to_owned()),
        "what the callback wrote was rendered in the answer's batch: {:?}",
        session.tree.texts()
    );
}

/// With no capture installed, and with one that captures nothing, the callback runs in
/// whatever is current at delivery, as it always did, and the answer's batch is the same
/// bytes either way.
#[test]
fn fr53_callbacks_without_a_context_hook_run_as_before() {
    let _serial = serial();

    let mut without = Session::start();
    current("A");
    let request = one(without.press("paste").clipboard);
    current("B");
    let bare = without.paste(request, "text");
    assert_eq!(seen(), vec![("clipboard", "B")]);
    assert!(entered().is_empty());
    drop(without);

    let mut nothing = Session::start();
    let hook = Hook::install(capture_nothing);
    current("A");
    let request = one(nothing.press("paste").clipboard);
    current("B");
    let captured_nothing = nothing.paste(request, "text");
    drop(hook);
    assert_eq!(seen(), vec![("clipboard", "B")]);
    assert!(entered().is_empty());

    assert!(!bare.is_empty());
    assert_eq!(
        bare, captured_nothing,
        "the same bytes with and without a hook"
    );
}

/// A callback whose tree is gone does not run at all, in that tree or any other, and the
/// answer is used up: a second one for the same request finds nothing.
#[test]
fn fr53_callback_whose_context_is_gone_is_dropped() {
    let _serial = serial();
    let mut session = Session::start();
    let _hook = Hook::install(capture_current_tree);

    current("A");
    let request = one(session.press("paste").clipboard);
    let _request_handler = on_window_request(Rc::new(|_: WindowRequest| saw("window request")));
    tear_down("A");
    current("B");

    let batch = session.paste(request, "lost");
    assert!(seen().is_empty(), "nothing ran: {:?}", seen());
    assert_eq!(entered(), vec!["A"], "A was asked and refused");
    let changes = decode_batch(&batch).expect("the batch decodes");
    assert!(changes.is_empty(), "nothing changed: {changes:?}");
    session.paste(request, "again");
    assert_eq!(entered(), vec!["A"], "the callback was used up");

    // A handler that stays registered is refused each time, and runs nowhere else.
    for _ in 0..2 {
        session.answer(HostEvent::new(
            0,
            0,
            EventPayload::WindowRequested {
                key: "ws/1",
                request: 3,
            },
        ));
    }
    assert!(seen().is_empty(), "nothing ran: {:?}", seen());
    assert_eq!(entered(), vec!["A", "A", "A"]);
    assert_eq!(CURRENT.with(Cell::get), "B");
}

/// One of each kind of callback the Renderer answers, every one registered while A was
/// current and answered while B is, runs inside A. A handler that stays registered keeps
/// its context from one answer to the next.
#[test]
fn fr53_every_host_answered_callback_keeps_its_context() {
    let _serial = serial();
    testing::reset(Some(ID), Backend::Renderer);
    let mut session = Session::start();
    let _hook = Hook::install(capture_current_tree);

    current("A");
    let dialog = one(session.press("open").dialogs);
    let write = one(session.press("save").storage);
    let action = session.press("message").message_actions;
    assert_eq!(action.len(), 1, "one action: {action:?}");
    let action = action[0];
    let _request_handler = on_window_request(Rc::new(|_: WindowRequest| saw("window request")));
    let _reopen_handler = on_application_reopen_handler(Rc::new(|| saw("reopen")));
    let _moment_handler = on_animation_event(Rc::new(|_: AnimationMoment| saw("animation moment")));
    let _activation_handler =
        on_activation(Rc::new(|_: NotificationActivation| saw("notification")));
    let query = position_query(|_| saw("position query"));

    // The storage write waits for its answer with a waker that reports where it woke.
    let waker = Waker::from(Arc::new(RecordWake));
    let poll = WRITE.with_borrow_mut(|slot| {
        slot.as_mut()
            .expect("the press started a write")
            .as_mut()
            .poll(&mut Context::from_waker(&waker))
    });
    assert!(poll.is_pending());

    current("B");
    session.answer(HostEvent::new(
        0,
        0,
        EventPayload::FileDialogResult {
            request: dialog,
            status: FileDialogStatus::Cancelled,
            filter: u32::MAX,
            paths: "",
        },
    ));
    session.answer(HostEvent::new(
        0,
        0,
        EventPayload::IoAnswer {
            request: write,
            status: IoStatus::Ok,
            data: &[],
        },
    ));
    session.answer(HostEvent::new(
        0,
        0,
        EventPayload::WindowRequested {
            key: "ws/1",
            request: 3,
        },
    ));
    session.answer(HostEvent::new(0, 0, EventPayload::ApplicationReopen));
    session.answer(HostEvent::new(0, 0, moment()));
    session.answer(HostEvent::new(0, 0, moment()));
    session.answer(HostEvent::new(
        0,
        0,
        EventPayload::NotificationActivated {
            action: 0,
            key: "k",
        },
    ));
    session.answer(HostEvent::new(
        0,
        0,
        EventPayload::PositionRect {
            request: query,
            rect: None,
        },
    ));
    session.answer(HostEvent::new(0, action, EventPayload::Clicked));

    assert_eq!(
        seen(),
        vec![
            ("file dialog", "A"),
            ("window request", "A"),
            ("reopen", "A"),
            ("animation moment", "A"),
            ("animation moment", "A"),
            ("notification", "A"),
            ("position query", "A"),
            ("message action", "A"),
        ]
    );
    assert_eq!(
        *WOKEN.lock().unwrap(),
        vec!["A"],
        "the storage answer woke in A"
    );
    let poll = WRITE.with_borrow_mut(|slot| {
        slot.as_mut()
            .expect("the write is still held")
            .as_mut()
            .poll(&mut Context::from_waker(&waker))
    });
    assert_eq!(poll, Poll::Ready(Ok(())));
    assert_eq!(CURRENT.with(Cell::get), "B");
    WRITE.with_borrow_mut(|slot| *slot = None);
    testing::reset(None, Backend::Renderer);
}

/// A runtime dropped at thread exit clears its hook from a thread-local's `Drop`, after this
/// thread's other storage may already be gone. That must not panic.
#[test]
fn fr53_clearing_the_hook_at_thread_exit_does_not_panic() {
    struct ClearsOnDrop;
    impl Drop for ClearsOnDrop {
        fn drop(&mut self) {
            compose_rust::runtime::clear_callback_context();
        }
    }
    thread_local! {
        static GUARD: ClearsOnDrop = const { ClearsOnDrop };
    }
    std::thread::spawn(|| {
        compose_rust::runtime::set_callback_context(|| None);
        GUARD.with(|_| {});
    })
    .join()
    .expect("clearing the hook while the thread exits does not panic");
}
