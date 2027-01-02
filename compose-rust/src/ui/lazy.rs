//! Lazy lists: the Renderer asks for the window it can show, and only that window is
//! composed.
//!
//! The shape is Compose's: a list takes a builder that says what its items are, in one or
//! more runs, and composes none of them itself.
//!
//! ```ignore
//! LazyColumn!(modifier = Modifier.fill_max_size(), content = |list| {
//!     list.item(|| { Text!("Header"); });
//!     list.items_keyed(tasks.len(), move |index| ids[index].clone(), move |index| {
//!         TaskRow(index);
//!     });
//! });
//! ```
//!
//! On the wire it is the windowing the `rsx!` lists use: the list declares how many items
//! there are, the Renderer reports the range it shows, and that range is composed, each item
//! in a `Box` carrying its key and its index. Scrolling runs the list's items and nothing
//! above it, because the range is a state only the items read.
//!
//! Two items' places are this side's to keep. The first item in view stays where it is when
//! items before it come or go: its key is looked up in the new order and the range moves
//! with it. And the item the keyboard focus is in stays composed while it is out of sight.

#![allow(non_snake_case)]

use super::lazy_state::{LazyListState, bind_lazy_list_state};
use super::widgets::{NestedScrollSubscription, motion_input, nested_scroll_input};
use super::{Attrs, Modifier, Mods, emit_node, push_modifiers, widget_key};
use crate::runtime::__private::{RestartGroup, start_restart_group};
use crate::runtime::composer::{EventCallback, OwnedAttr};
use crate::runtime::{MutableState, group_guard, key, mutable_state_of, remember};
use crate::schema::WidgetKind;
use crate::{MotionFinished, RangeRequest};
use std::cell::RefCell;
use std::collections::HashMap;
use std::rc::Rc;

/// One run of items.
struct Interval {
    count: usize,
    key: Option<Rc<dyn Fn(usize) -> String>>,
    content: Rc<dyn Fn(usize)>,
}

/// What a lazy list's builder is handed. Compose's `LazyListScope`.
#[derive(Default)]
pub struct LazyListScope {
    intervals: Vec<Interval>,
}

impl LazyListScope {
    /// One item.
    pub fn item(&mut self, content: impl Fn() + 'static) {
        self.intervals.push(Interval {
            count: 1,
            key: None,
            content: Rc::new(move |_| content()),
        });
    }

    /// `count` items, each composed by `content` with its index in this run. An item's
    /// key is its position in the whole list, so items that move are rebuilt; use
    /// [`LazyListScope::items_keyed`] for a list whose items move.
    pub fn items(&mut self, count: usize, content: impl Fn(usize) + 'static) {
        self.intervals.push(Interval {
            count,
            key: None,
            content: Rc::new(content),
        });
    }

    /// The same, with a stable key per item: an item that moves keeps its node and what
    /// it remembered.
    pub fn items_keyed(
        &mut self,
        count: usize,
        key: impl Fn(usize) -> String + 'static,
        content: impl Fn(usize) + 'static,
    ) {
        self.intervals.push(Interval {
            count,
            key: Some(Rc::new(key)),
            content: Rc::new(content),
        });
    }

    fn total(&self) -> usize {
        self.intervals.iter().map(|interval| interval.count).sum()
    }
}

/// Which list it is.
#[derive(Clone, Copy, PartialEq, Eq)]
enum Kind {
    Column,
    Row,
    Grid,
}

/// A lazy list and its builder.
pub(crate) struct LazyList {
    kind: Kind,
    modifier: Modifier,
    columns: Option<u32>,
    min_column_width: Option<f32>,
    on_motion_finished: Option<Box<dyn FnMut(MotionFinished)>>,
    state: Option<LazyListState>,
    nested_scroll: Option<NestedScrollSubscription>,
    done: bool,
}

/// A vertical list that composes only the items on screen. Compose's `LazyColumn`.
pub(crate) fn LazyColumn() -> LazyList {
    LazyList::new(Kind::Column)
}

/// A horizontal list that composes only the items on screen. Compose's `LazyRow`.
pub(crate) fn LazyRow() -> LazyList {
    LazyList::new(Kind::Row)
}

/// A grid that composes only the rows on screen. Compose's `LazyVerticalGrid`; say how
/// wide a column is with `columns` or `min_column_width`.
pub(crate) fn LazyGrid() -> LazyList {
    LazyList::new(Kind::Grid)
}

impl LazyList {
    fn new(kind: Kind) -> Self {
        Self {
            kind,
            modifier: Modifier::new(),
            columns: None,
            min_column_width: None,
            on_motion_finished: None,
            state: None,
            nested_scroll: None,
            done: false,
        }
    }

