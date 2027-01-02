//! The slot table, the walk that rebuilds it, and the bookkeeping that ties remembered
//! values, Renderer nodes, event handlers and state reads to the group that owns them.
//!
//! A group is one call site's identity: a key, what it remembered, the groups it called,
//! and the Renderer node it created, if it created one. Groups live in an arena and are
//! addressed by index, so a group that is recomposed on its own can be found again without
//! walking from the root, and a scope that read a state is named by its index alone.
//!
//! Composing a group matches each call against the children the group had last time, by
//! key, in order. A call that finds its key takes over that child with everything it
//! remembered; a call that does not gets a fresh child; a child no call claimed is disposed
//! when the group closes, and the Renderer nodes it created go with it. That is the whole
//! of positional memoisation, and the keys the macro computes are what make it safe.

use super::effects::Executor;
use crate::drawing::DrawList;
use crate::schema::WidgetKind;
use crate::spans::TextSpans;
use crate::writer::{AttrValue, NodeWriter};
use std::any::Any;
use std::cell::RefCell;
use std::collections::HashMap;
use std::future::Future;
use std::pin::Pin;
use std::rc::Rc;
use std::sync::{Arc, Mutex};

pub(crate) type GroupId = u32;

/// Marks an old child that a call has already claimed.
const TAKEN: GroupId = u32::MAX;

/// The root group. It is never disposed while the composition lives.
pub(crate) const ROOT: GroupId = 0;

pub(crate) struct Group {
    pub(crate) key: u64,
    pub(crate) parent: GroupId,
    pub(crate) depth: u32,
    pub(crate) generation: u32,
    pub(crate) alive: bool,
    pub(crate) slots: Vec<Box<dyn Any>>,
    /// The states made by the remember call in each slot, by slot index. They are freed
    /// when the slot is replaced or the group leaves the composition.
    pub(crate) owned: Vec<(usize, super::state::StateKey)>,
    pub(crate) children: Vec<GroupId>,
    /// The Renderer node this group created, if it is a widget's group.
    pub(crate) node: Option<u32>,
    /// Present for a restartable function's group.
    pub(crate) scope: Option<Box<Scope>>,
}

/// What a restartable function's group knows about its last run.
pub(crate) struct Scope {
    /// The parameters it last ran with, for the comparison that decides a skip.
    pub(crate) params: Vec<Option<Box<dyn Any>>>,
    /// Runs the function again with those parameters. Absent when a parameter could not
    /// be kept, in which case a state it read re-runs its caller instead.
    pub(crate) restart: Option<Rc<dyn Fn()>>,
    /// A state it read has changed since it last ran.
    pub(crate) invalid: bool,
    /// A parameter differed from the last run, so the restart has to be captured again.
    pub(crate) params_changed: bool,
    /// The states this scope read, so it can stop observing the ones it no longer reads.
    pub(crate) reads: Vec<u64>,
    pub(crate) previous_reads: Vec<u64>,
}

impl Scope {
    fn new() -> Self {
        Self {
            params: Vec::new(),
            restart: None,
            invalid: false,
            params_changed: false,
            reads: Vec::new(),
            previous_reads: Vec::new(),
        }
    }
}

/// One open group in the walk.
struct Frame {
    group: GroupId,
    /// The children the group had last time, in order, with claimed ones marked `TAKEN`.
    old: Vec<GroupId>,
    /// Where the next call looks first. Siblings usually come out in the order they went
    /// in, so the child at the cursor is nearly always the one.
    cursor: usize,
    new: Vec<GroupId>,
    slot: usize,
    /// How often each key has been opened in this group, so one call site inside a loop
    /// is a distinct identity per iteration.
    seen: Vec<(u64, u32)>,
    /// When set, the next group opened is this one, whatever its key. That is how a
    /// scope is restarted in place: the frame below it stands for its parent without
    /// rebuilding the parent's children.
    forced: Option<GroupId>,
    /// This frame stands for the parent of a restarted scope and rebuilds nothing.
    standin: bool,
    /// This frame's group is a restartable scope, pushed on the scope stack.
    scope: bool,
    skipped: bool,
}

/// Where the nodes composed next go: under which node, and after which sibling.
#[derive(Clone, Copy, Debug)]
pub(crate) struct NodeContext {
    pub(crate) parent: u32,
    pub(crate) last: Option<u32>,
}

/// Who read a state.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) enum Observer {
    Scope(GroupId, u32),
    Derived(u64),
}

/// A value an attribute had, kept to compare the next composition against.
#[derive(Clone, Debug, PartialEq)]
pub(crate) enum OwnedAttr {
    None,
    Text(String),
    /// A text kept for a node's accessible name.
    Label(std::sync::Arc<str>),
    Float(f64),
    Int(i64),
    Bool(bool),
    Draw(DrawList),
    Spans(TextSpans),
    /// A value that is more than one scalar, such as a transform or an animated value,
    /// in the layout the writer reads it back from.
    Bytes(Vec<u8>),
    /// A blob kept for the life of the program, such as an interned font feature list, so
    /// writing it again on every composition costs no allocation.
    Blob(&'static [u8]),
    /// A blob its widget shares with the value it was built from, such as the font
    /// feature table kept beside a list of text runs, so writing it costs no copy.
    Shared(Rc<[u8]>),
}

impl OwnedAttr {
    pub(crate) fn as_value(&self) -> AttrValue<'_> {
        match self {
            Self::None => AttrValue::None,
            Self::Text(text) => AttrValue::Text(text),
            Self::Label(text) => AttrValue::Text(text),
            Self::Float(value) => AttrValue::Float(*value),
            Self::Int(value) => AttrValue::Int(*value),
            Self::Bool(value) => AttrValue::Bool(*value),
            Self::Draw(list) => AttrValue::Bytes(list.as_bytes()),
            Self::Spans(spans) => AttrValue::Bytes(spans.as_bytes()),
            Self::Bytes(bytes) => AttrValue::Bytes(bytes),
            Self::Blob(bytes) => AttrValue::Bytes(bytes),
            Self::Shared(bytes) => AttrValue::Bytes(bytes),
        }
    }

    /// Whether writing `next` over `self` changes anything. The same rule `dioxus-core`
    /// applies before it calls a sink, so both front ends write a changed attribute and
    /// nothing else.
    fn differs(&self, next: &Self) -> bool {
        match (self, next) {
            (Self::Float(left), Self::Float(right)) => left.to_bits() != right.to_bits(),
            (Self::Label(left), Self::Label(right)) => {
                !std::sync::Arc::ptr_eq(left, right) && left != right
            }
            (Self::Text(left), Self::Label(right)) => left.as_str() != right.as_ref(),
            (Self::Label(left), Self::Text(right)) => left.as_ref() != right.as_str(),
            _ => self != next,
        }
    }
}

