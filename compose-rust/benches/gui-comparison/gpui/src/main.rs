//! The four screens in gpui, for the comparison in `../README.md`.

// A release build for Windows opens no console. What it prints still reaches a pipe.
#![cfg_attr(not(debug_assertions), windows_subsystem = "windows")]

use std::ops::Range;
use std::time::Instant;

use gpui::{
    AnyElement, App, Bounds, Context, Div, Entity, FontWeight, ListAlignment, ListState, QuitMode,
    Task, TitlebarOptions, UniformListScrollHandle, Window, WindowBounds, WindowHandle,
    WindowOptions, div, list, point, prelude::*, px, rgb, size, uniform_list,
};
use gpui_component::Root;
use gpui_component::button::Button;
use gpui_component::input::{Input, InputState};
use gpui_platform::application;
use gui_comparison_common::{self as common, Body, Run, Screen};

// gpui has no name for "the fixed-width font". These are the ones gpui-component uses.
#[cfg(target_os = "macos")]
const MONO: &str = "Menlo";
#[cfg(target_os = "windows")]
const MONO: &str = "Consolas";
#[cfg(not(any(target_os = "macos", target_os = "windows")))]
const MONO: &str = "DejaVu Sans Mono";

/// About the average height of a message: what the list takes for one it has not drawn yet.
const MESSAGE_HEIGHT: f32 = 110.0;
/// How far outside the view the list makes messages, as in gpui's `list_example`.
const OVERDRAW: f32 = 500.0;

enum Content {
    Blank,
    Form(Vec<Entity<InputState>>),
    List(UniformListScrollHandle),
    Chat(ListState),
}

struct Comparison {
    content: Content,
    /// How often a button of the form was pressed.
    presses: usize,
    /// The picture made while the window opened has been presented.
    shown: bool,
    scroll_from: Option<Instant>,
}

impl Comparison {
    fn new(run: Run, window: &mut Window, cx: &mut Context<Self>) -> Self {
        let content = match run.screen {
            Screen::Blank => Content::Blank,
            Screen::Form => Content::Form(
                (0..common::FORM_ROWS)
                    .map(|_| cx.new(|cx| InputState::new(window, cx)))
                    .collect(),
            ),
            Screen::List => Content::List(UniformListScrollHandle::new()),
            Screen::Chat => Content::Chat(
                ListState::new(common::MESSAGES, ListAlignment::Top, px(OVERDRAW))
                    .with_uniform_item_height(px(MESSAGE_HEIGHT)),
            ),
        };

        // gpui builds the first picture while it opens the window and presents it in the first
        // frame after that, without rendering again. This runs at the start of that frame, and
        // the task it leaves runs when the frame, present included, is done.
        cx.on_next_frame(window, move |this, _, cx| {
            this.shown = true;
            cx.spawn(async move |this, cx| {
                common::frame();
                if run.scroll {
                    cx.background_executor().timer(common::SCROLL_AFTER).await;
                    this.update(cx, |this, cx| {
                        this.scroll_from = Some(common::scroll_start());
                        cx.notify();
                    })
                    .ok();
                }
            })
            .detach();
        });

        Self {
            content,
            presses: 0,
            shown: false,
            scroll_from: None,
        }
    }

    /// Moves to where the scroll is now and asks for the next frame, until its time is over.
    fn scroll(&mut self, window: &Window) {
        let Some(start) = self.scroll_from else {
            return;
        };
        let elapsed = start.elapsed();
        if elapsed >= common::SCROLL_FOR {
            self.scroll_from = None;
            common::scroll_end(true);
            return;
        }
        // Both offsets are negative below the top.
        match &self.content {
            Content::List(handle) => {
                let handle = handle.0.borrow().base_handle.clone();
                let end = handle.max_offset().y.as_f32();
                handle.set_offset(point(px(0.0), px(-common::scroll_offset(elapsed, end))));
            }
            Content::Chat(state) => {
                let end = state.max_offset_for_scrollbar().y.as_f32();
                let offset = common::scroll_offset(elapsed, end);
                state.set_offset_from_scrollbar(point(px(0.0), px(-offset)));
            }
            Content::Blank | Content::Form(_) => {}
        }
        window.request_animation_frame();
    }

