//! What an event hands its handler, for the events whose payload is more than a value.
//!
//! These are the Host's types rather than an authoring layer's, because what they hold is
//! decided by the wire: a key press and whether it was consumed, the paths a drop
//! carried, the range a list asked for. Every runtime hands the same ones over.

use crate::Key;
use std::cell::{Cell, RefCell};
use std::rc::Rc;
use std::thread::LocalKey;

/// How many answer cells of one kind a thread keeps for reuse. Enough for every event that
/// can be alive at once in practice: the one being dispatched, any dispatched from inside its
/// handler, and the few a handler keeps. Past this, a new event gets a cell of its own that
/// is not kept, so a handler that hoards events costs allocations rather than a longer search.
const POOLED_CELLS: usize = 16;

type CellPool<T> = RefCell<Vec<Rc<Cell<T>>>>;

thread_local! {
    static FLAG_CELLS: CellPool<bool> = const { RefCell::new(Vec::new()) };
    static NESTED_SCROLL_CELLS: CellPool<(f32, f32)> = const { RefCell::new(Vec::new()) };
}

/// A cell for a new event's answer, set to `initial`.
///
/// It is the first pooled cell no live event holds, so a stream of events reuses the same
/// few cells and allocates nothing, while two events alive at the same time (one dispatched
/// from inside the other's handler, or one a handler kept) never share a cell.
fn answer_cell<T: Copy + 'static>(pool: &'static LocalKey<CellPool<T>>, initial: T) -> Rc<Cell<T>> {
    pool.with(|pool| {
        let mut pool = pool.borrow_mut();
        // A count of one is the pool's own reference: no event holds the cell any more.
        if let Some(cell) = pool.iter().find(|cell| Rc::strong_count(cell) == 1) {
            cell.set(initial);
            return Rc::clone(cell);
        }
        let cell = Rc::new(Cell::new(initial));
        if pool.len() < POOLED_CELLS {
            pool.push(Rc::clone(&cell));
        }
        cell
    })
}

/// The modifier keys held when an event happened.
///
/// The bits are the ones a key event carries on the wire, and a pointer event and a code
/// editor's hover carry the same: shift 1, ctrl 2, alt 4, meta 8. Meta is Command on macOS
/// and the Windows key elsewhere.
#[derive(Clone, Copy, Debug, Default, Eq, Hash, PartialEq)]
pub struct Modifiers(u32);

impl Modifiers {
    pub const SHIFT: u32 = 1;
    pub const CTRL: u32 = 2;
    pub const ALT: u32 = 4;
    pub const META: u32 = 8;

    /// The keys as the wire carries them. A bit no key above names is kept, so a value
    /// read from the wire writes back unchanged, and none of the accessors reports it.
    pub const fn from_bits(bits: u32) -> Self {
        Self(bits)
    }

    pub const fn new(shift: bool, ctrl: bool, alt: bool, meta: bool) -> Self {
        Self(
            ((shift as u32) * Self::SHIFT)
                | ((ctrl as u32) * Self::CTRL)
                | ((alt as u32) * Self::ALT)
                | ((meta as u32) * Self::META),
        )
    }

    pub const fn bits(self) -> u32 {
        self.0
    }

    pub const fn shift(self) -> bool {
        self.0 & Self::SHIFT != 0
    }

    pub const fn ctrl(self) -> bool {
        self.0 & Self::CTRL != 0
    }

    pub const fn alt(self) -> bool {
        self.0 & Self::ALT != 0
    }

    pub const fn meta(self) -> bool {
        self.0 & Self::META != 0
    }
}

/// A key-down event whose consumption state is shared with the Host boundary.
///
/// The flag lives in a cell taken from a small per-thread pool, the same one pointer events
/// and back requests use. A cell goes back to the pool once every copy of its event is
/// dropped, so a stream of events allocates nothing and two live events never share one.
#[derive(Clone, Debug)]
pub struct KeyEvent {
    key: Key,
    shift_key: bool,
    ctrl_key: bool,
    alt_key: bool,
    meta_key: bool,
    repeat: bool,
    code: u32,
    text: String,
    consumed: Rc<Cell<bool>>,
}

impl KeyEvent {
    pub fn new(key: Key, shift_key: bool, ctrl_key: bool, alt_key: bool, meta_key: bool) -> Self {
        Self {
            key,
            shift_key,
            ctrl_key,
            alt_key,
            meta_key,
            repeat: false,
            code: 0,
            text: String::new(),
            consumed: answer_cell(&FLAG_CELLS, false),
        }
    }

