//! The four screens of the comparison, written as an iced application.

// No console window on Windows. A pipe handed to the program still receives the marks.
#![cfg_attr(not(debug_assertions), windows_subsystem = "windows")]

use std::time::{Duration, Instant};

use common::{Body, Run, Screen};
use gui_comparison_common as common;
use iced::futures::channel::oneshot;
use iced::widget::operation::{self, AbsoluteOffset};
use iced::widget::scrollable::Viewport;
use iced::widget::{button, column, container, lazy, row, scrollable, space, text, text_input};
use iced::{
    Center, Element, Fill, Font, Pixels, Settings, Size, Subscription, Task, Theme, window,
};

/// The one scrollable a screen has, for the operation that moves it.
const SCROLLED: &str = "screen";

pub fn main() -> iced::Result {
    let run = Run::from_args();

    iced::application(move || App::new(run), App::update, App::view)
        .settings(Settings {
            default_text_size: Pixels(common::TEXT_SIZE),
            ..Settings::default()
        })
        .title("compare-iced")
        .theme(Theme::Light)
        .window_size(Size::new(common::WINDOW_WIDTH, common::WINDOW_HEIGHT))
        .subscription(App::subscription)
        .run()
}

struct App {
    run: Run,
    first_frame_seen: bool,
    scroll: Option<Instant>,
    /// The furthest the content scrolls, as the scrollable reports it.
    end: Option<f32>,
    fields: Vec<String>,
    presses: usize,
}

#[derive(Debug, Clone)]
enum Message {
    Frame,
    Viewport(Viewport),
    StartScroll,
    Edited(usize, String),
    Pressed,
}

impl App {
    fn new(run: Run) -> Self {
        Self {
            run,
            first_frame_seen: false,
            scroll: None,
            end: None,
            fields: vec![String::new(); common::FORM_ROWS],
            presses: 0,
        }
    }

    fn update(&mut self, message: Message) -> Task<Message> {
        match message {
            Message::Frame => return self.frame(),
            Message::Viewport(viewport) => {
                self.end = Some(viewport.content_bounds().height - viewport.bounds().height);
            }
            Message::StartScroll => self.scroll = Some(common::scroll_start()),
            Message::Edited(index, value) => self.fields[index] = value,
            Message::Pressed => self.presses += 1,
        }

        Task::none()
    }

    fn frame(&mut self) -> Task<Message> {
        if !self.first_frame_seen {
            self.first_frame_seen = true;
            common::frame();

            return if self.run.scroll {
                after(common::SCROLL_AFTER).map(|()| Message::StartScroll)
            } else {
                Task::none()
            };
        }

        // A picture already on its way when the scroll ended is not counted.
        let Some(start) = self.scroll else {
            return Task::none();
        };

        common::frame();
        let elapsed = start.elapsed();

        if elapsed >= common::SCROLL_FOR {
            self.scroll = None;
            common::scroll_end(true);

            return Task::none();
        }

        let y = common::scroll_offset(elapsed, self.end.unwrap_or(0.0));

        operation::scroll_to(SCROLLED, AbsoluteOffset { x: 0.0, y })
    }

    /// `frames` keeps the window drawing, so it is asked for only until the first picture and
    /// while scrolling.
    fn subscription(&self) -> Subscription<Message> {
        if !self.first_frame_seen || self.scroll.is_some() {
            window::frames().map(|_| Message::Frame)
        } else {
            Subscription::none()
        }
    }

    fn view(&self) -> Element<'_, Message> {
        match self.run.screen {
            Screen::Blank => space().into(),
            Screen::Form => self.form(),
            // The rows never change, so `lazy` keeps the widgets it built the first time.
            Screen::List => self.scrolled(lazy((), |_| list())),
            Screen::Chat => self.scrolled(lazy((), |_| chat())),
        }
    }

    fn scrolled<'a>(&self, content: impl Into<Element<'a, Message>>) -> Element<'a, Message> {
        let screen = scrollable(content).id(SCROLLED).width(Fill).height(Fill);

        // Listened to only until the end is known, so that scrolling sends no message of its own.
        if self.run.scroll && self.end.is_none() {
            screen.on_scroll(Message::Viewport).into()
        } else {
            screen.into()
        }
    }

    fn form(&self) -> Element<'_, Message> {
        let rows = self.fields.iter().enumerate().map(|(index, value)| {
            row![
                text(common::form_label(index)).width(120),
                text_input("", value).on_input(move |value| Message::Edited(index, value)),
                button(text(common::form_button(index))).on_press(Message::Pressed),
            ]
            .spacing(8)
            .align_y(Center)
            .into()
        });

        scrollable(column(rows).spacing(8).padding(12))
            .width(Fill)
            .height(Fill)
            .into()
    }
}

fn list() -> Element<'static, Message> {
    column((0..common::LIST_ROWS).map(|index| {
        let item = common::row(index);

        row![
            column![text(item.title), text(item.line)].width(Fill),
            text(item.number),
        ]
        .padding([0, 16])
        .height(common::ROW_HEIGHT)
        .align_y(Center)
        .into()
    }))
    .width(Fill)
    .into()
}

fn chat() -> Element<'static, Message> {
    column((0..common::MESSAGES).map(|index| {
        let message = common::message(index);

        let body: Element<'static, Message> = match message.body {
            Body::Text => text(message.text).into(),
            Body::Code => container(
                text(message.text)
                    .font(Font::MONOSPACE)
                    .wrapping(text::Wrapping::None),
            )
            .style(container::rounded_box)
            .padding(8)
            .width(Fill)
            .into(),
        };

        column![text(message.from), body].spacing(4).into()
    }))
    .spacing(12)
    .padding(16)
    .width(Fill)
    .into()
}

/// A task that is done after `delay`. The default executor has no timer, and enabling an
/// async runtime for one wait would add it to what is measured.
fn after(delay: Duration) -> Task<()> {
    let (sender, receiver) = oneshot::channel();

    std::thread::spawn(move || {
        std::thread::sleep(delay);
        let _ = sender.send(());
    });

    Task::perform(receiver, |_| ())
}