    pub(crate) fn modifier(mut self, modifier: Modifier) -> Self {
        self.modifier = modifier;
        self
    }

    /// A grid's fixed number of columns. Compose's `GridCells.Fixed`.
    pub(crate) fn columns(mut self, columns: u32) -> Self {
        self.columns = Some(columns);
        self
    }

    /// The narrowest a grid column may be. Compose's `GridCells.Adaptive`.
    pub(crate) fn min_column_width(mut self, dp: f32) -> Self {
        self.min_column_width = Some(dp);
        self
    }

    /// Runs once when this node's size motion comes to rest, with the size it settled
    /// at in dp. The node needs `Modifier::motion` for its size to move; without it
    /// nothing is reported. A run interrupted by a newer size is not reported, only
    /// the one that settles, and under reduced motion it arrives in the frame the
    /// size changes in.
    pub(crate) fn on_motion_finished(
        mut self,
        handler: impl FnMut(MotionFinished) + 'static,
    ) -> Self {
        self.on_motion_finished = Some(Box::new(handler));
        self
    }

    /// Subscribes the list to the phases in `kinds` of its own scroll and every scroll
    /// inside its items. The handler answers with `consume`, before the step is applied.
    pub(crate) fn on_nested_scroll(
        mut self,
        kinds: crate::NestedScrollKinds,
        handler: impl FnMut(crate::NestedScroll) + 'static,
    ) -> Self {
        self.nested_scroll = Some(NestedScrollSubscription::new(kinds, handler));
        self
    }

    /// Binds a [`LazyListState`], to scroll the list to an item and read where it is.
    pub(crate) fn state(mut self, state: LazyListState) -> Self {
        self.state = Some(state);
        self
    }

    /// Composes the list with the items `build` declares.
    pub(crate) fn content(mut self, build: impl FnOnce(&mut LazyListScope)) {
        self.done = true;
        let mut scope = LazyListScope::default();
        build(&mut scope);
        self.compose(scope);
    }

    fn compose(&mut self, scope: LazyListScope) {
        let (kind, modifier, columns, min_column_width) = (
            self.kind,
            std::mem::take(&mut self.modifier),
            self.columns,
            self.min_column_width,
        );
        let (widget, name) = match kind {
            Kind::Column => (WidgetKind::LazyColumn, "compose_rust::ui::LazyColumn"),
            Kind::Row => (WidgetKind::LazyRow, "compose_rust::ui::LazyRow"),
            Kind::Grid => (WidgetKind::LazyGrid, "compose_rust::ui::LazyGrid"),
        };
        let _group = group_guard(widget_key(name));
        // The window the Renderer last asked for. Only the items read it, so a scroll runs
        // them and nothing else.
        let range = remember(|| mutable_state_of(Asked::default()));
        let sent = remember(|| Rc::new(RefCell::new(Sent::default())));
        let total = scope.total();
        let request = range;
        let requests = Rc::clone(&sent);
        let listener = EventCallback::Range(Rc::new(RefCell::new(move |asked: RangeRequest| {
            let mut requests = requests.borrow_mut();
            requests.requests += 1;
            request.set(Asked {
                serial: requests.requests,
                window: Window {
                    start: asked.start(),
                    count: asked.count(),
                    first_visible: asked.first_visible(),
                    focused: asked.focused(),
                },
            });
        })));
        let intervals = Rc::new(scope.intervals);
        let mut listeners = vec![("onrangerequest", listener)];
        motion_input(self.on_motion_finished.take(), &mut listeners);
        let mut subscription = Attrs::new();
        nested_scroll_input(self.nested_scroll.take(), &mut subscription, &mut listeners);
        // A grid scrolls down like a column. Without a state the list hears no scroll
        // report and sends no request.
        let vertical = kind != Kind::Row;
        let state = self.state.take();
        if let Some(state) = state.clone() {
            listeners.push((
                "onscrollchanged",
                EventCallback::Scroll(Rc::new(RefCell::new(
                    move |report: crate::runtime::composer::ScrollReport| {
                        state.read(report, vertical);
                    },
                ))),
            ));
        }
        bind_lazy_list_state(state.as_ref(), vertical);
        emit_node(
            widget,
            |attrs: &mut Attrs| {
                push_modifiers(&modifier, Mods::Standard, attrs);
                attrs.push(("item_count", OwnedAttr::Int(total as i64)));
                if kind == Kind::Grid {
                    attrs.push((
                        "columns",
                        columns.map_or(OwnedAttr::None, |count| OwnedAttr::Int(i64::from(count))),
                    ));
                    attrs.push((
                        "min_column_width",
                        min_column_width
                            .map_or(OwnedAttr::None, |dp| OwnedAttr::Float(f64::from(dp))),
                    ));
                }
                attrs.append(&mut subscription);
            },
            listeners,
            || Items(range, sent, intervals),
        );
    }
}

