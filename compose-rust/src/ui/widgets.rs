//! What each widget writes: one description per widget in the schema.
//!
//! This is the inside of the widget functions in `functions`, and none of it is public
//! apart from `ScrollState`. Each description is made by a function with the widget's
//! name that takes what the widget cannot do without, and its methods set the rest. It is
//! composed when it is dropped, or at once by `content` for a widget that has children.
//! The public function of the same name fills one in from its parameters.
//!
//! Every attribute list below is the `rsx!` widget's, in its order, with its defaults. A
//! difference would be a widget that draws differently depending on which API wrote it.

#![allow(non_snake_case)]

use super::{
    Attrs, Modifier, Mods, dp_or_zero, emit, optional_text, paint_or_zero, push_modifiers,
    role_or_zero, widget_key,
};
use crate::asset::AssetId;
use crate::drawing::DrawList;
use crate::font_features::FontFeature;
use crate::fonts::FontRefs;
use crate::runtime::composer::{EventCallback, OwnedAttr};
use crate::schema::{
    Alignment, Arrangement, ButtonKind, ButtonVariant, ColorRole, CompactNavigation, ContentScale,
    HorizontalAlignment, IconRole, ImagePlayback, OverflowWrap, Paint, PopoverAlign,
    PopoverPlacement, ScrollbarWidth, SheetDetents, SheetPresentation, SlotRole, Snap, SpaceRole,
    TextAlign, TextOverflow, TypeRole, VerticalAlignment, WidgetKind, WordBreak,
};
use crate::spans::TextSpans;
use crate::{
    BackRequested, FileDrop, KeyEvent, MotionFinished, NestedScroll, NestedScrollKinds,
    PointerEvent, PointerKinds, TextInput,
};
use std::cell::RefCell;
use std::rc::Rc;

/// The empty handler every listener has until one is given. The `rsx!` widgets write
/// their listeners whether or not a handler was supplied, so these do too.
fn unit(handler: Option<Box<dyn FnMut()>>) -> EventCallback {
    match handler {
        Some(handler) => EventCallback::Unit(Rc::new(RefCell::new(handler))),
        None => EventCallback::Unit(Rc::new(RefCell::new(|| {}))),
    }
}

fn text_handler(handler: Option<Box<dyn FnMut(String)>>) -> EventCallback {
    match handler {
        Some(handler) => EventCallback::Text(Rc::new(RefCell::new(handler))),
        None => EventCallback::Text(Rc::new(RefCell::new(|_: String| {}))),
    }
}

fn value_handler(handler: Option<Box<dyn FnMut(f64)>>) -> EventCallback {
    match handler {
        Some(handler) => EventCallback::Value(Rc::new(RefCell::new(handler))),
        None => EventCallback::Value(Rc::new(RefCell::new(|_: f64| {}))),
    }
}

/// A node's subscription to pointer input: the kinds it wants and the handler that gets
/// them. A node without one has no pointer input at all.
struct PointerSubscription {
    kinds: PointerKinds,
    handler: Box<dyn FnMut(PointerEvent)>,
}

