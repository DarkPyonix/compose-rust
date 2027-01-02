#![deny(unsafe_op_in_unsafe_fn)]

// `#[Composable]` expands into paths that start at `::compose_rust`, so that an application
// that depends on this crate alone can use it. This makes the same paths resolve inside the
// crate, where its own composables are written.
extern crate self as compose_rust;

/// What only an Android application can ask for.
#[cfg(all(target_os = "android", feature = "webview"))]
pub mod android {
    pub use crate::web_screen::{
        WebScreen, WebScreenBlocked, WebScreenClosed, WebScreenError, WebScreenHandle,
        open_web_screen,
    };
}
pub mod animation;
pub mod app_state;
pub mod asset;
pub mod boundary;
/// Generated JNI shims. Compiled only for Android, where the Host is a cdylib that the
/// Kotlin Activity loads.
#[cfg(target_os = "android")]
#[path = "boundary_jni.gen.rs"]
mod boundary_jni;
/// Generated wasm shims. Compiled only for the browser, where the page owns the loop and
/// the Renderer's module owns the one linear memory both halves read.
#[cfg(target_family = "wasm")]
#[path = "boundary_wasm.gen.rs"]
mod boundary_wasm;
pub mod brush;
pub mod clipboard;
pub mod code;
/// The rule the code colours of the two systems without a code editor scheme are derived
/// by. Only the tests run it: the values themselves are literals in the token tables.
#[cfg(test)]
mod code_colours;
pub mod contrast;
#[cfg(target_family = "wasm")]
#[doc(hidden)]
pub use boundary_wasm::web_start as __web_start;
#[doc(hidden)]
pub mod codegen;
pub mod density;
pub mod design;
pub mod drawing;
mod extensions;
pub mod file_dialog;
pub mod font_features;
pub mod fonts;
#[cfg(feature = "frame-phases")]
pub mod frame_phases;
pub mod highlight;
pub mod input;
pub mod measure;
pub mod message;
pub mod native_view;
pub mod notification;
pub mod palette;
pub mod picked_file;
pub mod preview;
pub mod protocol;
pub mod rich_text;
pub mod runtime;
pub mod schema;
pub mod spans;
pub mod storage;
pub mod theme;
pub mod time;
pub mod tokens;
pub mod ui;
#[doc(hidden)]
pub mod web_event_buffer;
/// The page in a process of its own that `android` offers. Its rules are plain Rust, so the
/// tests run them on every system.
#[cfg(any(test, all(target_os = "android", feature = "webview")))]
mod web_screen;
/// Generated JNI shims for `web_screen`, beside the boundary's. Their Kotlin half is only in an
/// application built with the `webview` feature, so they are too.
#[cfg(all(target_os = "android", feature = "webview"))]
#[path = "web_screen_jni.gen.rs"]
mod web_screen_jni;
#[cfg(feature = "webview")]
pub mod web_view;
pub mod window;
pub mod windows;
mod writer;
pub mod zoom;