impl Drop for LazyList {
    fn drop(&mut self) {
        if !self.done && !std::thread::panicking() {
            self.done = true;
            self.compose(LazyListScope::default());
        }
    }
}

const ITEMS: u64 = widget_key("compose_rust::ui::LazyList::items");
const ITEM: u64 = widget_key("compose_rust::ui::LazyList::item");
const ITEM_BOX: u64 = widget_key("compose_rust::ui::LazyList::item_box");

/// The items a list's builder declared, compared by identity: a list composed again
/// declares them again, and a list whose window moved did not.
#[derive(Clone)]
struct SameIntervals(Rc<Vec<Interval>>);

impl PartialEq for SameIntervals {
    fn eq(&self, other: &Self) -> bool {
        Rc::ptr_eq(&self.0, &other.0)
    }
}

/// The items a list composes: a range of them, and one more while the focus is out of it.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
struct Window {
    start: usize,
    count: usize,
    first_visible: usize,
    focused: Option<usize>,
}

impl Window {
    /// The indices to compose out of `total`, in order.
    fn indices(&self, total: usize) -> impl Iterator<Item = usize> + use<> {
        let first = self.start.min(total);
        let last = first.saturating_add(self.count).min(total);
        let focused = self.focused.filter(|index| *index < total);
        focused
            .filter(|index| *index < first)
            .into_iter()
            .chain(first..last)
            .chain(focused.filter(|index| *index >= last))
    }
}

/// A window the Renderer asked for. Numbered, because asking for a window again after items
/// moved is a new request although it reads the same.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
struct Asked {
    serial: u64,
    window: Window,
}

/// What the Renderer was last sent. Its next request counts in this order.
#[derive(Default)]
struct Sent {
    /// How many requests came.
    requests: u64,
    /// The request this answers.
    serial: u64,
    window: Window,
    total: usize,
    /// The index and the key of every item composed.
    items: Vec<(usize, String)>,
}

impl Sent {
    /// The window to compose now: the one asked for, or the last one again, moved to where
    /// its items are among the new ones.
    fn next(&self, asked: Asked, total: usize, key: &dyn Fn(usize) -> String) -> Window {
        let mut window = if asked.serial == self.serial {
            self.window
        } else {
            asked.window
        };
        // With its first item in view a list shows what is put before it.
        if window.first_visible > 0 {
            let first = window.first_visible;
            // The first visible item, or the nearest one sent that is still there: those
            // after it first, then those before it.
            let after = self.items.partition_point(|(index, _)| *index < first);
            let nearest: Vec<&(usize, String)> = self.items[after..]
                .iter()
                .chain(self.items[..after].iter().rev())
                .collect();
            if let Some((was, is)) = moved(&nearest, self.total, total, key) {
                window.start = (window.start + is).saturating_sub(was);
                window.first_visible = (first + is).saturating_sub(was);
            }
        }
        window.focused = window.focused.and_then(|focused| {
            let item = self.items.iter().find(|(index, _)| *index == focused)?;
            moved(&[item], self.total, total, key).map(|(_, is)| is)
        });
        window
    }
}

/// Where the first of `wanted` that is still in the list was, and where it is. Looks at the
/// place it had, at the place it has if everything that changed is before it, and then at
/// every place outwards from its own.
fn moved(
    wanted: &[&(usize, String)],
    total_before: usize,
    total: usize,
    key: &dyn Fn(usize) -> String,
) -> Option<(usize, usize)> {
    let (was, first) = *wanted.first()?;
    let shifted = (was + total).checked_sub(total_before);
    for place in [Some(*was), shifted.filter(|place| place != was)]
        .into_iter()
        .flatten()
    {
        if place < total && key(place) == *first {
            return Some((*was, place));
        }
    }
    let ranks: HashMap<&str, usize> = wanted
        .iter()
        .enumerate()
        .map(|(rank, (_, key))| (key.as_str(), rank))
        .collect();
    let mut found: Option<(usize, usize)> = None;
    for distance in 0..=total.max(*was) {
        let below = was.checked_sub(distance);
        let above = Some(was + distance).filter(|_| distance > 0);
        for place in [below, above].into_iter().flatten() {
            if place >= total {
                continue;
            }
            match ranks.get(key(place).as_str()) {
                Some(0) => return Some((*was, place)),
                Some(rank) if found.is_none_or(|(best, _)| *rank < best) => {
                    found = Some((*rank, place));
                }
                _ => {}
            }
        }
    }
    found.map(|(rank, place)| (wanted[rank].0, place))
}

