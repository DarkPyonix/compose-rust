//! Scrolling a lazy list from Rust and reading where it is: a state the list is bound to,
//! the `ScrollTo` it sends for that list's node, and the `ScrollChanged` reports it reads.

use std::cell::Cell;
use std::fmt;
use std::rc::Rc;

use crate::runtime::{MutableState, mutable_state_of, with_composer_if_idle};

/// One request to move the list: the item the offset is measured from, the offset in
/// layout dp, and whether to animate.
#[derive(Clone, Copy, Debug, PartialEq)]
pub(crate) struct ItemRequest {
    pub(crate) item: u32,
    pub(crate) offset_dp: f32,
    pub(crate) animate: bool,
}

/// What a state and the composition share: the node the state is bound to (0 while it is
/// bound to none), the axis and window that node scrolls in, and the request waiting for
/// the next batch.
#[derive(Default)]
pub(crate) struct LazyListTarget {
    pub(crate) node: Cell<u32>,
    /// The `Window` node the list is in, 0 outside any window. Its density and zoom turn
    /// the request's dp into the pixels the wire carries.
    pub(crate) window: Cell<u32>,
    /// True for a list that scrolls down (`LazyColumn`, `LazyGrid`), false for `LazyRow`.
    pub(crate) vertical: Cell<bool>,
    /// Whether the composer already has this target on its list of work for the next batch.
    pub(crate) queued: Cell<bool>,
    pending: Cell<Option<ItemRequest>>,
}

impl LazyListTarget {
    /// Whether a request is waiting.
    pub(crate) fn has_pending(&self) -> bool {
        self.pending.get().is_some()
    }

    /// Hands over the request waiting, if any.
    pub(crate) fn take(&self) -> Option<ItemRequest> {
        self.pending.take()
    }
}

/// Where a [`LazyColumn`](fn@crate::ui::LazyColumn), [`LazyRow`](fn@crate::ui::LazyRow) or
/// [`LazyGrid`](fn@crate::ui::LazyGrid) is scrolled to, and a way to move it. Compose's
/// `LazyListState`.
///
/// The Renderer owns the scroll position. This state sends it requests to go to an item,
/// and keeps what the Renderer last reported as observable states: the first item in view,
/// how far into that item the list is scrolled, the size of the viewport, and whether the
/// list can scroll further either way. Every length is in layout dp, the dp widgets are laid
/// out in. Before the first report the item is 0, the lengths are `0.0` and both
/// `can_scroll_*` are `false`.
///
/// Make one with [`remember_lazy_list_state`] and give it to a list with `state = s.clone()`.
/// Cloning is cheap: every clone is the same state. A list composes only the items in view
/// whatever the state does; scrolling to an item far away makes the Renderer ask for the
/// window around it, and only that window is composed.
///
/// Following the newest item, as a chat transcript does, is up to the application: when an
/// item is added, scroll to it only if the end was in view. A reader who scrolled up to read
/// something older stays where they are.
///
/// ```ignore
/// use compose_rust::runtime::*;
/// use compose_rust::ui::*;
///
/// #[Composable]
/// fn Transcript(messages: Vec<String>) {
///     let state = remember_lazy_list_state();
///     let count = messages.len();
///     let follow = state.clone();
///     launched_effect(count, move || async move {
///         if count > 0 && !follow.can_scroll_forward() {
///             follow.scroll_to_item(count - 1, 0.0);
///         }
///     });
///     LazyColumn!(state = state, content = move |list| {
///         let messages = messages.clone();
///         list.items(count, move |index| { Text!(messages[index].clone()); });
///     });
/// }
/// ```
///
/// A request made before the list is on screen waits for it, and goes out with the first
/// batch the list is in. Only the last request made before a batch is sent, because the
/// list ends up where the last one says either way.
#[derive(Clone)]
pub struct LazyListState {
    target: Rc<LazyListTarget>,
    first_item: MutableState<usize>,
    first_offset: MutableState<f32>,
    viewport: MutableState<f32>,
    can_forward: MutableState<bool>,
    can_backward: MutableState<bool>,
}

impl Default for LazyListState {
    fn default() -> Self {
        Self::new()
    }
}

impl LazyListState {
    /// A state bound to no list yet, at the first item.
    pub fn new() -> Self {
        Self {
            target: Rc::default(),
            first_item: mutable_state_of(0),
            first_offset: mutable_state_of(0.0),
            viewport: mutable_state_of(0.0),
            can_forward: mutable_state_of(false),
            can_backward: mutable_state_of(false),
        }
    }

