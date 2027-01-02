//! The four screens of the comparison, written on compose-rust's authoring API the way its
//! guide and samples write one. SETTINGS.md says what each mark measures.

// A window application rather than a console one on Windows, as the guide's first program is.
// A pipe given by the program that starts this one is still inherited.
#![windows_subsystem = "windows"]

use std::cell::Cell;
use std::future::Future;
use std::rc::Rc;
use std::sync::OnceLock;

use compose_rust::runtime::*;
use compose_rust::ui::*;
use gui_comparison_common as common;
use gui_comparison_common::{Body, Run, Screen, TEXT_SIZE};

/// Room around the content of a row, a message and the form.
const ROOM: f32 = 12.0;

/// What the command line asked for. The root composable takes no parameters.
static RUN: OnceLock<Run> = OnceLock::new();

fn main() {
    let run = Run::from_args();
    RUN.set(run).expect("the command line is read once");
    LaunchBuilder::new()
        // What an application that says nothing gets, held to the light scheme.
        .with_theme(Theme::adaptive(DesignSystem::Material3).with_color_scheme(ColorScheme::Light))
        .with_window(
            compose_rust::schema::Window::new()
                .with_title("compare-compose-rust")
                .with_size(common::WINDOW_WIDTH as u16, common::WINDOW_HEIGHT as u16),
        )
        .launch(app);
}

#[Composable]
fn app() {
    let run = *RUN.get().expect("main sets it before launching");
    match run.screen {
        Screen::Blank => blank_screen(),
        Screen::Form => form_screen(),
        Screen::List => list_screen(run.scroll),
        Screen::Chat => chat_screen(run.scroll),
    }
}

// ----- the marks and the scroll ---------------------------------------------------------

/// Resolves at the start of the next frame.
fn next_frame() -> impl Future<Output = ()> {
    with_frame_nanos(|_| ())
}

/// Marks the first picture with content. A frame's callbacks run before it is drawn, so the
/// earliest moment an application can know that a picture was made is the start of the one
/// after it. `composed` says whether the content has reached the tree: a lazy list has no
/// rows until the renderer has asked for them.
async fn first_picture(composed: impl Fn() -> bool) {
    // The first callback can come before anything at all was drawn.
    next_frame().await;
    while !composed() {
        next_frame().await;
    }
    next_frame().await;
    common::frame();
}

/// Waits, then moves the list once a frame for as long as the comparison scrolls.
/// `end` is asked when the scroll starts, because the list knows its size only once drawn.
async fn scroll(end: impl FnOnce() -> f32, mut go_to: impl FnMut(f32)) {
    delay(common::SCROLL_AFTER).await;
    let end = end();
    let start = common::scroll_start();
    loop {
        next_frame().await;
        common::frame();
        let elapsed = start.elapsed();
        if elapsed >= common::SCROLL_FOR {
            break;
        }
        go_to(common::scroll_offset(elapsed, end));
    }
    common::scroll_end(true);
}

// ----- blank ----------------------------------------------------------------------------

#[Composable]
fn blank_screen() {
    launched_effect((), || first_picture(|| true));
    Box!(modifier = Modifier.fill_max_size());
}

// ----- form -----------------------------------------------------------------------------

#[Composable]
fn form_screen() {
    launched_effect((), || first_picture(|| true));
    ScrollColumn!(modifier = Modifier.fill_max_size(), {
        for index in 0..common::FORM_ROWS {
            form_row(index);
        }
    });
}

#[Composable]
fn form_row(index: usize) {
    let typed = remember(|| mutable_state_of(String::new()));
    let presses = remember(|| mutable_state_of(0_u32));
    Row!(
        modifier = Modifier.fill_max_width().padding(ROOM),
        spacing = ROOM,
        alignment = Alignment::CenterStart,
        {
            Text!(
                common::form_label(index),
                modifier = Modifier.width(120.0),
                type_role = TypeRole::Body,
                font_size = TEXT_SIZE
            );
            TextField!(
                "",
                move |text| typed.set(text),
                modifier = Modifier.weight(1.0),
                type_role = TypeRole::Body,
                font_size = TEXT_SIZE
            );
            Button!(
                common::form_button(index),
                move || presses.update(|count| *count += 1),
                font_size = TEXT_SIZE
            );
        }
    );
}

// ----- list -----------------------------------------------------------------------------

#[Composable]
fn list_screen(scrolls: bool) {
    let state = remember_lazy_list_state();
    let composed = remember(|| Rc::new(Cell::new(false)));
    let (place, drawn) = (state.clone(), Rc::clone(&composed));
    launched_effect((), move || async move {
        first_picture(|| drawn.get()).await;
        if scrolls {
            let viewport = place.clone();
            scroll(
                move || common::LIST_ROWS as f32 * common::ROW_HEIGHT - viewport.viewport_size(),
                // A lazy list is moved to an item and a distance into it. Every row has the
                // same height, so the item is a division.
                move |offset| {
                    let index = (offset / common::ROW_HEIGHT) as usize;
                    place.scroll_to_item(index, offset - index as f32 * common::ROW_HEIGHT);
                },
            )
            .await;
        }
    });
    LazyColumn!(
        modifier = Modifier.fill_max_size(),
        state = state,
        content = move |list| {
            list.items(common::LIST_ROWS, move |index| {
                composed.set(true);
                list_row(index);
            });
        }
    );
}

