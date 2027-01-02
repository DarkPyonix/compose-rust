// No console window in a release build on Windows; a pipe given to the process still works.
#![cfg_attr(not(debug_assertions), windows_subsystem = "windows")]

use gui_comparison_common as common;
use serde_json::{Value, json};
use tauri::{State, Theme, WebviewUrl, WebviewWindowBuilder};

/// Everything the page shows, and the numbers it scrolls by, so neither is written twice.
/// Only the rows of the screen asked for are sent.
#[tauri::command]
fn content(run: State<'_, common::Run>) -> Value {
    let (screen, rows) = match run.screen {
        common::Screen::Blank => ("blank", Vec::new()),
        common::Screen::Form => (
            "form",
            (0..common::FORM_ROWS)
                .map(|i| json!([common::form_label(i), common::form_button(i)]))
                .collect(),
        ),
        common::Screen::List => (
            "list",
            (0..common::LIST_ROWS)
                .map(|i| {
                    let row = common::row(i);
                    json!([row.title, row.line, row.number])
                })
                .collect(),
        ),
        common::Screen::Chat => (
            "chat",
            (0..common::MESSAGES)
                .map(|i| {
                    let message = common::message(i);
                    let code = message.body == common::Body::Code;
                    json!([message.from, code, message.text])
                })
                .collect(),
        ),
    };
    json!({
        "screen": screen,
        "rows": rows,
        "scroll": run.scroll,
        "textSize": common::TEXT_SIZE,
        "rowHeight": common::ROW_HEIGHT,
        "scrollAfterMs": common::SCROLL_AFTER.as_millis() as u64,
        "scrollForMs": common::SCROLL_FOR.as_millis() as u64,
        "scrollSpeed": common::SCROLL_SPEED,
    })
}

/// The page's clock is the system's, in milliseconds.
#[tauri::command]
fn first_frame(ms: u64) {
    common::first_frame_at(u128::from(ms) * 1_000_000);
}

#[tauri::command]
fn scroll_start() {
    common::scroll_start();
}

/// The page hands over its frame times once, so that nothing crosses to Rust while it scrolls.
#[tauri::command]
fn scroll_done(frames: Vec<u64>) {
    common::frames_from(frames);
    common::scroll_end(true);
}

fn main() {
    tauri::Builder::default()
        .manage(common::Run::from_args())
        .invoke_handler(tauri::generate_handler![
            content,
            first_frame,
            scroll_start,
            scroll_done
        ])
        .setup(|app| {
            WebviewWindowBuilder::new(app, "main", WebviewUrl::default())
                .title("compare-tauri")
                .inner_size(
                    f64::from(common::WINDOW_WIDTH),
                    f64::from(common::WINDOW_HEIGHT),
                )
                .resizable(true)
                .theme(Some(Theme::Light))
                .build()?;
            Ok(())
        })
        .run(tauri::generate_context!())
        .expect("error while running tauri application");
}