/// Writes a subscription as the two things the wire needs: the handler, and the mask. A
/// subscription of no kinds writes neither, so it is not a subscription.
fn pointer_input(
    subscription: Option<PointerSubscription>,
    attrs: &mut Attrs,
    listeners: &mut Vec<(&'static str, EventCallback)>,
) {
    let Some(subscription) = subscription else {
        return;
    };
    if subscription.kinds == PointerKinds::NONE {
        return;
    }
    attrs.push((
        "pointer_kinds",
        OwnedAttr::Int(i64::from(subscription.kinds.bits())),
    ));
    listeners.push((
        "onpointer",
        EventCallback::Pointer(Rc::new(RefCell::new(subscription.handler))),
    ));
}

/// What a node says about windows that is not a window's own: the key it is torn
/// off under, and the handler for a dragged window passing over it.
struct TearOff {
    key: Option<String>,
    drag_over: Option<Box<dyn FnMut(crate::windows::WindowDragOver)>>,
}

/// Writes a node's tear-off key and drag-over handler as what the wire needs. A node with
/// neither writes nothing.
fn tear_off_input(
    tear_off: Option<TearOff>,
    attrs: &mut Attrs,
    listeners: &mut Vec<(&'static str, EventCallback)>,
) {
    let Some(tear_off) = tear_off else {
        return;
    };
    if let Some(key) = tear_off.key {
        attrs.push(("tear_off_key", OwnedAttr::Text(key)));
    }
    if let Some(mut handler) = tear_off.drag_over {
        listeners.push((
            "onwindowdragover",
            EventCallback::Window(Rc::new(RefCell::new(
                move |event: crate::windows::WindowEvent| {
                    if let crate::windows::WindowEvent::DragOver { kind, window, x, y } = event {
                        handler(crate::windows::WindowDragOver { kind, window, x, y });
                    }
                },
            ))),
        ));
    }
}

/// Adds `tear_off_key` and `on_window_drag_over` to a builder that has a `tear_off` field.
macro_rules! tear_off {
    ($name:ident) => {
        impl $name {
            /// Lets the user pull this node out into a window of its own, named by `key`:
            /// the `RestoreKey` of the window that results.
            pub(crate) fn tear_off_key(mut self, key: impl Into<String>) -> Self {
                self.tear_off
                    .get_or_insert_with(|| TearOff {
                        key: None,
                        drag_over: None,
                    })
                    .key = Some(key.into());
                self
            }

            /// Hears a dragged window pass over this node: where a tab row shows the place
            /// a dropped tab would go.
            pub(crate) fn on_window_drag_over(
                mut self,
                handler: impl FnMut(crate::windows::WindowDragOver) + 'static,
            ) -> Self {
                self.tear_off
                    .get_or_insert_with(|| TearOff {
                        key: None,
                        drag_over: None,
                    })
                    .drag_over = Some(std::boxed::Box::new(handler));
                self
            }

            /// Makes this node take text from the platform's input method while it has
            /// focus, and hears what it gives: compositions starting, changing and ending,
            /// and text committed without one. For a node that draws its own text, such as
            /// a terminal. A key the node's key-down handler consumes never reaches the
            /// input method. A Host that consumes keys carrying text therefore keeps the
            /// input method from composing them: leave text keys unconsumed and take their
            /// text here. The key that opens a composition reaches the key-down handler
            /// first; once a composition is open, its keys stay with the input method.
            /// Only `Box`, `Column` and `Row` take it.
            pub(crate) fn on_text_input(
                mut self,
                handler: impl FnMut(TextInput) + 'static,
            ) -> Self {
                self.focus_and_keys.on_text_input = Some(std::boxed::Box::new(handler));
                self
            }

            /// Where this node draws its caret, as `[x, y, width, height]` in dp from its
            /// top left. The input method opens its candidate window there; without it the
            /// node's own rectangle is used.
            pub(crate) fn text_input_caret(mut self, caret: [f32; 4]) -> Self {
                self.focus_and_keys.text_input_caret = Some(caret);
                self
            }
        }
    };
}

/// Adds `on_pointer` to a builder that has a `pointer` field.
macro_rules! pointer_subscription {
    ($name:ident) => {
        impl $name {
            /// Subscribes the node to the kinds of pointer input in `kinds`. The handler runs
            /// on the same call as the input; calling `consume` on the event keeps it from
            /// the nearest subscribed ancestor and from the Renderer's own handling.
            ///
            /// A node that never calls this has no pointer input at all, and costs nothing.
            pub(crate) fn on_pointer(
                mut self,
                kinds: PointerKinds,
                handler: impl FnMut(PointerEvent) + 'static,
            ) -> Self {
                self.pointer = Some(PointerSubscription {
                    kinds,
                    handler: std::boxed::Box::new(handler),
                });
                self
            }
        }
    };
}

/// A node's subscription to the nested scroll inside it: the phases it wants and the handler
/// that answers them. A node without one gets no nested scroll modifier at all.
pub(crate) struct NestedScrollSubscription {
    kinds: NestedScrollKinds,
    handler: Box<dyn FnMut(NestedScroll)>,
}

impl NestedScrollSubscription {
    pub(crate) fn new(
        kinds: NestedScrollKinds,
        handler: impl FnMut(NestedScroll) + 'static,
    ) -> Self {
        Self {
            kinds,
            handler: std::boxed::Box::new(handler),
        }
    }
}

/// Writes a nested scroll subscription as the handler and the mask the wire needs. A
/// subscription of no phases writes neither, so it is not a subscription.
pub(crate) fn nested_scroll_input(
    subscription: Option<NestedScrollSubscription>,
    attrs: &mut Attrs,
    listeners: &mut Vec<(&'static str, EventCallback)>,
) {
    let Some(subscription) = subscription else {
        return;
    };
    if subscription.kinds == NestedScrollKinds::NONE {
        return;
    }
    attrs.push((
        "nested_scroll_kinds",
        OwnedAttr::Int(i64::from(subscription.kinds.bits())),
    ));
    listeners.push((
        "onnestedscroll",
        EventCallback::NestedScroll(Rc::new(RefCell::new(subscription.handler))),
    ));
}

/// Adds `on_nested_scroll` to a builder that has a `nested_scroll` field.
macro_rules! nested_scroll_subscription {
    ($name:ident) => {
        impl $name {
            /// Subscribes the node to the phases in `kinds` of every scroll inside it, its
            /// own included when it scrolls. The handler runs on the same call as the step
            /// and answers with `consume`: what it takes is gone before the step is applied.
            ///
            /// A node that never calls this gets no nested scroll modifier, and costs nothing.
            pub(crate) fn on_nested_scroll(
                mut self,
                kinds: NestedScrollKinds,
                handler: impl FnMut(NestedScroll) + 'static,
            ) -> Self {
                self.nested_scroll = Some(NestedScrollSubscription::new(kinds, handler));
                self
            }
        }
    };
}

/// Writes a container's click handler as the listener the wire needs. A container that was
/// given none has no `OnClick` at all, so it is not a control: it takes no focus, no key and
/// no pointer press, and says nothing to assistive technology.
fn click_input(
    on_click: Option<Box<dyn FnMut()>>,
    listeners: &mut Vec<(&'static str, EventCallback)>,
) {
    if let Some(handler) = on_click {
        listeners.push(("onclick", unit(Some(handler))));
    }
}

/// Adds `on_click` to a builder that has an `on_click` field.
macro_rules! click_handler {
    ($name:ident) => {
        impl $name {
            /// Makes the container a button. The Renderer gives it keyboard focus, runs
            /// the handler on a click and on Enter or Space, announces it to assistive
            /// technology as a button, and shows hover, pressed and focus state.
            ///
            /// A container that never calls this is not a control and costs nothing.
            pub(crate) fn on_click(mut self, handler: impl FnMut() + 'static) -> Self {
                self.on_click = Some(std::boxed::Box::new(handler));
                self
            }
        }
    };
}

/// Optional focus and key handlers on a node. A node that registers none of these
/// emits no focus or key listener property on the wire.
#[derive(Default)]
struct FocusAndKeyHandlers {
    on_focus_gained: Option<Box<dyn FnMut()>>,
    on_focus_lost: Option<Box<dyn FnMut()>>,
    on_key_down: Option<Box<dyn FnMut(KeyEvent)>>,
    on_key_up: Option<Box<dyn FnMut(KeyEvent)>>,
    on_motion_finished: Option<Box<dyn FnMut(MotionFinished)>>,
    on_back_requested: Option<Box<dyn FnMut(BackRequested)>>,
    on_text_input: Option<Box<dyn FnMut(TextInput)>>,
    text_input_caret: Option<[f32; 4]>,
    focus_handle: Option<super::FocusHandle>,
}

/// Writes where a node that takes text input draws its caret, four `f32` in dp. A node
/// that was given none writes nothing.
fn text_input_caret_attr(caret: Option<[f32; 4]>, attrs: &mut Attrs) {
    if let Some(caret) = caret {
        let mut bytes = Vec::with_capacity(16);
        for value in caret {
            bytes.extend_from_slice(&value.to_le_bytes());
        }
        attrs.push(("text_input_caret", OwnedAttr::Bytes(bytes)));
    }
}

/// Writes a text input handler as the listener the wire needs. A node that was given none
/// has no `OnTextInput` at all, and the Renderer opens no input session for it.
fn text_input(
    handler: Option<Box<dyn FnMut(TextInput)>>,
    listeners: &mut Vec<(&'static str, EventCallback)>,
) {
    if let Some(handler) = handler {
        listeners.push((
            "ontextinput",
            EventCallback::TextInput(Rc::new(RefCell::new(handler))),
        ));
    }
}

/// Writes a back handler as the listener the wire needs. A node that was given none has no
/// `OnBackRequested` at all, and a window with no such node leaves back to the platform.
fn back_input(
    handler: Option<Box<dyn FnMut(BackRequested)>>,
    listeners: &mut Vec<(&'static str, EventCallback)>,
) {
    if let Some(handler) = handler {
        listeners.push((
            "onbackrequested",
            EventCallback::Back(Rc::new(RefCell::new(handler))),
        ));
    }
}

/// Writes a motion handler as the listener the wire needs. A node that was given none has
/// no `OnMotionFinished` at all, and the Renderer attaches nothing to its size motion.
pub(super) fn motion_input(
    handler: Option<Box<dyn FnMut(MotionFinished)>>,
    listeners: &mut Vec<(&'static str, EventCallback)>,
) {
    if let Some(handler) = handler {
        listeners.push((
            "onmotionfinished",
            EventCallback::Motion(Rc::new(RefCell::new(handler))),
        ));
    }
}

/// A widget's own listeners with its motion handler after them, if it was given one.
fn with_motion(
    mut listeners: Vec<(&'static str, EventCallback)>,
    handler: Option<Box<dyn FnMut(MotionFinished)>>,
) -> Vec<(&'static str, EventCallback)> {
    motion_input(handler, &mut listeners);
    listeners
}

/// Adds `on_motion_finished` to a builder that has an `on_motion_finished` field. The
/// containers that take focus and key handlers get theirs from `focus_and_key_handlers`.
macro_rules! motion_handler {
    ($name:ident $(<$lifetime:lifetime>)?) => {
        impl$(<$lifetime>)? $name$(<$lifetime>)? {
            /// Runs once when this node's size motion comes to rest, with the size it settled
            /// at in dp. The node needs `Modifier::motion` for its size to move; without it
            /// nothing is reported. A run interrupted by a newer size is not reported, only
            /// the one that settles, and under reduced motion it arrives in the frame the
            /// size changes in.
            pub(crate) fn on_motion_finished(
                mut self,
                handler: impl FnMut(MotionFinished) + 'static,
            ) -> Self {
                self.on_motion_finished = Some(std::boxed::Box::new(handler));
                self
            }
        }
    };
}

/// Turns the handlers into listeners and binds the focus handle, if there is one, to the
/// node the widget is about to emit, so it is called right before that `emit`.
fn focus_and_key_input(
    mut handlers: FocusAndKeyHandlers,
    listeners: &mut Vec<(&'static str, EventCallback)>,
) {
    super::focus::bind_focus_handle(handlers.focus_handle.take());
    if let Some(handler) = handlers.on_focus_gained.take() {
        listeners.push(("onfocusgained", unit(Some(handler))));
    }
    if let Some(handler) = handlers.on_focus_lost.take() {
        listeners.push(("onfocuslost", unit(Some(handler))));
    }
    if let Some(handler) = handlers.on_key_down.take() {
        listeners.push((
            "onkeydown",
            EventCallback::Key(Rc::new(RefCell::new(handler))),
        ));
    }
    if let Some(handler) = handlers.on_key_up.take() {
        listeners.push((
            "onkeyup",
            EventCallback::Key(Rc::new(RefCell::new(handler))),
        ));
    }
    motion_input(handlers.on_motion_finished.take(), listeners);
    back_input(handlers.on_back_requested.take(), listeners);
    text_input(handlers.on_text_input.take(), listeners);
}

macro_rules! focus_and_key_handlers {
    ($name:ident) => {
        impl $name {
            /// Runs when this node or a descendant inside it gains keyboard focus.
            pub(crate) fn on_focus_gained(mut self, handler: impl FnMut() + 'static) -> Self {
                self.focus_and_keys.on_focus_gained = Some(std::boxed::Box::new(handler));
                self
            }

            /// Runs when this node and its descendants lose keyboard focus.
            pub(crate) fn on_focus_lost(mut self, handler: impl FnMut() + 'static) -> Self {
                self.focus_and_keys.on_focus_lost = Some(std::boxed::Box::new(handler));
                self
            }

            /// Sees each key pressed while this node or a descendant inside it holds focus;
            /// calling `consume` on the event keeps the Renderer from acting on it.
            pub(crate) fn on_key_down(mut self, handler: impl FnMut(KeyEvent) + 'static) -> Self {
                self.focus_and_keys.on_key_down = Some(std::boxed::Box::new(handler));
                self
            }

            /// Sees each key released while this node or a descendant inside it holds focus.
            pub(crate) fn on_key_up(mut self, handler: impl FnMut(KeyEvent) + 'static) -> Self {
                self.focus_and_keys.on_key_up = Some(std::boxed::Box::new(handler));
                self
            }

            /// Binds `handle` to this node, so `handle.request()` puts keyboard focus here.
            pub(crate) fn focus_handle(mut self, handle: &super::FocusHandle) -> Self {
                self.focus_and_keys.focus_handle = Some(handle.clone());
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
                self.focus_and_keys.on_motion_finished = Some(std::boxed::Box::new(handler));
                self
            }

            /// Hears a request to go back that no open overlay and no focused control took:
            /// Android's back, Escape, a mouse's back button or an iOS edge swipe. The
            /// innermost node with a handler hears it first; calling `consume` on the event
            /// ends it there, and leaving it passes it to the next handler out and then to
            /// the platform.
            pub(crate) fn on_back_requested(
                mut self,
                handler: impl FnMut(BackRequested) + 'static,
            ) -> Self {
                self.focus_and_keys.on_back_requested = Some(std::boxed::Box::new(handler));
                self
            }
        }
    };
}

/// Composes the description when the statement it was written in ends.
macro_rules! composed_on_drop {
    ($name:ident $(<$lifetime:lifetime>)?) => {
        impl$(<$lifetime>)? Drop for $name$(<$lifetime>)? {
            fn drop(&mut self) {
                // A panic is already unwinding the composition, and composing on the way
                // out would only risk a second one.
                if !self.done && !std::thread::panicking() {
                    self.done = true;
                    self.compose(|| {});
                }
            }
        }

        impl$(<$lifetime>)? $name$(<$lifetime>)? {
            /// What sits around it. Compose's `modifier` parameter.
            pub(crate) fn modifier(mut self, modifier: Modifier) -> Self {
                self.modifier = modifier;
                self
            }
        }
    };
}

/// A container's `content`: composes it now, with these children.
macro_rules! container {
    ($name:ident $(<$lifetime:lifetime>)?) => {
        composed_on_drop!($name $(<$lifetime>)?);

        impl$(<$lifetime>)? $name$(<$lifetime>)? {
            /// Composes this widget with `content` as its children.
            pub(crate) fn content(mut self, content: impl FnOnce()) {
                self.done = true;
                self.compose(content);
            }
        }
    };
}

// ----- layout ---------------------------------------------------------------------------

/// The properties a linear layout takes.
#[derive(Default)]
struct Linear {
    arrangement: Option<Arrangement>,
    spacing: Option<f32>,
    space_role: Option<SpaceRole>,
    alignment: Option<Alignment>,
    intrinsic_size: Option<bool>,
    radio_group: bool,
}

impl Linear {
    fn push(&self, attrs: &mut Attrs) {
        attrs.push(("arrangement", role_or_zero(self.arrangement)));
        attrs.push(("spacing", dp_or_zero(self.spacing)));
        attrs.push(("space_role", role_or_zero(self.space_role)));
        attrs.push(("alignment", role_or_zero(self.alignment)));
        if let Some(intrinsic) = self.intrinsic_size {
            attrs.push(("collapsible", OwnedAttr::Bool(intrinsic)));
        }
        // Written only for a group, so a plain layout sends what it always did.
        if self.radio_group {
            attrs.push(("radio_group", OwnedAttr::Bool(true)));
        }
    }
}

macro_rules! linear {
    ($name:ident, $widget:ident, $key:literal) => {
        #[doc = concat!("A `", stringify!($widget), "` and its builder.")]
        pub(crate) struct $name {
            modifier: Modifier,
            linear: Linear,
            pointer: Option<PointerSubscription>,
            nested_scroll: Option<NestedScrollSubscription>,
            on_click: Option<Box<dyn FnMut()>>,
            focus_and_keys: FocusAndKeyHandlers,
            tear_off: Option<TearOff>,
            done: bool,
        }

        #[doc = concat!("Lays its children out one after another. Compose's `", stringify!($widget), "`.")]
        pub(crate) fn $widget() -> $name {
            $name {
                modifier: Modifier::new(),
                linear: Linear::default(),
                pointer: None,
                nested_scroll: None,
                on_click: None,
                focus_and_keys: FocusAndKeyHandlers::default(),
                tear_off: None,
                done: false,
            }
        }

        impl $name {
            /// How the children share the main axis.
            pub(crate) fn arrangement(mut self, arrangement: Arrangement) -> Self {
                self.linear.arrangement = Some(arrangement);
                self
            }

            /// A literal gap between children, in dp.
            pub(crate) fn spacing(mut self, dp: f32) -> Self {
                self.linear.spacing = Some(dp);
                self
            }

            /// A gap from the design system's spacing ladder.
            pub(crate) fn space_role(mut self, role: SpaceRole) -> Self {
                self.linear.space_role = Some(role);
                self
            }

            /// Where the children sit on the cross axis.
            pub(crate) fn alignment(mut self, alignment: Alignment) -> Self {
                self.linear.alignment = Some(alignment);
                self
            }

            /// Sizes the cross axis to the tallest child in a `Row` or the widest child in
            /// a `Column`, so children with `fill_max_height` or `fill_max_width` match the
            /// largest sibling without an explicit container size.
            pub(crate) fn intrinsic_size(mut self, enabled: bool) -> Self {
                self.linear.intrinsic_size = Some(enabled);
                self
            }

            /// Makes this layout a group of the `RadioButton`s inside it.
            ///
            /// The group is one stop for Tab: the selected button, or the first when none
            /// is. The arrow keys move focus to the next or the previous button, wrapping
            /// at the ends, and each move sends that button's `on_change(true)` once, the
            /// same report a click sends. Which button is selected is still the
            /// application's to decide. Assistive technology hears the layout as a radio
            /// group.
            pub(crate) fn radio_group(mut self, enabled: bool) -> Self {
                self.linear.radio_group = enabled;
                self
            }

            fn compose(&mut self, content: impl FnOnce()) {
                let modifier = std::mem::take(&mut self.modifier);
                let linear = std::mem::take(&mut self.linear);
                let pointer = self.pointer.take();
                let tear_off = self.tear_off.take();
                let mut listeners = Vec::new();
                let mut subscription = Attrs::new();
                pointer_input(pointer, &mut subscription, &mut listeners);
                nested_scroll_input(self.nested_scroll.take(), &mut subscription, &mut listeners);
                click_input(self.on_click.take(), &mut listeners);
                text_input_caret_attr(self.focus_and_keys.text_input_caret.take(), &mut subscription);
                focus_and_key_input(std::mem::take(&mut self.focus_and_keys), &mut listeners);
                tear_off_input(tear_off, &mut subscription, &mut listeners);
                emit(
                    widget_key($key),
                    WidgetKind::$widget,
                    |attrs| {
                        push_modifiers(&modifier, Mods::Container, attrs);
                        linear.push(attrs);
                        attrs.append(&mut subscription);
                    },
                    listeners,
                    content,
                );
            }
        }

        container!($name);
        pointer_subscription!($name);
        nested_scroll_subscription!($name);
        click_handler!($name);
        focus_and_key_handlers!($name);
        tear_off!($name);
    };
}

linear!(ColumnScope, Column, "compose_rust::ui::Column");
linear!(RowScope, Row, "compose_rust::ui::Row");

/// A `FlowRow` and its builder.
pub(crate) struct FlowRowScope {
    modifier: Modifier,
    horizontal_spacing: Option<f32>,
    vertical_spacing: Option<f32>,
    horizontal_alignment: Option<HorizontalAlignment>,
    vertical_alignment: Option<VerticalAlignment>,
    max_items_in_each_row: Option<u32>,
    on_motion_finished: Option<Box<dyn FnMut(MotionFinished)>>,
    done: bool,
}

/// Lays its children out on a line and starts a new line when the next child does not fit
/// in what is left of it. Each child is measured at its own width, so a line breaks where
/// the text really ends rather than where an estimate put it. A child wider than the whole
/// line has the line to itself and is measured at the line's width. Compose's `FlowRow`.
pub(crate) fn FlowRow() -> FlowRowScope {
    FlowRowScope {
        modifier: Modifier::new(),
        horizontal_spacing: None,
        vertical_spacing: None,
        horizontal_alignment: None,
        vertical_alignment: None,
        max_items_in_each_row: None,
        on_motion_finished: None,
        done: false,
    }
}

impl FlowRowScope {
    /// The gap between two children on the same line, in dp.
    pub(crate) fn horizontal_spacing(mut self, dp: f32) -> Self {
        self.horizontal_spacing = Some(dp);
        self
    }

    /// The gap between two lines, in dp.
    pub(crate) fn vertical_spacing(mut self, dp: f32) -> Self {
        self.vertical_spacing = Some(dp);
        self
    }

    /// Where the children of a line sit along it when they do not fill it. `Start` when
    /// not set.
    pub(crate) fn horizontal_alignment(mut self, alignment: HorizontalAlignment) -> Self {
        self.horizontal_alignment = Some(alignment);
        self
    }

    /// Where a child sits inside the height of its line. `Top` when not set.
    pub(crate) fn vertical_alignment(mut self, alignment: VerticalAlignment) -> Self {
        self.vertical_alignment = Some(alignment);
        self
    }

    /// The most children one line holds, even when more would fit. No limit when not set.
    pub(crate) fn max_items_in_each_row(mut self, count: u32) -> Self {
        self.max_items_in_each_row = Some(count);
        self
    }

    fn compose(&mut self, content: impl FnOnce()) {
        let modifier = std::mem::take(&mut self.modifier);
        let (horizontal_spacing, vertical_spacing) =
            (self.horizontal_spacing, self.vertical_spacing);
        let (horizontal_alignment, vertical_alignment) =
            (self.horizontal_alignment, self.vertical_alignment);
        let max_items = self.max_items_in_each_row;
        let motion = self.on_motion_finished.take();
        emit(
            widget_key("compose_rust::ui::FlowRow"),
            WidgetKind::FlowRow,
            |attrs| {
                push_modifiers(&modifier, Mods::Container, attrs);
                // Only what was set is written: an absent property is the Renderer's
                // default, and a zero gap or tag would say nothing an absent one does not.
                if let Some(dp) = horizontal_spacing {
                    attrs.push(("horizontal_spacing", dp_or_zero(Some(dp))));
                }
                if let Some(dp) = vertical_spacing {
                    attrs.push(("vertical_spacing", dp_or_zero(Some(dp))));
                }
                if let Some(alignment) = horizontal_alignment {
                    attrs.push(("horizontal_alignment", role_or_zero(Some(alignment))));
                }
                if let Some(alignment) = vertical_alignment {
                    attrs.push(("vertical_alignment", role_or_zero(Some(alignment))));
                }
                if let Some(count) = max_items {
                    attrs.push(("max_items_in_each_row", OwnedAttr::Int(i64::from(count))));
                }
            },
            with_motion(Vec::new(), motion),
            content,
        );
    }
}

container!(FlowRowScope);
motion_handler!(FlowRowScope);

/// A `Box` and its builder. Named apart from `std::boxed::Box`, which a glob import of
/// this module would otherwise hide.
pub(crate) struct ComposeBox {
    modifier: Modifier,
    alignment: Option<Alignment>,
    pointer: Option<PointerSubscription>,
    nested_scroll: Option<NestedScrollSubscription>,
    on_click: Option<Box<dyn FnMut()>>,
    focus_and_keys: FocusAndKeyHandlers,
    tear_off: Option<TearOff>,
    done: bool,
}

/// Stacks its children on top of each other. Compose's `Box`.
pub(crate) fn Box() -> ComposeBox {
    ComposeBox {
        modifier: Modifier::new(),
        alignment: None,
        pointer: None,
        nested_scroll: None,
        on_click: None,
        focus_and_keys: FocusAndKeyHandlers::default(),
        tear_off: None,
        done: false,
    }
}

impl ComposeBox {
    /// Where the children sit inside it.
    pub(crate) fn alignment(mut self, alignment: Alignment) -> Self {
        self.alignment = Some(alignment);
        self
    }

    fn compose(&mut self, content: impl FnOnce()) {
        let (modifier, alignment) = (std::mem::take(&mut self.modifier), self.alignment);
        let pointer = self.pointer.take();
        let tear_off = self.tear_off.take();
        let mut listeners = Vec::new();
        let mut subscription = Attrs::new();
        pointer_input(pointer, &mut subscription, &mut listeners);
        nested_scroll_input(self.nested_scroll.take(), &mut subscription, &mut listeners);
        click_input(self.on_click.take(), &mut listeners);
        text_input_caret_attr(
            self.focus_and_keys.text_input_caret.take(),
            &mut subscription,
        );
        focus_and_key_input(std::mem::take(&mut self.focus_and_keys), &mut listeners);
        tear_off_input(tear_off, &mut subscription, &mut listeners);
        emit(
            widget_key("compose_rust::ui::Box"),
            WidgetKind::Box,
            |attrs| {
                push_modifiers(&modifier, Mods::Container, attrs);
                attrs.push(("alignment", role_or_zero(alignment)));
                attrs.append(&mut subscription);
            },
            listeners,
            content,
        );
    }
}

container!(ComposeBox);
pointer_subscription!(ComposeBox);
nested_scroll_subscription!(ComposeBox);
click_handler!(ComposeBox);
focus_and_key_handlers!(ComposeBox);
tear_off!(ComposeBox);

/// A plain container with the standard Modifiers and nothing of its own.
macro_rules! plain_container {
    ($name:ident, $widget:ident, $mods:expr, $key:literal, $doc:literal) => {
        #[doc = concat!("A `", stringify!($widget), "` and its builder.")]
        pub(crate) struct $name {
            modifier: Modifier,
            pointer: Option<PointerSubscription>,
            nested_scroll: Option<NestedScrollSubscription>,
            on_click: Option<Box<dyn FnMut()>>,
            focus_and_keys: FocusAndKeyHandlers,
            done: bool,
        }

        #[doc = $doc]
        pub(crate) fn $widget() -> $name {
            $name {
                modifier: Modifier::new(),
                pointer: None,
                nested_scroll: None,
                on_click: None,
                focus_and_keys: FocusAndKeyHandlers::default(),
                done: false,
            }
        }

        impl $name {
            fn compose(&mut self, content: impl FnOnce()) {
                let modifier = std::mem::take(&mut self.modifier);
                let pointer = self.pointer.take();
                let mut listeners = Vec::new();
                let mut subscription = Attrs::new();
                pointer_input(pointer, &mut subscription, &mut listeners);
                nested_scroll_input(self.nested_scroll.take(), &mut subscription, &mut listeners);
                click_input(self.on_click.take(), &mut listeners);
                focus_and_key_input(std::mem::take(&mut self.focus_and_keys), &mut listeners);
                emit(
                    widget_key($key),
                    WidgetKind::$widget,
                    |attrs| {
                        push_modifiers(&modifier, $mods, attrs);
                        attrs.append(&mut subscription);
                    },
                    listeners,
                    content,
                );
            }
        }

        container!($name);
        pointer_subscription!($name);
        nested_scroll_subscription!($name);
        click_handler!($name);
        focus_and_key_handlers!($name);
    };
}

/// The scroll position of a [`ScrollColumn`](fn@crate::ui::ScrollColumn) or
/// [`ScrollRow`](fn@crate::ui::ScrollRow), and a handle to move it.
///
/// The Renderer owns the scroll physics and the scrollbar; this handle reads the current
/// offset, the maximum offset and the size of the viewport in dp as observable states, and
/// sends target scroll requests.
///
/// The three values come from the position the Renderer reports for the container, along
/// the axis it scrolls on: the height of a `ScrollColumn`, the width of a `ScrollRow`. The
/// report is in physical pixels and is turned into dp with the density and the application's
/// zoom level of the window the container is in, so a value read here is the same dp that
/// `scroll_to` takes. Before the first report all three are `0.0`.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct ScrollState {
    offset: crate::runtime::MutableState<f32>,
    max_offset: crate::runtime::MutableState<f32>,
    viewport: crate::runtime::MutableState<f32>,
    command: crate::runtime::MutableState<(i64, f32, bool)>,
}

impl Default for ScrollState {
    fn default() -> Self {
        Self::new()
    }
}

impl ScrollState {
    /// Creates a new scroll state starting at 0 dp.
    pub fn new() -> Self {
        Self {
            offset: crate::runtime::mutable_state_of(0.0),
            max_offset: crate::runtime::mutable_state_of(0.0),
            viewport: crate::runtime::mutable_state_of(0.0),
            command: crate::runtime::mutable_state_of((0, 0.0, false)),
        }
    }

    /// The current scroll offset in dp. A composable that reads this runs again when the
    /// user or a programmatic scroll moves the container.
    pub fn offset(&self) -> f32 {
        self.offset.get()
    }

    /// The furthest offset in dp the container can scroll to (`0.0` when the content fits
    /// inside the viewport). A composable that reads this runs again when the content or
    /// viewport size changes the scrollable distance.
    pub fn max_offset(&self) -> f32 {
        self.max_offset.get()
    }

    /// The size in dp of the visible part of the container along the axis it scrolls on:
    /// the height of a `ScrollColumn`, the width of a `ScrollRow`. `0.0` until the Renderer
    /// has reported where the container is. A composable that reads this runs again when
    /// the viewport is resized.
    ///
    /// It is what one page is, so a "scroll one page" control moves by it:
    ///
    /// ```ignore
    /// let page = state.clone();
    /// Button!("Next", move || page.animate_scroll_to(page.offset() + page.viewport_size()));
    /// ```
    pub fn viewport_size(&self) -> f32 {
        self.viewport.get()
    }

    /// Jumps to `dp` (clamped by the Renderer to `0.0..=max_offset`).
    pub fn scroll_to(&self, dp: f32) {
        let (revision, _, _) = self.command.get_untracked();
        self.command
            .set((revision.wrapping_add(1).max(1), dp.max(0.0), false));
    }

    /// Smoothly scrolls to `dp` (clamped by the Renderer to `0.0..=max_offset`).
    pub fn animate_scroll_to(&self, dp: f32) {
        let (revision, _, _) = self.command.get_untracked();
        self.command
            .set((revision.wrapping_add(1).max(1), dp.max(0.0), true));
    }
}

/// Remembers a [`ScrollState`] across recompositions. Compose's `rememberScrollState`.
pub fn remember_scroll_state() -> ScrollState {
    crate::runtime::remember(ScrollState::new)
}

/// A length from a `ScrollChanged` report, in physical pixels, as layout dp: the dp widgets
/// are laid out and scrolled in, which `ScrollState::scroll_to` takes.
///
/// One layout dp is the display scale times the application's zoom step (`1.2^level`), which
/// is the density the Renderer draws native widgets with. It is not the zoom's whole factor
/// `k`: `k` also carries the system text size, and the Renderer applies that to text alone
/// (as the font scale), so a dp of layout does not grow with it. Dividing by `k` would make
/// every offset shrink when the reader enlarges their text.
///
/// Read inside a handler, the density and zoom are those of the window the handler's node is
/// in. `None` for a value that is not a number; a value below zero is zero.
pub(crate) fn scroll_px_to_layout_dp(px: f64) -> Option<f32> {
    let px_per_dp = f64::from(crate::density::density()) * f64::from(crate::zoom::zoom().app());
    let dp = px / px_per_dp;
    dp.is_finite().then(|| dp.max(0.0) as f32)
}

/// How many physical pixels one layout dp covers in the window `window` (the id of its
/// `Window` node), the inverse of [`scroll_px_to_layout_dp`]: the display scale times the
/// application's zoom step. 0 is the application's only window, or whichever window the
/// caller is in.
pub(crate) fn layout_px_per_dp_in(window: u32) -> f64 {
    let (scale, zoom) = if window == 0 {
        (crate::density::density(), crate::zoom::zoom())
    } else {
        (
            crate::density::density_of(window),
            crate::zoom::zoom_of(window),
        )
    };
    f64::from(scale) * f64::from(zoom.app())
}

fn scroll_state_input(
    state: Option<ScrollState>,
    vertical: bool,
    attrs: &mut Attrs,
    listeners: &mut Vec<(&'static str, EventCallback)>,
) {
    let Some(state) = state else {
        return;
    };
    let (revision, target, animate) = state.command.get();
    if revision > 0 {
        attrs.push(("value", OwnedAttr::Float(f64::from(target))));
        attrs.push(("determinate", OwnedAttr::Bool(animate)));
        attrs.push(("count", OwnedAttr::Int(revision)));
    }
    let offset = state.offset;
    let max_offset = state.max_offset;
    let viewport = state.viewport;
    listeners.push((
        "onscrollchanged",
        EventCallback::Scroll(Rc::new(RefCell::new(
            move |report: crate::runtime::composer::ScrollReport| {
                let (along, furthest, visible) = if vertical {
                    (report.y_px, report.max_y_px, report.viewport_height_px)
                } else {
                    (report.x_px, report.max_x_px, report.viewport_width_px)
                };
                // A value that is not a number leaves what was there.
                if let Some(value) = scroll_px_to_layout_dp(along) {
                    offset.set(value);
                }
                if let Some(value) = scroll_px_to_layout_dp(furthest) {
                    max_offset.set(value);
                }
                if let Some(value) = scroll_px_to_layout_dp(visible) {
                    viewport.set(value);
                }
            },
        ))),
    ));
}

macro_rules! scroll_container {
    ($name:ident, $widget:ident, $vertical:literal, $key:literal, $doc:literal) => {
        #[doc = concat!("A `", stringify!($widget), "` and its builder.")]
        pub(crate) struct $name {
            modifier: Modifier,
            scroll_state: Option<ScrollState>,
            snap: Snap,
            scrollbar: ScrollbarWidth,
            pointer: Option<PointerSubscription>,
            nested_scroll: Option<NestedScrollSubscription>,
            on_click: Option<Box<dyn FnMut()>>,
            focus_and_keys: FocusAndKeyHandlers,
            done: bool,
        }

        #[doc = $doc]
        pub(crate) fn $widget() -> $name {
            $name {
                modifier: Modifier::new(),
                scroll_state: None,
                snap: Snap::None,
                scrollbar: ScrollbarWidth::Auto,
                pointer: None,
                nested_scroll: None,
                on_click: None,
                focus_and_keys: FocusAndKeyHandlers::default(),
                done: false,
            }
        }

        impl $name {
            /// Binds a [`ScrollState`] so the application can read `offset()`,
            /// `max_offset()` and `viewport_size()` or call `scroll_to` and
            /// `animate_scroll_to`.
            pub(crate) fn scroll_state(mut self, state: &ScrollState) -> Self {
                self.scroll_state = Some(state.clone());
                self
            }

            /// Where the content comes to rest once a drag or a fling ends.
            ///
            /// `Snap::None`, the default, stops wherever the user left it.
            /// `Snap::ItemStart` stops with the start edge of the nearest direct child on
            /// the start of the visible area, like CSS `scroll-snap-align: start`. The
            /// Renderer runs the snap, so it follows the platform's fling physics.
            pub(crate) fn snap(mut self, snap: Snap) -> Self {
                self.snap = snap;
                self
            }

            /// How the scrollbar is drawn, like CSS `scrollbar-width`.
            ///
            /// `ScrollbarWidth::Auto`, the default, draws it at the design system's
            /// thickness and colour. `Thin` draws it at half that thickness. `None` draws
            /// no bar; the content still scrolls.
            pub(crate) fn scrollbar(mut self, scrollbar: ScrollbarWidth) -> Self {
                self.scrollbar = scrollbar;
                self
            }

            fn compose(&mut self, content: impl FnOnce()) {
                let modifier = std::mem::take(&mut self.modifier);
                let snap = self.snap;
                let scrollbar = self.scrollbar;
                let scroll_state = self.scroll_state.take();
                let pointer = self.pointer.take();
                let mut listeners = Vec::new();
                let mut subscription = Attrs::new();
                scroll_state_input(scroll_state, $vertical, &mut subscription, &mut listeners);
                pointer_input(pointer, &mut subscription, &mut listeners);
                nested_scroll_input(self.nested_scroll.take(), &mut subscription, &mut listeners);
                click_input(self.on_click.take(), &mut listeners);
                focus_and_key_input(std::mem::take(&mut self.focus_and_keys), &mut listeners);
                emit(
                    widget_key($key),
                    WidgetKind::$widget,
                    |attrs| {
                        push_modifiers(&modifier, Mods::Standard, attrs);
                        // Free scrolling is the default, and the default is not sent: a
                        // container that says nothing travels as it did before snapping.
                        if snap != Snap::None {
                            attrs.push(("snap", OwnedAttr::Int(i64::from(u16::from(snap)))));
                        }
                        // The design system's bar is the default and is not sent.
                        if scrollbar != ScrollbarWidth::Auto {
                            attrs.push((
                                "scrollbar_width",
                                OwnedAttr::Int(i64::from(u16::from(scrollbar))),
                            ));
                        }
                        attrs.append(&mut subscription);
                    },
                    listeners,
                    content,
                );
            }
        }

        container!($name);
        pointer_subscription!($name);
        nested_scroll_subscription!($name);
        click_handler!($name);
        focus_and_key_handlers!($name);
    };
}

scroll_container!(
    ScrollColumnScope,
    ScrollColumn,
    true,
    "compose_rust::ui::ScrollColumn",
    "All of its content, with a vertical scroll the Renderer owns."
);
scroll_container!(
    ScrollRowScope,
    ScrollRow,
    false,
    "compose_rust::ui::ScrollRow",
    "All of its content, with a horizontal scroll the Renderer owns."
);
plain_container!(
    CardScope,
    Card,
    Mods::Container,
    "compose_rust::ui::Card",
    "A grouped container. What it looks like is the design system's."
);
plain_container!(
    SurfaceScope,
    Surface,
    Mods::Container,
    "compose_rust::ui::Surface",
    "A plain background and elevation, without a card's meaning."
);
plain_container!(
    SelectionContainerScope,
    SelectionContainer,
    Mods::Standard,
    "compose_rust::ui::SelectionContainer",
    "Every `Text` inside can be selected and copied as one selection."
);
plain_container!(
    SpacerScope,
    Spacer,
    Mods::Standard,
    "compose_rust::ui::Spacer",
    "Empty space, sized by its Modifier."
);

// ----- text -----------------------------------------------------------------------------

/// A font list as the property blob, or nothing when it is empty.
fn font_bytes(font: &FontRefs) -> OwnedAttr {
    if font.is_empty() {
        OwnedAttr::None
    } else {
        OwnedAttr::Bytes(font.as_bytes().to_vec())
    }
}

/// A `Text` and its builder.
pub(crate) struct TextScope {
    modifier: Modifier,
    text: String,
    spans: TextSpans,
    type_role: Option<TypeRole>,
    font_size: Option<f32>,
    font_weight: Option<u16>,
    line_height: Option<f32>,
    line_height_em: Option<f32>,
    letter_spacing: Option<f32>,
    color: Option<Paint>,
    text_align: Option<TextAlign>,
    max_lines: Option<u32>,
    overflow: Option<TextOverflow>,
    font: FontRefs,
    font_features: OwnedAttr,
    word_break: Option<WordBreak>,
    overflow_wrap: Option<OverflowWrap>,
    pointer: Option<PointerSubscription>,
    on_motion_finished: Option<Box<dyn FnMut(MotionFinished)>>,
    done: bool,
}

/// Text. Compose's `Text`.
///
/// `type_role` alone takes the design system's size, weight, line height and letter
/// spacing; each other style method overrides one axis of it.
pub(crate) fn Text(text: impl Into<String>) -> TextScope {
    TextScope {
        modifier: Modifier::new(),
        text: text.into(),
        spans: TextSpans::default(),
        type_role: None,
        font_size: None,
        font_weight: None,
        line_height: None,
        line_height_em: None,
        letter_spacing: None,
        color: None,
        text_align: None,
        max_lines: None,
        overflow: None,
        font: FontRefs::default(),
        font_features: OwnedAttr::None,
        word_break: None,
        overflow_wrap: None,
        pointer: None,
        on_motion_finished: None,
        done: false,
    }
}

impl TextScope {
    /// Runs of different treatment inside the text: a bold phrase, a link, some code.
    pub(crate) fn spans(mut self, spans: TextSpans) -> Self {
        self.spans = spans;
        self
    }

    pub(crate) fn type_role(mut self, role: TypeRole) -> Self {
        self.type_role = Some(role);
        self
    }

    pub(crate) fn font_size(mut self, sp: f32) -> Self {
        self.font_size = Some(sp);
        self
    }

    pub(crate) fn font_weight(mut self, weight: u16) -> Self {
        self.font_weight = Some(weight);
        self
    }

    /// Explicit line height in sp, or NaN (normal) to use the font's own metrics.
    /// An unset line height (0 or never calling this) falls back to the type role's
    /// line height.
    pub(crate) fn line_height(mut self, sp: f32) -> Self {
        self.line_height = Some(sp);
        self
    }

    /// The line height as a multiple of the font size, like CSS's unitless `line-height`:
    /// 1.25 on 20 sp text is 25 sp lines. It wins over `line_height` where both are set.
    /// NaN, zero, a negative value or an infinity sends nothing.
    pub(crate) fn line_height_em(mut self, em: f32) -> Self {
        self.line_height_em = Some(em);
        self
    }

    /// Extra space between letters, in sp. 0 draws no extra spacing; NaN, like never
    /// calling this, takes the type role's spacing.
    pub(crate) fn letter_spacing(mut self, sp: f32) -> Self {
        self.letter_spacing = Some(sp);
        self
    }

    pub(crate) fn color(mut self, paint: Paint) -> Self {
        self.color = Some(paint);
        self
    }

    pub(crate) fn text_align(mut self, align: TextAlign) -> Self {
        self.text_align = Some(align);
        self
    }

    pub(crate) fn max_lines(mut self, lines: u32) -> Self {
        self.max_lines = Some(lines);
        self
    }

    pub(crate) fn overflow(mut self, overflow: TextOverflow) -> Self {
        self.overflow = Some(overflow);
        self
    }

    /// The fonts to try, in order. Only text with `TypeRole::None` takes its own fonts;
    /// text with a role is set in the theme's font for that role.
    pub(crate) fn font(mut self, font: FontRefs) -> Self {
        self.font = font;
        self
    }

    /// OpenType features of the font the text is set in, such as
    /// `FontFeature::TABULAR_NUMS` for digits of one width. Compose's
    /// `TextStyle.fontFeatureSettings`, CSS's `font-feature-settings`.
    ///
    /// Taken with or without a type role: a feature picks one of the forms the font already
    /// has and does not change the font. A tag given twice takes the later value, an empty
    /// list is no features, and at most `MAX_FONT_FEATURES` (16) are taken. A font without
    /// the feature draws as it would have.
    pub(crate) fn font_feature_settings(mut self, features: &[FontFeature]) -> Self {
        self.font_features = crate::font_features::font_feature_attr(features);
        self
    }

    /// Where a line may break inside a word. CSS `word-break`.
    pub(crate) fn word_break(mut self, word_break: WordBreak) -> Self {
        self.word_break = Some(word_break);
        self
    }

    /// Whether a token too long for its line, such as a path or a URL, may break inside
    /// itself. CSS `overflow-wrap`. With `Anywhere` such a token breaks between its letters
    /// even under `WordBreak::KeepAll`; tokens that fit keep the breaking rule they had.
    pub(crate) fn overflow_wrap(mut self, overflow_wrap: OverflowWrap) -> Self {
        self.overflow_wrap = Some(overflow_wrap);
        self
    }

    fn compose(&mut self, content: impl FnOnce()) {
        let modifier = std::mem::take(&mut self.modifier);
        let text = std::mem::take(&mut self.text);
        let spans = std::mem::take(&mut self.spans);
        let font = std::mem::take(&mut self.font);
        let font_features = std::mem::replace(&mut self.font_features, OwnedAttr::None);
        let (word_break, overflow_wrap) = (self.word_break, self.overflow_wrap);
        let (type_role, font_size, font_weight, line_height, letter_spacing) = (
            self.type_role,
            self.font_size,
            self.font_weight,
            self.line_height,
            self.letter_spacing,
        );
        let line_height_em = self.line_height_em;
        let (color, text_align, max_lines, overflow) =
            (self.color, self.text_align, self.max_lines, self.overflow);
        let pointer = self.pointer.take();
        let mut listeners = Vec::new();
        let mut subscription = Attrs::new();
        pointer_input(pointer, &mut subscription, &mut listeners);
        motion_input(self.on_motion_finished.take(), &mut listeners);
        emit(
            widget_key("compose_rust::ui::Text"),
            WidgetKind::Text,
            |attrs| {
                push_modifiers(&modifier, Mods::Standard, attrs);
                // Left out entirely when there are none, as the rsx widget leaves it out.
                let span_fonts = spans.font_table().to_vec();
                let span_features = spans.shared_feature_table();
                let span_metrics = spans.shared_metrics_table();
                attrs.push((
                    "spans",
                    if spans.is_empty() {
                        OwnedAttr::None
                    } else {
                        OwnedAttr::Spans(spans)
                    },
                ));
                // The fonts each styled run names travel beside the runs. Left out of the
                // list where no run names any: a first composition writes every attribute
                // in the list, an empty one as a record that sets nothing. A table that
                // goes away is cleared because it left the list.
                if !span_fonts.is_empty() {
                    attrs.push(("span_fonts", OwnedAttr::Bytes(span_fonts)));
                }
                // The OpenType features each styled run names travel beside the runs. Left
                // out of the list where no run names any, so such a text sends what it
                // always did: a first composition writes every attribute in the list, an
                // empty one as a record that sets nothing. A table that goes away is
                // cleared because it left the list.
                if let Some(table) = span_features {
                    attrs.push(("span_font_features", OwnedAttr::Shared(table)));
                }
                // The sizes and letter spacing styled runs set travel beside the runs, left
                // out where no run sets any, for the same reason as the features above.
                if let Some(table) = span_metrics {
                    attrs.push(("span_metrics", OwnedAttr::Shared(table)));
                }
                // The font list, the break rules and the features are each left out when
                // unset, for the same reason: their tags are outside the range the writer
                // drops at a neutral value, so listing them empty would send a record of
                // nothing for every plain text. One that was set and goes away is cleared
                // because it left the list.
                if !font.is_empty() {
                    attrs.push(("font", font_bytes(&font)));
                }
                if font_features != OwnedAttr::None {
                    attrs.push(("font_feature_settings", font_features));
                }
                if word_break.is_some() {
                    attrs.push(("word_break", super::role(word_break)));
                }
                if overflow_wrap.is_some() {
                    attrs.push(("overflow_wrap", super::role(overflow_wrap)));
                }
                attrs.push(("text", OwnedAttr::Text(text)));
                // `TypeRole::None` is tag 0, so it travels as an explicit 0 and a role that
                // was never set travels as nothing. Sent the other way, the text that names
                // its own fonts could not say it has no role, and the Renderer set it in
                // the default role's font with its fonts ignored.
                attrs.push(("type_role", super::role(type_role)));
                attrs.push(("font_size", dp_or_zero(font_size)));
                attrs.push((
                    "font_weight",
                    OwnedAttr::Int(i64::from(font_weight.unwrap_or(0))),
                ));
                attrs.push(("line_height", dp_or_zero(line_height)));
                push_line_height_em(line_height_em, attrs);
                // Unset is NaN, so an explicit 0 stays a 0 and draws no extra spacing.
                attrs.push((
                    "letter_spacing",
                    OwnedAttr::Float(letter_spacing.map_or(f64::NAN, f64::from)),
                ));
                attrs.push(("color", paint_or_zero(color)));
                attrs.push(("text_align", role_or_zero(text_align)));
                attrs.push((
                    "max_lines",
                    OwnedAttr::Int(i64::from(max_lines.unwrap_or(0))),
                ));
                attrs.push(("overflow", role_or_zero(overflow)));
                attrs.append(&mut subscription);
            },
            listeners,
            content,
        );
    }
}

composed_on_drop!(TextScope);
motion_handler!(TextScope);
pointer_subscription!(TextScope);

/// A `TextField` and its builder.
pub(crate) struct TextFieldScope {
    modifier: Modifier,
    text: String,
    placeholder: String,
    enabled: bool,
    multiline: bool,
    type_role: Option<TypeRole>,
    font_size: Option<f32>,
    font_weight: Option<u16>,
    line_height: Option<f32>,
    line_height_em: Option<f32>,
    letter_spacing: Option<f32>,
    color: Option<Paint>,
    placeholder_color: Option<Paint>,
    caret_color: Option<Paint>,
    font: FontRefs,
    font_features: OwnedAttr,
    word_break: Option<WordBreak>,
    overflow_wrap: Option<OverflowWrap>,
    on_value_change: Option<Box<dyn FnMut(String)>>,
    on_submit: Option<Box<dyn FnMut(String)>>,
    on_focus_gained: Option<Box<dyn FnMut()>>,
    on_focus_lost: Option<Box<dyn FnMut()>>,
    on_key_down: Option<Box<dyn FnMut(KeyEvent)>>,
    on_key_up: Option<Box<dyn FnMut(KeyEvent)>>,
    on_paste: Option<Box<dyn FnMut(crate::PasteRequest)>>,
    on_composition_change: Option<Box<dyn FnMut(bool)>>,
    on_motion_finished: Option<Box<dyn FnMut(MotionFinished)>>,
    focus_handle: Option<super::FocusHandle>,
    text_handle: Option<super::TextFieldHandle>,
    bare: bool,
    read_only: bool,
    obscured: bool,
    input_kind: crate::schema::TextInputKind,
    rich: bool,
    rich_state: Option<super::rich::RichTextState>,
    on_text_format: Option<Box<dyn FnMut(crate::rich_text::TextFormat)>>,
    on_rich_change: Option<Box<dyn FnMut(crate::rich_text::RichDocument)>>,
    done: bool,
}

/// An uncontrolled text field. Compose's `TextField`, with the value kept where the
/// platform's text input keeps it: the Renderer reports each change and the Host never
/// writes the value back while the user types.
pub(crate) fn TextField() -> TextFieldScope {
    TextFieldScope {
        modifier: Modifier::new(),
        text: String::new(),
        placeholder: String::new(),
        enabled: true,
        multiline: false,
        type_role: None,
        font_size: None,
        font_weight: None,
        line_height: None,
        line_height_em: None,
        letter_spacing: None,
        color: None,
        placeholder_color: None,
        caret_color: None,
        font: FontRefs::default(),
        font_features: OwnedAttr::None,
        word_break: None,
        overflow_wrap: None,
        on_value_change: None,
        on_submit: None,
        on_focus_gained: None,
        on_focus_lost: None,
        on_key_down: None,
        on_key_up: None,
        on_paste: None,
        on_composition_change: None,
        on_motion_finished: None,
        focus_handle: None,
        text_handle: None,
        bare: false,
        read_only: false,
        obscured: false,
        input_kind: crate::schema::TextInputKind::Text,
        rich: false,
        rich_state: None,
        on_text_format: None,
        on_rich_change: None,
        done: false,
    }
}

impl TextFieldScope {
    /// The text the field starts with. Only the start: the field stays uncontrolled, so
    /// what the user types is never written back, and a later value here changes nothing
    /// on the field that is already there. To show other text, such as another document,
    /// give the field a new identity with `key`, and the new field starts with this text.
    pub(crate) fn text(mut self, text: impl Into<String>) -> Self {
        self.text = text.into();
        self
    }

    pub(crate) fn placeholder(mut self, placeholder: impl Into<String>) -> Self {
        self.placeholder = placeholder.into();
        self
    }

    pub(crate) fn enabled(mut self, enabled: bool) -> Self {
        self.enabled = enabled;
        self
    }

    pub(crate) fn multiline(mut self, multiline: bool) -> Self {
        self.multiline = multiline;
        self
    }

    /// The rung of the type ladder the field's own text is set in.
    pub(crate) fn type_role(mut self, role: TypeRole) -> Self {
        self.type_role = Some(role);
        self
    }

    /// Explicit font size in sp. Overrides the type role's size.
    pub(crate) fn font_size(mut self, sp: f32) -> Self {
        self.font_size = Some(sp);
        self
    }

    /// Explicit font weight (e.g. 400, 500, 600, 700). Overrides the type role's weight.
    pub(crate) fn font_weight(mut self, weight: u16) -> Self {
        self.font_weight = Some(weight);
        self
    }

    /// Explicit line height in sp, or NaN (normal) to use the font's own metrics.
    /// An unset line height (0 or never calling this) falls back to the type role's
    /// line height.
    pub(crate) fn line_height(mut self, sp: f32) -> Self {
        self.line_height = Some(sp);
        self
    }

    /// The line height as a multiple of the font size, like CSS's unitless `line-height`:
    /// 1.25 on 20 sp text is 25 sp lines. It wins over `line_height` where both are set.
    /// NaN, zero, a negative value or an infinity sends nothing.
    pub(crate) fn line_height_em(mut self, em: f32) -> Self {
        self.line_height_em = Some(em);
        self
    }

    /// Explicit letter spacing in sp.
    pub(crate) fn letter_spacing(mut self, sp: f32) -> Self {
        self.letter_spacing = Some(sp);
        self
    }

    /// Explicit text colour.
    pub(crate) fn color(mut self, paint: Paint) -> Self {
        self.color = Some(paint);
        self
    }

    /// Explicit placeholder text colour. Sent only when set; absent keeps the design
    /// system's default.
    pub(crate) fn placeholder_color(mut self, paint: Paint) -> Self {
        self.placeholder_color = Some(paint);
        self
    }

    /// Explicit caret colour. Sent only when set; absent keeps the design
    /// system's default.
    pub(crate) fn caret_color(mut self, paint: Paint) -> Self {
        self.caret_color = Some(paint);
        self
    }

    /// The fonts to try for the field's text, in order. Taken only with `TypeRole::None`.
    pub(crate) fn font(mut self, font: FontRefs) -> Self {
        self.font = font;
        self
    }

    /// OpenType features for the typed text and the placeholder, as
    /// `Text::font_feature_settings` takes them. Taken with or without a type role.
    pub(crate) fn font_feature_settings(mut self, features: &[FontFeature]) -> Self {
        self.font_features = crate::font_features::font_feature_attr(features);
        self
    }

    /// Where a line of the typed text and of the placeholder may break inside a word, as
    /// `Text::word_break` does. CSS `word-break`.
    pub(crate) fn word_break(mut self, word_break: WordBreak) -> Self {
        self.word_break = Some(word_break);
        self
    }

    /// Whether a token too long for its line may break inside itself, in the typed text
    /// and the placeholder, as `Text::overflow_wrap` does. CSS `overflow-wrap`.
    pub(crate) fn overflow_wrap(mut self, overflow_wrap: OverflowWrap) -> Self {
        self.overflow_wrap = Some(overflow_wrap);
        self
    }

    pub(crate) fn on_value_change(mut self, handler: impl FnMut(String) + 'static) -> Self {
        self.on_value_change = Some(std::boxed::Box::new(handler));
        self
    }

    pub(crate) fn on_submit(mut self, handler: impl FnMut(String) + 'static) -> Self {
        self.on_submit = Some(std::boxed::Box::new(handler));
        self
    }

    pub(crate) fn on_focus_gained(mut self, handler: impl FnMut() + 'static) -> Self {
        self.on_focus_gained = Some(std::boxed::Box::new(handler));
        self
    }

    pub(crate) fn on_focus_lost(mut self, handler: impl FnMut() + 'static) -> Self {
        self.on_focus_lost = Some(std::boxed::Box::new(handler));
        self
    }

    /// Sees each key the field is pressed with; calling `consume` on the event keeps the
    /// field from acting on it.
    pub(crate) fn on_key_down(mut self, handler: impl FnMut(KeyEvent) + 'static) -> Self {
        self.on_key_down = Some(std::boxed::Box::new(handler));
        self
    }

    /// Sees each key released while the field holds focus.
    pub(crate) fn on_key_up(mut self, handler: impl FnMut(KeyEvent) + 'static) -> Self {
        self.on_key_up = Some(std::boxed::Box::new(handler));
        self
    }

    /// Asks before the field pastes, from the shortcut, the context menu or any other way
    /// the platform pastes. Calling `consume` on the request drops the paste; otherwise the
    /// field inserts the text as it would have. Without it the field pastes on its own.
    pub(crate) fn on_paste(mut self, handler: impl FnMut(crate::PasteRequest) + 'static) -> Self {
        self.on_paste = Some(std::boxed::Box::new(handler));
        self
    }

    /// Reports when an input method begins or ends an active composition in the field.
    pub(crate) fn on_composition_change(mut self, handler: impl FnMut(bool) + 'static) -> Self {
        self.on_composition_change = Some(std::boxed::Box::new(handler));
        self
    }

    /// Binds `handle` to this field, so `handle.request()` puts keyboard focus here.
    pub(crate) fn focus_handle(mut self, handle: &super::FocusHandle) -> Self {
        self.focus_handle = Some(handle.clone());
        self
    }

    /// Binds `handle` to this field, so `handle.set_text(..)` gives it a new text.
    pub(crate) fn text_handle(mut self, handle: &super::TextFieldHandle) -> Self {
        self.text_handle = Some(handle.clone());
        self
    }

    /// Runs once when the field's size motion comes to rest, with the size it settled at
    /// in dp. The field needs `Modifier::motion` for its size to move; without it nothing
    /// is reported. A run interrupted by a newer size is not reported, only the one that
    /// settles.
    pub(crate) fn on_motion_finished(
        mut self,
        handler: impl FnMut(MotionFinished) + 'static,
    ) -> Self {
        self.on_motion_finished = Some(std::boxed::Box::new(handler));
        self
    }

    /// Draws the field without the design system's frame: no fill, line, underline,
    /// corner clip, inner padding, minimum height or focus line. Text, placeholder, caret,
    /// selection and input methods stay as they are. For a field that sits inside a box
    /// which already draws its own frame, so the frame is not drawn twice. A `background`
    /// or `border` given on the node is still drawn.
    pub(crate) fn bare(mut self) -> Self {
        self.bare = true;
        self
    }

    /// Keeps the field focusable and selectable (including copy) while rejecting edits and
    /// announcing it as read-only.
    pub(crate) fn read_only(mut self, read_only: bool) -> Self {
        self.read_only = read_only;
        self
    }

    /// Draws the text as mask characters, refuses copy and cut, announces a password field
    /// and opens the platform keyboard in its password mode. The value still reaches
    /// `on_value_change` as typed.
    pub(crate) fn obscured(mut self, obscured: bool) -> Self {
        self.obscured = obscured;
        self
    }

    /// Which soft keyboard the field asks for. `Number` and `Decimal` also keep out what
    /// is not a number.
    pub(crate) fn input_kind(mut self, kind: crate::schema::TextInputKind) -> Self {
        self.input_kind = kind;
        self
    }

    /// Turns on rich text for the field and binds `state` to it. The Renderer then keeps
    /// character and paragraph formatting for the text, `state.format(..)` formats the
    /// selection, and the state reads back the formatting at the selection and the
    /// document.
    pub(crate) fn rich(mut self, state: &super::rich::RichTextState) -> Self {
        self.rich = true;
        self.rich_state = Some(state.clone());
        self
    }

    /// Hears the formatting at the selection each time it changes. Turns on rich text.
    pub(crate) fn on_format(
        mut self,
        handler: impl FnMut(crate::rich_text::TextFormat) + 'static,
    ) -> Self {
        self.rich = true;
        self.on_text_format = Some(std::boxed::Box::new(handler));
        self
    }

    /// Hears the document after the user pauses editing. Turns on rich text.
    pub(crate) fn on_rich_change(
        mut self,
        handler: impl FnMut(crate::rich_text::RichDocument) + 'static,
    ) -> Self {
        self.rich = true;
        self.on_rich_change = Some(std::boxed::Box::new(handler));
        self
    }

    fn compose(&mut self, content: impl FnOnce()) {
        let modifier = std::mem::take(&mut self.modifier);
        let text = std::mem::take(&mut self.text);
        let placeholder = std::mem::take(&mut self.placeholder);
        let (enabled, multiline, type_role) = (self.enabled, self.multiline, self.type_role);
        let (bare, read_only, rich) = (self.bare, self.read_only, self.rich);
        let (obscured, input_kind) = (self.obscured, self.input_kind);
        let (font_size, font_weight, line_height) =
            (self.font_size, self.font_weight, self.line_height);
        let line_height_em = self.line_height_em;
        let (letter_spacing, color) = (self.letter_spacing, self.color);
        let (placeholder_color, caret_color) = (self.placeholder_color, self.caret_color);
        let font = std::mem::take(&mut self.font);
        let font_features = std::mem::replace(&mut self.font_features, OwnedAttr::None);
        let (word_break, overflow_wrap) = (self.word_break, self.overflow_wrap);
        let key_down: EventCallback = match self.on_key_down.take() {
            Some(handler) => EventCallback::Key(Rc::new(RefCell::new(handler))),
            None => EventCallback::Key(Rc::new(RefCell::new(|_: KeyEvent| {}))),
        };
        let mut listeners = vec![
            ("onvaluechange", text_handler(self.on_value_change.take())),
            ("onsubmit", text_handler(self.on_submit.take())),
            ("onfocuslost", unit(self.on_focus_lost.take())),
            ("onkeydown", key_down),
        ];
        if let Some(handler) = self.on_focus_gained.take() {
            listeners.push(("onfocusgained", unit(Some(handler))));
        }
        if let Some(handler) = self.on_key_up.take() {
            listeners.push((
                "onkeyup",
                EventCallback::Key(Rc::new(RefCell::new(handler))),
            ));
        }
        // Only a field with the handler asks, so one without it pastes as it always did.
        if let Some(handler) = self.on_paste.take() {
            listeners.push((
                "onpaste",
                EventCallback::Paste(Rc::new(RefCell::new(handler))),
            ));
        }
        if let Some(mut handler) = self.on_composition_change.take() {
            listeners.push((
                "oncompositionchange",
                EventCallback::Value(Rc::new(RefCell::new(move |value: f64| {
                    handler(value != 0.0);
                }))),
            ));
        }
        motion_input(self.on_motion_finished.take(), &mut listeners);
        let rich_state = self.rich_state.take();
        rich_input(
            self.on_text_format.take(),
            self.on_rich_change.take(),
            rich_state.as_ref(),
            &mut listeners,
        );
        super::rich::bind_rich_state(rich_state.as_ref());
        super::focus::bind_focus_handle(self.focus_handle.take());
        super::text_handle::bind_text_field_handle(self.text_handle.take());
        emit(
            widget_key("compose_rust::ui::TextField"),
            WidgetKind::TextField,
            |attrs| {
                push_modifiers(&modifier, Mods::Standard, attrs);
                // Written only when there is a starting text, so a field without one sends
                // the same records it always did.
                if !text.is_empty() {
                    attrs.push(("text", OwnedAttr::Text(text)));
                }
                attrs.push(("placeholder", OwnedAttr::Text(placeholder)));
                attrs.push(("enabled", OwnedAttr::Bool(enabled)));
                attrs.push(("multiline", OwnedAttr::Bool(multiline)));
                if read_only {
                    attrs.push(("read_only", OwnedAttr::Bool(true)));
                }
                // Each written only when it differs from the default, so a plain field sends
                // what it always did. Turning one back off drops it, which the Renderer
                // reads as the default on the same node.
                if obscured {
                    attrs.push(("text_field_obscured", OwnedAttr::Bool(true)));
                }
                if input_kind != crate::schema::TextInputKind::Text {
                    attrs.push((
                        "text_field_input_kind",
                        OwnedAttr::Int(i64::from(input_kind.wire())),
                    ));
                }
                // Written only for a rich field, so a plain one sends what it always did.
                if rich {
                    attrs.push(("rich_text", OwnedAttr::Bool(true)));
                }
                // An explicit `TypeRole::None` is a 0 on the wire, an unset role nothing,
                // as for `Text`.
                attrs.push(("type_role", super::role(type_role)));
                if let Some(font_size) = font_size {
                    attrs.push(("font_size", OwnedAttr::Float(font_size as f64)));
                }
                if let Some(font_weight) = font_weight {
                    attrs.push(("font_weight", OwnedAttr::Int(font_weight as i64)));
                }
                if let Some(line_height) = line_height {
                    attrs.push(("line_height", OwnedAttr::Float(line_height as f64)));
                }
                push_line_height_em(line_height_em, attrs);
                if let Some(letter_spacing) = letter_spacing {
                    attrs.push(("letter_spacing", OwnedAttr::Float(letter_spacing as f64)));
                }
                if let Some(color) = color {
                    attrs.push(("color", super::paint(Some(color))));
                }
                if let Some(placeholder_color) = placeholder_color {
                    attrs.push(("placeholder_color", super::paint(Some(placeholder_color))));
                }
                if let Some(caret_color) = caret_color {
                    attrs.push(("caret_color", super::paint(Some(caret_color))));
                }
                // The font list, the features and the break rules are each left out when
                // unset, as `Text` leaves them out, and cleared once when they go away.
                if !font.is_empty() {
                    attrs.push(("font", font_bytes(&font)));
                }
                if font_features != OwnedAttr::None {
                    attrs.push(("font_feature_settings", font_features));
                }
                if word_break.is_some() {
                    attrs.push(("word_break", super::role(word_break)));
                }
                if overflow_wrap.is_some() {
                    attrs.push(("overflow_wrap", super::role(overflow_wrap)));
                }
                // Written only for a bare field, so a framed one sends what it always did.
                if bare {
                    attrs.push(("bare", OwnedAttr::Bool(true)));
                }
            },
            listeners,
            content,
        );
    }
}

composed_on_drop!(TextFieldScope);

/// Listens for a rich field's formatting and document. A listener is registered only where
/// someone hears it, the bound state or the handler the caller gave, so a field nobody
/// asks anything of is not sent events nobody reads.
fn rich_input(
    on_format: Option<Box<dyn FnMut(crate::rich_text::TextFormat)>>,
    on_document: Option<Box<dyn FnMut(crate::rich_text::RichDocument)>>,
    state: Option<&super::rich::RichTextState>,
    listeners: &mut Vec<(&'static str, EventCallback)>,
) {
    let format_state = state.map(super::rich::RichTextState::format_state);
    if format_state.is_some() || on_format.is_some() {
        let mut handler = on_format;
        listeners.push((
            "ontextformat",
            EventCallback::TextFormat(Rc::new(RefCell::new(
                move |format: crate::rich_text::TextFormat| {
                    if let Some(state) = &format_state {
                        state.set(format);
                    }
                    if let Some(handler) = handler.as_mut() {
                        handler(format);
                    }
                },
            ))),
        ));
    }
    let document_state = state.map(super::rich::RichTextState::document_state);
    if document_state.is_some() || on_document.is_some() {
        let mut handler = on_document;
        listeners.push((
            "onrichtextchanged",
            EventCallback::RichText(Rc::new(RefCell::new(
                move |document: crate::rich_text::RichDocument| {
                    if let Some(handler) = handler.as_mut() {
                        handler(document.clone());
                    }
                    if let Some(state) = &document_state {
                        state.set(document);
                    }
                },
            ))),
        ));
    }
}

// ----- buttons and controls ---------------------------------------------------------------

/// A line height that is a multiple of the font size, written only when it is one (finite
/// and above zero). Its tag is outside the range the writer drops at a neutral value, so a
/// widget that never sets it sends what it always sent, and one that stops setting it
/// clears it because it left the list.
fn push_line_height_em(line_height_em: Option<f32>, attrs: &mut Attrs) {
    if let Some(em) = crate::measure::line_height_em(line_height_em) {
        attrs.push(("line_height_em", OwnedAttr::Float(f64::from(em))));
    }
}

/// The label's line limit and overflow, written only when they were set, so a widget that
/// never asks for them sends what it always sent.
fn lines_and_overflow(max_lines: Option<u32>, overflow: Option<TextOverflow>, attrs: &mut Attrs) {
    if let Some(lines) = max_lines {
        attrs.push(("max_lines", OwnedAttr::Int(i64::from(lines))));
    }
    if overflow.is_some() {
        attrs.push(("overflow", role_or_zero(overflow)));
    }
}

/// The colours and size a Switch, Slider, Checkbox or RadioButton was asked to draw with. Each is sent
/// only when it was set, so a control that sets none sends the properties it always has
/// and the design system draws it.
#[derive(Clone, Copy, Default)]
struct ControlLook {
    track: Option<Paint>,
    thumb: Option<Paint>,
    active_track: Option<Paint>,
    container: Option<Paint>,
    check: Option<Paint>,
    outline: Option<Paint>,
    size: Option<(f32, f32)>,
    /// How high a Switch lifts its thumb, in dp.
    thumb_elevation: Option<f32>,
    /// The width in dp and the paint of the line around a Switch's track.
    track_border: Option<(f32, Paint)>,
    /// The width in dp of a Checkbox's border, in every state.
    outline_width: Option<f32>,
    /// Whether a mixed Checkbox is filled.
    mixed_fill: Option<bool>,
    /// A mixed Checkbox's bar: thickness, inset and corner radius, in dp.
    mixed_bar: Option<(f32, f32, f32)>,
}

impl ControlLook {
    fn push(&self, attrs: &mut Attrs) {
        let paints = [
            ("track_color", self.track),
            ("thumb_color", self.thumb),
            ("active_track_color", self.active_track),
            ("container_color", self.container),
            ("check_color", self.check),
            ("outline_color", self.outline),
        ];
        for (name, paint) in paints {
            if let Some(paint) = paint {
                attrs.push((name, super::paint(Some(paint))));
            }
        }
        if let Some((width, height)) = self.size {
            let mut bytes = Vec::with_capacity(8);
            bytes.extend_from_slice(&width.to_bits().to_le_bytes());
            bytes.extend_from_slice(&height.to_bits().to_le_bytes());
            attrs.push(("control_size", OwnedAttr::Bytes(bytes)));
        }
        if let Some(dp) = self.thumb_elevation {
            attrs.push(("thumb_elevation", OwnedAttr::Float(f64::from(dp))));
        }
        if let Some((width, paint)) = self.track_border {
            // The `Border` modifier's two fields, in its order: the width, then the paint.
            let mut bytes = Vec::with_capacity(12);
            bytes.extend_from_slice(&width.to_bits().to_le_bytes());
            bytes.extend_from_slice(&paint.to_bits().to_le_bytes());
            attrs.push(("track_border", OwnedAttr::Bytes(bytes)));
        }
        if let Some(dp) = self.outline_width {
            attrs.push(("outline_width", OwnedAttr::Float(f64::from(dp))));
        }
        if let Some(filled) = self.mixed_fill {
            attrs.push(("mixed_fill", OwnedAttr::Bool(filled)));
        }
        if let Some((thickness, inset, radius)) = self.mixed_bar {
            let mut bytes = Vec::with_capacity(12);
            for value in [thickness, inset, radius] {
                bytes.extend_from_slice(&value.to_bits().to_le_bytes());
            }
            attrs.push(("mixed_bar", OwnedAttr::Bytes(bytes)));
        }
    }
}

/// Adds a colour setter that fills one slot of `look`.
macro_rules! control_colour {
    ($name:ident, $slot:ident, $setter:ident, $doc:literal) => {
        impl $name {
            #[doc = $doc]
            pub(crate) fn $setter(mut self, paint: Paint) -> Self {
                self.look.$slot = Some(paint);
                self
            }
        }
    };
}

/// Writes a widget's own accessible name. It replaces one the Modifier gave, so the name
/// said on the widget is the one that reaches assistive technology.
fn push_accessible_name(name: Option<String>, attrs: &mut Attrs) {
    if let Some(name) = name.filter(|name| !name.is_empty()) {
        attrs.retain(|(key, _)| *key != "accessible_name");
        attrs.push(("accessible_name", OwnedAttr::Text(name)));
    }
}

/// Adds `accessible_name` to a builder that has an `accessible_name` field.
macro_rules! accessible_name {
    ($name:ident) => {
        impl $name {
            /// The name assistive technology reads. With no visible label it is the
            /// control's name; with one it replaces the label, and on an icon-only button
            /// it is read instead of the icon's meaning.
            pub(crate) fn accessible_name(mut self, name: impl Into<String>) -> Self {
                self.accessible_name = Some(name.into());
                self
            }
        }
    };
}

/// A `Button` and its builder.
pub(crate) struct ButtonScope {
    modifier: Modifier,
    text: String,
    icon: Option<IconRole>,
    enabled: bool,
    variant: Option<ButtonVariant>,
    kind: Option<ButtonKind>,
    color: Option<Paint>,
    max_lines: Option<u32>,
    overflow: Option<TextOverflow>,
    accessible_name: Option<String>,
    text_align: Option<TextAlign>,
    font_size: Option<f32>,
    font_weight: Option<u16>,
    type_role: Option<TypeRole>,
    line_height_em: Option<f32>,
    content_padding: Option<(f32, f32)>,
    on_click: Option<Box<dyn FnMut()>>,
    focus_handle: Option<super::FocusHandle>,
    on_motion_finished: Option<Box<dyn FnMut(MotionFinished)>>,
    done: bool,
}

/// A button with a label. Compose's `Button`; the variant is the design system's seam,
/// so `ButtonVariant::Text` is Compose's `TextButton` and `Outlined` its `OutlinedButton`.
///
/// An empty label with an icon is an icon button, named for assistive technology by its
/// icon's meaning.
pub(crate) fn Button(text: impl Into<String>) -> ButtonScope {
    ButtonScope {
        modifier: Modifier::new(),
        text: text.into(),
        icon: None,
        enabled: true,
        variant: None,
        kind: None,
        color: None,
        max_lines: None,
        overflow: None,
        accessible_name: None,
        text_align: None,
        font_size: None,
        font_weight: None,
        type_role: None,
        line_height_em: None,
        content_padding: None,
        on_click: None,
        focus_handle: None,
        on_motion_finished: None,
        done: false,
    }
}

accessible_name!(ButtonScope);

impl ButtonScope {
    /// Where the label sits in the button. A button that never calls this sends nothing
    /// and keeps its label centred.
    pub(crate) fn text_align(mut self, align: TextAlign) -> Self {
        self.text_align = Some(align);
        self
    }

    /// The label's size in sp. A button that never calls this sends nothing and takes the
    /// design system's size for its variant.
    pub(crate) fn font_size(mut self, sp: f32) -> Self {
        self.font_size = Some(sp);
        self
    }

    /// The label's weight (e.g. 400, 500, 600, 700). Overrides the type role's weight. A
    /// button that never calls this sends nothing.
    pub(crate) fn font_weight(mut self, weight: u16) -> Self {
        self.font_weight = Some(weight);
        self
    }

    /// The rung of the type ladder the label is set in: its size, weight and line height.
    /// `font_size` and `font_weight` win over the role's values. A button that never calls
    /// this sends nothing and keeps the design system's label style for its variant.
    pub(crate) fn type_role(mut self, role: TypeRole) -> Self {
        self.type_role = Some(role);
        self
    }

    /// The label's line height as a multiple of its font size, like CSS's unitless
    /// `line-height`: 1.25 on a 20 sp label is 25 sp lines. NaN, zero, a negative value or
    /// an infinity sends nothing, and the label keeps the design system's line height.
    pub(crate) fn line_height_em(mut self, em: f32) -> Self {
        self.line_height_em = Some(em);
        self
    }

    /// The room between the button's edge and its label, in dp: `horizontal` at each side
    /// and `vertical` above and below. It replaces the design system's padding for this
    /// button only, and still gives way when the button is too small for the label and
    /// the padding together. `Modifier::padding` is the room around the button and is not
    /// changed by this. A button that never calls this sends nothing and keeps the design
    /// system's padding.
    pub(crate) fn content_padding(mut self, horizontal: f32, vertical: f32) -> Self {
        self.content_padding = Some((horizontal, vertical));
        self
    }

    /// The meaning of the glyph on it, never a picture.
    pub(crate) fn icon(mut self, icon: IconRole) -> Self {
        self.icon = Some(icon);
        self
    }

    pub(crate) fn enabled(mut self, enabled: bool) -> Self {
        self.enabled = enabled;
        self
    }

    pub(crate) fn variant(mut self, variant: ButtonVariant) -> Self {
        self.variant = Some(variant);
        self
    }

    /// What the button is, apart from how loud it is: `ButtonKind::ActionKey` is one key of
    /// a dense grid, drawn in the design system's own calculator-key shape.
    pub(crate) fn kind(mut self, kind: ButtonKind) -> Self {
        self.kind = Some(kind);
        self
    }

    /// How many lines the label may take. A label is one line unless this says more, so a
    /// Korean label is never broken between syllables by a squeezed parent.
    pub(crate) fn max_lines(mut self, lines: u32) -> Self {
        self.max_lines = Some(lines);
        self
    }

    /// What happens to a label longer than its lines.
    pub(crate) fn overflow(mut self, overflow: TextOverflow) -> Self {
        self.overflow = Some(overflow);
        self
    }

    /// The label's colour, for the rare button whose meaning is not its variant's.
    pub(crate) fn color(mut self, paint: Paint) -> Self {
        self.color = Some(paint);
        self
    }

    pub(crate) fn on_click(mut self, handler: impl FnMut() + 'static) -> Self {
        self.on_click = Some(std::boxed::Box::new(handler));
        self
    }

    /// Binds `handle` to this button, so `handle.request()` puts keyboard focus here.
    pub(crate) fn focus_handle(mut self, handle: &super::FocusHandle) -> Self {
        self.focus_handle = Some(handle.clone());
        self
    }

    fn compose(&mut self, content: impl FnOnce()) {
        let modifier = std::mem::take(&mut self.modifier);
        let text = std::mem::take(&mut self.text);
        let (icon, enabled, variant, kind, color) =
            (self.icon, self.enabled, self.variant, self.kind, self.color);
        let (max_lines, overflow) = (self.max_lines, self.overflow);
        let accessible_name = self.accessible_name.take();
        let (text_align, font_size) = (self.text_align, self.font_size);
        let (font_weight, type_role) = (self.font_weight, self.type_role);
        let line_height_em = self.line_height_em;
        let content_padding = self.content_padding;
        let mut listeners = vec![("onclick", unit(self.on_click.take()))];
        super::focus::bind_focus_handle(self.focus_handle.take());
        motion_input(self.on_motion_finished.take(), &mut listeners);
        emit(
            widget_key("compose_rust::ui::Button"),
            WidgetKind::Button,
            |attrs| {
                push_modifiers(&modifier, Mods::Standard, attrs);
                attrs.push(("text", OwnedAttr::Text(text)));
                attrs.push(("icon", super::role(icon)));
                attrs.push(("enabled", OwnedAttr::Bool(enabled)));
                attrs.push(("variant", role_or_zero(variant)));
                attrs.push(("button_kind", role_or_zero(kind)));
                attrs.push(("color", super::paint(color)));
                lines_and_overflow(max_lines, overflow, attrs);
                push_accessible_name(accessible_name, attrs);
                if text_align.is_some() {
                    attrs.push(("text_align", role_or_zero(text_align)));
                }
                if font_size.is_some() {
                    attrs.push(("font_size", dp_or_zero(font_size)));
                }
                if let Some(font_weight) = font_weight {
                    attrs.push(("font_weight", OwnedAttr::Int(i64::from(font_weight))));
                }
                if type_role.is_some() {
                    attrs.push(("type_role", super::role(type_role)));
                }
                push_line_height_em(line_height_em, attrs);
                // Written only when it was set, so a button that never asks sends what it
                // always sent.
                if let Some((horizontal, vertical)) = content_padding {
                    let mut bytes = Vec::with_capacity(8);
                    bytes.extend_from_slice(&horizontal.to_le_bytes());
                    bytes.extend_from_slice(&vertical.to_le_bytes());
                    attrs.push(("content_padding", OwnedAttr::Bytes(bytes)));
                }
            },
            listeners,
            content,
        );
    }
}

container!(ButtonScope);
motion_handler!(ButtonScope);

/// A two-state control, for Checkbox, RadioButton and Switch alike: the Host owns the
/// value, the control draws exactly what it is told and reports what the user asked for.
macro_rules! toggle {
    ($name:ident, $widget:ident, $setter:ident, $key:literal, $doc:literal) => {
        #[doc = concat!("A `", stringify!($widget), "` and its builder.")]
        pub(crate) struct $name {
            modifier: Modifier,
            checked: bool,
            // Only a Checkbox has a third state; the other two never set it.
            indeterminate: bool,
            enabled: bool,
            accessible_name: Option<String>,
            look: ControlLook,
            on_change: Option<Box<dyn FnMut(bool)>>,
            on_motion_finished: Option<Box<dyn FnMut(MotionFinished)>>,
            done: bool,
        }

        #[doc = $doc]
        pub(crate) fn $widget($setter: bool) -> $name {
            $name {
                modifier: Modifier::new(),
                checked: $setter,
                indeterminate: false,
                enabled: true,
                accessible_name: None,
                look: ControlLook::default(),
                on_change: None,
                on_motion_finished: None,
                done: false,
            }
        }

        accessible_name!($name);

        impl $name {
            pub(crate) fn enabled(mut self, enabled: bool) -> Self {
                self.enabled = enabled;
                self
            }

            /// Called with the state the user asked for. The control changes only when the
            /// value passed in does.
            pub(crate) fn on_change(mut self, handler: impl FnMut(bool) + 'static) -> Self {
                self.on_change = Some(std::boxed::Box::new(handler));
                self
            }

            fn compose(&mut self, content: impl FnOnce()) {
                let modifier = std::mem::take(&mut self.modifier);
                let (checked, enabled) = (self.checked, self.enabled);
                let indeterminate = self.indeterminate;
                let accessible_name = self.accessible_name.take();
                let look = self.look;
                let handler: EventCallback = match self.on_change.take() {
                    Some(mut handler) => EventCallback::Value(Rc::new(RefCell::new(
                        // Off is 0.0 and on is anything else, so a Renderer that reports a
                        // half-finished transition still reads as on.
                        move |value: f64| handler(value != 0.0),
                    ))),
                    None => value_handler(None),
                };
                let motion = self.on_motion_finished.take();
                emit(
                    widget_key($key),
                    WidgetKind::$widget,
                    |attrs| {
                        push_modifiers(&modifier, Mods::Standard, attrs);
                        attrs.push(("checked", OwnedAttr::Bool(checked)));
                        attrs.push(("enabled", OwnedAttr::Bool(enabled)));
                        push_accessible_name(accessible_name, attrs);
                        look.push(attrs);
                        // Sent only while it is mixed, so a box that never is writes no
                        // record, and one that stops being mixed sends a removal.
                        if indeterminate {
                            attrs.push(("indeterminate", OwnedAttr::Bool(true)));
                        }
                    },
                    with_motion(vec![("onchange", handler)], motion),
                    content,
                );
            }
        }

        composed_on_drop!($name);
        motion_handler!($name);
    };
}

control_colour!(
    SwitchScope,
    track,
    track_color,
    "The track, whichever state it is in. The Host owns the state, so it passes the colour \
     that goes with it."
);
control_colour!(
    SwitchScope,
    thumb,
    thumb_color,
    "The thumb that travels along the track."
);

impl SwitchScope {
    /// The track's width and height in dp. The thumb scales with the height.
    pub(crate) fn size(mut self, width: f32, height: f32) -> Self {
        self.look.size = Some((width, height));
        self
    }

    /// How high the thumb is lifted, in dp: a soft shadow under it that travels with it.
    /// Zero is no shadow; not calling this leaves the design system's.
    pub(crate) fn thumb_elevation(mut self, dp: f32) -> Self {
        self.look.thumb_elevation = Some(dp);
        self
    }

    /// A line of `width` dp in `paint` around the track, in both states. A width of zero is
    /// no line; not calling this leaves the design system's.
    pub(crate) fn track_border(mut self, (width, paint): (f32, Paint)) -> Self {
        self.look.track_border = Some((width, paint));
        self
    }
}

control_colour!(
    CheckboxScope,
    container,
    container_color,
    "The box when it is checked or mixed."
);
control_colour!(
    CheckboxScope,
    check,
    check_color,
    "The check mark, or the dash of a mixed box."
);
control_colour!(
    CheckboxScope,
    outline,
    outline_color,
    "The box's border, in every state alike."
);

impl CheckboxScope {
    /// The length of the box's side in dp.
    pub(crate) fn size(mut self, side: f32) -> Self {
        self.look.size = Some((side, side));
        self
    }

    /// Whether the box is mixed: filled, with a dash instead of a check, whatever
    /// `checked` says.
    pub(crate) fn indeterminate(mut self, indeterminate: bool) -> Self {
        self.indeterminate = indeterminate;
        self
    }

    /// The width of the box's border in dp, in every state, on a filled box as well. Zero
    /// is no border; not calling this leaves the design system's.
    pub(crate) fn outline_width(mut self, dp: f32) -> Self {
        self.look.outline_width = Some(dp);
        self
    }

    /// Whether a mixed box is filled. False leaves its inside unfilled and draws its border
    /// and bar in the colour a checked box is filled with; not calling this fills it.
    pub(crate) fn mixed_fill(mut self, filled: bool) -> Self {
        self.look.mixed_fill = Some(filled);
        self
    }

    /// The bar a mixed box draws, `(thickness, inset, radius)` in dp: as tall as the
    /// thickness, inset that far from the inner edge of the border on both sides, centred
    /// vertically, with corners of that radius. Not calling this leaves the design system's.
    pub(crate) fn mixed_bar(mut self, (thickness, inset, radius): (f32, f32, f32)) -> Self {
        self.look.mixed_bar = Some((thickness, inset, radius));
        self
    }
}

control_colour!(
    RadioButtonScope,
    container,
    ring_color,
    "The ring around the button, selected or not. Where the design system fills a selected \
     button, the fill takes this colour as well."
);
control_colour!(
    RadioButtonScope,
    check,
    dot_color,
    "The dot inside a selected button."
);

impl RadioButtonScope {
    /// The diameter of the ring in dp. The dot scales with it.
    pub(crate) fn size(mut self, side: f32) -> Self {
        self.look.size = Some((side, side));
        self
    }
}

toggle!(
    CheckboxScope,
    Checkbox,
    checked,
    "compose_rust::ui::Checkbox",
    "A box that is ticked or not. Compose's `Checkbox(checked, onCheckedChange)`."
);
toggle!(
    RadioButtonScope,
    RadioButton,
    selected,
    "compose_rust::ui::RadioButton",
    "One choice out of several. Compose's `RadioButton(selected, onClick)`."
);
toggle!(
    SwitchScope,
    Switch,
    checked,
    "compose_rust::ui::Switch",
    "An on and off control. Compose's `Switch(checked, onCheckedChange)`."
);

/// A `Slider` and its builder.
pub(crate) struct SliderScope {
    modifier: Modifier,
    color: Option<Paint>,
    value: f32,
    min: f32,
    max: f32,
    steps: u32,
    enabled: bool,
    accessible_name: Option<String>,
    look: ControlLook,
    thumb_size: Option<f32>,
    on_change: Option<Box<dyn FnMut(f32)>>,
    on_motion_finished: Option<Box<dyn FnMut(MotionFinished)>>,
    done: bool,
}

/// A value picked from a range. Compose's `Slider`. The drag is the Renderer's; `value`
/// seeds it and moves it when the change came from elsewhere.
pub(crate) fn Slider(value: f32) -> SliderScope {
    SliderScope {
        modifier: Modifier::new(),
        color: None,
        value,
        min: 0.0,
        max: 1.0,
        steps: 0,
        enabled: true,
        accessible_name: None,
        look: ControlLook::default(),
        thumb_size: None,
        on_change: None,
        on_motion_finished: None,
        done: false,
    }
}

accessible_name!(SliderScope);
control_colour!(
    SliderScope,
    track,
    track_color,
    "The part of the track that is not filled."
);
control_colour!(SliderScope, thumb, thumb_color, "The thumb.");
control_colour!(
    SliderScope,
    active_track,
    active_track_color,
    "The part of the track up to the thumb."
);

impl SliderScope {
    /// The two ends. Compose's `valueRange`.
    pub(crate) fn range(mut self, min: f32, max: f32) -> Self {
        self.min = min;
        self.max = max;
        self
    }

    /// Stops between the ends; zero is continuous.
    pub(crate) fn steps(mut self, steps: u32) -> Self {
        self.steps = steps;
        self
    }

    pub(crate) fn enabled(mut self, enabled: bool) -> Self {
        self.enabled = enabled;
        self
    }

    /// The filled part of the track and the thumb.
    pub(crate) fn color(mut self, paint: Paint) -> Self {
        self.color = Some(paint);
        self
    }

    /// The thumb's diameter in dp. Without it the design system picks the size. The track
    /// and the area that takes a press do not change with it, so a small thumb is still
    /// easy to grab.
    pub(crate) fn thumb_size(mut self, dp: f32) -> Self {
        self.thumb_size = Some(dp);
        self
    }

    pub(crate) fn on_change(mut self, handler: impl FnMut(f32) + 'static) -> Self {
        self.on_change = Some(std::boxed::Box::new(handler));
        self
    }

    fn compose(&mut self, content: impl FnOnce()) {
        let modifier = std::mem::take(&mut self.modifier);
        let thumb_size = self.thumb_size;
        let (color, value, min, max, steps, enabled) = (
            self.color,
            self.value,
            self.min,
            self.max,
            self.steps,
            self.enabled,
        );
        let accessible_name = self.accessible_name.take();
        let look = self.look;
        let handler = match self.on_change.take() {
            Some(mut handler) => EventCallback::Value(Rc::new(RefCell::new(move |value: f64| {
                handler(value as f32)
            }))),
            None => value_handler(None),
        };
        let motion = self.on_motion_finished.take();
        emit(
            widget_key("compose_rust::ui::Slider"),
            WidgetKind::Slider,
            |attrs| {
                push_modifiers(&modifier, Mods::Standard, attrs);
                attrs.push(("color", super::paint(color)));
                attrs.push(("value", OwnedAttr::Float(f64::from(value))));
                attrs.push(("min", OwnedAttr::Float(f64::from(min))));
                attrs.push(("max", OwnedAttr::Float(f64::from(max))));
                attrs.push(("steps", OwnedAttr::Int(i64::from(steps))));
                attrs.push(("enabled", OwnedAttr::Bool(enabled)));
                push_accessible_name(accessible_name, attrs);
                look.push(attrs);
                if let Some(dp) = thumb_size {
                    attrs.push(("thumb_size", OwnedAttr::Float(f64::from(dp))));
                }
            },
            with_motion(vec![("onchange", handler)], motion),
            content,
        );
    }
}

composed_on_drop!(SliderScope);
motion_handler!(SliderScope);

/// A `ProgressIndicator` and its builder.
pub(crate) struct ProgressIndicatorScope {
    modifier: Modifier,
    value: f32,
    determinate: bool,
    circular: bool,
    color: Option<Paint>,
    track_color: Option<Paint>,
    on_motion_finished: Option<Box<dyn FnMut(MotionFinished)>>,
    done: bool,
}

/// How far along something is, as a fraction. Compose's `LinearProgressIndicator(progress)`.
pub(crate) fn ProgressIndicator(value: f32) -> ProgressIndicatorScope {
    ProgressIndicatorScope {
        modifier: Modifier::new(),
        value,
        determinate: true,
        circular: false,
        color: None,
        track_color: None,
        on_motion_finished: None,
        done: false,
    }
}

/// Work in progress of no known length.
pub(crate) fn IndeterminateProgressIndicator() -> ProgressIndicatorScope {
    ProgressIndicator(0.0).determinate(false)
}

impl ProgressIndicatorScope {
    pub(crate) fn determinate(mut self, determinate: bool) -> Self {
        self.determinate = determinate;
        self
    }

    /// The circular form rather than the linear one.
    pub(crate) fn circular(mut self, circular: bool) -> Self {
        self.circular = circular;
        self
    }

    /// The indicator's colour.
    pub(crate) fn color(mut self, paint: Paint) -> Self {
        self.color = Some(paint);
        self
    }

    /// The track's colour.
    pub(crate) fn track_color(mut self, paint: Paint) -> Self {
        self.track_color = Some(paint);
        self
    }

    fn compose(&mut self, content: impl FnOnce()) {
        let modifier = std::mem::take(&mut self.modifier);
        let (value, determinate, circular) = (self.value, self.determinate, self.circular);
        let (color, track_color) = (self.color, self.track_color);
        let motion = self.on_motion_finished.take();
        emit(
            widget_key("compose_rust::ui::ProgressIndicator"),
            WidgetKind::ProgressIndicator,
            |attrs| {
                push_modifiers(&modifier, Mods::Standard, attrs);
                attrs.push(("value", OwnedAttr::Float(f64::from(value))));
                attrs.push(("determinate", OwnedAttr::Bool(determinate)));
                attrs.push(("circular", OwnedAttr::Bool(circular)));
                if let Some(color) = color {
                    attrs.push(("color", super::paint(Some(color))));
                }
                if let Some(track) = track_color {
                    attrs.push(("track_color", super::paint(Some(track))));
                }
            },
            with_motion(Vec::new(), motion),
            content,
        );
    }
}

composed_on_drop!(ProgressIndicatorScope);
motion_handler!(ProgressIndicatorScope);

/// A `Divider` and its builder.
pub(crate) struct DividerScope {
    modifier: Modifier,
    vertical: bool,
    on_motion_finished: Option<Box<dyn FnMut(MotionFinished)>>,
    done: bool,
}

/// A line between two things. Compose's `HorizontalDivider`; `vertical` makes it the other.
pub(crate) fn Divider() -> DividerScope {
    DividerScope {
        modifier: Modifier::new(),
        vertical: false,
        on_motion_finished: None,
        done: false,
    }
}

/// A hairline between two rows of a grouped list, in the design system's quiet edge or
/// the given colour. The same node as a `Divider` whose `modifier` has `background(color)`.
pub(crate) fn Separator(color: Option<Paint>) -> DividerScope {
    Divider().modifier(Modifier::new().background_if(color))
}

impl DividerScope {
    pub(crate) fn vertical(mut self, vertical: bool) -> Self {
        self.vertical = vertical;
        self
    }

    fn compose(&mut self, content: impl FnOnce()) {
        let modifier = std::mem::take(&mut self.modifier);
        let vertical = self.vertical;
        let motion = self.on_motion_finished.take();
        emit(
            widget_key("compose_rust::ui::Divider"),
            WidgetKind::Divider,
            |attrs| {
                push_modifiers(&modifier, Mods::Standard, attrs);
                attrs.push(("vertical", OwnedAttr::Bool(vertical)));
            },
            with_motion(Vec::new(), motion),
            content,
        );
    }
}

composed_on_drop!(DividerScope);
motion_handler!(DividerScope);

// ----- pictures -------------------------------------------------------------------------

/// An `Image` or an `Icon` and its builder.
pub(crate) struct AssetScope {
    modifier: Modifier,
    widget: WidgetKind,
    source: PictureSource,
    color: Option<Paint>,
    content_scale: Option<ContentScale>,
    playback: ImagePlayback,
    on_error: Option<Box<dyn FnMut(crate::ui::ImageFailure)>>,
    on_motion_finished: Option<Box<dyn FnMut(MotionFinished)>>,
    done: bool,
}

/// A registered asset drawn as a picture. Compose's `Image`.
pub(crate) fn Image(asset_id: u32) -> AssetScope {
    AssetScope {
        modifier: Modifier::new(),
        widget: WidgetKind::Image,
        source: PictureSource::Asset(asset_id),
        color: None,
        content_scale: None,
        playback: ImagePlayback::Auto,
        on_error: None,
        on_motion_finished: None,
        done: false,
    }
}

/// A registered icon, tinted. Compose's `Icon`.
pub(crate) fn Icon(asset_id: u32) -> AssetScope {
    AssetScope {
        modifier: Modifier::new(),
        widget: WidgetKind::Icon,
        source: PictureSource::Asset(asset_id),
        color: None,
        content_scale: None,
        playback: ImagePlayback::Auto,
        on_error: None,
        on_motion_finished: None,
        done: false,
    }
}

/// The other ways to make an `Icon`, beside [`Icon()`] with an id registered by role.
pub(crate) enum Icon {}

impl Icon {
    /// An icon drawn from an SVG the application ships, registered with
    /// [`asset`](crate::asset::asset) as [`AssetKind::Svg`](crate::schema::AssetKind::Svg).
    ///
    /// The picture is drawn in the icon slot at the size an [`IconRole`] icon has in the
    /// design system, and in the icon's colour: every fill and every stroke takes the
    /// [`color`](AssetScope::color) given, or the colour an icon has when none is, and keeps
    /// its own alpha. A colour given as a role follows the light and the dark scheme.
    ///
    /// ```ignore
    /// static BELL: &[u8] = include_bytes!("../icons/bell.svg");
    ///
    /// IconAsset!(asset(AssetKind::Svg, BELL), color = Paint::Role(ColorRole::Primary));
    /// ```
    pub(crate) fn asset(asset_id: AssetId) -> AssetScope {
        AssetScope {
            modifier: Modifier::new(),
            widget: WidgetKind::Icon,
            source: PictureSource::Tinted(asset_id),
            color: None,
            content_scale: None,
            playback: ImagePlayback::Auto,
            on_error: None,
            on_motion_finished: None,
            done: false,
        }
    }

    /// One meaning out of the closed set, drawn on its own: the design system's artwork for
    /// `role`, at the size and in the colour an icon has in a button or a destination.
    ///
    /// ```ignore
    /// RoleIcon!(IconRole::Warning, color = Paint::Role(ColorRole::Error));
    /// ```
    pub(crate) fn role(role: IconRole) -> AssetScope {
        AssetScope {
            modifier: Modifier::new(),
            widget: WidgetKind::Icon,
            source: PictureSource::Role(role),
            color: None,
            content_scale: None,
            playback: ImagePlayback::Auto,
            on_error: None,
            on_motion_finished: None,
            done: false,
        }
    }
}

/// What a picture node draws.
#[derive(Clone, Copy)]
enum PictureSource {
    /// A registered asset, in its own colours. An `Icon` given a `VectorIcon` asset draws
    /// the role it was registered with.
    Asset(u32),
    /// A picture drawn as an icon: in the icon slot, at an icon's size, and in the icon's
    /// colour rather than its own.
    Tinted(u32),
    /// A role, with no asset at all: the artwork is the design system's.
    Role(IconRole),
}

impl AssetScope {
    /// The tint. An icon only; an image ignores it, as the rsx widget has no such property.
    pub(crate) fn color(mut self, paint: Paint) -> Self {
        self.color = Some(paint);
        self
    }

    /// Whether an animated GIF or WebP plays. An image only.
    ///
    /// Not calling it is `ImagePlayback::Auto`, which plays the picture as the file says.
    /// `Paused` holds the first frame and `Once` holds the last one after a single run,
    /// which `on_motion_finished` hears. Where the system asks for reduced motion every
    /// picture holds its first frame. A still picture ignores it.
    pub(crate) fn playback(mut self, playback: ImagePlayback) -> Self {
        self.playback = playback;
        self
    }

    /// How the picture is laid into its box. An image only; an icon takes its design
    /// system's optical size instead.
    ///
    /// Not calling it draws `ContentScale::Fit`, the whole picture in its own proportions.
    /// `ContentScale::FillBounds` stretches it to the box, as CSS `object-fit: fill` does.
    pub(crate) fn content_scale(mut self, scale: ContentScale) -> Self {
        self.content_scale = Some(scale);
        self
    }

    /// Hears that the picture could not be drawn. An image only.
    pub(crate) fn on_error(
        mut self,
        handler: impl FnMut(crate::ui::ImageFailure) + 'static,
    ) -> Self {
        self.on_error = Some(std::boxed::Box::new(handler));
        self
    }

    fn compose(&mut self, content: impl FnOnce()) {
        let modifier = std::mem::take(&mut self.modifier);
        let (widget, source, color) = (self.widget, self.source, self.color);
        let content_scale = self.content_scale;
        let playback = self.playback;
        let key = if widget == WidgetKind::Icon {
            widget_key("compose_rust::ui::Icon")
        } else {
            widget_key("compose_rust::ui::Image")
        };
        let motion = self.on_motion_finished.take();
        let mut listeners = Vec::new();
        if let Some(handler) = self.on_error.take() {
            listeners.push((
                "onimageerror",
                EventCallback::ImageError(Rc::new(RefCell::new(handler))),
            ));
        }
        emit(
            key,
            widget,
            |attrs| {
                push_modifiers(&modifier, Mods::Standard, attrs);
                match source {
                    PictureSource::Asset(asset_id) => {
                        attrs.push(("asset", OwnedAttr::Int(i64::from(asset_id))));
                    }
                    PictureSource::Tinted(asset_id) => {
                        attrs.push(("icon_asset", OwnedAttr::Int(i64::from(asset_id))));
                    }
                    PictureSource::Role(role) => attrs.push(("icon", super::role(Some(role)))),
                }
                if widget == WidgetKind::Icon {
                    attrs.push(("color", paint_or_zero(color)));
                }
                // A picture that never chose is not sent a choice, so it reaches the
                // Renderer exactly as it did before there was one.
                if let (WidgetKind::Image, Some(scale)) = (widget, content_scale) {
                    attrs.push(("content_scale", OwnedAttr::Int(i64::from(u16::from(scale)))));
                }
                // `Auto` is what a picture does without being told, so it is not sent.
                if widget == WidgetKind::Image && playback != ImagePlayback::Auto {
                    attrs.push((
                        "image_playback",
                        OwnedAttr::Int(i64::from(u16::from(playback))),
                    ));
                }
            },
            with_motion(listeners, motion),
            content,
        );
    }
}

composed_on_drop!(AssetScope);
motion_handler!(AssetScope);

/// A `Canvas` and its builder.
pub(crate) struct CanvasScope {
    modifier: Modifier,
    commands: DrawList,
    view_box: Option<(f32, f32)>,
    on_motion_finished: Option<Box<dyn FnMut(MotionFinished)>>,
    done: bool,
}

/// Pixels the widget vocabulary cannot produce. Compose's `Canvas`, with the drawing as a
/// value rather than a callback: drawing code cannot cross into the Renderer, and an equal
/// list costs no record.
pub(crate) fn Canvas(commands: DrawList) -> CanvasScope {
    let view_box = commands.view_box();
    CanvasScope {
        modifier: Modifier::new(),
        commands,
        view_box,
        on_motion_finished: None,
        done: false,
    }
}

impl CanvasScope {
    /// Scales the command list's coordinates from `(width, height)` to the `Canvas`'s
    /// measured width and height. Stroke widths stay in dp.
    pub(crate) fn view_box(mut self, width: f32, height: f32) -> Self {
        self.view_box = Some((width, height));
        self
    }

    /// Scales the command list's coordinates as `0.0..=1.0` fractions of the `Canvas`'s
    /// measured width and height. Stroke widths stay in dp.
    pub(crate) fn fractional(self) -> Self {
        self.view_box(1.0, 1.0)
    }

    fn compose(&mut self, content: impl FnOnce()) {
        let modifier = std::mem::take(&mut self.modifier);
        let commands = std::mem::take(&mut self.commands);
        let view_box = self.view_box;
        let motion = self.on_motion_finished.take();
        emit(
            widget_key("compose_rust::ui::Canvas"),
            WidgetKind::Canvas,
            |attrs| {
                push_modifiers(&modifier, Mods::Standard, attrs);
                attrs.push(("commands", OwnedAttr::Draw(commands)));
                if let Some((width, height)) = view_box {
                    attrs.push(("min", OwnedAttr::Float(f64::from(width))));
                    attrs.push(("max", OwnedAttr::Float(f64::from(height))));
                }
            },
            with_motion(Vec::new(), motion),
            content,
        );
    }
}

composed_on_drop!(CanvasScope);
motion_handler!(CanvasScope);

// ----- pickers ----------------------------------------------------------------------------

/// A `DatePicker` and its builder.
pub(crate) struct DatePickerScope {
    modifier: Modifier,
    value: i64,
    min: Option<i64>,
    max: Option<i64>,
    enabled: bool,
    on_change: Option<Box<dyn FnMut(i64)>>,
    on_motion_finished: Option<Box<dyn FnMut(MotionFinished)>>,
    done: bool,
}

/// A date, as whole days since 1970-01-01. How it is picked is the design system's.
pub(crate) fn DatePicker(value: i64) -> DatePickerScope {
    DatePickerScope {
        modifier: Modifier::new(),
        value,
        min: None,
        max: None,
        enabled: true,
        on_change: None,
        on_motion_finished: None,
        done: false,
    }
}

impl DatePickerScope {
    pub(crate) fn min(mut self, days: i64) -> Self {
        self.min = Some(days);
        self
    }

    pub(crate) fn max(mut self, days: i64) -> Self {
        self.max = Some(days);
        self
    }

    pub(crate) fn enabled(mut self, enabled: bool) -> Self {
        self.enabled = enabled;
        self
    }

    pub(crate) fn on_change(mut self, handler: impl FnMut(i64) + 'static) -> Self {
        self.on_change = Some(std::boxed::Box::new(handler));
        self
    }

    fn compose(&mut self, content: impl FnOnce()) {
        let modifier = std::mem::take(&mut self.modifier);
        let (value, min, max, enabled) = (self.value, self.min, self.max, self.enabled);
        let handler = match self.on_change.take() {
            Some(mut handler) => EventCallback::Value(Rc::new(RefCell::new(move |value: f64| {
                handler(value as i64)
            }))),
            None => value_handler(None),
        };
        let motion = self.on_motion_finished.take();
        emit(
            widget_key("compose_rust::ui::DatePicker"),
            WidgetKind::DatePicker,
            |attrs| {
                push_modifiers(&modifier, Mods::Standard, attrs);
                attrs.push(("value", OwnedAttr::Int(value)));
                attrs.push(("min", OwnedAttr::Int(min.unwrap_or(i64::MIN))));
                attrs.push(("max", OwnedAttr::Int(max.unwrap_or(i64::MAX))));
                attrs.push(("enabled", OwnedAttr::Bool(enabled)));
            },
            with_motion(vec![("onchange", handler)], motion),
            content,
        );
    }
}

composed_on_drop!(DatePickerScope);
motion_handler!(DatePickerScope);

const MINUTES_IN_A_DAY: u32 = 24 * 60;

/// A `TimePicker` and its builder.
pub(crate) struct TimePickerScope {
    modifier: Modifier,
    value: u32,
    min: Option<u32>,
    max: Option<u32>,
    enabled: bool,
    on_change: Option<Box<dyn FnMut(u32)>>,
    on_motion_finished: Option<Box<dyn FnMut(MotionFinished)>>,
    done: bool,
}

/// A time of day, as minutes since midnight.
pub(crate) fn TimePicker(value: u32) -> TimePickerScope {
    TimePickerScope {
        modifier: Modifier::new(),
        value,
        min: None,
        max: None,
        enabled: true,
        on_change: None,
        on_motion_finished: None,
        done: false,
    }
}

impl TimePickerScope {
    pub(crate) fn min(mut self, minutes: u32) -> Self {
        self.min = Some(minutes);
        self
    }

    pub(crate) fn max(mut self, minutes: u32) -> Self {
        self.max = Some(minutes);
        self
    }

    pub(crate) fn enabled(mut self, enabled: bool) -> Self {
        self.enabled = enabled;
        self
    }

    pub(crate) fn on_change(mut self, handler: impl FnMut(u32) + 'static) -> Self {
        self.on_change = Some(std::boxed::Box::new(handler));
        self
    }

    fn compose(&mut self, content: impl FnOnce()) {
        let modifier = std::mem::take(&mut self.modifier);
        let (value, min, max, enabled) = (self.value, self.min, self.max, self.enabled);
        let handler = match self.on_change.take() {
            Some(mut handler) => EventCallback::Value(Rc::new(RefCell::new(move |value: f64| {
                handler((value as i64).clamp(0, i64::from(MINUTES_IN_A_DAY - 1)) as u32)
            }))),
            None => value_handler(None),
        };
        let motion = self.on_motion_finished.take();
        emit(
            widget_key("compose_rust::ui::TimePicker"),
            WidgetKind::TimePicker,
            |attrs| {
                push_modifiers(&modifier, Mods::Standard, attrs);
                attrs.push(("value", OwnedAttr::Int(i64::from(value))));
                attrs.push(("min", OwnedAttr::Int(i64::from(min.unwrap_or(0)))));
                attrs.push((
                    "max",
                    OwnedAttr::Int(i64::from(max.unwrap_or(MINUTES_IN_A_DAY - 1))),
                ));
                attrs.push(("enabled", OwnedAttr::Bool(enabled)));
            },
            with_motion(vec![("onchange", handler)], motion),
            content,
        );
    }
}

composed_on_drop!(TimePickerScope);
motion_handler!(TimePickerScope);

/// A `Dropdown` and its builder.
pub(crate) struct DropdownScope {
    modifier: Modifier,
    selected_index: usize,
    enabled: bool,
    closed: bool,
    bare: bool,
    on_change: Option<Box<dyn FnMut(usize)>>,
    on_motion_finished: Option<Box<dyn FnMut(MotionFinished)>>,
    done: bool,
}

/// One choice out of a list; each child is one option.
pub(crate) fn Dropdown(selected_index: usize) -> DropdownScope {
    DropdownScope {
        modifier: Modifier::new(),
        selected_index,
        enabled: true,
        closed: false,
        bare: false,
        on_change: None,
        on_motion_finished: None,
        done: false,
    }
}

/// A compact closed-field selector that always rests as a single line and opens its
/// options in a popup below the field on every design system.
pub(crate) fn Select(selected_index: usize) -> DropdownScope {
    Dropdown(selected_index).closed(true)
}

impl DropdownScope {
    pub(crate) fn enabled(mut self, enabled: bool) -> Self {
        self.enabled = enabled;
        self
    }

    /// Keeps the control as a closed single-line field that opens a popup menu on click,
    /// even on design systems whose default picker presentation is a wheel.
    pub(crate) fn closed(mut self, closed: bool) -> Self {
        self.closed = closed;
        self
    }

    pub(crate) fn on_change(mut self, handler: impl FnMut(usize) + 'static) -> Self {
        self.on_change = Some(std::boxed::Box::new(handler));
        self
    }

    /// Draws the closed field without the design system's frame: no fill, line, corner
    /// clip, inner padding, minimum height or focus line. For a select that sits inside a
    /// box which already draws its own frame. A `background` or `border` given on the node
    /// is still drawn.
    pub(crate) fn bare(mut self) -> Self {
        self.bare = true;
        self
    }

    fn compose(&mut self, content: impl FnOnce()) {
        let modifier = std::mem::take(&mut self.modifier);
        let (selected_index, enabled, closed) = (self.selected_index, self.enabled, self.closed);
        let bare = self.bare;
        let handler = match self.on_change.take() {
            Some(mut handler) => EventCallback::Value(Rc::new(RefCell::new(move |value: f64| {
                handler((value as i64).max(0) as usize)
            }))),
            None => value_handler(None),
        };
        let motion = self.on_motion_finished.take();
        emit(
            widget_key("compose_rust::ui::Dropdown"),
            WidgetKind::Dropdown,
            |attrs| {
                push_modifiers(&modifier, Mods::Standard, attrs);
                attrs.push(("selected_index", OwnedAttr::Int(selected_index as i64)));
                attrs.push(("enabled", OwnedAttr::Bool(enabled)));
                if closed {
                    attrs.push(("collapsible", OwnedAttr::Bool(true)));
                }
                if bare {
                    attrs.push(("bare", OwnedAttr::Bool(true)));
                }
            },
            with_motion(vec![("onchange", handler)], motion),
            content,
        );
    }
}

container!(DropdownScope);
motion_handler!(DropdownScope);

/// A `MenuItem` and its builder.
pub(crate) struct MenuItemScope {
    modifier: Modifier,
    text: String,
    icon: Option<IconRole>,
    selected: bool,
    enabled: bool,
    color: Option<Paint>,
    shortcut_label: Option<String>,
    on_click: Option<Box<dyn FnMut()>>,
    on_motion_finished: Option<Box<dyn FnMut(MotionFinished)>>,
    done: bool,
}

/// A single row in a `Menu` or action list: left-aligned label, optional leading icon,
/// and optional selected state.
///
/// On the wire it is a `Button` marked as a menu entry, so a Renderer that puts menus up
/// as the operating system's own can tell it from any other button.
pub(crate) fn MenuItem(text: impl Into<String>) -> MenuItemScope {
    MenuItemScope {
        modifier: Modifier::new(),
        text: text.into(),
        icon: None,
        selected: false,
        enabled: true,
        color: None,
        shortcut_label: None,
        on_click: None,
        on_motion_finished: None,
        done: false,
    }
}

impl MenuItemScope {
    /// Leading semantic icon for this menu row.
    pub(crate) fn icon(mut self, icon: IconRole) -> Self {
        self.icon = Some(icon);
        self
    }

    /// Marks this row as the currently selected option.
    pub(crate) fn selected(mut self, selected: bool) -> Self {
        self.selected = selected;
        self
    }

    pub(crate) fn enabled(mut self, enabled: bool) -> Self {
        self.enabled = enabled;
        self
    }

    /// Overrides the row's label and icon colour (for example, a destructive action).
    pub(crate) fn color(mut self, paint: Paint) -> Self {
        self.color = Some(paint);
        self
    }

    /// The text shown at the row's trailing edge for the key that does the same thing,
    /// such as "Ctrl+S". Text only: the key itself stays the application's to handle.
    pub(crate) fn shortcut_label(mut self, label: impl Into<String>) -> Self {
        self.shortcut_label = Some(label.into());
        self
    }

    pub(crate) fn on_click(mut self, handler: impl FnMut() + 'static) -> Self {
        self.on_click = Some(std::boxed::Box::new(handler));
        self
    }

    fn compose(&mut self, content: impl FnOnce()) {
        let modifier = std::mem::take(&mut self.modifier);
        let text = std::mem::take(&mut self.text);
        let (icon, selected, enabled, color) = (self.icon, self.selected, self.enabled, self.color);
        let shortcut_label = self.shortcut_label.take();
        let mut listeners = vec![("onclick", unit(self.on_click.take()))];
        motion_input(self.on_motion_finished.take(), &mut listeners);
        emit(
            widget_key("compose_rust::ui::MenuItem"),
            WidgetKind::Button,
            |attrs| {
                push_modifiers(&modifier, Mods::Standard, attrs);
                attrs.push(("text", OwnedAttr::Text(text)));
                attrs.push(("icon", super::role(icon)));
                attrs.push(("enabled", OwnedAttr::Bool(enabled)));
                attrs.push(("variant", role_or_zero(Some(ButtonVariant::Text))));
                attrs.push(("text_align", role_or_zero(Some(TextAlign::Start))));
                attrs.push(("checked", OwnedAttr::Bool(selected)));
                attrs.push(("color", super::paint(color)));
                attrs.push((
                    "shortcut_label",
                    shortcut_label.map_or(OwnedAttr::None, OwnedAttr::Text),
                ));
                attrs.push(("menu_entry", OwnedAttr::Bool(true)));
            },
            listeners,
            content,
        );
    }
}

composed_on_drop!(MenuItemScope);
motion_handler!(MenuItemScope);

/// A `Submenu` and its builder.
pub(crate) struct SubmenuScope {
    modifier: Modifier,
    text: String,
    icon: Option<IconRole>,
    enabled: bool,
    on_motion_finished: Option<Box<dyn FnMut(MotionFinished)>>,
    done: bool,
}

/// An entry of a `Menu` that opens a menu of its own: a row named `text` whose content is
/// the entries it opens. Compose Desktop's nested `Menu` in a menu bar.
///
/// On the wire it is a `Menu` marked as a menu entry, whose first child is the `MenuItem`
/// that names it. Whether it is open is the Renderer's, as it is in every platform's menu,
/// so opening and closing it sends nothing to the Host.
pub(crate) fn Submenu(text: impl Into<String>) -> SubmenuScope {
    SubmenuScope {
        modifier: Modifier::new(),
        text: text.into(),
        icon: None,
        enabled: true,
        on_motion_finished: None,
        done: false,
    }
}

impl SubmenuScope {
    /// Leading semantic icon for the submenu's row.
    pub(crate) fn icon(mut self, icon: IconRole) -> Self {
        self.icon = Some(icon);
        self
    }

    /// A disabled submenu shows its row greyed and does not open.
    pub(crate) fn enabled(mut self, enabled: bool) -> Self {
        self.enabled = enabled;
        self
    }

    fn compose(&mut self, content: impl FnOnce()) {
        let modifier = std::mem::take(&mut self.modifier);
        let text = std::mem::take(&mut self.text);
        let (icon, enabled) = (self.icon, self.enabled);
        let motion = self.on_motion_finished.take();
        emit(
            widget_key("compose_rust::ui::Submenu"),
            WidgetKind::Menu,
            |attrs| {
                push_modifiers(&modifier, Mods::Standard, attrs);
                attrs.push(("menu_entry", OwnedAttr::Bool(true)));
            },
            with_motion(Vec::new(), motion),
            || {
                {
                    let _anchor = crate::runtime::group_guard(widget_key(
                        "compose_rust::ui::Submenu::anchor",
                    ));
                    let mut row = MenuItem(text).enabled(enabled);
                    if let Some(icon) = icon {
                        row = row.icon(icon);
                    }
                    drop(row);
                }
                let _entries =
                    crate::runtime::group_guard(widget_key("compose_rust::ui::Submenu::entries"));
                content();
            },
        );
    }
}

container!(SubmenuScope);
motion_handler!(SubmenuScope);

// ----- surfaces that come and go ----------------------------------------------------------

/// A `Dialog` or a `Sheet` and its builder: `open` seeds the Renderer's own open state,
/// and `on_dismiss` says once that the user asked to close it.
pub(crate) struct ModalScope {
    modifier: Modifier,
    widget: WidgetKind,
    open: bool,
    scrim: Option<Paint>,
    max_height_fraction: Option<f32>,
    presentation: SheetPresentation,
    max_width: Option<u32>,
    handle: bool,
    detents: SheetDetents,
    drag_to_dismiss: bool,
    on_dismiss: Option<Box<dyn FnMut()>>,
    on_motion_finished: Option<Box<dyn FnMut(MotionFinished)>>,
    done: bool,
}

/// A modal. Compose's `Dialog`, kept in the tree and opened by `open`, so its enter and
/// exit belong to the Renderer.
pub(crate) fn Dialog(open: bool) -> ModalScope {
    ModalScope {
        modifier: Modifier::new(),
        widget: WidgetKind::Dialog,
        open,
        scrim: None,
        max_height_fraction: None,
        presentation: SheetPresentation::Edge,
        max_width: None,
        handle: true,
        detents: SheetDetents::NONE,
        drag_to_dismiss: true,
        on_dismiss: None,
        on_motion_finished: None,
        done: false,
    }
}

/// A surface that slides in from the edge the Renderer chooses. Compose's
/// `ModalBottomSheet`, without a promise about which edge.
pub(crate) fn Sheet(open: bool) -> ModalScope {
    ModalScope {
        modifier: Modifier::new(),
        widget: WidgetKind::Sheet,
        open,
        scrim: None,
        max_height_fraction: None,
        presentation: SheetPresentation::Edge,
        max_width: None,
        handle: true,
        detents: SheetDetents::NONE,
        drag_to_dismiss: true,
        on_dismiss: None,
        on_motion_finished: None,
        done: false,
    }
}

impl ModalScope {
    pub(crate) fn on_dismiss(mut self, handler: impl FnMut() + 'static) -> Self {
        self.on_dismiss = Some(std::boxed::Box::new(handler));
        self
    }

    /// Sets the modal scrim colour, overriding the design system default.
    pub(crate) fn scrim(mut self, paint: impl Into<Paint>) -> Self {
        self.scrim = Some(paint.into());
        self
    }

    /// The tallest the sheet grows, as a fraction of the window's height, above 0 and at
    /// most 1.
    ///
    /// Below it the sheet is as tall as its content; content taller than that stops the
    /// sheet at the fraction and scrolls inside it. A fraction above 1 is taken as 1, and
    /// one that is not above 0 is not sent, which leaves the height to the design system
    /// as it is without this call. A `Dialog` sizes itself to its content and does not
    /// take it.
    pub(crate) fn max_height_fraction(mut self, fraction: f32) -> Self {
        self.max_height_fraction = (fraction > 0.0).then(|| fraction.min(1.0));
        self
    }

    /// What form the sheet takes: an edge drawer (`Edge`, the default) or a centered modal
    /// (`Centered`). A `Dialog` is always centered and does not take this.
    pub(crate) fn presentation(mut self, presentation: SheetPresentation) -> Self {
        self.presentation = presentation;
        self
    }

    /// The maximum width of a centered sheet in dp.
    ///
    /// Zero or absent leaves the width to the design system (560 dp). Content wider than
    /// this or a window narrower than this shrinks the sheet to fit. An edge sheet sizes
    /// its width by its edge and does not take this.
    pub(crate) fn max_width(mut self, max_width_dp: u32) -> Self {
        self.max_width = (max_width_dp > 0).then_some(max_width_dp);
        self
    }

    /// Whether a bottom sheet draws its drag handle at the top of its surface. On by
    /// default.
    ///
    /// Turning it off removes only the handle: the sheet still drags down and closes the
    /// same way. Only a `Sheet` sends it; a `Dialog` has no handle.
    pub(crate) fn handle(mut self, show: bool) -> Self {
        self.handle = show;
        self
    }

    /// The heights a bottom sheet rests at. `MEDIUM | LARGE` opens at half the window and
    /// is pulled up to nearly all of it and back; one of them is that one height; `NONE`
    /// leaves the height to the design system. A centered sheet and one that comes from
    /// the side have no resting heights and ignore it. Only a `Sheet` sends it.
    pub(crate) fn detents(mut self, detents: SheetDetents) -> Self {
        self.detents = detents;
        self
    }

    /// Whether pulling a bottom sheet down closes it. On by default.
    ///
    /// Turned off, the pull stops at the lowest resting height and no dismissal is sent,
    /// so a sheet holding unsaved input is not closed by a stray drag. Escape, the
    /// platform's back and a press outside still ask to close it.
    pub(crate) fn drag_to_dismiss(mut self, enabled: bool) -> Self {
        self.drag_to_dismiss = enabled;
        self
    }

    fn compose(&mut self, content: impl FnOnce()) {
        let modifier = std::mem::take(&mut self.modifier);
        let (widget, open) = (self.widget, self.open);
        // Each is sent only when it says something other than the default, so a sheet
        // that sets neither writes what it always did.
        let detents = if widget == WidgetKind::Sheet {
            self.detents.bits()
        } else {
            0
        };
        let keep_on_drag = widget == WidgetKind::Sheet && !self.drag_to_dismiss;
        let max_height_fraction = self
            .max_height_fraction
            .filter(|_| widget == WidgetKind::Sheet);
        let presentation = self.presentation;
        let max_width = self.max_width.filter(|_| widget == WidgetKind::Sheet);
        // Sent only to turn the handle off, so a sheet that keeps it costs no record.
        let hide_handle = widget == WidgetKind::Sheet && !self.handle;
        let key = if widget == WidgetKind::Dialog {
            widget_key("compose_rust::ui::Dialog")
        } else {
            widget_key("compose_rust::ui::Sheet")
        };
        let scrim = self.scrim;
        let motion = self.on_motion_finished.take();
        emit(
            key,
            widget,
            |attrs| {
                push_modifiers(&modifier, Mods::Standard, attrs);
                attrs.push(("open", OwnedAttr::Bool(open)));
                if let Some(scrim) = scrim {
                    attrs.push(("scrim", super::paint(Some(scrim))));
                }
                if let Some(fraction) = max_height_fraction {
                    attrs.push(("max_height_fraction", OwnedAttr::Float(f64::from(fraction))));
                }
                if widget == WidgetKind::Sheet && presentation != SheetPresentation::Edge {
                    attrs.push((
                        "presentation",
                        OwnedAttr::Int(i64::from(u16::from(presentation))),
                    ));
                }
                if let Some(max_width) = max_width {
                    attrs.push(("max_width", OwnedAttr::Int(i64::from(max_width))));
                }
                if hide_handle {
                    attrs.push(("sheet_handle", OwnedAttr::Bool(false)));
                }
                if detents != 0 {
                    attrs.push(("sheet_detents", OwnedAttr::Int(i64::from(detents))));
                }
                if keep_on_drag {
                    attrs.push(("sheet_drag_to_dismiss", OwnedAttr::Bool(false)));
                }
            },
            with_motion(vec![("ondismiss", unit(self.on_dismiss.take()))], motion),
            content,
        );
    }
}

container!(ModalScope);
motion_handler!(ModalScope);

/// A `Menu` and its builder.
pub(crate) struct MenuScope<'a> {
    modifier: Modifier,
    expanded: bool,
    scrim: Option<Paint>,
    on_dismiss: Option<Box<dyn FnMut()>>,
    anchor: Option<Box<dyn FnOnce() + 'a>>,
    on_motion_finished: Option<Box<dyn FnMut(MotionFinished)>>,
    done: bool,
}

/// A popup hanging off its anchor. Compose's `DropdownMenu`, with the anchor said rather
/// than positioned: the Renderer places the popup.
pub(crate) fn Menu<'a>(expanded: bool) -> MenuScope<'a> {
    MenuScope {
        modifier: Modifier::new(),
        expanded,
        scrim: None,
        on_dismiss: None,
        anchor: None,
        on_motion_finished: None,
        done: false,
    }
}

impl<'a> MenuScope<'a> {
    pub(crate) fn on_dismiss(mut self, handler: impl FnMut() + 'static) -> Self {
        self.on_dismiss = Some(std::boxed::Box::new(handler));
        self
    }

    /// Sets the popup scrim colour, overriding the design system default.
    pub(crate) fn scrim(mut self, paint: impl Into<Paint>) -> Self {
        self.scrim = Some(paint.into());
        self
    }

    /// The widget the menu hangs off. It is the first child on the wire.
    pub(crate) fn anchor(mut self, anchor: impl FnOnce() + 'a) -> Self {
        self.anchor = Some(std::boxed::Box::new(anchor));
        self
    }

    fn compose(&mut self, content: impl FnOnce()) {
        let modifier = std::mem::take(&mut self.modifier);
        let expanded = self.expanded;
        let anchor = self.anchor.take();
        let scrim = self.scrim;
        let motion = self.on_motion_finished.take();
        emit(
            widget_key("compose_rust::ui::Menu"),
            WidgetKind::Menu,
            |attrs| {
                push_modifiers(&modifier, Mods::Standard, attrs);
                attrs.push(("open", OwnedAttr::Bool(expanded)));
                if let Some(scrim) = scrim {
                    attrs.push(("scrim", super::paint(Some(scrim))));
                }
            },
            with_motion(vec![("ondismiss", unit(self.on_dismiss.take()))], motion),
            || {
                if let Some(anchor) = anchor {
                    let _anchor =
                        crate::runtime::group_guard(widget_key("compose_rust::ui::Menu::anchor"));
                    anchor();
                }
                let _entries =
                    crate::runtime::group_guard(widget_key("compose_rust::ui::Menu::entries"));
                content();
            },
        );
    }
}

container!(MenuScope<'a>);
motion_handler!(MenuScope<'a>);

/// A `Popover` and its builder.
pub(crate) struct PopoverScope<'a> {
    modifier: Modifier,
    open: bool,
    placement: Option<PopoverPlacement>,
    align: Option<PopoverAlign>,
    offset: Option<f32>,
    side_box: u32,
    scrim: bool,
    scrim_color: Option<Paint>,
    on_dismiss: Option<Box<dyn FnMut()>>,
    anchor: Option<Box<dyn FnOnce() + 'a>>,
    on_motion_finished: Option<Box<dyn FnMut(MotionFinished)>>,
    done: bool,
}

/// A floating box of any content attached to its anchor.
///
/// The anchor is always drawn. The content is drawn only while `open` is true, and `open`
/// is the application's: pressing outside the box or pressing Escape calls `on_dismiss`
/// once and changes nothing, so the handler is where the application closes it or keeps
/// it open to ask about unsaved work.
///
/// The Renderer places the box. It opens on the side `placement` names, lined up with the
/// edge `align` names, and it moves to the opposite side or slides along the edge when it
/// would otherwise leave the window.
///
/// `modifier` belongs to the floating box, not to the anchor: a shape, a border, a shadow
/// or a material given there replaces the design system's for this box.
pub(crate) fn Popover<'a>(open: bool) -> PopoverScope<'a> {
    PopoverScope {
        modifier: Modifier::new(),
        open,
        placement: None,
        align: None,
        offset: None,
        side_box: 0,
        scrim: false,
        scrim_color: None,
        on_dismiss: None,
        anchor: None,
        on_motion_finished: None,
        done: false,
    }
}

impl<'a> PopoverScope<'a> {
    /// Called once when the user presses outside the box or presses Escape.
    pub(crate) fn on_dismiss(mut self, handler: impl FnMut() + 'static) -> Self {
        self.on_dismiss = Some(std::boxed::Box::new(handler));
        self
    }

    /// The side of the anchor the box opens on. `Bottom` when it is not said.
    pub(crate) fn placement(mut self, placement: PopoverPlacement) -> Self {
        self.placement = Some(placement);
        self
    }

    /// The edge of the anchor the box lines up with. `Start` when it is not said.
    pub(crate) fn align(mut self, align: PopoverAlign) -> Self {
        self.align = Some(align);
        self
    }

    /// The gap between the anchor and the box, in dp. The design system's gap when it is
    /// not said.
    pub(crate) fn offset(mut self, dp: f32) -> Self {
        self.offset = Some(dp);
        self
    }

    /// The box the content opens beside, instead of the anchor: the node `handle` is
    /// bound to when this is called. Along the side `placement` names the content stands
    /// `offset` away from this box; across it, the content still lines up with the anchor.
    /// A handle bound to no node yet sends nothing.
    pub(crate) fn side_box(mut self, handle: &crate::ui::FocusHandle) -> Self {
        self.side_box = handle.bound_node();
        self
    }

    /// Whether the window behind the box is dimmed while it is open. It is not, unless
    /// asked.
    pub(crate) fn scrim(mut self, scrim: bool) -> Self {
        self.scrim = scrim;
        self
    }

    /// Dims the window behind the box with this colour instead of the design system's.
    pub(crate) fn scrim_color(mut self, paint: impl Into<Paint>) -> Self {
        self.scrim_color = Some(paint.into());
        self
    }

    /// The widget the box is attached to. It is the first child on the wire.
    pub(crate) fn anchor(mut self, anchor: impl FnOnce() + 'a) -> Self {
        self.anchor = Some(std::boxed::Box::new(anchor));
        self
    }

    fn compose(&mut self, content: impl FnOnce()) {
        let modifier = std::mem::take(&mut self.modifier);
        let open = self.open;
        let (placement, align, offset) = (self.placement, self.align, self.offset);
        let side_box = self.side_box;
        let (scrim, scrim_color) = (self.scrim, self.scrim_color);
        let anchor = self.anchor.take();
        let motion = self.on_motion_finished.take();
        emit(
            widget_key("compose_rust::ui::Popover"),
            WidgetKind::Popover,
            |attrs| {
                push_modifiers(&modifier, Mods::Standard, attrs);
                attrs.push(("open", OwnedAttr::Bool(open)));
                if let Some(placement) = placement {
                    attrs.push(("placement", role_or_zero(Some(placement))));
                }
                if let Some(align) = align {
                    attrs.push(("align", role_or_zero(Some(align))));
                }
                if let Some(offset) = offset {
                    attrs.push(("offset_dp", OwnedAttr::Float(f64::from(offset))));
                }
                if side_box != 0 {
                    attrs.push(("popover_side_box", OwnedAttr::Int(i64::from(side_box))));
                }
                if let Some(color) = scrim_color {
                    attrs.push(("scrim", super::paint(Some(color))));
                } else if scrim {
                    attrs.push(("scrim", OwnedAttr::Bool(true)));
                }
            },
            with_motion(vec![("ondismiss", unit(self.on_dismiss.take()))], motion),
            || {
                if let Some(anchor) = anchor {
                    let _anchor = crate::runtime::group_guard(widget_key(
                        "compose_rust::ui::Popover::anchor",
                    ));
                    anchor();
                }
                let _content =
                    crate::runtime::group_guard(widget_key("compose_rust::ui::Popover::content"));
                content();
            },
        );
    }
}

container!(PopoverScope<'a>);
motion_handler!(PopoverScope<'a>);

// ----- platform views -------------------------------------------------------------------

/// A `NativeView` and its builder.
pub(crate) struct NativeViewScope {
    modifier: Modifier,
    handle: crate::schema::NativeHandle,
    visible: bool,
    on_focus_change: Option<Box<dyn FnMut(bool)>>,
    done: bool,
}

/// A place in the window for a platform view the application made: a web view, a video
/// surface or a map, as an `NSView`, an `HWND` or an X11 window.
///
/// Make the view against the handle the window reported
/// (`compose_rust::native_view::native_parent`), then hand it over here. The Renderer
/// puts it over this node's rectangle and keeps it there as the layout moves and scrolls,
/// cuts it to what the node's ancestors and any menu, popover or dialog drawn above it
/// leave showing, and hands keyboard focus to it and back. It never destroys the view:
/// once the node is gone, or `NativeHandle::NONE` has replaced the handle, and the batch
/// saying so has been applied, the view is the application's to destroy.
///
/// The node has no size of its own. Give it one with its modifier (a size, a fill, a
/// weight); what the modifier draws shows only where the view does not cover it.
pub(crate) fn NativeView(handle: crate::schema::NativeHandle) -> NativeViewScope {
    NativeViewScope {
        modifier: Modifier::new(),
        handle,
        visible: true,
        on_focus_change: None,
        done: false,
    }
}

impl NativeViewScope {
    /// Whether the view shows. A hidden view stays in the window with everything it holds,
    /// so showing it again shows the same page; only removing the node takes it out.
    pub(crate) fn visible(mut self, visible: bool) -> Self {
        self.visible = visible;
        self
    }

    /// Hears the view take keyboard focus (`true`) and lose it (`false`): a click in it, a
    /// focus request, the window going to the background and coming back.
    pub(crate) fn on_focus_change(mut self, handler: impl FnMut(bool) + 'static) -> Self {
        self.on_focus_change = Some(std::boxed::Box::new(handler));
        self
    }

    fn compose(&mut self, _content: impl FnOnce()) {
        let modifier = std::mem::take(&mut self.modifier);
        let visible = self.visible;
        let handle = self.handle;
        let mut listeners = Vec::new();
        if let Some(mut handler) = self.on_focus_change.take() {
            listeners.push((
                "onnativeviewfocus",
                EventCallback::Value(Rc::new(RefCell::new(move |value: f64| {
                    handler(value != 0.0)
                }))),
            ));
        }
        let _group = crate::runtime::group_guard(widget_key("compose_rust::ui::NativeView"));
        // The node and the handle last written for it. The handle is a command rather than
        // a property, so it goes out only when it changed or the node is new.
        let sent: Rc<std::cell::Cell<(u32, u64)>> =
            crate::runtime::remember(|| Rc::new(std::cell::Cell::new((0, 0))));
        super::emit_node(
            WidgetKind::NativeView,
            |attrs| {
                push_modifiers(&modifier, Mods::Standard, attrs);
                if !visible {
                    attrs.push(("native_visible", OwnedAttr::Bool(false)));
                }
            },
            listeners,
            // A NativeView takes no children: the content is the place to write the
            // command, because it runs with the node's id at hand.
            || {
                crate::runtime::with_composer(|composer| {
                    let Some(node) = composer.node_stack.last().map(|context| context.parent)
                    else {
                        return;
                    };
                    let (sent_node, sent_handle) = sent.get();
                    // A new node with no view needs nothing written: it has none yet.
                    let unchanged = if sent_node == node {
                        sent_handle == handle.0
                    } else {
                        handle.is_none()
                    };
                    if !unchanged {
                        composer.writer.batch_mut().attach_native_view(node, handle);
                    }
                    sent.set((node, handle.0));
                });
            },
        );
    }
}

composed_on_drop!(NativeViewScope);

// ----- media players --------------------------------------------------------------------

/// A `VideoPlayer` or an `AudioPlayer` and its builder.
pub(crate) struct MediaPlayerScope {
    modifier: Modifier,
    widget: WidgetKind,
    source: crate::ui::MediaSource,
    playing: bool,
    muted: bool,
    volume: Option<f32>,
    looping: bool,
    rate: Option<f32>,
    controls: bool,
    position_interval: Option<std::time::Duration>,
    description: Option<String>,
    background: bool,
    poster: Option<u32>,
    content_scale: Option<ContentScale>,
    controller: Option<crate::ui::MediaController>,
    on_state_changed: Option<Box<dyn FnMut(crate::ui::MediaEvent)>>,
    on_error: Option<Box<dyn FnMut(crate::ui::MediaFailure)>>,
    done: bool,
}

fn media_player(widget: WidgetKind, source: crate::ui::MediaSource) -> MediaPlayerScope {
    MediaPlayerScope {
        modifier: Modifier::new(),
        widget,
        source,
        playing: false,
        muted: false,
        volume: None,
        looping: false,
        rate: None,
        controls: true,
        position_interval: None,
        description: None,
        background: false,
        poster: None,
        content_scale: None,
        controller: None,
        on_state_changed: None,
        on_error: None,
        done: false,
    }
}

/// A video, played by the platform's player and drawn into the node like a picture.
pub(crate) fn VideoPlayer(source: crate::ui::MediaSource) -> MediaPlayerScope {
    media_player(WidgetKind::VideoPlayer, source)
}

/// A sound, played by the platform's player, with the design system's controls.
pub(crate) fn AudioPlayer(source: crate::ui::MediaSource) -> MediaPlayerScope {
    media_player(WidgetKind::AudioPlayer, source)
}

impl MediaPlayerScope {
    /// Whether the application wants it playing. The Renderer follows a change of this
    /// value; the user can still pause with the controls or a media key, which the state
    /// handler hears.
    pub(crate) fn playing(mut self, playing: bool) -> Self {
        self.playing = playing;
        self
    }

    /// Whether the sound is off.
    pub(crate) fn muted(mut self, muted: bool) -> Self {
        self.muted = muted;
        self
    }

    /// How loud, from 0 to 1. A value outside is taken to the nearer end.
    pub(crate) fn volume(mut self, volume: f32) -> Self {
        self.volume = Some(volume);
        self
    }

    /// Whether it starts again from the beginning at the end.
    pub(crate) fn looping(mut self, looping: bool) -> Self {
        self.looping = looping;
        self
    }

    /// How fast, from 0.5 to 2. A value outside is taken to the nearer end.
    pub(crate) fn rate(mut self, rate: f32) -> Self {
        self.rate = Some(rate);
        self
    }

    /// Whether the design system draws the controls. Without them the application draws
    /// its own and drives the player through a controller.
    pub(crate) fn controls(mut self, controls: bool) -> Self {
        self.controls = controls;
        self
    }

    /// How often a playing player reports its position. Zero is never; less than 100 ms
    /// is 100 ms. Once a second when it is not said.
    pub(crate) fn position_interval(mut self, interval: std::time::Duration) -> Self {
        self.position_interval = Some(interval);
        self
    }

    /// What the media is: shown beside an audio player's controls, its accessible name,
    /// and the title the system's now playing display shows.
    pub(crate) fn description(mut self, description: impl Into<String>) -> Self {
        self.description = Some(description.into());
        self
    }

    /// Whether it keeps playing while the application is in the background. It pauses
    /// there unless asked; on iOS and Android the application has to declare background
    /// audio for this to be allowed.
    pub(crate) fn background(mut self, background: bool) -> Self {
        self.background = background;
        self
    }

    /// A raster asset drawn before the first frame of a video.
    pub(crate) fn poster(mut self, asset_id: u32) -> Self {
        self.poster = Some(asset_id);
        self
    }

    /// How a video sits in the node, as an `Image` does. `Fit` when it is not said.
    pub(crate) fn content_scale(mut self, scale: ContentScale) -> Self {
        self.content_scale = Some(scale);
        self
    }

    /// Binds a controller to this player.
    pub(crate) fn controller(mut self, controller: &crate::ui::MediaController) -> Self {
        self.controller = Some(controller.clone());
        self
    }

    /// Hears the player's state change and, while it plays, its position reports.
    pub(crate) fn on_state_changed(
        mut self,
        handler: impl FnMut(crate::ui::MediaEvent) + 'static,
    ) -> Self {
        self.on_state_changed = Some(std::boxed::Box::new(handler));
        self
    }

    /// Hears the player fail.
    pub(crate) fn on_error(
        mut self,
        handler: impl FnMut(crate::ui::MediaFailure) + 'static,
    ) -> Self {
        self.on_error = Some(std::boxed::Box::new(handler));
        self
    }

    fn compose(&mut self, content: impl FnOnce()) {
        let modifier = std::mem::take(&mut self.modifier);
        let widget = self.widget;
        let source = std::mem::replace(&mut self.source, crate::ui::MediaSource::Asset(0));
        let (playing, muted, looping, controls, background) = (
            self.playing,
            self.muted,
            self.looping,
            self.controls,
            self.background,
        );
        let (volume, rate, interval) = (self.volume, self.rate, self.position_interval);
        let description = self.description.take();
        let (poster, content_scale) = (self.poster, self.content_scale);
        let controller = self.controller.take();
        let mut listeners = Vec::new();
        let state_handler = self.on_state_changed.take();
        if controller.is_some() || state_handler.is_some() {
            let reader = controller.clone();
            let mut handler = state_handler;
            listeners.push((
                "onmediastatechanged",
                EventCallback::Media(Rc::new(RefCell::new(
                    move |event: crate::ui::MediaEvent| {
                        if let Some(reader) = &reader {
                            reader.read(&event);
                        }
                        if let Some(handler) = handler.as_mut() {
                            handler(event);
                        }
                    },
                ))),
            ));
        }
        let error_handler = self.on_error.take();
        if controller.is_some() || error_handler.is_some() {
            let reader = controller.clone();
            let mut handler = error_handler;
            listeners.push((
                "onmediaerror",
                EventCallback::MediaError(Rc::new(RefCell::new(
                    move |failure: crate::ui::MediaFailure| {
                        if let Some(reader) = &reader {
                            reader.failed();
                        }
                        if let Some(handler) = handler.as_mut() {
                            handler(failure);
                        }
                    },
                ))),
            ));
        }
        crate::ui::media::bind_media_controller(controller.as_ref());
        let key = if widget == WidgetKind::VideoPlayer {
            widget_key("compose_rust::ui::VideoPlayer")
        } else {
            widget_key("compose_rust::ui::AudioPlayer")
        };
        emit(
            key,
            widget,
            |attrs| {
                push_modifiers(&modifier, Mods::Standard, attrs);
                match source {
                    crate::ui::MediaSource::Url(url) => {
                        attrs.push(("media_url", OwnedAttr::Text(url)));
                    }
                    crate::ui::MediaSource::Asset(id) => {
                        attrs.push(("media_asset", OwnedAttr::Int(i64::from(id))));
                    }
                }
                // The booleans are written every time, so turning one off is a change the
                // Renderer sees rather than a property that went quiet.
                attrs.push(("media_playing", OwnedAttr::Bool(playing)));
                attrs.push(("media_muted", OwnedAttr::Bool(muted)));
                if let Some(volume) = volume {
                    let volume = if volume.is_finite() {
                        volume.clamp(0.0, 1.0)
                    } else {
                        1.0
                    };
                    attrs.push(("media_volume", OwnedAttr::Float(f64::from(volume))));
                }
                attrs.push(("media_looping", OwnedAttr::Bool(looping)));
                if let Some(rate) = rate {
                    let rate = if rate.is_finite() {
                        rate.clamp(0.5, 2.0)
                    } else {
                        1.0
                    };
                    attrs.push(("media_rate", OwnedAttr::Float(f64::from(rate))));
                }
                attrs.push(("media_controls", OwnedAttr::Bool(controls)));
                if let Some(interval) = interval {
                    let ms = u32::try_from(interval.as_millis()).unwrap_or(u32::MAX);
                    attrs.push(("media_position_interval_ms", OwnedAttr::Int(i64::from(ms))));
                }
                if let Some(poster) = poster {
                    attrs.push(("video_poster", OwnedAttr::Int(i64::from(poster))));
                }
                if let Some(scale) = content_scale {
                    attrs.push(("content_scale", role_or_zero(Some(scale))));
                }
                if let Some(description) = description {
                    attrs.push(("media_description", OwnedAttr::Text(description)));
                }
                if background {
                    attrs.push(("media_background", OwnedAttr::Bool(true)));
                }
            },
            listeners,
            content,
        );
    }
}

container!(MediaPlayerScope);

/// A `Tabs` and its builder.
pub(crate) struct TabsScope {
    modifier: Modifier,
    color: Option<Paint>,
    selected_index: usize,
    on_motion_finished: Option<Box<dyn FnMut(MotionFinished)>>,
    done: bool,
}

/// A row of tabs; each child is one tab, and a tap is that child's own click. Compose's
/// `TabRow`.
pub(crate) fn Tabs(selected_index: usize) -> TabsScope {
    TabsScope {
        modifier: Modifier::new(),
        color: None,
        selected_index,
        on_motion_finished: None,
        done: false,
    }
}

impl TabsScope {
    /// The mark that shows which tab is selected.
    pub(crate) fn color(mut self, paint: Paint) -> Self {
        self.color = Some(paint);
        self
    }

    fn compose(&mut self, content: impl FnOnce()) {
        let modifier = std::mem::take(&mut self.modifier);
        let (color, selected_index) = (self.color, self.selected_index);
        let motion = self.on_motion_finished.take();
        emit(
            widget_key("compose_rust::ui::Tabs"),
            WidgetKind::Tabs,
            |attrs| {
                push_modifiers(&modifier, Mods::Standard, attrs);
                attrs.push(("color", super::paint(color)));
                attrs.push(("selected_index", OwnedAttr::Int(selected_index as i64)));
            },
            with_motion(Vec::new(), motion),
            content,
        );
    }
}

container!(TabsScope);
motion_handler!(TabsScope);

/// A `TopAppBar` and its builder.
pub(crate) struct TopAppBarScope {
    modifier: Modifier,
    title: String,
    separator: Option<bool>,
    on_motion_finished: Option<Box<dyn FnMut(MotionFinished)>>,
    done: bool,
}

/// The bar across the top of a screen; its children are its content. Compose's
/// `TopAppBar`, with the title a property so the Renderer can find it.
pub(crate) fn TopAppBar() -> TopAppBarScope {
    TopAppBarScope {
        modifier: Modifier::new(),
        title: String::new(),
        separator: None,
        on_motion_finished: None,
        done: false,
    }
}

impl TopAppBarScope {
    pub(crate) fn title(mut self, title: impl Into<String>) -> Self {
        self.title = title.into();
        self
    }

    /// Whether to draw the design system's hairline separator under the bar.
    ///
    /// When unset, the active design system decides (e.g. Cupertino, Fluent and GNOME draw one;
    /// Material 3 and Deepin do not; setting a custom border on the bar also suppresses it).
    pub(crate) fn hairline(mut self, show: bool) -> Self {
        self.separator = Some(show);
        self
    }

    /// Alias for [`Self::hairline`].
    pub(crate) fn separator(mut self, show: bool) -> Self {
        self.separator = Some(show);
        self
    }

    fn compose(&mut self, content: impl FnOnce()) {
        let modifier = std::mem::take(&mut self.modifier);
        let title = std::mem::take(&mut self.title);
        let separator = self.separator;
        let motion = self.on_motion_finished.take();
        emit(
            widget_key("compose_rust::ui::TopAppBar"),
            WidgetKind::TopAppBar,
            |attrs| {
                push_modifiers(&modifier, Mods::Standard, attrs);
                attrs.push(("text", OwnedAttr::Text(title)));
                if let Some(separator) = separator {
                    attrs.push(("separator", OwnedAttr::Bool(separator)));
                }
            },
            with_motion(Vec::new(), motion),
            content,
        );
    }
}

container!(TopAppBarScope);
motion_handler!(TopAppBarScope);

/// A `Tooltip` and its builder.
pub(crate) struct TooltipScope {
    modifier: Modifier,
    text: String,
    on_motion_finished: Option<Box<dyn FnMut(MotionFinished)>>,
    done: bool,
}

/// An explanation attached to its child, which assistive technology reads too. Compose's
/// `TooltipBox`.
pub(crate) fn Tooltip(text: impl Into<String>) -> TooltipScope {
    TooltipScope {
        modifier: Modifier::new(),
        text: text.into(),
        on_motion_finished: None,
        done: false,
    }
}

impl TooltipScope {
    fn compose(&mut self, content: impl FnOnce()) {
        let modifier = std::mem::take(&mut self.modifier);
        let text = std::mem::take(&mut self.text);
        let motion = self.on_motion_finished.take();
        emit(
            widget_key("compose_rust::ui::Tooltip"),
            WidgetKind::Tooltip,
            |attrs| {
                push_modifiers(&modifier, Mods::Standard, attrs);
                attrs.push(("text", OwnedAttr::Text(text)));
            },
            with_motion(Vec::new(), motion),
            content,
        );
    }
}

container!(TooltipScope);
motion_handler!(TooltipScope);

// ----- frames and navigation --------------------------------------------------------------

/// Composes one slot of a frame: a ScaffoldSlot node holding `content`, in a group of its
/// own so that a slot coming and going leaves the others where they were.
fn slot(role: SlotRole, key: u64, content: impl FnOnce()) {
    emit(
        key,
        WidgetKind::ScaffoldSlot,
        |attrs| attrs.push(("slot", OwnedAttr::Int(i64::from(u16::from(role))))),
        Vec::new(),
        content,
    );
}

type Slot<'a> = Option<Box<dyn FnOnce() + 'a>>;

/// A `Scaffold` and its builder.
pub(crate) struct ScaffoldScope<'a> {
    modifier: Modifier,
    top_bar: Slot<'a>,
    bottom_bar: Slot<'a>,
    floating_action: Slot<'a>,
    on_motion_finished: Option<Box<dyn FnMut(MotionFinished)>>,
    done: bool,
}

/// The screen's frame: which slots it has filled, and the page. Compose's `Scaffold`.
/// What each slot becomes on this platform at this width is the Renderer's decision.
///
/// The Modifier carries the two things a frame takes: `background` and `material`.
pub(crate) fn Scaffold<'a>() -> ScaffoldScope<'a> {
    ScaffoldScope {
        modifier: Modifier::new(),
        top_bar: None,
        bottom_bar: None,
        floating_action: None,
        on_motion_finished: None,
        done: false,
    }
}

impl<'a> ScaffoldScope<'a> {
    pub(crate) fn top_bar(mut self, bar: impl FnOnce() + 'a) -> Self {
        self.top_bar = Some(std::boxed::Box::new(bar));
        self
    }

    pub(crate) fn bottom_bar(mut self, bar: impl FnOnce() + 'a) -> Self {
        self.bottom_bar = Some(std::boxed::Box::new(bar));
        self
    }

    pub(crate) fn floating_action(mut self, action: impl FnOnce() + 'a) -> Self {
        self.floating_action = Some(std::boxed::Box::new(action));
        self
    }

    fn compose(&mut self, content: impl FnOnce()) {
        let modifier = std::mem::take(&mut self.modifier);
        let (top_bar, bottom_bar, floating_action) = (
            self.top_bar.take(),
            self.bottom_bar.take(),
            self.floating_action.take(),
        );
        let motion = self.on_motion_finished.take();
        emit(
            widget_key("compose_rust::ui::Scaffold"),
            WidgetKind::Scaffold,
            |attrs| push_modifiers(&modifier, Mods::Scaffold, attrs),
            with_motion(Vec::new(), motion),
            || {
                if let Some(bar) = top_bar {
                    slot(
                        SlotRole::TopBar,
                        widget_key("compose_rust::ui::Scaffold::top_bar"),
                        bar,
                    );
                }
                if let Some(bar) = bottom_bar {
                    slot(
                        SlotRole::BottomBar,
                        widget_key("compose_rust::ui::Scaffold::bottom_bar"),
                        bar,
                    );
                }
                if let Some(action) = floating_action {
                    slot(
                        SlotRole::FloatingAction,
                        widget_key("compose_rust::ui::Scaffold::floating_action"),
                        action,
                    );
                }
                slot(
                    SlotRole::Content,
                    widget_key("compose_rust::ui::Scaffold::content"),
                    content,
                );
            },
        );
    }
}

container!(ScaffoldScope<'a>);
motion_handler!(ScaffoldScope<'a>);

/// A `Navigation` and its builder.
pub(crate) struct NavigationScope<'a> {
    modifier: Modifier,
    selected_index: usize,
    compact: CompactNavigation,
    head: Slot<'a>,
    foot: Slot<'a>,
    on_motion_finished: Option<Box<dyn FnMut(MotionFinished)>>,
    done: bool,
}

/// A set of destinations and the screen they lead to. The children that are
/// `NavigationItem`s are the destinations; whether they are a bar, a rail or a drawer is
/// the Renderer's choice. Compose's `NavigationSuiteScaffold`.
pub(crate) fn Navigation<'a>(selected_index: usize) -> NavigationScope<'a> {
    NavigationScope {
        modifier: Modifier::new(),
        selected_index,
        compact: CompactNavigation::Default,
        head: None,
        foot: None,
        on_motion_finished: None,
        done: false,
    }
}

impl<'a> NavigationScope<'a> {
    /// What the destinations become in a compact window.
    ///
    /// Without it the design system answers, which is a bottom bar on most of them. An
    /// application whose own reference draws a compact window differently says so here:
    /// `Sidebar` puts the sidebar away behind a toggle on every design system, `None`
    /// leaves the destinations off a compact window so the screen can reach them its own
    /// way, and `Floating` draws them as a pill-shaped bar floating over the bottom of the
    /// page. Medium and Expanded windows keep the design system's rail and drawer whatever
    /// this says, and the screen still never asks how wide the window is.
    pub(crate) fn compact(mut self, compact: CompactNavigation) -> Self {
        self.compact = compact;
        self
    }

    /// What sits above the destinations in a strip.
    pub(crate) fn head(mut self, head: impl FnOnce() + 'a) -> Self {
        self.head = Some(std::boxed::Box::new(head));
        self
    }

    /// What sits below them.
    pub(crate) fn foot(mut self, foot: impl FnOnce() + 'a) -> Self {
        self.foot = Some(std::boxed::Box::new(foot));
        self
    }

    fn compose(&mut self, content: impl FnOnce()) {
        let modifier = std::mem::take(&mut self.modifier);
        let selected_index = self.selected_index;
        let compact = self.compact;
        let (head, foot) = (self.head.take(), self.foot.take());
        let motion = self.on_motion_finished.take();
        emit(
            widget_key("compose_rust::ui::Navigation"),
            WidgetKind::Navigation,
            |attrs| {
                push_modifiers(&modifier, Mods::Standard, attrs);
                attrs.push(("selected_index", OwnedAttr::Int(selected_index as i64)));
                // No choice is the default, and the default is not sent: a navigation that
                // says nothing travels exactly as it did before there was a choice.
                if compact != CompactNavigation::Default {
                    attrs.push((
                        "compact_navigation",
                        OwnedAttr::Int(i64::from(u16::from(compact))),
                    ));
                }
            },
            with_motion(Vec::new(), motion),
            || {
                if let Some(head) = head {
                    slot(
                        SlotRole::TopBar,
                        widget_key("compose_rust::ui::Navigation::head"),
                        head,
                    );
                }
                if let Some(foot) = foot {
                    slot(
                        SlotRole::BottomBar,
                        widget_key("compose_rust::ui::Navigation::foot"),
                        foot,
                    );
                }
                let _destinations = crate::runtime::group_guard(widget_key(
                    "compose_rust::ui::Navigation::content",
                ));
                content();
            },
        );
    }
}

container!(NavigationScope<'a>);
motion_handler!(NavigationScope<'a>);

/// A `NavigationItem` and its builder.
pub(crate) struct NavigationItemScope {
    modifier: Modifier,
    text: String,
    icon: Option<IconRole>,
    color: Option<Paint>,
    enabled: bool,
    section: Option<String>,
    count: Option<u32>,
    on_click: Option<Box<dyn FnMut()>>,
    on_motion_finished: Option<Box<dyn FnMut(MotionFinished)>>,
    done: bool,
}

/// One destination inside a `Navigation`. Compose's `NavigationSuiteItem`.
pub(crate) fn NavigationItem(text: impl Into<String>) -> NavigationItemScope {
    NavigationItemScope {
        modifier: Modifier::new(),
        text: text.into(),
        icon: None,
        color: None,
        enabled: true,
        section: None,
        count: None,
        on_click: None,
        on_motion_finished: None,
        done: false,
    }
}

impl NavigationItemScope {
    pub(crate) fn icon(mut self, icon: IconRole) -> Self {
        self.icon = Some(icon);
        self
    }

    pub(crate) fn color(mut self, paint: Paint) -> Self {
        self.color = Some(paint);
        self
    }

    pub(crate) fn enabled(mut self, enabled: bool) -> Self {
        self.enabled = enabled;
        self
    }

    /// The named group of the strip this destination belongs to.
    pub(crate) fn section(mut self, section: impl Into<String>) -> Self {
        self.section = Some(section.into());
        self
    }

    /// How many things the destination holds.
    pub(crate) fn count(mut self, count: u32) -> Self {
        self.count = Some(count);
        self
    }

    pub(crate) fn on_click(mut self, handler: impl FnMut() + 'static) -> Self {
        self.on_click = Some(std::boxed::Box::new(handler));
        self
    }

    fn compose(&mut self, content: impl FnOnce()) {
        let modifier = std::mem::take(&mut self.modifier);
        let text = std::mem::take(&mut self.text);
        let section = self.section.take();
        let (icon, color, enabled, count) = (self.icon, self.color, self.enabled, self.count);
        let motion = self.on_motion_finished.take();
        emit(
            widget_key("compose_rust::ui::NavigationItem"),
            WidgetKind::NavigationItem,
            |attrs| {
                push_modifiers(&modifier, Mods::Standard, attrs);
                attrs.push(("text", OwnedAttr::Text(text)));
                attrs.push(("icon", super::role(icon)));
                attrs.push(("color", super::paint(color)));
                attrs.push(("enabled", OwnedAttr::Bool(enabled)));
                attrs.push(("section", optional_text(section)));
                // The badge's own property: absent is no count, which is not a count of 0.
                attrs.push((
                    "count",
                    count.map_or(OwnedAttr::None, |count| OwnedAttr::Int(i64::from(count))),
                ));
            },
            with_motion(vec![("onclick", unit(self.on_click.take()))], motion),
            content,
        );
    }
}

composed_on_drop!(NavigationItemScope);
motion_handler!(NavigationItemScope);

// ----- small things ---------------------------------------------------------------------

/// A `FileDropTarget` and its builder.
pub(crate) struct FileDropTargetScope {
    modifier: Modifier,
    alignment: Option<Alignment>,
    on_files_entered: Option<Box<dyn FnMut()>>,
    on_files_left: Option<Box<dyn FnMut()>>,
    on_files_dropped: Option<Box<dyn FnMut(FileDrop)>>,
    on_motion_finished: Option<Box<dyn FnMut(MotionFinished)>>,
    done: bool,
}

/// A place files may be dropped. Desktop only in effect.
pub(crate) fn FileDropTarget() -> FileDropTargetScope {
    FileDropTargetScope {
        modifier: Modifier::new(),
        alignment: None,
        on_files_entered: None,
        on_files_left: None,
        on_files_dropped: None,
        on_motion_finished: None,
        done: false,
    }
}

impl FileDropTargetScope {
    pub(crate) fn alignment(mut self, alignment: Alignment) -> Self {
        self.alignment = Some(alignment);
        self
    }

    pub(crate) fn on_files_entered(mut self, handler: impl FnMut() + 'static) -> Self {
        self.on_files_entered = Some(std::boxed::Box::new(handler));
        self
    }

    /// Runs once when files that entered this target leave it without being dropped: onto
    /// another node or empty space, out of the window, or a cancelled drag.
    pub(crate) fn on_files_left(mut self, handler: impl FnMut() + 'static) -> Self {
        self.on_files_left = Some(std::boxed::Box::new(handler));
        self
    }

    pub(crate) fn on_files_dropped(mut self, handler: impl FnMut(FileDrop) + 'static) -> Self {
        self.on_files_dropped = Some(std::boxed::Box::new(handler));
        self
    }

    fn compose(&mut self, content: impl FnOnce()) {
        let modifier = std::mem::take(&mut self.modifier);
        let alignment = self.alignment;
        let dropped: EventCallback = match self.on_files_dropped.take() {
            Some(handler) => EventCallback::Files(Rc::new(RefCell::new(handler))),
            None => EventCallback::Files(Rc::new(RefCell::new(|_: FileDrop| {}))),
        };
        let motion = self.on_motion_finished.take();
        emit(
            widget_key("compose_rust::ui::FileDropTarget"),
            WidgetKind::FileDropTarget,
            |attrs| {
                push_modifiers(&modifier, Mods::Standard, attrs);
                attrs.push(("alignment", super::role(alignment)));
            },
            with_motion(
                vec![
                    ("onfilesentered", unit(self.on_files_entered.take())),
                    ("onfilesleft", unit(self.on_files_left.take())),
                    ("onfilesdropped", dropped),
                ],
                motion,
            ),
            content,
        );
    }
}

container!(FileDropTargetScope);
motion_handler!(FileDropTargetScope);

/// A `Chip` and its builder.
pub(crate) struct ChipScope {
    modifier: Modifier,
    text: String,
    icon: Option<IconRole>,
    selected: bool,
    enabled: bool,
    max_lines: Option<u32>,
    overflow: Option<TextOverflow>,
    line_height_em: Option<f32>,
    on_click: Option<Box<dyn FnMut()>>,
    on_motion_finished: Option<Box<dyn FnMut(MotionFinished)>>,
    done: bool,
}

/// A small token that is chosen or filters. Compose's `FilterChip`.
pub(crate) fn Chip(text: impl Into<String>) -> ChipScope {
    ChipScope {
        modifier: Modifier::new(),
        text: text.into(),
        icon: None,
        selected: false,
        enabled: true,
        max_lines: None,
        overflow: None,
        line_height_em: None,
        on_click: None,
        on_motion_finished: None,
        done: false,
    }
}

impl ChipScope {
    pub(crate) fn icon(mut self, icon: IconRole) -> Self {
        self.icon = Some(icon);
        self
    }

    pub(crate) fn selected(mut self, selected: bool) -> Self {
        self.selected = selected;
        self
    }

    pub(crate) fn enabled(mut self, enabled: bool) -> Self {
        self.enabled = enabled;
        self
    }

    /// How many lines the label may take. A label is one line unless this says more, so a
    /// chip label is one line unless this says more.
    pub(crate) fn max_lines(mut self, lines: u32) -> Self {
        self.max_lines = Some(lines);
        self
    }

    /// What happens to a label longer than its lines.
    pub(crate) fn overflow(mut self, overflow: TextOverflow) -> Self {
        self.overflow = Some(overflow);
        self
    }

    /// The label's line height as a multiple of its font size, like CSS's unitless
    /// `line-height`. NaN, zero, a negative value or an infinity sends nothing, and the
    /// label keeps the design system's line height.
    pub(crate) fn line_height_em(mut self, em: f32) -> Self {
        self.line_height_em = Some(em);
        self
    }

    pub(crate) fn on_click(mut self, handler: impl FnMut() + 'static) -> Self {
        self.on_click = Some(std::boxed::Box::new(handler));
        self
    }

    fn compose(&mut self, content: impl FnOnce()) {
        let modifier = std::mem::take(&mut self.modifier);
        let text = std::mem::take(&mut self.text);
        let (max_lines, overflow) = (self.max_lines, self.overflow);
        let line_height_em = self.line_height_em;
        let (icon, selected, enabled) = (self.icon, self.selected, self.enabled);
        let motion = self.on_motion_finished.take();
        emit(
            widget_key("compose_rust::ui::Chip"),
            WidgetKind::Chip,
            |attrs| {
                push_modifiers(&modifier, Mods::Chip, attrs);
                attrs.push(("text", OwnedAttr::Text(text)));
                attrs.push(("icon", super::role(icon)));
                attrs.push(("checked", OwnedAttr::Bool(selected)));
                attrs.push(("enabled", OwnedAttr::Bool(enabled)));
                lines_and_overflow(max_lines, overflow, attrs);
                push_line_height_em(line_height_em, attrs);
            },
            with_motion(vec![("onclick", unit(self.on_click.take()))], motion),
            content,
        );
    }
}

composed_on_drop!(ChipScope);
motion_handler!(ChipScope);

/// A `FloatingAction` and its builder.
pub(crate) struct FloatingActionScope {
    modifier: Modifier,
    text: String,
    icon: Option<IconRole>,
    on_click: Option<Box<dyn FnMut()>>,
    on_motion_finished: Option<Box<dyn FnMut(MotionFinished)>>,
    done: bool,
}

/// The one action a screen is about. Compose's `ExtendedFloatingActionButton`; where it
/// goes is the design system's answer.
pub(crate) fn FloatingAction(text: impl Into<String>) -> FloatingActionScope {
    FloatingActionScope {
        modifier: Modifier::new(),
        text: text.into(),
        icon: None,
        on_click: None,
        on_motion_finished: None,
        done: false,
    }
}

impl FloatingActionScope {
    pub(crate) fn icon(mut self, icon: IconRole) -> Self {
        self.icon = Some(icon);
        self
    }

    pub(crate) fn on_click(mut self, handler: impl FnMut() + 'static) -> Self {
        self.on_click = Some(std::boxed::Box::new(handler));
        self
    }

    fn compose(&mut self, content: impl FnOnce()) {
        let modifier = std::mem::take(&mut self.modifier);
        let text = std::mem::take(&mut self.text);
        let icon = self.icon;
        let motion = self.on_motion_finished.take();
        emit(
            widget_key("compose_rust::ui::FloatingAction"),
            WidgetKind::FloatingAction,
            |attrs| {
                push_modifiers(&modifier, Mods::None, attrs);
                attrs.push(("text", OwnedAttr::Text(text)));
                attrs.push(("icon", super::role(icon)));
            },
            with_motion(vec![("onclick", unit(self.on_click.take()))], motion),
            content,
        );
    }
}

composed_on_drop!(FloatingActionScope);
motion_handler!(FloatingActionScope);

/// A `Badge` and its builder.
pub(crate) struct BadgeScope {
    modifier: Modifier,
    value: Option<u32>,
    text: Option<String>,
    color: Option<ColorRole>,
    on_motion_finished: Option<Box<dyn FnMut(MotionFinished)>>,
    done: bool,
}

/// A count, a word or a dot, on its child or on its own. Compose's `BadgedBox` and `Badge`.
pub(crate) fn Badge() -> BadgeScope {
    BadgeScope {
        modifier: Modifier::new(),
        value: None,
        text: None,
        color: None,
        on_motion_finished: None,
        done: false,
    }
}

impl BadgeScope {
    /// How many.
    pub(crate) fn value(mut self, value: u32) -> Self {
        self.value = Some(value);
        self
    }

    /// One short word, shown where a count would be.
    pub(crate) fn text(mut self, text: impl Into<String>) -> Self {
        self.text = Some(text.into());
        self
    }

    /// The role the mark is filled with; the error role where it is not given.
    pub(crate) fn color(mut self, role: ColorRole) -> Self {
        self.color = Some(role);
        self
    }

    fn compose(&mut self, content: impl FnOnce()) {
        let modifier = std::mem::take(&mut self.modifier);
        let text = self.text.take();
        let (value, color) = (self.value, self.color);
        let motion = self.on_motion_finished.take();
        emit(
            widget_key("compose_rust::ui::Badge"),
            WidgetKind::Badge,
            |attrs| {
                push_modifiers(&modifier, Mods::Standard, attrs);
                attrs.push((
                    "count",
                    value.map_or(OwnedAttr::None, |value| OwnedAttr::Int(i64::from(value))),
                ));
                attrs.push(("text", optional_text(text)));
                attrs.push(("color", super::paint(color.map(Paint::Role))));
            },
            with_motion(Vec::new(), motion),
            content,
        );
    }
}

container!(BadgeScope);
motion_handler!(BadgeScope);

/// A `SplitPane` and its builder.
pub(crate) struct SplitPaneScope {
    modifier: Modifier,
    value: Option<f32>,
    min: Option<f32>,
    max: Option<f32>,
    collapsible: bool,
    collapse_below: Option<f32>,
    selected_index: usize,
    label: Option<String>,
    on_change: Option<Box<dyn FnMut(f32)>>,
    on_dismiss: Option<Box<dyn FnMut()>>,
    on_motion_finished: Option<Box<dyn FnMut(MotionFinished)>>,
    done: bool,
}

/// A side pane and a body with a divider the user drags. Exactly two children, side pane
/// first. The drag is reported once, when it ends.
pub(crate) fn SplitPane() -> SplitPaneScope {
    SplitPaneScope {
        modifier: Modifier::new(),
        value: None,
        min: None,
        max: None,
        collapsible: false,
        collapse_below: None,
        selected_index: 0,
        label: None,
        on_change: None,
        on_dismiss: None,
        on_motion_finished: None,
        done: false,
    }
}

impl SplitPaneScope {
    /// The side pane's width in dp, or 0 to open it folded.
    pub(crate) fn value(mut self, dp: f32) -> Self {
        self.value = Some(dp);
        self
    }

    pub(crate) fn min(mut self, dp: f32) -> Self {
        self.min = Some(dp);
        self
    }

    pub(crate) fn max(mut self, dp: f32) -> Self {
        self.max = Some(dp);
        self
    }

    pub(crate) fn collapsible(mut self, collapsible: bool) -> Self {
        self.collapsible = collapsible;
        self
    }

    /// The split pane's own width in dp below which it shows one pane at a time, the one
    /// `selected_index` names. At or above it the panes are never stacked, and the design
    /// system still decides between two columns and a side pane laid over the body.
    ///
    /// Without it the line is the size class's: stacked below 600 dp. 0 is the same as not
    /// calling this. The width is measured on the Renderer, so crossing the line sends the
    /// Host nothing. A negative or non-finite width is reported as a protocol error and
    /// the split pane is drawn as if it had none.
    pub(crate) fn collapse_below(mut self, dp: f32) -> Self {
        self.collapse_below = Some(dp);
        self
    }

    /// Which pane shows when only one fits: 0 the side pane, 1 the body.
    pub(crate) fn selected_index(mut self, index: usize) -> Self {
        self.selected_index = index;
        self
    }

    /// What a screen reader calls the divider.
    pub(crate) fn label(mut self, label: impl Into<String>) -> Self {
        self.label = Some(label.into());
        self
    }

    pub(crate) fn on_change(mut self, handler: impl FnMut(f32) + 'static) -> Self {
        self.on_change = Some(std::boxed::Box::new(handler));
        self
    }

    pub(crate) fn on_dismiss(mut self, handler: impl FnMut() + 'static) -> Self {
        self.on_dismiss = Some(std::boxed::Box::new(handler));
        self
    }

    fn compose(&mut self, content: impl FnOnce()) {
        let modifier = std::mem::take(&mut self.modifier);
        let label = self.label.take();
        let (value, min, max, collapsible, collapse_below, selected_index) = (
            self.value,
            self.min,
            self.max,
            self.collapsible,
            self.collapse_below,
            self.selected_index,
        );
        let change = match self.on_change.take() {
            Some(mut handler) => EventCallback::Value(Rc::new(RefCell::new(move |value: f64| {
                handler(value as f32)
            }))),
            None => value_handler(None),
        };
        let as_float = |value: Option<f32>| {
            value.map_or(OwnedAttr::None, |value| OwnedAttr::Float(f64::from(value)))
        };
        let motion = self.on_motion_finished.take();
        emit(
            widget_key("compose_rust::ui::SplitPane"),
            WidgetKind::SplitPane,
            |attrs| {
                push_modifiers(&modifier, Mods::Standard, attrs);
                attrs.push(("value", as_float(value)));
                attrs.push(("min", as_float(min)));
                attrs.push(("max", as_float(max)));
                attrs.push(("collapsible", OwnedAttr::Bool(collapsible)));
                attrs.push(("collapse_below", as_float(collapse_below)));
                attrs.push(("selected_index", OwnedAttr::Int(selected_index as i64)));
                attrs.push(("text", optional_text(label)));
            },
            with_motion(
                vec![
                    ("onchange", change),
                    ("ondismiss", unit(self.on_dismiss.take())),
                ],
                motion,
            ),
            content,
        );
    }
}

container!(SplitPaneScope);
motion_handler!(SplitPaneScope);

/// The worked extension widget: Material 3's determinate linear progress indicator.
pub(crate) struct LinearProgressIndicatorScope {
    modifier: Modifier,
    progress: f32,
    on_motion_finished: Option<Box<dyn FnMut(MotionFinished)>>,
    done: bool,
}

/// The extension widget the schema carries as its example.
pub(crate) fn LinearProgressIndicator(progress: f32) -> LinearProgressIndicatorScope {
    LinearProgressIndicatorScope {
        modifier: Modifier::new(),
        progress,
        on_motion_finished: None,
        done: false,
    }
}

impl LinearProgressIndicatorScope {
    fn compose(&mut self, content: impl FnOnce()) {
        let modifier = std::mem::take(&mut self.modifier);
        let progress = self.progress;
        let motion = self.on_motion_finished.take();
        emit(
            widget_key("compose_rust::ui::LinearProgressIndicator"),
            WidgetKind::LinearProgressIndicator,
            |attrs| {
                push_modifiers(&modifier, Mods::None, attrs);
                attrs.push(("progress", OwnedAttr::Float(f64::from(progress))));
            },
            with_motion(Vec::new(), motion),
            content,
        );
    }
}

composed_on_drop!(LinearProgressIndicatorScope);
motion_handler!(LinearProgressIndicatorScope);

// ----- windows --------------------------------------------------------------------

/// A `Window` and its builder.
pub(crate) struct WindowScope {
    on_close_request: Option<Box<dyn FnMut()>>,
    title: Option<String>,
    size: Option<(f32, f32)>,
    min_size: Option<(f32, f32)>,
    resizable: Option<bool>,
    report_size: Option<bool>,
    chrome: Option<crate::schema::Chrome>,
    title_bar: Option<crate::schema::TitleBar>,
    title_bar_height: Option<f32>,
    icon: Option<u32>,
    position: Option<(f32, f32)>,
    restore_key: Option<String>,
    zoom_level: Option<i8>,
    drag_from_pointer: Option<crate::windows::DragFromPointer>,
    theme: Option<crate::schema::Theme>,
    on_focus_changed: Option<Box<dyn FnMut(bool)>>,
    on_moved: Option<Box<dyn FnMut(crate::windows::WindowFrame)>>,
    on_drag: Option<Box<dyn FnMut(crate::windows::WindowDragEvent)>>,
    on_unavailable: Option<Box<dyn FnMut()>>,
    on_closed: Option<Box<dyn FnMut()>>,
    on_back_requested: Option<Box<dyn FnMut(BackRequested)>>,
    done: bool,
}

/// A platform window, a child of the root, whose children are the window's content. Compose
/// Desktop's `Window`. The application has to be launched with
/// [`LaunchBuilder::windows`](crate::LaunchBuilder::windows).
///
/// `on_close_request` is called when the user asks to close the window. It does not close
/// it: the window closes when the application stops composing this `Window`, which is
/// where a dialog that asks about unsaved work goes.
///
/// ```ignore
/// Window!(move || open.set(false), title = "Notes", size = (900.0, 600.0), {
///     Text!("Hello");
/// });
/// ```
pub(crate) fn Window(on_close_request: impl FnMut() + 'static) -> WindowScope {
    WindowScope {
        on_close_request: Some(std::boxed::Box::new(on_close_request)),
        title: None,
        size: None,
        min_size: None,
        resizable: None,
        report_size: None,
        chrome: None,
        title_bar: None,
        title_bar_height: None,
        icon: None,
        position: None,
        restore_key: None,
        zoom_level: None,
        drag_from_pointer: None,
        theme: None,
        on_focus_changed: None,
        on_moved: None,
        on_drag: None,
        on_unavailable: None,
        on_closed: None,
        on_back_requested: None,
        done: false,
    }
}

impl Drop for WindowScope {
    fn drop(&mut self) {
        // A panic is already unwinding the composition, and composing on the way out would
        // only risk a second one.
        if !self.done && !std::thread::panicking() {
            self.done = true;
            self.compose(|| {});
        }
    }
}

/// A window handler as the callback the runtime delivers events to.
fn window_callback(handler: impl FnMut(crate::windows::WindowEvent) + 'static) -> EventCallback {
    EventCallback::Window(Rc::new(RefCell::new(handler)))
}

impl WindowScope {
    /// What the window calls itself.
    pub(crate) fn title(mut self, title: impl Into<String>) -> Self {
        self.title = Some(title.into());
        self
    }

    /// The size the window opens at, in dp. A later change resizes it.
    pub(crate) fn size(mut self, width: f32, height: f32) -> Self {
        self.size = Some((width, height));
        self
    }

    /// The smallest size the user can make it, in dp.
    pub(crate) fn min_size(mut self, width: f32, height: f32) -> Self {
        self.min_size = Some((width, height));
        self
    }

    pub(crate) fn resizable(mut self, resizable: bool) -> Self {
        self.resizable = Some(resizable);
        self
    }

    /// Asks to be told every time the window's width or height, rounded to whole dp,
    /// changes. Without it the size is reported only when its class or the safe area
    /// changes. Turn it on only for a window that lays out by its exact size: each
    /// whole-dp change while the user drags an edge costs one call into the Host.
    pub(crate) fn report_size(mut self, report: bool) -> Self {
        self.report_size = Some(report);
        self
    }

    /// Who draws the caption.
    pub(crate) fn chrome(mut self, chrome: crate::schema::Chrome) -> Self {
        self.chrome = Some(chrome);
        self
    }

    /// Which of the two title bars the window has.
    pub(crate) fn title_bar(mut self, title_bar: crate::schema::TitleBar) -> Self {
        self.title_bar = Some(title_bar);
        self
    }

    /// The height in dp of the bar the application draws at the top of a window whose chrome
    /// is `FullSize`. macOS centres the window buttons in it; other platforms ignore it.
    pub(crate) fn title_bar_height(mut self, height: f32) -> Self {
        self.title_bar_height = Some(height);
        self
    }

    /// The window's icon, as the id of a registered asset. Without one it wears the
    /// application's.
    pub(crate) fn icon(mut self, asset_id: u32) -> Self {
        self.icon = Some(asset_id);
        self
    }

    /// Where the window sits, in screen dp from the top left of the main screen. Changing
    /// it moves the window; the position the user chose is not given back. Without it the
    /// platform places the window.
    pub(crate) fn position(mut self, x: f32, y: f32) -> Self {
        self.position = Some((x, y));
        self
    }

    /// The application's stable name for the window, which matches a window the system
    /// brings back to the node that describes it.
    pub(crate) fn restore_key(mut self, key: impl Into<String>) -> Self {
        self.restore_key = Some(key.into());
        self
    }

    /// The window's own application zoom level, kept inside its range.
    pub(crate) fn zoom_level(mut self, level: i8) -> Self {
        self.zoom_level = Some(crate::zoom::clamp_level(level));
        self
    }

    /// Opens the window under a pointer that is held down and follows it until it is let
    /// go. Read when the window opens and not again.
    pub(crate) fn drag_from_pointer(mut self, drag: crate::windows::DragFromPointer) -> Self {
        self.drag_from_pointer = Some(drag);
        self
    }

    /// A theme for this window over the application's.
    pub(crate) fn theme(mut self, theme: crate::schema::Theme) -> Self {
        self.theme = Some(theme);
        self
    }

    /// The window became the key window or stopped being it.
    pub(crate) fn on_focus_changed(mut self, handler: impl FnMut(bool) + 'static) -> Self {
        self.on_focus_changed = Some(std::boxed::Box::new(handler));
        self
    }

    /// The window's outer frame moved or changed size.
    pub(crate) fn on_moved(
        mut self,
        handler: impl FnMut(crate::windows::WindowFrame) + 'static,
    ) -> Self {
        self.on_moved = Some(std::boxed::Box::new(handler));
        self
    }

    /// The window is being dragged out of a tab, and how that ended.
    pub(crate) fn on_drag(
        mut self,
        handler: impl FnMut(crate::windows::WindowDragEvent) + 'static,
    ) -> Self {
        self.on_drag = Some(std::boxed::Box::new(handler));
        self
    }

    /// The platform could not open this window. Tell the user, or put the tab back.
    pub(crate) fn on_unavailable(mut self, handler: impl FnMut() + 'static) -> Self {
        self.on_unavailable = Some(std::boxed::Box::new(handler));
        self
    }

    /// The system closed the window without asking. Stop composing it.
    pub(crate) fn on_closed(mut self, handler: impl FnMut() + 'static) -> Self {
        self.on_closed = Some(std::boxed::Box::new(handler));
        self
    }

    /// Hears a request to go back in this window that no node inside it consumed.
    pub(crate) fn on_back_requested(
        mut self,
        handler: impl FnMut(BackRequested) + 'static,
    ) -> Self {
        self.on_back_requested = Some(std::boxed::Box::new(handler));
        self
    }

    /// Composes this window with `content` as its children.
    pub(crate) fn content(mut self, content: impl FnOnce()) {
        self.done = true;
        self.compose(content);
    }

    fn compose(&mut self, content: impl FnOnce()) {
        use crate::windows::WindowEvent;
        let pair = |value: (f32, f32)| {
            let mut bytes = Vec::with_capacity(8);
            bytes.extend_from_slice(&value.0.to_bits().to_le_bytes());
            bytes.extend_from_slice(&value.1.to_bits().to_le_bytes());
            OwnedAttr::Bytes(bytes)
        };
        // Only what was said is written. A property left out is not a property sent as
        // nothing, and one that was said before and is not now is taken away.
        let mut properties: Attrs = Vec::new();
        if let Some(title) = self.title.take() {
            properties.push(("window_title", OwnedAttr::Text(title)));
        }
        if let Some(size) = self.size {
            properties.push(("window_size", pair(size)));
        }
        if let Some(size) = self.min_size {
            properties.push(("window_min_size", pair(size)));
        }
        if let Some(resizable) = self.resizable {
            properties.push(("window_resizable", OwnedAttr::Bool(resizable)));
        }
        if let Some(report) = self.report_size {
            properties.push(("report_size", OwnedAttr::Bool(report)));
        }
        if let Some(chrome) = self.chrome {
            properties.push(("window_chrome", OwnedAttr::Int(i64::from(chrome as u16))));
        }
        if let Some(title_bar) = self.title_bar {
            properties.push((
                "window_title_bar",
                OwnedAttr::Int(i64::from(title_bar as u16)),
            ));
        }
        if let Some(height) = self.title_bar_height {
            properties.push((
                "window_title_bar_height",
                OwnedAttr::Float(f64::from(height)),
            ));
        }
        if let Some(icon) = self.icon {
            properties.push(("window_icon", OwnedAttr::Int(i64::from(icon))));
        }
        if let Some(position) = self.position {
            properties.push(("window_position", pair(position)));
        }
        if let Some(key) = self.restore_key.take() {
            properties.push(("window_restore_key", OwnedAttr::Text(key)));
        }
        if let Some(level) = self.zoom_level {
            properties.push(("window_zoom_level", OwnedAttr::Int(i64::from(level))));
        }
        if let Some(drag) = self.drag_from_pointer {
            properties.push(("drag_from_pointer", OwnedAttr::Bytes(drag.to_bytes())));
        }

        let mut listeners: Vec<(&'static str, EventCallback)> = Vec::new();
        let mut close = self.on_close_request.take();
        listeners.push((
            "onwindowclose",
            window_callback(move |event| {
                if let (WindowEvent::CloseRequested, Some(handler)) = (event, close.as_mut()) {
                    handler();
                }
            }),
        ));
        if let Some(mut handler) = self.on_focus_changed.take() {
            listeners.push((
                "onwindowfocus",
                window_callback(move |event| {
                    if let WindowEvent::FocusChanged { focused } = event {
                        handler(focused);
                    }
                }),
            ));
        }
        if let Some(mut handler) = self.on_moved.take() {
            listeners.push((
                "onwindowmoved",
                window_callback(move |event| {
                    if let WindowEvent::Moved {
                        x,
                        y,
                        width,
                        height,
                    } = event
                    {
                        handler(crate::windows::WindowFrame {
                            x,
                            y,
                            width,
                            height,
                        });
                    }
                }),
            ));
        }
        if let Some(mut handler) = self.on_drag.take() {
            listeners.push((
                "onwindowdrag",
                window_callback(move |event| {
                    if let WindowEvent::Drag {
                        phase,
                        screen_x,
                        screen_y,
                        over_window,
                    } = event
                    {
                        handler(crate::windows::WindowDragEvent {
                            phase,
                            screen_x,
                            screen_y,
                            over_window,
                        });
                    }
                }),
            ));
        }
        if let Some(mut handler) = self.on_unavailable.take() {
            listeners.push((
                "onwindowunavailable",
                window_callback(move |event| {
                    if event == WindowEvent::Unavailable {
                        handler();
                    }
                }),
            ));
        }
        if let Some(mut handler) = self.on_closed.take() {
            listeners.push((
                "onwindowclosed",
                window_callback(move |event| {
                    if event == WindowEvent::Closed {
                        handler();
                    }
                }),
            ));
        }
        back_input(self.on_back_requested.take(), &mut listeners);

        let theme = self.theme.take();
        emit(
            widget_key("compose_rust::ui::Window"),
            WidgetKind::Window,
            |attrs| attrs.append(&mut properties),
            listeners,
            move || {
                // The group has its node by now, so the window is known.
                if let (Some(theme), Some(window)) = (theme, crate::windows::current_window()) {
                    window.set_theme(theme);
                }
                content();
            },
        );
    }
}