#[Composable]
fn list_row(index: usize) {
    let row = common::row(index);
    Row!(
        modifier = Modifier
            .fill_max_width()
            .height(common::ROW_HEIGHT)
            .padding_xy(ROOM, 0.0),
        spacing = ROOM,
        alignment = Alignment::CenterStart,
        {
            Column!(modifier = Modifier.weight(1.0), {
                one_line(row.title, ColorRole::OnSurface);
                one_line(row.line, ColorRole::OnSurfaceVariant);
            });
            one_line(row.number, ColorRole::OnSurface);
        }
    );
}

/// A text that stays on one line. 20 is the line height two lines need to fit a row.
#[Composable]
fn one_line(text: String, color: ColorRole) {
    Text!(
        text,
        type_role = TypeRole::Body,
        font_size = TEXT_SIZE,
        line_height = 20.0,
        color = Paint::Role(color),
        max_lines = 1,
        overflow = TextOverflow::Ellipsis
    );
}

// ----- chat -----------------------------------------------------------------------------

/// Turns a distance from the top into a message and a distance into it. compose-rust moves a
/// lazy list only to an item plus an offset, and has neither a scroll by a distance nor the
/// length of the whole list, so an application whose items differ in height adds them up.
struct Place {
    /// What each message's measured size is kept under, 0 until it has been composed.
    sizes: Rc<Vec<Cell<u32>>>,
    /// The message the last request went to, and where it starts.
    item: usize,
    top: f32,
}

impl Place {
    /// The height of a message with the room around it, once the renderer has measured it.
    fn height(&self, item: usize) -> Option<f32> {
        let inside = compose_rust::node_size(self.sizes.get(item)?.get()).height_dp;
        // The size reported is the one inside the padding.
        (inside > 0.0).then_some(inside + 2.0 * ROOM)
    }

    /// `offset` only grows: ten seconds do not reach the end of the conversation.
    fn at(&mut self, offset: f32) -> (usize, f32) {
        // A message not measured yet is left to the renderer, which goes past the end of the
        // one it is given into the next.
        while let Some(height) = self.height(self.item) {
            if offset - self.top < height {
                break;
            }
            self.top += height;
            self.item += 1;
        }
        (self.item, offset - self.top)
    }
}

#[Composable]
fn chat_screen(scrolls: bool) {
    let state = remember_lazy_list_state();
    let composed = remember(|| Rc::new(Cell::new(false)));
    let sizes = remember(|| Rc::new(vec![Cell::new(0_u32); common::MESSAGES]));
    let (list_state, drawn, measured) = (state.clone(), Rc::clone(&composed), Rc::clone(&sizes));
    launched_effect((), move || async move {
        first_picture(|| drawn.get()).await;
        if scrolls {
            let mut place = Place {
                sizes: measured,
                item: 0,
                top: 0.0,
            };
            // The list does not say how long it is. It stops by itself at its end.
            scroll(
                || f32::INFINITY,
                move |offset| {
                    let (item, into) = place.at(offset);
                    list_state.scroll_to_item(item, into);
                },
            )
            .await;
        }
    });
    LazyColumn!(
        modifier = Modifier.fill_max_size(),
        state = state,
        content = move |list| {
            list.items(common::MESSAGES, move |index| {
                composed.set(true);
                // Measured only for the scroll, which is all that needs the heights.
                let size = scrolls.then(|| remember_node_size().token());
                if let Some(token) = size {
                    sizes[index].set(token as u32);
                }
                message(index, size);
            });
        }
    );
}

#[Composable]
fn message(index: usize, size: Option<i64>) {
    let message = common::message(index);
    let mut modifier = Modifier.fill_max_width().padding(ROOM);
    if let Some(token) = size {
        modifier = modifier.observe_size_every_dp(token);
    }
    Column!(modifier = modifier, spacing = 4.0, {
        Text!(
            message.from,
            type_role = TypeRole::BodyStrong,
            font_size = TEXT_SIZE
        );
        match message.body {
            Body::Text => {
                Text!(
                    message.text,
                    type_role = TypeRole::Body,
                    font_size = TEXT_SIZE
                );
            }
            Body::Code => {
                Text!(
                    message.text,
                    // Measured at its own width, so a long line is cut and not wrapped.
                    modifier = Modifier
                        .fill_max_width()
                        .background(Paint::Role(ColorRole::SurfaceVariant))
                        .corner_radius(8.0)
                        .padding(ROOM)
                        .unbounded_width(),
                    type_role = TypeRole::Mono,
                    font_size = TEXT_SIZE
                );
            }
        }
    });
}