    /// Adds what the wire carries beyond the modifiers: whether a held key is repeating,
    /// the physical key as a USB HID usage value, and the DOM `key` string.
    pub fn with_details(mut self, repeat: bool, code: u32, text: &str) -> Self {
        self.repeat = repeat;
        self.code = code;
        self.text = text.to_owned();
        self
    }

    /// True when the event comes from a held key repeating.
    pub fn repeat(&self) -> bool {
        self.repeat
    }

    /// The physical key as a USB HID usage value, the same on every layout.
    pub fn code(&self) -> u32 {
        self.code
    }

    /// The DOM `key` string, such as `"ArrowDown"` or `"a"`.
    pub fn text(&self) -> &str {
        &self.text
    }

    pub fn key(&self) -> Key {
        self.key
    }

    pub fn shift_key(&self) -> bool {
        self.shift_key
    }

    pub fn ctrl_key(&self) -> bool {
        self.ctrl_key
    }

    pub fn alt_key(&self) -> bool {
        self.alt_key
    }

    pub fn meta_key(&self) -> bool {
        self.meta_key
    }

    /// The four modifier keys together, in the bits a code editor's hover also carries.
    pub fn modifiers(&self) -> Modifiers {
        Modifiers::new(self.shift_key, self.ctrl_key, self.alt_key, self.meta_key)
    }

    pub fn consume(&self) {
        self.consumed.set(true);
    }

    pub fn consumed(&self) -> bool {
        self.consumed.get()
    }
}

/// A request to go back that nothing the Renderer owns took: Android's back gesture or
/// button, Escape, a mouse's back button, or a swipe in from the leading edge on iOS.
///
/// The innermost node with a handler hears it first. A handler that acted on it calls
/// [`consume`](BackRequested::consume), and the request ends there. One that did not
/// leaves it for the next handler out, and after the last of them for the platform:
/// Android then does what it does with a back nobody claimed.
#[derive(Clone, Debug)]
pub struct BackRequested {
    source: crate::schema::BackSource,
    consumed: Rc<Cell<bool>>,
}

impl BackRequested {
    pub fn new(source: crate::schema::BackSource) -> Self {
        Self {
            source,
            consumed: answer_cell(&FLAG_CELLS, false),
        }
    }

    /// Which gesture or key asked.
    pub fn source(&self) -> crate::schema::BackSource {
        self.source
    }

    /// Says the request was acted on, so no outer handler and no platform default sees it.
    pub fn consume(&self) {
        self.consumed.set(true);
    }

    pub fn consumed(&self) -> bool {
        self.consumed.get()
    }
}

/// Where an input method is with the text it gives a node that is not a text field.
#[derive(Clone, Copy, Debug, Eq, PartialEq, Hash)]
pub enum TextInputPhase {
    /// A composition started. The text is empty; the update that follows carries the first
    /// letters.
    CompositionStart,
    /// The composition changed. The text is all of it as it stands now.
    CompositionUpdate,
    /// The composition ended. The text is what was committed, or empty when it was
    /// cancelled.
    CompositionEnd,
    /// Text was committed without a composition: a typed character, or text an input
    /// method put in directly.
    Commit,
}

impl TextInputPhase {
    /// The phase a wire word names, or `None` for a word no phase has.
    pub const fn from_wire(word: u32) -> Option<Self> {
        match word {
            0 => Some(Self::CompositionStart),
            1 => Some(Self::CompositionUpdate),
            2 => Some(Self::CompositionEnd),
            3 => Some(Self::Commit),
            _ => None,
        }
    }

    /// The word this phase travels as.
    pub const fn to_wire(self) -> u32 {
        match self {
            Self::CompositionStart => 0,
            Self::CompositionUpdate => 1,
            Self::CompositionEnd => 2,
            Self::Commit => 3,
        }
    }
}

/// Text an input method gave a focused node that draws its own text, such as a terminal.
///
/// The composition is the Renderer's: this reports it, and nothing the handler does sends
/// text back. A key the node's key-down handler consumed never becomes one of these.
#[derive(Clone, Debug, Eq, PartialEq)]
pub struct TextInput {
    phase: TextInputPhase,
    text: String,
}