    fn form(fields: &[Entity<InputState>], cx: &Context<Self>) -> AnyElement {
        div()
            .id("form")
            .size_full()
            .overflow_y_scroll()
            .flex()
            .flex_col()
            .gap_2()
            .p_4()
            .children(fields.iter().enumerate().map(|(index, field)| {
                div()
                    .flex()
                    .flex_none()
                    .items_center()
                    .gap_3()
                    .child(div().w(px(120.0)).child(common::form_label(index)))
                    .child(div().flex_1().child(Input::new(field)))
                    .child(
                        Button::new(("save", index))
                            .label(common::form_button(index))
                            .on_click(cx.listener(|this, _, _, cx| {
                                this.presses += 1;
                                cx.notify();
                            })),
                    )
            }))
            .into_any_element()
    }

    fn list(handle: &UniformListScrollHandle, cx: &Context<Self>) -> AnyElement {
        uniform_list(
            "list",
            common::LIST_ROWS,
            cx.processor(|_, range: Range<usize>, _, _| range.map(list_row).collect::<Vec<_>>()),
        )
        .track_scroll(handle)
        .size_full()
        .into_any_element()
    }

    fn chat(state: &ListState) -> AnyElement {
        list(state.clone(), |index, _, _| {
            chat_message(index).into_any_element()
        })
        .size_full()
        .into_any_element()
    }
}

fn list_row(index: usize) -> Div {
    let row = common::row(index);
    div()
        .h(px(common::ROW_HEIGHT))
        .w_full()
        .px_4()
        .flex()
        .items_center()
        .justify_between()
        .child(
            div()
                .flex()
                .flex_col()
                .child(div().font_weight(FontWeight::SEMIBOLD).child(row.title))
                .child(div().text_color(rgb(0x666666)).child(row.line)),
        )
        .child(row.number)
}

fn chat_message(index: usize) -> Div {
    let message = common::message(index);
    let body = match message.body {
        Body::Text => div().child(message.text),
        Body::Code => div()
            .p_2()
            .rounded_md()
            .bg(rgb(0xf0f0f0))
            .overflow_hidden()
            .font_family(MONO)
            .whitespace_nowrap()
            .child(message.text),
    };
    div()
        .w_full()
        .px_4()
        .py_2()
        .flex()
        .flex_col()
        .child(div().font_weight(FontWeight::SEMIBOLD).child(message.from))
        .child(body)
}

impl Render for Comparison {
    fn render(&mut self, window: &mut Window, cx: &mut Context<Self>) -> impl IntoElement {
        if self.shown {
            // gpui renders, paints and presents in one update of the application, and runs what
            // was deferred at its end: just after this picture was presented.
            cx.defer(|_| common::frame());
        }
        self.scroll(window);

        let page = div()
            .size_full()
            .bg(rgb(0xffffff))
            .text_color(rgb(0x1a1a1a))
            .text_size(px(common::TEXT_SIZE));
        match &self.content {
            Content::Blank => page,
            Content::Form(fields) => page.child(Self::form(fields, cx)),
            Content::List(handle) => page.child(Self::list(handle, cx)),
            Content::Chat(state) => page.child(Self::chat(state)),
        }
    }
}

/// Ends the program with the reason when there is no window, as on a computer where gpui finds
/// nothing to draw with. Nothing would be on the screen to say so.
fn exit_without_window<V: 'static>(opened: Task<gpui::Result<WindowHandle<V>>>, cx: &App) {
    cx.spawn(async move |_| {
        if let Err(error) = opened.await {
            eprintln!("no window: {error:#}");
            std::process::exit(1);
        }
    })
    .detach();
}

fn main() {
    let run = Run::from_args();
    application()
        .with_quit_mode(QuitMode::LastWindowClosed)
        .run(move |cx: &mut App| {
            let bounds = Bounds::centered(
                None,
                size(px(common::WINDOW_WIDTH), px(common::WINDOW_HEIGHT)),
                cx,
            );
            let options = WindowOptions {
                window_bounds: Some(WindowBounds::Windowed(bounds)),
                titlebar: Some(TitlebarOptions {
                    title: Some("compare-gpui".into()),
                    ..Default::default()
                }),
                ..Default::default()
            };
            if run.screen == Screen::Form {
                // gpui-component asks for both: this call, and its `Root` around the window.
                gpui_component::init(cx);
                let opened = cx.open_window(options, move |window, cx| {
                    let view = cx.new(|cx| Comparison::new(run, window, cx));
                    cx.new(|cx| Root::new(view, window, cx))
                });
                exit_without_window(opened, cx);
            } else {
                let opened = cx.open_window(options, move |window, cx| {
                    cx.new(|cx| Comparison::new(run, window, cx))
                });
                exit_without_window(opened, cx);
            }
            cx.activate(true);
        });
}