/// The handler an event is delivered to.
#[derive(Clone)]
pub(crate) enum EventCallback {
    Unit(Rc<RefCell<dyn FnMut()>>),
    Text(Rc<RefCell<dyn FnMut(String)>>),
    Key(Rc<RefCell<dyn FnMut(crate::KeyEvent)>>),
    Value(Rc<RefCell<dyn FnMut(f64)>>),
    Range(Rc<RefCell<dyn FnMut(crate::RangeRequest)>>),
    Files(Rc<RefCell<dyn FnMut(crate::FileDrop)>>),
    Pointer(Rc<RefCell<dyn FnMut(crate::PointerEvent)>>),
    /// The size a node's size motion settled at.
    Motion(Rc<RefCell<dyn FnMut(crate::MotionFinished)>>),
    /// The formatting at a rich text field's selection.
    TextFormat(Rc<RefCell<dyn FnMut(crate::rich_text::TextFormat)>>),
    /// A rich text field's document.
    RichText(Rc<RefCell<dyn FnMut(crate::rich_text::RichDocument)>>),
    /// A request to go back, which the handler consumes or leaves.
    Back(Rc<RefCell<dyn FnMut(crate::BackRequested)>>),
    /// One step of a nested scroll, which the handler takes some of or leaves.
    NestedScroll(Rc<RefCell<dyn FnMut(crate::NestedScroll)>>),
    /// A media player's state change or position report.
    Media(Rc<RefCell<dyn FnMut(crate::ui::MediaEvent)>>),
    /// A media player's failure.
    MediaError(Rc<RefCell<dyn FnMut(crate::ui::MediaFailure)>>),
    /// A picture an image could not draw.
    ImageError(Rc<RefCell<dyn FnMut(crate::ui::ImageFailure)>>),
    /// What an input method gave a focused node that is not a text field.
    TextInput(Rc<RefCell<dyn FnMut(crate::TextInput)>>),
    /// A paste a text field asks about, which the handler consumes to drop it.
    Paste(Rc<RefCell<dyn FnMut(crate::PasteRequest)>>),
    /// A window's report, or a dragged window passing over a node.
    Window(Rc<RefCell<dyn FnMut(crate::windows::WindowEvent)>>),
    /// Where a scroll container is, for the `ScrollState` bound to it.
    Scroll(Rc<RefCell<dyn FnMut(ScrollReport)>>),
    /// One of a web view's reports. The handler says whether it consumed it, which only a
    /// navigation about to start reads.
    #[cfg(feature = "webview")]
    Web(Rc<RefCell<dyn FnMut(crate::web_view::WebEvent) -> bool>>),
}

/// Where a scroll container is, as the Renderer reports it: physical pixels on both axes.
#[derive(Clone, Copy, Debug, PartialEq)]
pub(crate) struct ScrollReport {
    /// In a lazy list, the first item in view, which the main axis offset is measured
    /// into. 0 everywhere else.
    pub(crate) item: u32,
    /// The container can still scroll towards the start of its main axis.
    pub(crate) can_scroll_backward: bool,
    /// The container can still scroll towards the end of its main axis.
    pub(crate) can_scroll_forward: bool,
    pub(crate) x_px: f64,
    pub(crate) y_px: f64,
    pub(crate) max_x_px: f64,
    pub(crate) max_y_px: f64,
    pub(crate) viewport_width_px: f64,
    pub(crate) viewport_height_px: f64,
}

pub(crate) struct HandlerEntry {
    pub(crate) node: u32,
    pub(crate) callback: EventCallback,
}