impl TextInput {
    pub fn new(phase: TextInputPhase, text: impl Into<String>) -> Self {
        Self {
            phase,
            text: text.into(),
        }
    }

    /// Where the input method is: a composition starting, changing or ending, or text
    /// committed without one.
    pub fn phase(&self) -> TextInputPhase {
        self.phase
    }

    /// The composed text for the composition phases, the committed text for the others.
    pub fn text(&self) -> &str {
        &self.text
    }
}

/// A paste a text field is about to make, put to its `on_paste` handler before anything is
/// inserted.
///
/// The text is the plain text the field would insert, the same the clipboard holds. Text
/// longer than [`MAX_TEXT_BYTES`](crate::clipboard::MAX_TEXT_BYTES) is not carried, and
/// [`text`](PasteRequest::text) says [`ClipboardError::TooLong`](crate::clipboard::ClipboardError)
/// with its length instead, so an application can refuse a paste it cannot look at rather
/// than see part of it.
///
/// A handler that calls [`consume`](PasteRequest::consume) drops the paste: the field's
/// text and selection stay as they were and no `on_value_change` follows. A handler that
/// does not lets the field insert the text as it would have without one.
#[derive(Clone, Debug)]
pub struct PasteRequest {
    text: Result<String, crate::clipboard::ClipboardError>,
    consumed: Rc<Cell<bool>>,
}

impl PasteRequest {
    /// A paste of `text`.
    pub fn new(text: &str) -> Self {
        Self {
            text: Ok(text.to_owned()),
            consumed: Rc::new(Cell::new(false)),
        }
    }

    /// A paste of text too long to carry, `len` bytes of it.
    pub fn too_long(len: usize) -> Self {
        Self {
            text: Err(crate::clipboard::ClipboardError::TooLong { len }),
            consumed: Rc::new(Cell::new(false)),
        }
    }

    /// The text the field would insert, or [`ClipboardError::TooLong`](crate::clipboard::ClipboardError)
    /// when it was longer than one paste carries.
    pub fn text(&self) -> Result<&str, crate::clipboard::ClipboardError> {
        match &self.text {
            Ok(text) => Ok(text),
            Err(error) => Err(*error),
        }
    }

    /// The text's length in UTF-8 bytes, carried or not.
    pub fn len(&self) -> usize {
        match &self.text {
            Ok(text) => text.len(),
            Err(crate::clipboard::ClipboardError::TooLong { len }) => *len,
        }
    }

    /// True when there is nothing to insert.
    pub fn is_empty(&self) -> bool {
        self.len() == 0
    }

    /// Drops the paste, so the field inserts nothing.
    pub fn consume(&self) {
        self.consumed.set(true);
    }

    pub fn consumed(&self) -> bool {
        self.consumed.get()
    }
}

/// The paths of the files a reader let go over a node.
///
/// Separated on the wire by a NUL, which is the one byte no path on any of the three
/// desktops may contain. A newline would have been shorter to read and wrong: a file
/// called "notes\nfor tuesday" is legal on two of them, and splitting on newlines would
/// have turned one file into two.
#[derive(Clone, Debug, PartialEq)]
pub struct FileDrop {
    paths: Vec<String>,
}

impl FileDrop {
    /// Takes apart the one string the paths travelled in.
    ///
    /// Public because the separation is part of what this type promises, and a test that
    /// could not build one could only check it through a window.
    pub fn new(joined: &str) -> Self {
        Self {
            paths: joined
                .split('\0')
                .filter(|path| !path.is_empty())
                .map(str::to_owned)
                .collect(),
        }
    }

    /// Every path that arrived, in the order the platform gave them.
    pub fn paths(&self) -> &[String] {
        &self.paths
    }
}

/// A node's size motion came to rest: the size it settled at, in dp.
///
/// Delivered once for each change of size that runs to its end, after the last frame of
/// the run, so a screen can wait for a collapse to finish before it takes the child out.
/// A run that a newer target interrupts is not reported; the one that settles is. Under
/// reduced motion the size changes in one frame and this arrives in that frame.
#[derive(Clone, Copy, Debug, PartialEq)]
pub struct MotionFinished {
    pub width_dp: f32,
    pub height_dp: f32,
}

/// The visible item range the Renderer asks the Host to materialise.
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub struct RangeRequest {
    start: u32,
    count: u32,
    first_visible: u32,
    focused: Option<u32>,
}