pub use animation::{
    Animated, AnimationMoment, AnimationSpec, GraphicsLayer, KeyframeAnimation, KeyframeAt,
    KeyframeError, Repeat, animate_color_as_state, animate_float_as_state, animate_offset_as_state,
    control_animation, entrance, reduced_motion, spring_settle_ms, start_animation, transition,
};
pub use app_state::{
    AppLifecycle, AppLifecycleSubscription, PowerModeSubscription, app_lifecycle, power_mode,
    subscribe_app_lifecycle, subscribe_power_mode,
};
pub use asset::{AssetHold, AssetId, asset, lazy_asset, release_asset};
pub use boundary::{
    Host, LaunchBuilder, MutationBatch, RendererApi, RuntimeFactory, demo_theme, demo_theme_for,
    install_renderer_api, launch_runtime, request_frame_from_worker,
};
pub use brush::{Brush, Stop, brush, release_brush};
pub use code::{
    CaretRect, CodeChange, CodeEditorColors, CodeHover, CodeMetrics, CodePointer, CodeRange,
    CodeRect, CodeScroll, ContentPadding, Decoration, Decorations, EditGroupResult, EditRejected,
    Fold, FoldChange, Folds, GutterDecoration, GutterDecorations, Position, SaveRequest,
    SelectionChange, SelectionsChange, SyntaxSpan, SyntaxSpans, ViewZone, ViewZones, VisibleRange,
    WordWrap,
};
#[doc(hidden)]
pub use compose_rust_macros::__compose_call_check;
pub use compose_rust_macros::Preview;
pub use density::density;
pub use design::design_system;
pub use drawing::{DrawCommand, DrawList, DrawListBuilder};
pub use file_dialog::{FileDialog, FileDialogResult, FileDialogSender};
pub use font_features::FontFeature;
pub use fonts::{FontRef, FontRefs, FontStack};
pub use input::{
    BackRequested, FileDrop, KeyEvent, Modifiers, MotionFinished, NestedScroll, NestedScrollKinds,
    PasteRequest, PointerEvent, PointerKinds, RangeRequest, TextInput, TextInputPhase,
    pointer_button,
};
pub use message::{Message, show_message};
pub use notification::{
    Notification, NotificationActivation, NotificationSender, notification_permission,
    request_notification_permission, withdraw_notification,
};
pub use palette::{Palette, PaletteViolation};
pub use picked_file::{Delivery, FileError, PickedFile};
pub use preview::{PreviewContext, PreviewSize, PreviewSpec, PreviewVariant};
pub use rich_text::{
    CharacterRun, Format, ParagraphFormat, RichDocument, RichTextError, TextFormat, Toggle, Tri,
};
pub use runtime::{
    Batch, CallbackContext, Composable, ComposeHost, Recomposer, Runtime, application,
    clear_callback_context, launch, set_callback_context, use_app_lifecycle, use_power_mode,
};
pub use schema::BackSource;
pub use schema::ImagePlayback;
pub use schema::SheetDetents;
pub use schema::TextInputKind;
pub use schema::{
    Alignment, Arrangement, AssetKind, BackgroundRepeat, ButtonKind, ButtonVariant, Chrome, Color,
    ColorRole, ColorScheme, CompactNavigation, ContentScale, DecorationKind, DesignSystem,
    EditGroupStatus, EventPayload, GenericFamily, GutterDecorationKind, HoverPhase, IconRole, Key,
    LoopMode, MaterialRole, MessageDuration, MessageHorizontal, MessagePlacement, MessageVertical,
    Modifier, MotionRole, NotificationImportance, NotificationPermission, NotificationPresentation,
    OverflowWrap, Paint, PopoverAlign, PopoverPlacement, PropertyKind, RevealAlign, SCHEMA_HASH,
    ScrollbarWidth, Selection, SemanticsRole, Severity, ShapeRole, SheetPresentation, Snap,
    SpaceRole, TextAlign, TextOverflow, Theme, TileMode, TypeRole, WidgetKind, WindowHeightClass,
    WindowSizeClass, WordBreak,
};
pub use schema::{
    AnimatedProperty, Animation, AnimationControl, AnimationEventKind, AnimationEvents,
    ColorInterpolation, FillMode, Keyframe, KeyframeValue, PlayState, PlaybackDirection, PowerMode,
    ReducedMotion, StepPosition, SystemColorScheme, Timing, TransformFunction,
    TransformFunctionKind,
};
pub use schema::{Cursor, PointerKind, PointerType, UserSelect, WheelDeltaMode};
pub use schema::{FormatOp, ListKind, ParagraphRole};
pub use schema::{MinimapSide, WordWrapMode};
pub use schema::{NativeHandle, NativeParentKind};
pub use schema::{NestedScrollPhase, NestedScrollPointer, NestedScrollSource};
pub use theme::{
    ThemeHandle, resolved_color_scheme, subscribe_system_color_scheme, system_color_scheme,
};
pub use ui::{RichTextState, remember_rich_text_state};
pub use ui::{ScrollState, remember_scroll_state};
pub use window::{NodeSize, WindowSafeArea, WindowSize, node_size, window_size};
pub use windows::{
    DragFromPointer, LastWindowClosed, WindowDragEvent, WindowDragOver, WindowDragOverKind,
    WindowDragPhase, WindowEvent, WindowFrame, WindowHandle, WindowMode, WindowRequest,
    current_window,
};
pub use zoom::{Zoom, ZoomHandle, zoom};

/// Declares the entry point an iOS application starts at.
///
/// iOS is the one platform where the application is the library: the renderer is a
/// Kotlin/Native archive and the two are linked into a single executable, so there is no
/// Activity to load anything and no page to fetch anything. What there is instead is a
/// `main`, and a `main` in an application bundle has to be C, so this exports the launch
/// under a name that C can call.
///
/// ```ignore
/// compose_rust::ios_main!(launch);
/// ```
///
/// The export exists only in a build for iOS. Anywhere else nothing calls it, and an
/// unconditional export would collide with the same name in every other application
/// linked into one binary, which is what a benchmark that drives several of them does.
#[macro_export]
macro_rules! ios_main {
    ($launch:path) => {
        #[cfg(target_os = "ios")]
        #[unsafe(no_mangle)]
        pub extern "C" fn compose_rust_ios_main() -> i32 {
            $launch();
            0
        }
    };
}

/// Declares the Android entry point for an application whose root is a composable.
///
/// Android has no `main`: the Kotlin Activity owns the process and the frame loop, so the
/// root is registered from `JNI_OnLoad`, which the generated shims reach through the
/// symbol this defines.
///
/// ```ignore
/// compose_rust::android_application!(app);
/// ```
///
/// The export exists only in a build for Android, for the reason [`ios_main!`] gives.
#[macro_export]
macro_rules! android_application {
    ($content:path) => {
        $crate::android_application!($crate::LaunchBuilder::new(), $content);
    };
    ($builder:expr, $content:path) => {
        #[cfg(target_os = "android")]
        #[unsafe(no_mangle)]
        pub extern "C" fn compose_rust_android_main() {
            let _ = $builder
                .with_mode($crate::LoopMode::Platform)
                .try_launch($content);
        }
    };
}

/// Declares the browser entry point for an application whose root is a composable.
///
/// A page has no library loader and no `main` of its own: the Renderer's module owns the
/// loop and calls this once both wasm modules exist. The export is defined where the root
/// is because a browser refuses to instantiate a module with an import nobody supplies.
///
/// ```ignore
/// compose_rust::web_application!(app);
/// ```
#[macro_export]
macro_rules! web_application {
    ($content:path) => {
        $crate::web_application!($crate::LaunchBuilder::new(), $content);
    };
    ($builder:expr, $content:path) => {
        #[cfg(target_family = "wasm")]
        #[unsafe(no_mangle)]
        pub extern "C" fn compose_rust_host_web_start() -> u32 {
            $crate::__web_start($builder, $crate::runtime::recomposer_for($content))
        }

        /// Off the web nothing calls this, but the builder and the root are still type
        /// checked. Not exported, so it collides with no other application in a binary.
        #[cfg(not(target_family = "wasm"))]
        #[allow(dead_code)]
        fn __compose_rust_web_start_unused() -> u32 {
            let _: fn() = $content;
            let _ = $builder;
            0
        }
    };
}
