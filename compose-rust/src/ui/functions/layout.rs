//! Layout containers.

use super::{set, set_some};
use crate::schema::{
    Alignment, Arrangement, HorizontalAlignment, ScrollbarWidth, Snap, SpaceRole, VerticalAlignment,
};
use crate::ui::widgets::{
    ContainerHandlers, FocusAndKeyHandlers, NestedScrollSubscription, PointerSubscription, TearOff,
};
use crate::ui::{FocusHandle, Modifier, ScrollState};
use crate::windows::WindowDragOver;
use crate::{
    BackRequested, KeyEvent, MotionFinished, NestedScroll, NestedScrollKinds, PointerEvent,
    PointerKinds, TextInput,
};
use compose_rust_macros::Composable;

/// A handler without the type of its call site.
macro_rules! boxed {
    ($handler:ident $(, $event:ty)?) => {
        $handler.map(|handler| {
            std::boxed::Box::new(handler) as std::boxed::Box<dyn FnMut($($event)?)>
        })
    };
}

/// A container that can be a control: the parameters every one of them takes after its
/// own, and the content.
///
/// `on_back_requested` hears a request to go back that no open overlay and no focused
/// control took: Android's back, Escape, a mouse's back button or an iOS edge swipe. The
/// innermost container with a handler hears it first. Calling `consume` on the event ends
/// it there; leaving it passes it to the next handler out and then to the platform.
///
/// `on_text_input`, on `Box`, `Column` and `Row`, makes the container take text from the
/// platform's input method while it has focus, for one that draws its own text such as a
/// terminal. The handler hears compositions start, change and end, and text committed
/// without one. A key `on_key_down` consumes never reaches the input method, so a container
/// whose `on_key_down` consumes keys carrying text keeps the input method from composing
/// them: leave text keys unconsumed and take their text from `on_text_input`. The key that
/// opens a composition reaches `on_key_down` first; once a composition is open, its keys
/// stay with the input method.
/// `text_input_caret` is where the container draws its caret, `[x, y, width, height]` in dp
/// from its top left, and the input method's candidate window opens there.
///
/// `tear_off: true` marks `Box`, `Column` and `Row`. It adds the two parameters of a node
/// the user can pull out into a window, `on_text_input` and `text_input_caret`.
macro_rules! container {
    (
        $(#[$doc:meta])*
        $name:ident, tear_off: $tear_off:tt,
        params: { $($(#[$attr:meta])* $param:ident: $ty:ty => $plain:ty,)* },
        apply: |$scope:ident| $apply:block
    ) => {
        container!(@function
            $(#[$doc])*
            $name,
            params: { $($(#[$attr])* $param: $ty => $plain,)* },
            tear_off: $tear_off,
            apply: |$scope| $apply
        );
    };
    (@function
        $(#[$doc:meta])*
        $name:ident,
        params: { $($(#[$attr:meta])* $param:ident: $ty:ty => $plain:ty,)* },
        tear_off: true,
        apply: |$scope:ident| $apply:block
    ) => {
        $(#[$doc])*
        #[Composable(widget)]
        pub fn $name<'a>(
            modifier: Modifier,
            $($(#[$attr])* $param: $ty,)*
            #[default(None::<fn()>)] on_click: Option<impl FnMut() + 'static>,
            #[default(None::<(::compose_rust::PointerKinds, fn(::compose_rust::PointerEvent))>)]
            on_pointer: Option<(PointerKinds, impl FnMut(PointerEvent) + 'static)>,
            #[default(None::<(::compose_rust::NestedScrollKinds, fn(::compose_rust::NestedScroll))>)]
            on_nested_scroll: Option<(NestedScrollKinds, impl FnMut(NestedScroll) + 'static)>,
            #[default(None::<fn()>)] on_focus_gained: Option<impl FnMut() + 'static>,
            #[default(None::<fn()>)] on_focus_lost: Option<impl FnMut() + 'static>,
            #[default(None::<fn(::compose_rust::KeyEvent)>)]
            on_key_down: Option<impl FnMut(KeyEvent) + 'static>,
            #[default(None::<fn(::compose_rust::KeyEvent)>)]
            on_key_up: Option<impl FnMut(KeyEvent) + 'static>,
            #[default(None::<&::compose_rust::ui::FocusHandle>)]
            focus_handle: impl Into<Option<&'a FocusHandle>>,
            #[default(None::<fn(::compose_rust::MotionFinished)>)]
            on_motion_finished: Option<impl FnMut(MotionFinished) + 'static>,
            #[default(None::<fn(::compose_rust::BackRequested)>)]
            on_back_requested: Option<impl FnMut(BackRequested) + 'static>,
            #[default(None::<fn(::compose_rust::TextInput)>)]
            on_text_input: Option<impl FnMut(TextInput) + 'static>,
            #[default(None::<[f32; 4]>)] text_input_caret: Option<[f32; 4]>,
            #[default(None::<&str>)] tear_off_key: impl Into<Option<&'a str>>,
            #[default(None::<fn(::compose_rust::windows::WindowDragOver)>)]
            on_window_drag_over: Option<impl FnMut(WindowDragOver) + 'static>,
            #[default(|| {})] content: impl FnOnce(),
        ) {
            container!(@body $name, { $($param: $plain,)* }, |$scope| $apply);
            let tear_off_key: Option<&'a str> = tear_off_key.into();
            let drag_over = boxed!(on_window_drag_over, WindowDragOver);
            let focus_handle: Option<&'a FocusHandle> = focus_handle.into();
            let handlers = ContainerHandlers {
                on_click: boxed!(on_click),
                pointer: on_pointer.map(|(kinds, handler)| PointerSubscription {
                    kinds,
                    handler: std::boxed::Box::new(handler),
                }),
                nested_scroll: on_nested_scroll
                    .map(|(kinds, handler)| NestedScrollSubscription::new(kinds, handler)),
                focus_and_keys: FocusAndKeyHandlers {
                    on_focus_gained: boxed!(on_focus_gained),
                    on_focus_lost: boxed!(on_focus_lost),
                    on_key_down: boxed!(on_key_down, KeyEvent),
                    on_key_up: boxed!(on_key_up, KeyEvent),
                    on_motion_finished: boxed!(on_motion_finished, MotionFinished),
                    on_back_requested: boxed!(on_back_requested, BackRequested),
                    on_text_input: boxed!(on_text_input, TextInput),
                    text_input_caret,
                    focus_handle: focus_handle.cloned(),
                },
                tear_off: (tear_off_key.is_some() || drag_over.is_some()).then(|| TearOff {
                    key: tear_off_key.map(str::to_owned),
                    drag_over,
                }),
            };
            let mut content = Some(content);
            body(modifier, $($param.into(),)* handlers, &mut || {
                if let Some(content) = content.take() {
                    content();
                }
            });
        }
    };
    (@function
        $(#[$doc:meta])*
        $name:ident,
        params: { $($(#[$attr:meta])* $param:ident: $ty:ty => $plain:ty,)* },
        tear_off: false,
        apply: |$scope:ident| $apply:block
    ) => {
        $(#[$doc])*
        #[Composable(widget)]
        pub fn $name<'a>(
            modifier: Modifier,
            $($(#[$attr])* $param: $ty,)*
            #[default(None::<fn()>)] on_click: Option<impl FnMut() + 'static>,
            #[default(None::<(::compose_rust::PointerKinds, fn(::compose_rust::PointerEvent))>)]
            on_pointer: Option<(PointerKinds, impl FnMut(PointerEvent) + 'static)>,
            #[default(None::<(::compose_rust::NestedScrollKinds, fn(::compose_rust::NestedScroll))>)]
            on_nested_scroll: Option<(NestedScrollKinds, impl FnMut(NestedScroll) + 'static)>,
            #[default(None::<fn()>)] on_focus_gained: Option<impl FnMut() + 'static>,
            #[default(None::<fn()>)] on_focus_lost: Option<impl FnMut() + 'static>,
            #[default(None::<fn(::compose_rust::KeyEvent)>)]
            on_key_down: Option<impl FnMut(KeyEvent) + 'static>,
            #[default(None::<fn(::compose_rust::KeyEvent)>)]
            on_key_up: Option<impl FnMut(KeyEvent) + 'static>,
            #[default(None::<&::compose_rust::ui::FocusHandle>)]
            focus_handle: impl Into<Option<&'a FocusHandle>>,
            #[default(None::<fn(::compose_rust::MotionFinished)>)]
            on_motion_finished: Option<impl FnMut(MotionFinished) + 'static>,
            #[default(None::<fn(::compose_rust::BackRequested)>)]
            on_back_requested: Option<impl FnMut(BackRequested) + 'static>,
            #[default(|| {})] content: impl FnOnce(),
        ) {
            container!(@body $name, { $($param: $plain,)* }, |$scope| $apply);
            let focus_handle: Option<&'a FocusHandle> = focus_handle.into();
            let handlers = ContainerHandlers {
                on_click: boxed!(on_click),
                pointer: on_pointer.map(|(kinds, handler)| PointerSubscription {
                    kinds,
                    handler: std::boxed::Box::new(handler),
                }),
                nested_scroll: on_nested_scroll
                    .map(|(kinds, handler)| NestedScrollSubscription::new(kinds, handler)),
                focus_and_keys: FocusAndKeyHandlers {
                    on_focus_gained: boxed!(on_focus_gained),
                    on_focus_lost: boxed!(on_focus_lost),
                    on_key_down: boxed!(on_key_down, KeyEvent),
                    on_key_up: boxed!(on_key_up, KeyEvent),
                    on_motion_finished: boxed!(on_motion_finished, MotionFinished),
                    on_back_requested: boxed!(on_back_requested, BackRequested),
                    focus_handle: focus_handle.cloned(),
                    ..FocusAndKeyHandlers::default()
                },
                tear_off: None,
            };
            let mut content = Some(content);
            body(modifier, $($param.into(),)* handlers, &mut || {
                if let Some(content) = content.take() {
                    content();
                }
            });
        }
    };
    // The widget itself. It names no type of the call site, so it is compiled once, and the
    // public function is only what turns its arguments into these.
    (@body $name:ident, { $($param:ident: $plain:ty,)* }, |$scope:ident| $apply:block) => {
        fn body(
            modifier: Modifier,
            $($param: $plain,)*
            handlers: ContainerHandlers,
            content: &mut dyn FnMut(),
        ) {
            let mut $scope = crate::ui::widgets::$name().modifier(modifier);
            $apply;
            $scope = $scope.handlers(handlers);
            $scope.content(content);
        }
    };
}

/// The parameters `Column` and `Row` share.
macro_rules! linear {
    ($(#[$doc:meta])* $name:ident) => {
        container! {
            $(#[$doc])*
            $name, tear_off: true,
            params: {
                #[default(None::<::compose_rust::ui::Arrangement>)]
                arrangement: impl Into<Option<Arrangement>> => Option<Arrangement>,
                #[default(None::<f32>)] spacing: impl Into<Option<f32>> => Option<f32>,
                #[default(None::<::compose_rust::ui::SpaceRole>)]
                space_role: impl Into<Option<SpaceRole>> => Option<SpaceRole>,
                #[default(None::<::compose_rust::ui::Alignment>)]
                alignment: impl Into<Option<Alignment>> => Option<Alignment>,
                #[default(None::<bool>)] intrinsic_size: impl Into<Option<bool>> => Option<bool>,
                #[default(false)] radio_group: bool => bool,
            },
            apply: |scope| {
                set_some!(scope; arrangement, spacing, space_role, alignment, intrinsic_size);
                scope = scope.radio_group(radio_group);
            }
        }
    };
}

linear! {
    /// Lays its children out one below another. Compose's `Column`.
    ///
    /// `arrangement` is how the children share the main axis, `spacing` a literal gap in
    /// dp and `space_role` a gap from the design system's ladder, `alignment` where they
    /// sit on the cross axis. `intrinsic_size` sizes the column to its widest child, so
    /// children with `fill_max_width` match it. `radio_group` makes it a group of the
    /// `RadioButton`s inside: one stop for Tab, with the arrow keys moving the selection.
    ///
    /// With `on_click` the column is a button: it takes focus, runs the handler on a click
    /// and on Enter or Space, and is announced as a button. Without it the column is not a
    /// control.
    Column
}

linear! {
    /// Lays its children out one after another. Compose's `Row`.
    ///
    /// The parameters are `Column`'s, with the axes exchanged: `intrinsic_size` sizes the
    /// row to its tallest child, so children with `fill_max_height` match it.
    Row
}

container! {
    /// Stacks its children on top of each other. Compose's `Box`. `alignment` is where
    /// the children sit inside it.
    Box, tear_off: true,
    params: {
        #[default(None::<::compose_rust::ui::Alignment>)]
        alignment: impl Into<Option<Alignment>> => Option<Alignment>,
    },
    apply: |scope| {
        set_some!(scope; alignment);
    }
}

/// The parameters `ScrollColumn` and `ScrollRow` share.
macro_rules! scroll {
    ($(#[$doc:meta])* $name:ident) => {
        container! {
            $(#[$doc])*
            $name, tear_off: false,
            params: {
                #[default(None::<&::compose_rust::ui::ScrollState>)]
                scroll_state: impl Into<Option<&'a ScrollState>> => Option<&ScrollState>,
                #[default(::compose_rust::ui::Snap::None)] snap: Snap => Snap,
                #[default(::compose_rust::ui::ScrollbarWidth::Auto)] scrollbar: ScrollbarWidth => ScrollbarWidth,
            },
            apply: |scope| {
                set_some!(scope; scroll_state);
                scope = scope.snap(snap);
                scope = scope.scrollbar(scrollbar);
            }
        }
    };
}

scroll! {
    /// All of its content, with a vertical scroll the Renderer owns.
    ///
    /// `scroll_state` binds a [`ScrollState`] to read the offset, the furthest offset and
    /// the size of the viewport, and to move it. `snap` is
    /// where the content comes to rest once a drag or a fling ends. `scrollbar` is how
    /// the scrollbar is drawn.
    ScrollColumn
}

scroll! {
    /// All of its content, with a horizontal scroll the Renderer owns. The parameters are
    /// `ScrollColumn`'s.
    ScrollRow
}

container! {
    /// A grouped container. What it looks like is the design system's.
    Card, tear_off: false,
    params: {},
    apply: |scope| {}
}

container! {
    /// A plain background and elevation, without a card's meaning.
    Surface, tear_off: false,
    params: {},
    apply: |scope| {}
}

container! {
    /// Every `Text` inside can be selected and copied as one selection.
    SelectionContainer, tear_off: false,
    params: {},
    apply: |scope| {}
}

container! {
    /// Empty space, sized by its Modifier.
    Spacer, tear_off: false,
    params: {},
    apply: |scope| {}
}

/// Lays its children out in rows and starts a new row when one is full. Compose's
/// `FlowRow`.
///
/// The two spacings are gaps in dp between the children of a row and between the rows.
/// The two alignments place the children of a row and the rows. `max_items_in_each_row`
/// starts a new row after that many children even when more would fit.
#[Composable(widget)]
pub fn FlowRow(
    modifier: Modifier,
    #[default(None::<f32>)] horizontal_spacing: impl Into<Option<f32>>,
    #[default(None::<f32>)] vertical_spacing: impl Into<Option<f32>>,
    #[default(None::<::compose_rust::ui::HorizontalAlignment>)] horizontal_alignment: impl Into<
        Option<HorizontalAlignment>,
    >,
    #[default(None::<::compose_rust::ui::VerticalAlignment>)] vertical_alignment: impl Into<
        Option<VerticalAlignment>,
    >,
    #[default(None::<u32>)] max_items_in_each_row: impl Into<Option<u32>>,
    #[default(None::<fn(::compose_rust::MotionFinished)>)] on_motion_finished: Option<
        impl FnMut(MotionFinished) + 'static,
    >,
    #[default(|| {})] content: impl FnOnce(),
) {
    let mut scope = crate::ui::widgets::FlowRow().modifier(modifier);
    set!(
        scope;
        horizontal_spacing,
        vertical_spacing,
        horizontal_alignment,
        vertical_alignment,
        max_items_in_each_row,
    );
    set_some!(scope; on_motion_finished);
    scope.content(content);
}