impl RangeRequest {
    pub fn new(start: u32, count: u32, first_visible: u32, focused: Option<u32>) -> Self {
        Self {
            start,
            count,
            first_visible,
            focused,
        }
    }

    pub fn start(&self) -> usize {
        self.start as usize
    }

    pub fn count(&self) -> usize {
        self.count as usize
    }

    /// The first item in view.
    pub fn first_visible(&self) -> usize {
        self.first_visible as usize
    }

    /// The item the keyboard focus is in, if it is in one.
    pub fn focused(&self) -> Option<usize> {
        self.focused.map(|item| item as usize)
    }
}

/// Which kinds of pointer event a node subscribes to, as the bit mask the wire carries.
///
/// The bit of a kind is `1 << (tag - 1)`, so `Move` is 1 and `ContextMenu` is 128. A mask
/// of zero subscribes to nothing, and a node with no subscription gets no pointer input
/// at all, which is what keeps a screen of plain containers free of it.
#[derive(Clone, Copy, Debug, Default, Eq, PartialEq)]
pub struct PointerKinds(pub u32);

impl PointerKinds {
    pub const NONE: Self = Self(0);
    pub const MOVE: Self = Self::of(crate::schema::PointerKind::Move);
    pub const ENTER: Self = Self::of(crate::schema::PointerKind::Enter);
    pub const LEAVE: Self = Self::of(crate::schema::PointerKind::Leave);
    pub const DOWN: Self = Self::of(crate::schema::PointerKind::Down);
    pub const UP: Self = Self::of(crate::schema::PointerKind::Up);
    pub const CANCEL: Self = Self::of(crate::schema::PointerKind::Cancel);
    pub const WHEEL: Self = Self::of(crate::schema::PointerKind::Wheel);
    pub const CONTEXT_MENU: Self = Self::of(crate::schema::PointerKind::ContextMenu);
    /// Every kind.
    pub const ALL: Self = Self(0xff);

    /// The mask holding one kind.
    pub const fn of(kind: crate::schema::PointerKind) -> Self {
        Self(1 << (kind as u32 - 1))
    }

    /// This mask and `other` together.
    pub const fn union(self, other: Self) -> Self {
        Self(self.0 | other.0)
    }

    /// Whether `kind` is in the mask.
    pub const fn contains(self, kind: crate::schema::PointerKind) -> bool {
        self.0 & Self::of(kind).0 != 0
    }

    pub const fn bits(self) -> u32 {
        self.0
    }
}

impl std::ops::BitOr for PointerKinds {
    type Output = Self;

    fn bitor(self, other: Self) -> Self {
        self.union(other)
    }
}

/// The bit of each mouse button in `buttons` and `button`: the same numbers as the DOM's
/// `buttons` and Compose's `PointerButtons`.
pub mod pointer_button {
    pub const PRIMARY: u32 = 1;
    pub const SECONDARY: u32 = 2;
    pub const TERTIARY: u32 = 4;
    pub const BACK: u32 = 8;
    pub const FORWARD: u32 = 16;
}

/// One pointer event handed to a handler, with its consumption state shared with the
/// Host boundary like [`KeyEvent`]'s.
///
/// Calling [`PointerEvent::consume`] keeps the event from reaching an ancestor's handler
/// and from doing what the Renderer would otherwise do with it: a consumed `Wheel` does not
/// scroll, a consumed `ContextMenu` shows no menu.
#[derive(Clone, Debug)]
pub struct PointerEvent {
    kind: crate::schema::PointerKind,
    pointer_id: u32,
    pointer_type: crate::schema::PointerType,
    x: f32,
    y: f32,
    buttons: u32,
    button: u32,
    modifiers: u32,
    click_count: u32,
    delta_x: f32,
    delta_y: f32,
    delta_mode: crate::schema::WheelDeltaMode,
    timestamp_nanos: u64,
    consumed: Rc<Cell<bool>>,
}

impl PointerEvent {
    #[allow(clippy::too_many_arguments)]
    pub fn new(
        kind: crate::schema::PointerKind,
        pointer_id: u32,
        pointer_type: crate::schema::PointerType,
        x: f32,
        y: f32,
        buttons: u32,
        button: u32,
        modifiers: u32,
        click_count: u32,
        delta_x: f32,
        delta_y: f32,
        delta_mode: crate::schema::WheelDeltaMode,
        timestamp_nanos: u64,
    ) -> Self {
        Self {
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
            consumed: answer_cell(&FLAG_CELLS, false),
        }
    }