/// The run `index` falls in, and its place in that run.
fn interval_at(intervals: &[Interval], index: usize) -> Option<(&Interval, usize)> {
    let mut offset = index;
    for interval in intervals {
        if offset < interval.count {
            return Some((interval, offset));
        }
        offset -= interval.count;
    }
    None
}

/// The key of the item at `index`: its own, or one made of its place in the list. The number
/// alone would be a key an application may give another item, and Compose refuses to lay out
/// two items with one key.
fn key_at(intervals: &[Interval], index: usize) -> String {
    interval_at(intervals, index)
        .and_then(|(interval, offset)| interval.key.as_ref().map(|key| key(offset)))
        .unwrap_or_else(|| format!("compose-item-{index}"))
}

/// The window of items, as a scope of its own that the range state invalidates.
fn Items(range: MutableState<Asked>, sent: Rc<RefCell<Sent>>, intervals: Rc<Vec<Interval>>) {
    let scope: RestartGroup = start_restart_group(ITEMS);
    let fresh = scope.param_changed(0, &SameIntervals(Rc::clone(&intervals)));
    if !scope.must_run() && !fresh {
        scope.skip();
        return;
    }
    {
        let (sent, intervals) = (Rc::clone(&sent), Rc::clone(&intervals));
        scope.set_restart(move || Items(range, Rc::clone(&sent), Rc::clone(&intervals)));
    }
    let total: usize = intervals.iter().map(|interval| interval.count).sum();
    let asked = range.get();
    let window = sent
        .borrow()
        .next(asked, total, &|index| key_at(&intervals, index));
    let mut items = Vec::new();
    for index in window.indices(total) {
        let Some((interval, local)) = interval_at(&intervals, index) else {
            continue;
        };
        let item_key = key_at(&intervals, index);
        items.push((index, item_key.clone()));
        let content = Rc::clone(&interval.content);
        key(item_key.clone(), || {
            let _group = group_guard(ITEM_BOX);
            emit_node(
                WidgetKind::Box,
                |attrs: &mut Attrs| {
                    attrs.push(("item_key", OwnedAttr::Text(item_key)));
                    attrs.push(("item_index", OwnedAttr::Int(index as i64)));
                },
                Vec::new(),
                || Item(content, local),
            );
        });
    }
    let mut sent = sent.borrow_mut();
    sent.serial = asked.serial;
    sent.window = window;
    sent.total = total;
    sent.items = items;
}

/// One item's content, compared by the closure that composes it and its index.
#[derive(Clone)]
struct SameItem(Rc<dyn Fn(usize)>, usize);

impl PartialEq for SameItem {
    fn eq(&self, other: &Self) -> bool {
        Rc::ptr_eq(&self.0, &other.0) && self.1 == other.1
    }
}