/// The first slot of a widget's group: its node, what it last wrote, and its handlers.
pub(crate) struct NodeState {
    pub(crate) node: u32,
    pub(crate) attrs: Vec<(&'static str, OwnedAttr)>,
    pub(crate) handlers: Vec<(&'static str, u64)>,
}

/// Work that runs after a composition has been applied, never during it.
pub(crate) enum Effect {
    Run(Box<dyn FnOnce()>),
    Launch {
        handle: Rc<super::effects::LaunchHandle>,
        start: Box<dyn FnOnce() -> Pin<Box<dyn Future<Output = ()>>>>,
    },
}

/// What other threads hand the UI thread: states they wrote and tasks they woke.
///
/// The one part of a runtime that is shared. Everything else belongs to the UI thread and
/// is reached only from inside a Host call.
#[derive(Default)]
pub(crate) struct RuntimeSignal {
    pub(crate) dirty: Mutex<Vec<u64>>,
    pub(crate) woken: Mutex<Vec<usize>>,
}

impl RuntimeSignal {
    pub(crate) fn push_dirty(&self, id: u64) {
        self.dirty
            .lock()
            .unwrap_or_else(|poison| poison.into_inner())
            .push(id);
    }

    pub(crate) fn push_woken(&self, id: usize) {
        self.woken
            .lock()
            .unwrap_or_else(|poison| poison.into_inner())
            .push(id);
    }
}

/// The most attribute buffers kept for reuse. A frame needs about as many as it has nodes
/// on the largest screen it builds, and what is past this is allocated again.
const ATTR_POOL_LIMIT: usize = 512;

/// The most group lists kept for reuse.
const VEC_POOL_LIMIT: usize = 1024;

pub(crate) struct Composer {
    pub(crate) groups: Vec<Group>,
    free: Vec<GroupId>,
    frames: Vec<Frame>,
    pub(crate) scope_stack: Vec<GroupId>,
    pub(crate) node_stack: Vec<NodeContext>,
    pub(crate) derived_stack: Vec<u64>,
    pub(crate) writer: NodeWriter,
    pub(crate) handlers: HashMap<u64, HandlerEntry>,
    pub(crate) observers: HashMap<u64, Vec<Observer>>,
    pub(crate) derived_deps: HashMap<u64, Vec<u64>>,
    pub(crate) invalid: Vec<GroupId>,
    pub(crate) signal: Arc<RuntimeSignal>,
    pub(crate) disposals: Vec<Box<dyn FnOnce()>>,
    pub(crate) effects: Vec<Effect>,
    /// Remembered values and closures that left the composition. They are dropped after
    /// the composer is released, because a destructor may reach back into the runtime.
    pub(crate) graveyard: Vec<Box<dyn Any>>,
    pub(crate) executor: Executor,
    pub(crate) ambient: super::state::Ambient,
    vec_pool: Vec<Vec<GroupId>>,
    attr_pool: Vec<Vec<(&'static str, OwnedAttr)>>,
    seen_pool: Vec<Vec<(u64, u32)>>,
    /// Scratch for the dirty states drained from the signal, kept for its capacity.
    pub(crate) dirty_scratch: Vec<u64>,
    /// The focus handle the widget being composed asked to be bound to its node.
    focus_binding: Option<Rc<crate::ui::focus::FocusTarget>>,
    /// The focus handles asked for since the last batch, each once.
    focus_requests: Vec<Rc<crate::ui::focus::FocusTarget>>,
    /// The rich text state the widget being composed asked to be bound to its node.
    rich_binding: Option<Rc<crate::ui::rich::RichTarget>>,
    /// The rich text states with commands waiting, each once. A state whose field is not on
    /// screen stays here until it is.
    rich_requests: Vec<Rc<crate::ui::rich::RichTarget>>,
    /// The text field handle the field being composed asked to be bound to its node.
    text_binding: Option<Rc<crate::ui::text_handle::TextFieldTarget>>,
    /// The text field handles given a text since the last batch, each once.
    text_requests: Vec<Rc<crate::ui::text_handle::TextFieldTarget>>,
    /// The lazy list state the list being composed asked to be bound to its node.
    scroll_binding: Option<Rc<crate::ui::lazy_state::LazyListTarget>>,
    /// The lazy list states with a request waiting, each once. A state whose list is not
    /// on screen stays here until it is.
    scroll_requests: Vec<Rc<crate::ui::lazy_state::LazyListTarget>>,
    /// The media controller the player being composed asked to be bound to its node.
    media_binding: Option<Rc<crate::ui::media::MediaTarget>>,
    /// The media controllers with commands waiting, each once. A controller whose player
    /// is not on screen stays here until it is.
    media_requests: Vec<Rc<crate::ui::media::MediaTarget>>,
}

impl Composer {
    pub(crate) fn new() -> Self {
        let root = Group {
            key: 0,
            parent: ROOT,
            depth: 0,
            generation: 0,
            alive: true,
            slots: Vec::new(),
            owned: Vec::new(),
            children: Vec::new(),
            node: None,
            scope: Some(Box::new(Scope::new())),
        };
        Self {
            groups: vec![root],
            free: Vec::new(),
            frames: Vec::with_capacity(64),
            scope_stack: Vec::with_capacity(32),
            node_stack: Vec::with_capacity(32),
            derived_stack: Vec::new(),
            writer: NodeWriter::new(),
            handlers: HashMap::with_capacity(64),
            observers: HashMap::with_capacity(64),
            derived_deps: HashMap::new(),
            invalid: Vec::with_capacity(16),
            signal: Arc::new(RuntimeSignal::default()),
            disposals: Vec::new(),
            effects: Vec::new(),
            graveyard: Vec::new(),
            executor: Executor::default(),
            ambient: super::state::Ambient::new(),
            vec_pool: Vec::new(),
            attr_pool: Vec::new(),
            seen_pool: Vec::new(),
            dirty_scratch: Vec::new(),
            focus_binding: None,
            focus_requests: Vec::new(),
            rich_binding: None,
            rich_requests: Vec::new(),
            text_binding: None,
            text_requests: Vec::new(),
            scroll_binding: None,
            scroll_requests: Vec::new(),
            media_binding: None,
            media_requests: Vec::new(),
        }
    }

    pub(crate) fn composing(&self) -> bool {
        !self.frames.is_empty()
    }

    fn take_vec(&mut self) -> Vec<GroupId> {
        self.vec_pool.pop().unwrap_or_default()
    }

    fn give_vec(&mut self, mut vec: Vec<GroupId>) {
        // The same two rules as `recycle_attrs`: a group made fresh opens with an empty
        // list and hands that back when it closes, one empty buffer per new group, and
        // none of them is worth keeping.
        if vec.capacity() == 0 || self.vec_pool.len() >= VEC_POOL_LIMIT {
            return;
        }
        vec.clear();
        self.vec_pool.push(vec);
    }

    /// Puts an attribute buffer back for the next node to fill.
    ///
    /// A buffer with no capacity is not worth keeping, and the pool is bounded: a node
    /// that is updated hands back the buffer it held and, after the swap, an empty one, and
    /// taking from a pool whose top is the empty one never reuses the buffer under it. Kept
    /// unbounded, the pool grew by one filled buffer per node update, about 1.5 KB each,
    /// which is the growth of a few hundred KB per frame that a chat sample showed.
    fn recycle_attrs(&mut self, mut attrs: Vec<(&'static str, OwnedAttr)>) {
        if attrs.capacity() == 0 || self.attr_pool.len() >= ATTR_POOL_LIMIT {
            return;
        }
        attrs.clear();
        self.attr_pool.push(attrs);
    }

    pub(crate) fn take_attrs(&mut self) -> Vec<(&'static str, OwnedAttr)> {
        self.attr_pool.pop().unwrap_or_default()
    }

    fn allocate_group(&mut self, key: u64, parent: GroupId) -> GroupId {
        let depth = self.groups[parent as usize].depth + 1;
        if let Some(id) = self.free.pop() {
            let group = &mut self.groups[id as usize];
            group.key = key;
            group.parent = parent;
            group.depth = depth;
            group.generation = group.generation.wrapping_add(1);
            group.alive = true;
            group.node = None;
            group.scope = None;
            return id;
        }
        let id = self.groups.len() as GroupId;
        self.groups.push(Group {
            key,
            parent,
            depth,
            generation: 0,
            alive: true,
            slots: Vec::new(),
            owned: Vec::new(),
            children: Vec::new(),
            node: None,
            scope: None,
        });
        id
    }

    /// Opens the root group for a whole composition.
    pub(crate) fn begin_root(&mut self) {
        let old = std::mem::take(&mut self.groups[ROOT as usize].children);
        let new = self.take_vec();
        let seen = self.seen_pool.pop().unwrap_or_default();
        self.frames.push(Frame {
            group: ROOT,
            old,
            cursor: 0,
            new,
            slot: 0,
            seen,
            forced: None,
            standin: false,
            scope: true,
            skipped: false,
        });
        self.begin_scope_reads(ROOT);
        self.scope_stack.push(ROOT);
        self.node_stack.push(NodeContext {
            parent: crate::writer::PLACEHOLDER_NODE,
            last: None,
        });
    }

    pub(crate) fn end_root(&mut self) {
        self.node_stack.pop();
        self.end_group();
    }

    /// Opens a child group of the current one, taking over the child that carried the
    /// same key last time if there is one.
    pub(crate) fn start_group(&mut self, key: u64) -> GroupId {
        let frame = self
            .frames
            .last_mut()
            .expect("a group is always inside the root");
        if let Some(forced) = frame.forced.take() {
            return self.push_existing(forced);
        }
        let occurrence = match frame.seen.iter_mut().find(|(seen, _)| *seen == key) {
            Some((_, count)) => {
                *count += 1;
                *count
            }
            None => {
                frame.seen.push((key, 0));
                0
            }
        };
        let identity = if occurrence == 0 {
            key
        } else {
            mix(key, u64::from(occurrence))
        };
        let parent = frame.group;
        let mut matched = None;
        if let Some(&candidate) = frame.old.get(frame.cursor) {
            if candidate != TAKEN && self.groups[candidate as usize].key == identity {
                matched = Some(frame.cursor);
            }
        }
        if matched.is_none() {
            matched = frame.old.iter().position(|&candidate| {
                candidate != TAKEN && self.groups[candidate as usize].key == identity
            });
        }
        let group = match matched {
            Some(position) => {
                let group = frame.old[position];
                frame.old[position] = TAKEN;
                frame.cursor = position + 1;
                group
            }
            None => self.allocate_group(identity, parent),
        };
        self.push_existing(group)
    }

    fn push_existing(&mut self, group: GroupId) -> GroupId {
        let old = std::mem::take(&mut self.groups[group as usize].children);
        let new = self.take_vec();
        let seen = self.seen_pool.pop().unwrap_or_default();
        self.frames.push(Frame {
            group,
            old,
            cursor: 0,
            new,
            slot: 0,
            seen,
            forced: None,
            standin: false,
            scope: false,
            skipped: false,
        });
        group
    }

    /// Closes the current group, disposing whatever of its old children no call claimed.
    pub(crate) fn end_group(&mut self) {
        let Some(mut frame) = self.frames.pop() else {
            return;
        };
        let mut seen = std::mem::take(&mut frame.seen);
        seen.clear();
        self.seen_pool.push(seen);
        if frame.standin {
            // Nothing was rebuilt here: the restarted scope was put back where it stood.
            self.give_vec(frame.old);
            self.give_vec(frame.new);
            return;
        }
        let group = frame.group;
        if frame.scope {
            self.end_scope_reads(group, frame.skipped);
            if self.scope_stack.last() == Some(&group) {
                self.scope_stack.pop();
            }
        }
        for &child in &frame.old {
            if child != TAKEN {
                self.dispose_group(child, true);
            }
        }
        // Slots this run did not reach belong to nothing now.
        let slots = &mut self.groups[group as usize].slots;
        if frame.slot < slots.len() {
            let gone: Vec<Box<dyn Any>> = slots.drain(frame.slot..).collect();
            for slot in gone {
                self.forget_slot(slot);
            }
        }
        let new = std::mem::take(&mut frame.new);
        let old_buffer = std::mem::take(&mut frame.old);
        self.groups[group as usize].children = new;
        self.give_vec(old_buffer);
        if let Some(parent) = self.frames.last_mut() {
            if !parent.standin {
                parent.new.push(group);
            }
        }
    }

    /// Keeps everything the current group held last time without running any more of it.
    ///
    /// This is Compose's skip: the parameters compared equal and nothing it read changed,
    /// so its body is not run, and the slots and children it would have rebuilt are
    /// carried over as they were. Its nodes still have to be counted where they stand, or
    /// the siblings composed after it would be placed in front of them.
    pub(crate) fn skip_to_group_end(&mut self) {
        let Some(frame) = self.frames.last_mut() else {
            return;
        };
        frame.skipped = true;
        let group = frame.group;
        let old = std::mem::take(&mut frame.old);
        for child in old.iter().copied() {
            if child != TAKEN {
                frame.new.push(child);
            }
        }
        frame.old = old;
        frame.old.clear();
        frame.slot = self.groups[group as usize].slots.len();
        let mut nodes = Vec::new();
        self.top_nodes(group, &mut nodes);
        for node in nodes {
            self.place(node);
        }
    }

    /// The nodes directly under the current node context that this group created, in
    /// order. A node's own children leave and move with it, so only the first node on
    /// each path is collected.
    fn top_nodes(&self, group: GroupId, into: &mut Vec<u32>) {
        let data = &self.groups[group as usize];
        if let Some(node) = data.node {
            into.push(node);
            return;
        }
        for &child in &data.children {
            self.top_nodes(child, into);
        }
    }

    // ----- remembered values -------------------------------------------------------

    /// The value the current call site remembered, if it is of this type.
    pub(crate) fn remembered<T: Clone + 'static>(&mut self) -> Option<T> {
        let frame = self.frames.last_mut()?;
        let group = frame.group;
        let index = frame.slot;
        let slot = self.groups[group as usize].slots.get(index)?;
        let value = slot.downcast_ref::<T>()?.clone();
        self.frames.last_mut()?.slot += 1;
        Some(value)
    }

    /// Like `remembered`, but only takes the value, and only moves past it, when `accept`
    /// says it is still good.
    pub(crate) fn remembered_if<T: Clone + 'static>(
        &mut self,
        accept: impl FnOnce(&T) -> bool,
    ) -> Option<T> {
        let frame = self.frames.last()?;
        let group = frame.group;
        let index = frame.slot;
        let value = self.groups[group as usize]
            .slots
            .get(index)?
            .downcast_ref::<T>()?;
        if !accept(value) {
            return None;
        }
        let value = value.clone();
        self.frames.last_mut()?.slot += 1;
        Some(value)
    }

    /// Stores a fresh value in the current call site's slot, discarding whatever a call
    /// site of another type left there.
    pub(crate) fn remember_new<T: 'static>(&mut self, value: T) {
        self.remember_new_owning(value, Vec::new());
    }

    /// Like `remember_new`, and the states in `owned` are freed with the slot.
    pub(crate) fn remember_new_owning<T: 'static>(
        &mut self,
        value: T,
        owned: Vec<super::state::StateKey>,
    ) {
        let Some(frame) = self.frames.last_mut() else {
            return;
        };
        let group = frame.group;
        let index = frame.slot;
        frame.slot += 1;
        let slots = &mut self.groups[group as usize].slots;
        if index < slots.len() {
            let old = std::mem::replace(&mut slots[index], Box::new(value));
            self.forget_slot(old);
            self.release_owned(group, Some(index));
        } else {
            slots.push(Box::new(value));
        }
        self.groups[group as usize]
            .owned
            .extend(owned.into_iter().map(|key| (index, key)));
    }

