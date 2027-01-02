// As the Rust template does. A pipe given to the program still reaches it.
#![cfg_attr(not(debug_assertions), windows_subsystem = "windows")]

use std::cell::Cell;
use std::error::Error;
use std::rc::Rc;
use std::time::Instant;

use gui_comparison_common as common;
use slint::{Model, ModelRc, ModelTracker, RenderingState, Timer};

slint::include_modules!();

// The sizes written out in ui/app.slint.
const _: () = assert!(
    common::WINDOW_WIDTH == 1000.0
        && common::WINDOW_HEIGHT == 700.0
        && common::TEXT_SIZE == 14.0
        && common::ROW_HEIGHT == 48.0
);

// Slint takes a family by name; "monospace" is not one on Windows or macOS.
const CODE_FONT: &str = if cfg!(target_os = "windows") {
    "Consolas"
} else if cfg!(target_os = "macos") {
    "Menlo"
} else {
    "DejaVu Sans Mono"
};

/// A model that makes a row when the list asks for it.
struct Lazy<T> {
    count: usize,
    make: fn(usize) -> T,
}

impl<T> Model for Lazy<T> {
    type Data = T;

    fn row_count(&self) -> usize {
        self.count
    }

    fn row_data(&self, row: usize) -> Option<T> {
        (row < self.count).then(|| (self.make)(row))
    }

    // The data never changes.
    fn model_tracker(&self) -> &dyn ModelTracker {
        &()
    }
}

fn model<T: 'static>(count: usize, make: fn(usize) -> T) -> ModelRc<T> {
    ModelRc::new(Lazy { count, make })
}

fn form_row(index: usize) -> FormRow {
    FormRow {
        label: common::form_label(index).into(),
        button: common::form_button(index).into(),
    }
}

fn list_row(index: usize) -> ListRow {
    let row = common::row(index);
    ListRow {
        title: row.title.into(),
        line: row.line.into(),
        number: row.number.into(),
    }
}

fn chat_message(index: usize) -> ChatMessage {
    let message = common::message(index);
    ChatMessage {
        sender: message.from.into(),
        code: message.body == common::Body::Code,
        text: message.text.into(),
    }
}

fn scroll_later(ui: slint::Weak<App>, started: Rc<Cell<Option<Instant>>>) {
    Timer::single_shot(common::SCROLL_AFTER, move || {
        if let Some(ui) = ui.upgrade() {
            started.set(Some(common::scroll_start()));
            ui.global::<Bench>().set_scrolling(true);
        }
    });
}

fn main() -> Result<(), Box<dyn Error>> {
    let run = common::Run::from_args();
    let ui = App::new()?;

    let bench = ui.global::<Bench>();
    bench.set_code_font(CODE_FONT.into());
    match run.screen {
        common::Screen::Blank => {}
        common::Screen::Form => {
            bench.set_form(model(common::FORM_ROWS, form_row));
            bench.set_screen(1);
        }
        common::Screen::List => {
            bench.set_rows(model(common::LIST_ROWS, list_row));
            bench.set_screen(2);
        }
        common::Screen::Chat => {
            bench.set_messages(model(common::MESSAGES, chat_message));
            bench.set_screen(3);
        }
    }

    let started = Rc::new(Cell::new(None::<Instant>));
    // False with a renderer that tells an application nothing about its pictures.
    let readable = Rc::new(Cell::new(true));

    bench.on_step({
        let ui = ui.as_weak();
        let started = started.clone();
        let readable = readable.clone();
        let gone = Cell::new(0.0_f32);
        move |place, end| {
            let Some(start) = started.get() else {
                return place;
            };
            let elapsed = start.elapsed();
            if elapsed >= common::SCROLL_FOR {
                common::scroll_end(readable.get());
                if let Some(ui) = ui.upgrade() {
                    ui.global::<Bench>().set_scrolling(false);
                }
                return place;
            }
            // Moved by the difference: a ListView re-estimates its content's height while it
            // scrolls and shifts content-y with it, so an absolute place would jump.
            let offset = common::scroll_offset(elapsed, end);
            place - (offset - gone.replace(offset))
        }
    });

    // Called after the scene is drawn and before it is presented.
    let notifier = ui.window().set_rendering_notifier({
        let ui = ui.as_weak();
        let started = started.clone();
        let mut pending = run.scroll;
        move |state, _| {
            if matches!(state, RenderingState::AfterRendering) {
                common::frame();
                if std::mem::take(&mut pending) {
                    scroll_later(ui.clone(), started.clone());
                }
            }
        }
    });

    // The software renderer has no notifier. No first-frame mark then, rather than a guess,
    // and the scroll counts from here.
    if let Err(error) = notifier {
        eprintln!("frames not readable: {error}");
        readable.set(false);
        if run.scroll {
            scroll_later(ui.as_weak(), started.clone());
        }
    }

    ui.run()?;
    Ok(())
}