/// One item, as a scope of its own: a state its content reads runs this item again and
/// no other.
fn Item(content: Rc<dyn Fn(usize)>, index: usize) {
    let scope: RestartGroup = start_restart_group(ITEM);
    let changed = scope.param_changed(0, &SameItem(Rc::clone(&content), index));
    if !scope.must_run() && !changed {
        scope.skip();
        return;
    }
    {
        let content = Rc::clone(&content);
        scope.set_restart(move || Item(Rc::clone(&content), index));
    }
    content(index);
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn fr39_the_items_of_several_runs_are_one_index_space() {
        let mut scope = LazyListScope::default();
        scope.item(|| {});
        scope.items(3, |_| {});
        scope.items_keyed(2, |index| format!("k{index}"), |_| {});
        assert_eq!(scope.total(), 6);
    }

    #[test]
    fn fr8_an_item_without_a_key_never_has_the_key_of_another() {
        let mut scope = LazyListScope::default();
        scope.item(|| {});
        // Rows keyed by their number in a log, which are also places in this list.
        scope.items_keyed(3, |index| index.to_string(), |_| {});
        scope.items(2, |_| {});
        scope.item(|| {});
        let keys: Vec<String> = (0..scope.total())
            .map(|index| key_at(&scope.intervals, index))
            .collect();
        assert_eq!(
            keys[1..4],
            ["0", "1", "2"],
            "a keyed item keeps its own key"
        );
        let different: std::collections::HashSet<&String> = keys.iter().collect();
        assert_eq!(
            different.len(),
            keys.len(),
            "two items share a key: {keys:?}"
        );
    }

    /// A list of `keys` that was sent the items in `window`.
    fn sent(keys: &[u32], window: Window) -> Sent {
        Sent {
            requests: 1,
            serial: 1,
            window,
            total: keys.len(),
            items: window
                .indices(keys.len())
                .map(|index| (index, keys[index].to_string()))
                .collect(),
        }
    }

    fn window(start: usize, count: usize, first_visible: usize, focused: Option<usize>) -> Window {
        Window {
            start,
            count,
            first_visible,
            focused,
        }
    }

    /// The window after the list becomes `keys` with no new request, and how many keys were
    /// asked for to find it.
    fn after(sent: &Sent, keys: &[u32]) -> (Window, usize) {
        let asked = Asked {
            serial: sent.serial,
            window: sent.window,
        };
        let looked = std::cell::Cell::new(0);
        let next = sent.next(asked, keys.len(), &|index| {
            looked.set(looked.get() + 1);
            keys[index].to_string()
        });
        (next, looked.get())
    }

    #[test]
    fn fr8_the_window_moves_with_its_first_visible_item() {
        let before: Vec<u32> = (0..1000).collect();
        let shown = sent(&before, window(96, 28, 100, None));
        let put = |at: usize, count: u32| {
            let mut keys = before.clone();
            keys.splice(at..at, 5000..5000 + count);
            keys
        };
        assert_eq!(after(&shown, &before), (window(96, 28, 100, None), 1));
        assert_eq!(after(&shown, &put(0, 200)), (window(296, 28, 300, None), 2));
        assert_eq!(after(&shown, &put(98, 200)).0, window(296, 28, 300, None));
        // Put after the first visible item, it is below it and moves nothing.
        assert_eq!(after(&shown, &put(101, 200)), (shown.window, 1));
        assert_eq!(after(&shown, &before[50..]).0, window(46, 28, 50, None));
        // Some before it and some at the end: neither quick look finds it.
        let mut both = put(0, 3);
        both.extend(9000..9010);
        assert_eq!(after(&shown, &both).0, window(99, 28, 103, None));
        // It is gone: the next one sent takes its place, or else the one before it.
        let mut gone = put(0, 200);
        gone.remove(300);
        assert_eq!(after(&shown, &gone).0, window(295, 28, 299, None));
        let mut tail = before[..98].to_vec();
        tail.splice(0..0, 5000..5010);
        assert_eq!(after(&shown, &tail).0, window(106, 28, 110, None));
        assert_eq!(after(&shown, &[1, 2, 3]).0, window(96, 28, 100, None));
        assert_eq!(after(&shown, &[]).0, window(96, 28, 100, None));
    }

    #[test]
    fn fr8_a_window_at_the_first_item_stays() {
        let before: Vec<u32> = (0..1000).collect();
        let shown = sent(&before, window(0, 20, 0, None));
        let more: Vec<u32> = (5000..5200).chain(0..1000).collect();
        assert_eq!(after(&shown, &more), (shown.window, 0));
    }

    #[test]
    fn fr8_a_request_counts_in_the_order_last_sent() {
        let before: Vec<u32> = (0..1000).collect();
        let shown = sent(&before, window(96, 28, 100, None));
        let more: Vec<u32> = (5000..5200).chain(0..1000).collect();
        let asked = Asked {
            serial: 2,
            window: window(100, 28, 104, Some(102)),
        };
        assert_eq!(
            shown.next(asked, more.len(), &|index| more[index].to_string()),
            window(300, 28, 304, Some(302))
        );
    }

    #[test]
    fn fr8_a_focused_item_is_one_more_and_goes_with_its_data() {
        let before: Vec<u32> = (0..1000).collect();
        let shown = sent(&before, window(500, 20, 504, Some(3)));
        assert_eq!(shown.items.len(), 21);
        assert_eq!(shown.items[0], (3, "3".to_owned()));
        let more: Vec<u32> = (5000..5200).chain(0..1000).collect();
        assert_eq!(after(&shown, &more).0, window(700, 20, 704, Some(203)));
        let without: Vec<u32> = (0..1000).filter(|key| *key != 3).collect();
        assert_eq!(after(&shown, &without).0, window(499, 20, 503, None));
        let inside = window(500, 20, 504, Some(510));
        assert_eq!(inside.indices(1000).count(), 20);
        let below = window(500, 20, 504, Some(900));
        assert_eq!(below.indices(1000).last(), Some(900));
        assert_eq!(below.indices(800).count(), 20);
    }
}