    /// Frees the states a group's slots own, all of them or those of one slot. The values
    /// go to the graveyard, so they are dropped with the composer free.
    fn release_owned(&mut self, group: GroupId, slot: Option<usize>) {
        let owned = std::mem::take(&mut self.groups[group as usize].owned);
        let (gone, kept): (Vec<_>, Vec<_>) = owned
            .into_iter()
            .partition(|(index, _)| slot.is_none_or(|slot| slot == *index));
        self.groups[group as usize].owned = kept;
        for (_, key) in gone {
            if let Some(value) = super::state::release_state(key) {
                self.graveyard.push(value);
            }
        }
    }

    /// Mutable access to the current slot if it holds a `T`, advancing past it.
    pub(crate) fn slot_mut<T: 'static>(&mut self) -> Option<&mut T> {
        let frame = self.frames.last_mut()?;
        let group = frame.group;
        let index = frame.slot;
        let has = self.groups[group as usize]
            .slots
            .get(index)
            .is_some_and(|slot| slot.is::<T>());
        if !has {
            return None;
        }
        self.frames.last_mut()?.slot += 1;
        self.groups[group as usize].slots[index].downcast_mut::<T>()
    }

    /// The slot at the current position, without advancing, if it is a `T`.
    pub(crate) fn peek_slot_mut<T: 'static>(&mut self) -> Option<&mut T> {
        let frame = self.frames.last()?;
        let group = frame.group;
        let index = frame.slot;
        self.groups[group as usize]
            .slots
            .get_mut(index)?
            .downcast_mut::<T>()
    }

    fn forget_slot(&mut self, mut slot: Box<dyn Any>) {
        if let Some(state) = slot.downcast_mut::<NodeState>() {
            for (_, handler) in state.handlers.drain(..) {
                if let Some(entry) = self.handlers.remove(&handler) {
                    self.graveyard.push(Box::new(entry.callback));
                }
            }
            let attrs = std::mem::take(&mut state.attrs);
            self.graveyard.push(Box::new(attrs));
        } else if let Some(effect) = slot.downcast_mut::<super::effects::EffectSlot>() {
            effect.dispose(self);
        }
        self.graveyard.push(slot);
    }

    /// Takes a group and everything under it out of the composition.
    ///
    /// `top` is whether its nodes are the first on their paths, so the Renderer has to be
    /// told: a node under a removed node leaves with it and costs no record of its own.
    fn dispose_group(&mut self, group: GroupId, top: bool) {
        let mut top = top;
        if let Some(node) = self.groups[group as usize].node {
            if top {
                self.writer.remove_node(node);
            }
            top = false;
        }
        let children = std::mem::take(&mut self.groups[group as usize].children);
        for &child in &children {
            self.dispose_group(child, top);
        }
        self.give_vec(children);
        let slots = std::mem::take(&mut self.groups[group as usize].slots);
        for slot in slots.into_iter().rev() {
            self.forget_slot(slot);
        }
        self.release_owned(group, None);
        if let Some(scope) = self.groups[group as usize].scope.take() {
            let generation = self.groups[group as usize].generation;
            for read in scope.reads.iter().chain(scope.previous_reads.iter()) {
                self.unobserve(*read, Observer::Scope(group, generation));
            }
            self.graveyard.push(scope);
        }
        let data = &mut self.groups[group as usize];
        data.alive = false;
        data.node = None;
        data.generation = data.generation.wrapping_add(1);
        self.free.push(group);
    }

    // ----- restartable scopes ------------------------------------------------------

    /// Opens a restartable function's group and makes it the scope reads are charged to.
    pub(crate) fn start_restart_group(&mut self, key: u64) -> GroupId {
        let group = self.start_group(key);
        if self.groups[group as usize].scope.is_none() {
            self.groups[group as usize].scope = Some(Box::new(Scope::new()));
        }
        if let Some(frame) = self.frames.last_mut() {
            frame.scope = true;
        }
        self.begin_scope_reads(group);
        self.scope_stack.push(group);
        group
    }

    fn begin_scope_reads(&mut self, group: GroupId) {
        if let Some(scope) = self.groups[group as usize].scope.as_mut() {
            std::mem::swap(&mut scope.reads, &mut scope.previous_reads);
            scope.reads.clear();
            scope.params_changed = false;
        }
    }

    fn end_scope_reads(&mut self, group: GroupId, skipped: bool) {
        let generation = self.groups[group as usize].generation;
        let Some(scope) = self.groups[group as usize].scope.as_mut() else {
            return;
        };
        if skipped {
            // Nothing ran, so it still reads exactly what it read before.
            std::mem::swap(&mut scope.reads, &mut scope.previous_reads);
            scope.previous_reads.clear();
            return;
        }
        scope.invalid = false;
        let previous = std::mem::take(&mut scope.previous_reads);
        let stale: Vec<u64> = previous
            .iter()
            .copied()
            .filter(|read| !scope.reads.contains(read))
            .collect();
        let mut previous = previous;
        previous.clear();
        if let Some(scope) = self.groups[group as usize].scope.as_mut() {
            scope.previous_reads = previous;
        }
        for read in stale {
            self.unobserve(read, Observer::Scope(group, generation));
        }
    }

    /// Whether the current scope has to run: it is new, something it read changed, or it
    /// cannot be restarted on its own and so cannot be skipped either.
    pub(crate) fn must_run(&self, group: GroupId) -> bool {
        match self.groups[group as usize].scope.as_ref() {
            Some(scope) => scope.invalid || scope.restart.is_none(),
            None => true,
        }
    }

    /// Compares one parameter with the one the scope last ran with, and keeps the new one.
    pub(crate) fn param_changed<T: PartialEq + Clone + 'static>(
        &mut self,
        group: GroupId,
        index: usize,
        value: &T,
    ) -> bool {
        let Some(scope) = self.groups[group as usize].scope.as_mut() else {
            return true;
        };
        if scope.params.len() <= index {
            scope.params.resize_with(index + 1, || None);
        }
        let changed = match scope.params[index]
            .as_mut()
            .and_then(|stored| stored.downcast_mut::<T>())
        {
            Some(stored) => {
                if stored == value {
                    false
                } else {
                    *stored = value.clone();
                    true
                }
            }
            None => {
                scope.params[index] = Some(Box::new(value.clone()));
                true
            }
        };
        if changed {
            scope.params_changed = true;
        }
        changed
    }

    pub(crate) fn wants_restart(&self, group: GroupId) -> bool {
        self.groups[group as usize]
            .scope
            .as_ref()
            .is_some_and(|scope| scope.restart.is_none() || scope.params_changed)
    }

    pub(crate) fn set_restart(&mut self, group: GroupId, restart: Rc<dyn Fn()>) {
        if let Some(scope) = self.groups[group as usize].scope.as_mut() {
            if let Some(old) = scope.restart.replace(restart) {
                self.graveyard.push(Box::new(old));
            }
        }
    }

    /// Marks a scope as needing to run again.
    pub(crate) fn invalidate(&mut self, group: GroupId, generation: u32) {
        let Some(data) = self.groups.get_mut(group as usize) else {
            return;
        };
        if !data.alive || data.generation != generation {
            return;
        }
        let restartable = group == ROOT
            || data
                .scope
                .as_ref()
                .is_some_and(|scope| scope.restart.is_some());
        if !restartable {
            // A scope that cannot run on its own is run by the nearest one that can.
            let mut ancestor = data.parent;
            loop {
                let candidate = &self.groups[ancestor as usize];
                if ancestor == ROOT
                    || candidate
                        .scope
                        .as_ref()
                        .is_some_and(|scope| scope.restart.is_some())
                {
                    let generation = candidate.generation;
                    return self.invalidate(ancestor, generation);
                }
                ancestor = candidate.parent;
            }
        }
        if let Some(scope) = data.scope.as_mut() {
            if !scope.invalid {
                scope.invalid = true;
                self.invalid.push(group);
            }
        }
    }

    /// The invalid scopes, outermost first, so that a scope its parent re-runs anyway is
    /// not also run on its own.
    pub(crate) fn take_invalid(&mut self) -> Vec<GroupId> {
        let mut invalid = std::mem::take(&mut self.invalid);
        invalid.sort_by_key(|group| (self.groups[*group as usize].depth, *group));
        invalid.dedup();
        invalid
    }

    /// Sets up the walk so the next group opened is `group`, in place, with the node
    /// context it had. Returns the function that re-runs it, or nothing when it no longer
    /// needs to run.
    ///
    /// The root is not restarted here: the Host composes it again from its content.
    pub(crate) fn prepare_restart(&mut self, group: GroupId) -> Option<Rc<dyn Fn()>> {
        if group == ROOT {
            return None;
        }
        let data = &self.groups[group as usize];
        if !data.alive {
            return None;
        }
        let parent = data.parent;
        let scope = data.scope.as_ref()?;
        if !scope.invalid {
            return None;
        }
        let restart = scope.restart.clone()?;
        let context = self.context_before(group);
        let new = self.take_vec();
        let old = self.take_vec();
        let seen = self.seen_pool.pop().unwrap_or_default();
        self.frames.push(Frame {
            group: parent,
            old,
            cursor: 0,
            new,
            slot: 0,
            seen,
            forced: Some(group),
            standin: true,
            scope: false,
            skipped: false,
        });
        self.node_stack.push(context);
        Some(restart)
    }

    /// Whether the root itself has to be composed again.
    pub(crate) fn root_invalid(&self) -> bool {
        self.groups[ROOT as usize]
            .scope
            .as_ref()
            .is_some_and(|scope| scope.invalid)
    }

    pub(crate) fn finish_restart(&mut self) {
        self.node_stack.pop();
        self.end_group();
    }

    /// The node a restarted group's first node goes after, and the node it goes under.
    fn context_before(&self, group: GroupId) -> NodeContext {
        let mut current = group;
        loop {
            if current == ROOT {
                return NodeContext {
                    parent: crate::writer::PLACEHOLDER_NODE,
                    last: None,
                };
            }
            let parent = self.groups[current as usize].parent;
            let siblings = &self.groups[parent as usize].children;
            if let Some(position) = siblings.iter().position(|&child| child == current) {
                for &sibling in siblings[..position].iter().rev() {
                    if let Some(node) = self.last_top_node(sibling) {
                        return NodeContext {
                            parent: self.container_of(parent),
                            last: Some(node),
                        };
                    }
                }
            }
            if self.groups[parent as usize].node.is_some() || parent == ROOT {
                return NodeContext {
                    parent: self.container_of(parent),
                    last: None,
                };
            }
            current = parent;
        }
    }

    /// The node that groups under `group` place their nodes into.
    fn container_of(&self, group: GroupId) -> u32 {
        let mut current = group;
        loop {
            if let Some(node) = self.groups[current as usize].node {
                return node;
            }
            if current == ROOT {
                return crate::writer::PLACEHOLDER_NODE;
            }
            current = self.groups[current as usize].parent;
        }
    }

    fn last_top_node(&self, group: GroupId) -> Option<u32> {
        let data = &self.groups[group as usize];
        if let Some(node) = data.node {
            return Some(node);
        }
        data.children
            .iter()
            .rev()
            .find_map(|&child| self.last_top_node(child))
    }

    // ----- state observation -------------------------------------------------------

    /// Charges a read of `state` to whatever is reading: a derived state being computed,
    /// or the innermost scope that can be restarted. Says whether this runtime had not
    /// observed the state before, so the state can learn where to send its changes.
    pub(crate) fn record_read(&mut self, state: u64) -> bool {
        let observer = if let Some(&derived) = self.derived_stack.last() {
            let deps = self.derived_deps.entry(derived).or_default();
            if !deps.contains(&state) {
                deps.push(state);
            }
            Observer::Derived(derived)
        } else if self.composing() {
            let Some(group) = self.reading_scope() else {
                return false;
            };
            let generation = self.groups[group as usize].generation;
            if let Some(scope) = self.groups[group as usize].scope.as_mut() {
                if !scope.reads.contains(&state) {
                    scope.reads.push(state);
                }
            }
            Observer::Scope(group, generation)
        } else {
            return false;
        };
        let fresh = !self.observers.contains_key(&state);
        let list = self.observers.entry(state).or_default();
        if !list.contains(&observer) {
            list.push(observer);
        }
        fresh
    }

    /// The innermost scope a state read re-runs: one that can be restarted on its own, or
    /// the root, which always can.
    fn reading_scope(&self) -> Option<GroupId> {
        self.scope_stack.iter().rev().copied().find(|&group| {
            group == ROOT
                || self.groups[group as usize]
                    .scope
                    .as_ref()
                    .is_some_and(|scope| scope.restart.is_some())
        })
    }

    pub(crate) fn unobserve(&mut self, state: u64, observer: Observer) {
        if let Some(list) = self.observers.get_mut(&state) {
            list.retain(|existing| *existing != observer);
        }
    }

    // ----- nodes -------------------------------------------------------------------

    /// Places a node of the current group after the last one placed in this context.
    pub(crate) fn place(&mut self, node: u32) {
        let Some(context) = self.node_stack.last_mut() else {
            return;
        };
        let (parent, last) = (context.parent, context.last);
        context.last = Some(node);
        self.writer.place_after(parent, node, last);
    }

    /// Creates or updates the current group's widget node.
    ///
    /// `attrs` is the full attribute list in the order the `rsx!` widget writes it. On the
    /// first composition every attribute is written, as `dioxus-core` writes every
    /// dynamic attribute of a new template; after that, only the ones whose value changed,
    /// as it does when it diffs one. Listeners get a handler id once, for the life of the
    /// node, and only their closure is replaced afterwards.
    pub(crate) fn update_node(
        &mut self,
        widget: WidgetKind,
        attrs: Vec<(&'static str, OwnedAttr)>,
        listeners: Vec<(&'static str, EventCallback)>,
    ) -> u32 {
        let group = self.frames.last().map_or(ROOT, |frame| frame.group);
        let mut attrs = attrs;
        let node = if let Some(state) = self.slot_mut::<NodeState>() {
            let node = state.node;
            let previous = std::mem::take(&mut state.attrs);
            let mut handlers = std::mem::take(&mut state.handlers);
            // An attribute the widget no longer writes is taken away, the way
            // `dioxus-core` removes one that left a template's attribute list.
            for (name, _) in &previous {
                if !attrs.iter().any(|(new_name, _)| new_name == name) {
                    self.writer.set_attribute(node, name, &AttrValue::None);
                }
            }
            for (name, value) in &attrs {
                let changed = match previous.iter().find(|(old_name, _)| old_name == name) {
                    Some((_, old)) => old.differs(value),
                    None => true,
                };
                if !changed {
                    continue;
                }
                // A text that only grew at the end is a streamed tail: it goes out as the
                // tail rather than as the whole string again. Text with runs is resent
                // whole, because the runs are offsets into all of it.
                if widget == WidgetKind::Text && *name == "text" {
                    if let (Some((_, OwnedAttr::Text(old))), OwnedAttr::Text(new)) = (
                        previous.iter().find(|(old_name, _)| *old_name == "text"),
                        value,
                    ) {
                        let plain = !attrs
                            .iter()
                            .any(|(name, value)| *name == "spans" && *value != OwnedAttr::None);
                        if plain
                            && !old.is_empty()
                            && new.len() > old.len()
                            && new.starts_with(old.as_str())
                        {
                            self.writer
                                .batch_mut()
                                .append_text_node(node, &new[old.len()..]);
                            continue;
                        }
                    }
                }
                self.writer.set_attribute(node, name, &value.as_value());
            }
            for (name, callback) in listeners {
                match handlers.iter().find(|(existing, _)| *existing == name) {
                    Some(&(_, id)) => {
                        if let Some(entry) = self.handlers.get_mut(&id) {
                            let old = std::mem::replace(&mut entry.callback, callback);
                            self.graveyard.push(Box::new(old));
                        }
                    }
                    None => {
                        let id = self.writer.allocate_handler_id();
                        self.writer.set_listener(node, name, id);
                        self.handlers.insert(id, HandlerEntry { node, callback });
                        handlers.push((name, id));
                    }
                }
            }
            self.recycle_attrs(previous);
            // Put the state back with what was written this time.
            let index = self.frames.last().map_or(0, |frame| frame.slot) - 1;
            if let Some(state) =
                self.groups[group as usize].slots[index].downcast_mut::<NodeState>()
            {
                std::mem::swap(&mut state.attrs, &mut attrs);
                state.handlers = handlers;
            }
            node
        } else {
            let node = self.writer.allocate_node(widget);
            let mut handlers = Vec::with_capacity(listeners.len());
            // Attributes and listeners go out in the order the widget lists them, which
            // for every widget here is attributes first and listeners after.
            for (name, value) in &attrs {
                self.writer.set_attribute(node, name, &value.as_value());
            }
            for (name, callback) in listeners {
                let id = self.writer.allocate_handler_id();
                self.writer.set_listener(node, name, id);
                self.handlers.insert(id, HandlerEntry { node, callback });
                handlers.push((name, id));
            }
            self.remember_new(NodeState {
                node,
                attrs: std::mem::take(&mut attrs),
                handlers,
            });
            node
        };
        self.recycle_attrs(attrs);
        self.groups[group as usize].node = Some(node);
        self.place(node);
        if let Some(target) = self.focus_binding.take() {
            target.node.set(node);
        }
        if let Some(target) = self.rich_binding.take() {
            target.node.set(node);
            // Commands made before the field was composed go out with this batch.
            if target.has_pending() {
                self.request_rich(target);
            }
        }
        if let Some(target) = self.text_binding.take() {
            target.node.set(node);
        }
        if let Some(target) = self.scroll_binding.take() {
            target.node.set(node);
            target.window.set(self.enclosing_window());
            // A request made before the list was composed goes out with this batch.
            if target.has_pending() {
                self.request_scroll(target);
            }
        }
        if let Some(target) = self.media_binding.take() {
            target.node.set(node);
            // Commands given before the player was composed go out with this batch.
            if target.has_pending() {
                self.request_media(target);
            }
        }
        node
    }

    /// Binds a media controller to the node the next `update_node` creates or updates,
    /// which is the node of the player that asked.
    pub(crate) fn bind_media_to_next_node(&mut self, target: Rc<crate::ui::media::MediaTarget>) {
        if self.composing() {
            self.media_binding = Some(target);
        }
    }

    /// Records that a media controller has commands waiting, to be written with the next
    /// batch once its player is on screen. A controller is listed once however often it
    /// asks.
    pub(crate) fn request_media(&mut self, target: Rc<crate::ui::media::MediaTarget>) {
        if !target.queued.replace(true) {
            self.media_requests.push(target);
        }
    }

    /// Writes the `MediaAction` records of each media controller whose player is on
    /// screen, in the order they were asked for. A controller whose player is not there
    /// yet keeps its commands, and one nobody holds any more drops them.
    pub(crate) fn flush_media_requests(&mut self) {
        if self.media_requests.is_empty() {
            return;
        }
        let mut requests = std::mem::take(&mut self.media_requests);
        let mut index = 0;
        while index < requests.len() {
            let target = &requests[index];
            let node = target.node.get();
            if Rc::strong_count(target) == 1 {
                target.clear();
                target.queued.set(false);
                requests.swap_remove(index);
            } else if node != 0 && self.writer.is_placed(node) {
                target.queued.set(false);
                target.drain(|op, position_ms| {
                    self.writer.batch_mut().media_action(node, op, position_ms);
                });
                requests.swap_remove(index);
            } else {
                index += 1;
            }
        }
        // What is left waits for its player. The buffer is kept for its capacity.
        self.media_requests = requests;
    }

    /// Binds a rich text state to the node the next `update_node` creates or updates, which
    /// is the node of the widget that asked.
    pub(crate) fn bind_rich_to_next_node(&mut self, target: Rc<crate::ui::rich::RichTarget>) {
        if self.composing() {
            self.rich_binding = Some(target);
        }
    }

    /// Records that a rich text state has commands waiting, to be written with the next
    /// batch once its field is on screen. A state is listed once however many it has.
    pub(crate) fn request_rich(&mut self, target: Rc<crate::ui::rich::RichTarget>) {
        if !target.queued.replace(true) {
            self.rich_requests.push(target);
        }
    }

    /// Writes the commands waiting for rich text fields that are on screen, in the order
    /// they were made. A state whose field is not there yet keeps its commands, and a state
    /// nobody holds any more drops them.
    pub(crate) fn flush_rich_requests(&mut self) {
        if self.rich_requests.is_empty() {
            return;
        }
        let mut waiting = Vec::new();
        for target in std::mem::take(&mut self.rich_requests) {
            let node = target.node.get();
            if Rc::strong_count(&target) == 1 {
                drop(target.take());
                target.queued.set(false);
            } else if node != 0 && self.writer.is_placed(node) {
                target.queued.set(false);
                for request in target.take() {
                    match request {
                        crate::ui::rich::RichRequest::Format(format) => {
                            self.writer.batch_mut().format_text(node, format);
                        }
                        crate::ui::rich::RichRequest::Load(document) => {
                            self.writer.batch_mut().set_rich_text(node, &document, None);
                        }
                    }
                }
            } else {
                waiting.push(target);
            }
        }
        self.rich_requests = waiting;
    }

    /// Binds a focus handle to the node the next `update_node` creates or updates, which
    /// is the node of the widget that asked.
    pub(crate) fn bind_focus_to_next_node(&mut self, target: Rc<crate::ui::focus::FocusTarget>) {
        if self.composing() {
            self.focus_binding = Some(target);
        }
    }

    /// Records a focus request for the handle's node, to be written once with the next
    /// batch. A handle whose node is not on screen asks for nothing.
    pub(crate) fn request_focus(&mut self, target: Rc<crate::ui::focus::FocusTarget>) {
        let node = target.node.get();
        if node == 0 || !self.writer.is_placed(node) || target.requested.get() {
            return;
        }
        target.requested.set(true);
        self.focus_requests.push(target);
    }

    /// Binds a text field handle to the node the next `update_node` creates or updates,
    /// which is the node of the field that asked.
    pub(crate) fn bind_text_to_next_node(
        &mut self,
        target: Rc<crate::ui::text_handle::TextFieldTarget>,
    ) {
        if self.composing() {
            self.text_binding = Some(target);
        }
    }

    /// Keeps `text` for the handle's field, to be written once with the next batch. A later
    /// call before then replaces it. A handle whose field is not on screen asks for nothing.
    pub(crate) fn request_set_text(
        &mut self,
        target: Rc<crate::ui::text_handle::TextFieldTarget>,
        text: &str,
        selection: Option<crate::schema::Selection>,
    ) {
        let node = target.node.get();
        if node == 0 || !self.writer.is_placed(node) {
            return;
        }
        {
            let mut kept = target.text.borrow_mut();
            kept.clear();
            kept.push_str(text);
        }
        target.selection.set(selection);
        if !target.queued.replace(true) {
            self.text_requests.push(target);
        }
    }

    /// Writes the texts given since the last batch, one `SetText` per field, for the
    /// fields that are still on screen.
    pub(crate) fn flush_text_requests(&mut self) {
        if self.text_requests.is_empty() {
            return;
        }
        let mut requests = std::mem::take(&mut self.text_requests);
        for target in requests.drain(..) {
            target.queued.set(false);
            let node = target.node.get();
            if node != 0 && self.writer.is_placed(node) {
                let text = target.text.borrow();
                self.writer
                    .batch_mut()
                    .set_text_node(node, &text, target.selection.get());
            }
        }
        if self.text_requests.is_empty() {
            self.text_requests = requests;
        }
    }

    /// Writes the focus requests made since the last batch, each once, for the nodes
    /// that are still on screen.
    pub(crate) fn flush_focus_requests(&mut self) {
        if self.focus_requests.is_empty() {
            return;
        }
        let mut requests = std::mem::take(&mut self.focus_requests);
        for target in requests.drain(..) {
            target.requested.set(false);
            let node = target.node.get();
            if node != 0 && self.writer.is_placed(node) {
                self.writer.batch_mut().request_focus(node);
            }
        }
        // Keep the buffer, so a screen that moves focus often does not allocate for it.
        if self.focus_requests.is_empty() {
            self.focus_requests = requests;
        }
    }

    /// Binds a lazy list state to the node the next `update_node` creates or updates, which
    /// is the node of the list that asked.
    pub(crate) fn bind_scroll_to_next_node(
        &mut self,
        target: Rc<crate::ui::lazy_state::LazyListTarget>,
    ) {
        if self.composing() {
            self.scroll_binding = Some(target);
        }
    }

    /// Records that a lazy list state has a request waiting, to be written with the next
    /// batch once its list is on screen. A state is listed once however often it asks.
    pub(crate) fn request_scroll(&mut self, target: Rc<crate::ui::lazy_state::LazyListTarget>) {
        if !target.queued.replace(true) {
            self.scroll_requests.push(target);
        }
    }

    /// Writes one `ScrollTo` for each lazy list on screen that has a request waiting, on
    /// the list's main axis and in the pixels of the window it is in. A state whose list is
    /// not there yet keeps its request, and a state nobody holds any more drops it.
    pub(crate) fn flush_scroll_requests(&mut self) {
        if self.scroll_requests.is_empty() {
            return;
        }
        let mut requests = std::mem::take(&mut self.scroll_requests);
        let mut index = 0;
        while index < requests.len() {
            let target = &requests[index];
            let node = target.node.get();
            if Rc::strong_count(target) == 1 {
                target.take();
                target.queued.set(false);
                requests.swap_remove(index);
            } else if node != 0 && self.writer.is_placed(node) {
                target.queued.set(false);
                if let Some(request) = target.take() {
                    let offset_px = f64::from(request.offset_dp)
                        * crate::ui::widgets::layout_px_per_dp_in(target.window.get());
                    let (x_px, y_px) = if target.vertical.get() {
                        (None, Some(offset_px))
                    } else {
                        (Some(offset_px), None)
                    };
                    self.writer.batch_mut().scroll_to(
                        node,
                        crate::schema::ScrollTo {
                            x_px,
                            y_px,
                            item: request.item,
                            animate: request.animate,
                        },
                    );
                }
                requests.swap_remove(index);
            } else {
                index += 1;
            }
        }
        // What is left waits for its list. The buffer is kept for its capacity.
        self.scroll_requests = requests;
    }

    /// Opens the node context a widget's children are placed in.
    pub(crate) fn push_node_context(&mut self, parent: u32) {
        self.node_stack.push(NodeContext { parent, last: None });
    }

    pub(crate) fn pop_node_context(&mut self) {
        self.node_stack.pop();
    }

    /// Queues work for after the composition is applied.
    pub(crate) fn push_effect(&mut self, effect: Effect) {
        self.effects.push(effect);
    }

    /// Forgets a walk a panic left half done.
    pub(crate) fn clear_walk(&mut self) {
        self.frames.clear();
        self.scope_stack.clear();
        self.node_stack.clear();
        self.derived_stack.clear();
    }

    /// The `Window` node the group being composed sits in, or 0 in a tree with no windows
    /// or outside every window.
    pub(crate) fn enclosing_window(&self) -> u32 {
        if !self.writer.has_windows() {
            return 0;
        }
        let Some(mut group) = self.current_group() else {
            return 0;
        };
        loop {
            if let Some(node) = self.groups[group as usize].node {
                if self.writer.is_window(node) {
                    return node;
                }
            }
            if group == ROOT {
                return 0;
            }
            group = self.groups[group as usize].parent;
        }
    }

    pub(crate) fn current_group(&self) -> Option<GroupId> {
        self.frames.last().map(|frame| frame.group)
    }
}

/// Combines a call site with an occurrence count. Any mixing that keeps nearby small
/// numbers apart does; this is the one from splitmix64.
pub(crate) fn mix(key: u64, occurrence: u64) -> u64 {
    let mut value = key ^ occurrence.wrapping_mul(0x9E37_79B9_7F4A_7C15);
    value = (value ^ (value >> 30)).wrapping_mul(0xBF58_476D_1CE4_E5B9);
    value = (value ^ (value >> 27)).wrapping_mul(0x94D0_49BB_1331_11EB);
    value ^ (value >> 31)
}

/// A call site's key from a path and an ordinal, at compile time.
pub const fn call_site(path: &str, ordinal: u32) -> u64 {
    let bytes = path.as_bytes();
    let mut hash = 0xcbf2_9ce4_8422_2325_u64;
    let mut index = 0;
    while index < bytes.len() {
        hash ^= bytes[index] as u64;
        hash = hash.wrapping_mul(0x100_0000_01b3);
        index += 1;
    }
    hash ^= ordinal as u64;
    hash.wrapping_mul(0x100_0000_01b3)
}

impl Drop for Composer {
    fn drop(&mut self) {
        // A composition that ends while groups are still in it frees their states too.
        // The values are dropped last, with no lock held, because a destructor may use
        // another state.
        let mut values = Vec::new();
        for group in &mut self.groups {
            for (_, key) in group.owned.drain(..) {
                values.extend(super::state::release_state(key));
            }
        }
        drop(values);
    }
}