    pub fn kind(&self) -> crate::schema::PointerKind {
        self.kind
    }

    /// Names one finger, pen or mouse across its events. A mouse is 1.
    pub fn pointer_id(&self) -> u32 {
        self.pointer_id
    }

    pub fn pointer_type(&self) -> crate::schema::PointerType {
        self.pointer_type
    }

    /// Distance from the node's left edge, in dp. Outside the node while it holds a capture.
    pub fn x(&self) -> f32 {
        self.x
    }

    /// Distance from the node's top edge, in dp.
    pub fn y(&self) -> f32 {
        self.y
    }

    /// The buttons held now, as a mask of [`pointer_button`] bits.
    pub fn buttons(&self) -> u32 {
        self.buttons
    }

    /// The button that caused this `Down` or `Up`, and 0 for any other kind.
    pub fn button(&self) -> u32 {
        self.button
    }

    pub fn shift_key(&self) -> bool {
        self.modifiers & 1 != 0
    }

    pub fn ctrl_key(&self) -> bool {
        self.modifiers & 2 != 0
    }

    pub fn alt_key(&self) -> bool {
        self.modifiers & 4 != 0
    }

    pub fn meta_key(&self) -> bool {
        self.modifiers & 8 != 0
    }

    /// The modifier keys held, in the bits a key event carries.
    pub fn modifiers(&self) -> Modifiers {
        Modifiers::from_bits(self.modifiers)
    }

    /// Consecutive presses in the same place on a `Down` or `Up`: 1, 2, and so on.
    pub fn click_count(&self) -> u32 {
        self.click_count
    }

    /// Wheel travel, positive to the right. Zero for any other kind.
    pub fn delta_x(&self) -> f32 {
        self.delta_x
    }

    /// Wheel travel, positive downward.
    pub fn delta_y(&self) -> f32 {
        self.delta_y
    }

    pub fn delta_mode(&self) -> crate::schema::WheelDeltaMode {
        self.delta_mode
    }

    /// When the OS produced the input, on the monotonic clock `render_frame` also uses.
    pub fn timestamp_nanos(&self) -> u64 {
        self.timestamp_nanos
    }

    pub fn consume(&self) {
        self.consumed.set(true);
    }

    pub fn consumed(&self) -> bool {
        self.consumed.get()
    }
}

/// Which phases of a nested scroll a node subscribes to, as the bit mask the wire carries.
///
/// The bit of a phase is `1 << (phase - 1)`, so `PRE_SCROLL` is 1 and `SETTLED` is 16.
/// [`FLING_SCROLL`](NestedScrollKinds::FLING_SCROLL) is not a phase: without it the scroll
/// phases a fling produces (`source` [`Fling`](crate::NestedScrollSource::Fling)) are not
/// sent, so a handler that only cares about the finger is not called on every frame of a
/// fling. A mask of zero subscribes to nothing, and a node with no subscription gets no
/// nested scroll modifier at all.
#[derive(Clone, Copy, Debug, Default, Eq, PartialEq)]
pub struct NestedScrollKinds(pub u32);

impl NestedScrollKinds {
    pub const NONE: Self = Self(0);
    pub const PRE_SCROLL: Self = Self::of(crate::schema::NestedScrollPhase::PreScroll);
    pub const POST_SCROLL: Self = Self::of(crate::schema::NestedScrollPhase::PostScroll);
    pub const PRE_FLING: Self = Self::of(crate::schema::NestedScrollPhase::PreFling);
    pub const POST_FLING: Self = Self::of(crate::schema::NestedScrollPhase::PostFling);
    pub const SETTLED: Self = Self::of(crate::schema::NestedScrollPhase::Settled);
    /// Also send the scroll phases of a fling.
    pub const FLING_SCROLL: Self = Self(1 << 5);
    /// Every phase, and the scroll phases of a fling.
    pub const ALL: Self = Self(0x3f);

    /// The mask holding one phase.
    pub const fn of(phase: crate::schema::NestedScrollPhase) -> Self {
        Self(1 << (phase as u32 - 1))
    }

    /// This mask and `other` together.
    pub const fn union(self, other: Self) -> Self {
        Self(self.0 | other.0)
    }

