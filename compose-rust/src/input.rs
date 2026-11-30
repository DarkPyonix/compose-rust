//! What an event hands its handler, for the events whose payload is more than a value.
//!
//! These are the Host's types rather than an authoring layer's, because what they hold is
//! decided by the wire: a key press and whether it was consumed, the paths a drop
//! carried, the range a list asked for. Every runtime hands the same ones over.

use crate::Key;
use std::cell::Cell;
use std::rc::Rc;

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
            consumed: Rc::new(Cell::new(false)),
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
            consumed: Rc::new(Cell::new(false)),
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
}

impl RangeRequest {
    pub fn new(start: u32, count: u32) -> Self {
        Self { start, count }
    }

    pub fn start(&self) -> usize {
        self.start as usize
    }

    pub fn count(&self) -> usize {
        self.count as usize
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
            consumed: Rc::new(Cell::new(false)),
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
