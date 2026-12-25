//! Where a callback the Renderer answers later was registered, so that it runs there.
//!
//! A clipboard read, a file dialog, a storage operation, a window request, an animation
//! moment and a message action all keep a callback until the Renderer answers. The Host
//! runs it through [`Runtime::run_in_context`](super::Runtime::run_in_context), which knows
//! the runtime but not which part of it asked. A runtime that holds one UI tree needs
//! nothing more. A runtime that holds several, one per editor window say, does: a clipboard
//! answer for the second window's editor that ran in the first window's tree would see the
//! first window as its own. The hook here lets such a runtime say where each callback was
//! registered and put it back there when the answer arrives.

use std::cell::{Cell, RefCell};
use std::thread::LocalKey;

/// Where a callback was registered, captured so it can run there later.
///
/// The Host runs a callback the Renderer answers (a clipboard read, a file dialog, a
/// storage answer, a window request, an animation moment, a message action) inside the
/// runtime, but the runtime alone cannot say which of its UI trees asked. A runtime that
/// holds several, one per window, would otherwise run a clipboard answer for the second
/// window's editor in the first window's tree, where the current window is the wrong one.
/// Such a runtime implements this and installs a capture with [`set_callback_context`].
pub trait CallbackContext {
    /// Runs `f` inside the captured context.
    ///
    /// A context that no longer exists, a tree that was torn down, does not call `f`. The
    /// callback is then dropped without running, because running it in another tree is
    /// the thing this exists to prevent. Calling `f` more than once runs the callback once.
    fn enter(&self, f: &mut dyn FnMut());
}

type Capture = fn() -> Option<Box<dyn CallbackContext>>;

thread_local! {
    /// The capture the runtime on this UI thread installed, if any.
    static CAPTURE: Cell<Option<Capture>> = const { Cell::new(None) };
}

/// Installs `capture` for this thread, replacing whatever was installed before.
///
/// Call it once, on the UI thread, from a runtime that holds more than one UI tree. Every
/// API that keeps a callback for the Renderer to answer calls `capture` when the callback is
/// stored and keeps what it returns with the callback. When the answer arrives, the Host
/// enters the runtime as before and then runs the callback inside
/// [`CallbackContext::enter`]. `None` means no particular context, and that callback runs
/// exactly as it would with no hook installed.
///
/// The capture belongs to the thread, not to a Host, so it outlives the Host it was
/// installed beside. [`clear_callback_context`] takes it away again; a test that installs
/// one clears it before it ends, so the next test on the same thread starts without it.
///
/// A callback a worker thread registers, such as a dialog asked for through
/// `FileDialogSender`, is not captured: a context is not `Send`, and a worker is in no tree.
pub fn set_callback_context(capture: fn() -> Option<Box<dyn CallbackContext>>) {
    CAPTURE.with(|installed| installed.set(Some(capture)));
}

/// Removes the capture [`set_callback_context`] installed on this thread. Callbacks stored
/// from now on run as they would with no hook; callbacks already stored keep the context
/// they were stored with.
///
/// Safe to call while the thread is exiting, from another thread-local's `Drop` (a runtime
/// dropped at thread exit clears its hook that way): once this thread's storage is gone
/// there is nothing left to clear, and it does nothing.
pub fn clear_callback_context() {
    let _ = CAPTURE.try_with(|installed| installed.set(None));
}

/// The context a callback was stored in, or none. Costs nothing when no capture is
/// installed: no call and no allocation.
pub(crate) struct Captured(Option<Box<dyn CallbackContext>>);

impl Captured {
    /// The context of whatever is registering a callback right now.
    pub(crate) fn here() -> Self {
        // While the thread is exiting its storage may already be gone; nothing registered
        // then has a tree to run in, so it gets no context.
        Self(
            CAPTURE
                .try_with(Cell::get)
                .ok()
                .flatten()
                .and_then(|capture| capture()),
        )
    }

    /// Runs `f` in the captured context, or directly when there is none. Returns whether it
    /// ran: a context that is gone drops it.
    pub(crate) fn run(&self, f: &mut dyn FnMut()) -> bool {
        match &self.0 {
            None => {
                f();
                true
            }
            Some(context) => enter_once(context.as_ref(), f),
        }
    }