    /// Jumps so that item `index` starts `offset_dp` before the start of the viewport (the
    /// list scrolled `offset_dp` into it). The Renderer stops at the end of the list, so a
    /// request for the last item shows the last item at the end of the viewport.
    ///
    /// Every call is a request of its own, the same item again included: a list the user
    /// has scrolled away from goes back.
    pub fn scroll_to_item(&self, index: usize, offset_dp: f32) {
        self.request(index, offset_dp, false);
    }

    /// The same as [`LazyListState::scroll_to_item`], moving there smoothly.
    pub fn animate_scroll_to_item(&self, index: usize, offset_dp: f32) {
        self.request(index, offset_dp, true);
    }

    /// The index of the first item in view, counted across every run the list's builder
    /// declared. A composable that reads this runs again when it changes.
    pub fn first_visible_item(&self) -> usize {
        self.first_item.get()
    }

    /// How far the list is scrolled into its first visible item, in dp. A composable that
    /// reads this runs again when it changes.
    pub fn first_visible_item_offset(&self) -> f32 {
        self.first_offset.get()
    }

    /// Whether the list can scroll further towards its end. `false` means the end of the
    /// list is in view. A composable that reads this runs again when it changes.
    pub fn can_scroll_forward(&self) -> bool {
        self.can_forward.get()
    }

    /// Whether the list can scroll back towards its start. `false` means the start of the
    /// list is in view. A composable that reads this runs again when it changes.
    pub fn can_scroll_backward(&self) -> bool {
        self.can_backward.get()
    }

    /// The size in dp of the visible part of the list along the axis it scrolls on: the
    /// height of a `LazyColumn` or `LazyGrid`, the width of a `LazyRow`. A composable that
    /// reads this runs again when the viewport is resized.
    pub fn viewport_size(&self) -> f32 {
        self.viewport.get()
    }

    /// Whether the state is bound to a list. A list that has since left the screen still
    /// counts until another list takes the state.
    pub fn is_bound(&self) -> bool {
        self.target.node.get() != 0
    }

    fn request(&self, index: usize, offset_dp: f32, animate: bool) {
        // An index past what the wire holds is past any list, and the Renderer stops at
        // the end. An offset that is not a number is no offset.
        let item = u32::try_from(index).unwrap_or(u32::MAX);
        let offset_dp = if offset_dp.is_finite() {
            offset_dp.max(0.0)
        } else {
            0.0
        };
        self.target.pending.set(Some(ItemRequest {
            item,
            offset_dp,
            animate,
        }));
        let target = Rc::clone(&self.target);
        with_composer_if_idle(|composer| composer.request_scroll(target));
    }

    pub(crate) fn target(&self) -> Rc<LazyListTarget> {
        Rc::clone(&self.target)
    }

    /// Keeps what a `ScrollChanged` report says, along the axis the list scrolls on.
    pub(crate) fn read(&self, report: crate::runtime::composer::ScrollReport, vertical: bool) {
        let (along, visible) = if vertical {
            (report.y_px, report.viewport_height_px)
        } else {
            (report.x_px, report.viewport_width_px)
        };
        self.first_item.set(report.item as usize);
        // A value that is not a number leaves what was there.
        if let Some(value) = super::widgets::scroll_px_to_layout_dp(along) {
            self.first_offset.set(value);
        }
        if let Some(value) = super::widgets::scroll_px_to_layout_dp(visible) {
            self.viewport.set(value);
        }
        self.can_forward.set(report.can_scroll_forward);
        self.can_backward.set(report.can_scroll_backward);
    }
}

impl fmt::Debug for LazyListState {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("LazyListState")
            .field("node", &self.target.node.get())
            .field("pending", &self.target.pending.get())
            .finish()
    }
}

impl PartialEq for LazyListState {
    fn eq(&self, other: &Self) -> bool {
        Rc::ptr_eq(&self.target, &other.target)
    }
}

/// A [`LazyListState`] this call site keeps across compositions. Compose's
/// `rememberLazyListState`.
#[track_caller]
pub fn remember_lazy_list_state() -> LazyListState {
    crate::runtime::remember(LazyListState::new)
}

/// Binds `state` to the list being composed, which is about to create or update its node,
/// and says which axis that list scrolls on. Called right before the list's `emit_node`.
pub(crate) fn bind_lazy_list_state(state: Option<&LazyListState>, vertical: bool) {
    if let Some(state) = state {
        let target = state.target();
        target.vertical.set(vertical);
        with_composer_if_idle(|composer| composer.bind_scroll_to_next_node(target));
    }
}