    /// Whether `phase` is in the mask.
    pub const fn contains(self, phase: crate::schema::NestedScrollPhase) -> bool {
        self.0 & Self::of(phase).0 != 0
    }

    pub const fn bits(self) -> u32 {
        self.0
    }
}

impl std::ops::BitOr for NestedScrollKinds {
    type Output = Self;

    fn bitor(self, other: Self) -> Self {
        self.union(other)
    }
}

/// One step of a nested scroll handed to a handler: what is left to scroll or fling, and
/// what the nodes inside already took.
///
/// Lengths are physical pixels, and velocities physical pixels a second, signed the way
/// Compose signs them: positive is the content moving down or right, so a finger dragged
/// down past the top of a column leaves a positive `available().1` in `PostScroll`.
///
/// The handler says how much it takes with [`consume`](NestedScroll::consume). What it takes
/// is gone before the scroll is applied: in `PreScroll` the children get the rest, in
/// `PostScroll` the platform's overscroll effect does. The Renderer cuts the answer to what
/// was available on each axis, so taking too much, or the wrong way, takes everything or
/// nothing rather than failing.
///
/// The answer belongs to this event alone. The Host reads it when the handler returns, so
/// consuming a kept event later changes nothing the Renderer sees. Its cell comes from a
/// small per-thread pool and goes back once every copy of the event is dropped, which is
/// what lets a stream of scroll steps run without allocating.
#[derive(Clone, Debug)]
pub struct NestedScroll {
    phase: crate::schema::NestedScrollPhase,
    source: crate::schema::NestedScrollSource,
    pointer_type: crate::schema::NestedScrollPointer,
    available: (f32, f32),
    consumed_by_children: (f32, f32),
    answer: Rc<Cell<(f32, f32)>>,
}

impl NestedScroll {
    pub fn new(
        phase: crate::schema::NestedScrollPhase,
        source: crate::schema::NestedScrollSource,
        pointer_type: crate::schema::NestedScrollPointer,
        available: (f32, f32),
        consumed_by_children: (f32, f32),
    ) -> Self {
        let answer = answer_cell(&NESTED_SCROLL_CELLS, (0.0, 0.0));
        Self {
            phase,
            source,
            pointer_type,
            available,
            consumed_by_children,
            answer,
        }
    }

    pub fn phase(&self) -> crate::schema::NestedScrollPhase {
        self.phase
    }

    /// Whether a finger, a wheel or a fling produced the step.
    pub fn source(&self) -> crate::schema::NestedScrollSource {
        self.source
    }

    /// The input that started the gesture. A fling and its `Settled` carry the input the
    /// finger or wheel was.
    pub fn pointer_type(&self) -> crate::schema::NestedScrollPointer {
        self.pointer_type
    }

    /// What is left for this node, in physical pixels (or pixels a second in a fling phase).
    pub fn available(&self) -> (f32, f32) {
        self.available
    }

    /// What the scroll containers and subscribed nodes inside already took. Zero except in
    /// `PostScroll` and `PostFling`.
    pub fn consumed_by_children(&self) -> (f32, f32) {
        self.consumed_by_children
    }

    /// [`available`](NestedScroll::available) in layout dp: the dp widgets are laid out and
    /// scrolled in, at the density and zoom of the window the handler's node is in. Unlike a
    /// scroll offset it keeps its sign.
    pub fn available_dp(&self) -> (f32, f32) {
        let px_per_dp = crate::ui::widgets::layout_px_per_dp_in(0) as f32;
        (self.available.0 / px_per_dp, self.available.1 / px_per_dp)
    }

    /// Takes `x` and `y` physical pixels (or pixels a second) of what was available. A later
    /// call replaces an earlier one.
    pub fn consume(&self, x: f32, y: f32) {
        self.answer.set((x, y));
    }

    /// [`consume`](NestedScroll::consume) in layout dp, at the same density
    /// [`available_dp`](NestedScroll::available_dp) divides by.
    pub fn consume_dp(&self, x: f32, y: f32) {
        let px_per_dp = crate::ui::widgets::layout_px_per_dp_in(0) as f32;
        self.consume(x * px_per_dp, y * px_per_dp);
    }

    /// Takes everything that was available.
    pub fn consume_all(&self) {
        self.consume(self.available.0, self.available.1);
    }

    /// What the handler took, in physical pixels: zero when it took nothing.
    pub fn consumed(&self) -> (f32, f32) {
        self.answer.get()
    }
}