    /// [`Self::run`] for a callback that can be called once.
    pub(crate) fn run_once<A>(&self, callback: impl FnOnce(A), argument: A) -> bool {
        let mut pending = Some((callback, argument));
        self.run(&mut || {
            if let Some((callback, argument)) = pending.take() {
                callback(argument);
            }
        })
    }
}

fn enter_once(context: &dyn CallbackContext, f: &mut dyn FnMut()) -> bool {
    let mut ran = false;
    context.enter(&mut || {
        if !ran {
            ran = true;
            f();
        }
    });
    ran
}

/// Where a handler that stays registered keeps its context between answers.
enum Held {
    /// Stored with no context, and run directly.
    Plain,
    Context(Box<dyn CallbackContext>),
    /// Handed to a delivery that is running the handler right now.
    Lent,
}

/// A handler answered more than once (a window request, an animation moment, a
/// notification press), with the context it was registered in.
pub(crate) struct Subscribed<H> {
    id: u64,
    handler: H,
    context: Held,
}

type Subscriptions<H> = &'static LocalKey<RefCell<Vec<Subscribed<H>>>>;

/// Adds `handler` to `list` under `id`, with the context it is being registered in.
pub(crate) fn subscribe<H: 'static>(list: Subscriptions<H>, id: u64, handler: H) {
    // Captured before the list is borrowed: a capture may do anything.
    let context = match Captured::here().0 {
        Some(context) => Held::Context(context),
        None => Held::Plain,
    };
    let entry = Subscribed {
        id,
        handler,
        context,
    };
    list.with_borrow_mut(|entries| entries.push(entry));
}

/// Removes the registration `id` from `list`. It is dropped after the list is let go of,
/// because dropping a context may do anything, registering another callback included.
pub(crate) fn unsubscribe<H: 'static>(list: Subscriptions<H>, id: u64) {
    let removed = list.with_borrow_mut(|entries| {
        let at = entries.iter().position(|entry| entry.id == id)?;
        Some(entries.remove(at))
    });
    drop(removed);
}

/// Hands one answer to every handler in `list`, each in the context it was registered in.
/// Returns whether any was registered.
///
/// The list is copied out first, as it always was, because a handler may register or drop
/// one: a handler registered during the delivery waits for the next answer, and a handler
/// with no context that is dropped during it still hears this one. A handler with a context
/// borrows that context from the list while it runs, so one dropped before its turn has no
/// context left and does not run anywhere else.
pub(crate) fn deliver_each<H: Clone + 'static>(
    list: Subscriptions<H>,
    mut call: impl FnMut(&H),
) -> bool {
    let handlers: Vec<(u64, H, bool)> = list.with_borrow(|entries| {
        entries
            .iter()
            .map(|entry| {
                let plain = matches!(entry.context, Held::Plain);
                (entry.id, entry.handler.clone(), plain)
            })
            .collect()
    });
    for (id, handler, plain) in &handlers {
        if *plain {
            call(handler);
            continue;
        }
        let lent = list.with_borrow_mut(|entries| {
            let entry = entries.iter_mut().find(|entry| entry.id == *id)?;
            match std::mem::replace(&mut entry.context, Held::Lent) {
                Held::Context(context) => Some(context),
                other => {
                    entry.context = other;
                    None
                }
            }
        });
        let Some(context) = lent else {
            continue;
        };
        enter_once(context.as_ref(), &mut || call(handler));
        // Put back for the next answer, unless the handler was dropped while it ran, in
        // which case the context goes with it, once the list is let go of.
        let orphaned = list.with_borrow_mut(|entries| {
            let waiting = entries
                .iter_mut()
                .find(|entry| entry.id == *id && matches!(entry.context, Held::Lent));
            match waiting {
                Some(entry) => {
                    entry.context = Held::Context(context);
                    None
                }
                None => Some(context),
            }
        });
        drop(orphaned);
    }
    !handlers.is_empty()
}
