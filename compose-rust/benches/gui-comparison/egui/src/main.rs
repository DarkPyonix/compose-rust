//! The comparison's four screens in egui and eframe.

// As eframe_template: no console window in release. An inherited pipe still works.
#![cfg_attr(not(debug_assertions), windows_subsystem = "windows")]

use std::time::{Duration, Instant};

use eframe::egui::{
    self, Align, Color32, FontId, Label, Layout, RichText, ScrollArea, TextEdit, TextStyle, vec2,
};
use egui_extras::{Column, TableBuilder};
use gui_comparison_common as common;

/// Space inside a code block, around its text.
const CODE_MARGIN: f32 = 8.0;
/// Space between a message's sender and its body. Set by hand so the height given to the
/// table and the height drawn come from the same number.
const MESSAGE_GAP: f32 = 4.0;

fn main() -> eframe::Result {
    let run = common::Run::from_args();
    let options = eframe::NativeOptions {
        viewport: egui::ViewportBuilder::default()
            .with_inner_size([common::WINDOW_WIDTH, common::WINDOW_HEIGHT]),
        #[cfg(feature = "glow")]
        renderer: eframe::Renderer::Glow,
        ..Default::default()
    };
    eframe::run_native(
        "compare-egui",
        options,
        Box::new(move |cc| Ok(Box::new(App::new(cc, run)))),
    )
}

struct App {
    run: common::Run,
    first_frame: Option<Instant>,
    scroll: Option<Instant>,
    scrolled: bool,
    /// Content height minus viewport height, as the scroll area last reported it.
    end: f32,
    fields: Vec<String>,
    presses: Vec<u32>,
    /// Message heights for the width and pixel density they were measured at.
    heights: Vec<f32>,
    measured_for: (f32, f32),
}

impl App {
    fn new(cc: &eframe::CreationContext<'_>, run: common::Run) -> Self {
        cc.egui_ctx.set_theme(egui::Theme::Light);
        cc.egui_ctx.all_styles_mut(|style| {
            let size = common::TEXT_SIZE;
            for (name, font) in [
                (TextStyle::Body, FontId::proportional(size)),
                (TextStyle::Button, FontId::proportional(size)),
                (TextStyle::Monospace, FontId::monospace(size)),
            ] {
                style.text_styles.insert(name, font);
            }
        });
        Self {
            run,
            first_frame: None,
            scroll: None,
            scrolled: false,
            end: 0.0,
            fields: vec![String::new(); common::FORM_ROWS],
            presses: vec![0; common::FORM_ROWS],
            heights: Vec::new(),
            measured_for: (0.0, 0.0),
        }
    }

    /// Where the scroll is now, or `None` while nothing is to be moved.
    fn scroll_offset(&mut self, ctx: &egui::Context) -> Option<f32> {
        if !self.run.scroll || self.scrolled {
            return None;
        }
        let start = match self.scroll {
            Some(start) => start,
            None => {
                let waited = self.first_frame.map_or(Duration::ZERO, |at| at.elapsed());
                if self.first_frame.is_none() || waited < common::SCROLL_AFTER {
                    // One wake-up when the wait is over. Nothing else ticks.
                    ctx.request_repaint_after(common::SCROLL_AFTER.saturating_sub(waited));
                    return None;
                }
                *self.scroll.insert(common::scroll_start())
            }
        };
        let elapsed = start.elapsed();
        if elapsed >= common::SCROLL_FOR {
            self.scrolled = true;
            common::scroll_end(true);
            return None;
        }
        ctx.request_repaint();
        Some(common::scroll_offset(elapsed, self.end))
    }

    fn form(&mut self, ui: &mut egui::Ui) {
        ScrollArea::vertical().auto_shrink(false).show(ui, |ui| {
            for (index, (field, presses)) in
                self.fields.iter_mut().zip(&mut self.presses).enumerate()
            {
                ui.horizontal(|ui| {
                    ui.label(common::form_label(index));
                    ui.add(TextEdit::singleline(field));
                    let button = ui.button(common::form_button(index));
                    if button.clicked() {
                        *presses += 1;
                    }
                    button.on_hover_ui(|ui| {
                        ui.label(format!("Pressed {presses} times"));
                    });
                });
            }
        });
    }

    fn list(&mut self, ui: &mut egui::Ui) {
        // Rows are exactly ROW_HEIGHT apart, with no gap between them.
        ui.spacing_mut().item_spacing.y = 0.0;
        let mut area = ScrollArea::vertical().auto_shrink(false);
        if let Some(offset) = self.scroll_offset(ui.ctx()) {
            area = area.vertical_scroll_offset(offset);
        }
        let shown = area.show_rows(ui, common::ROW_HEIGHT, common::LIST_ROWS, |ui, rows| {
            for index in rows {
                let row = common::row(index);
                let size = vec2(ui.available_width(), common::ROW_HEIGHT);
                ui.allocate_ui(size, |ui| {
                    ui.set_min_size(size);
                    ui.horizontal(|ui| {
                        ui.vertical(|ui| {
                            ui.label(row.title);
                            ui.label(row.line);
                        });
                        ui.with_layout(Layout::right_to_left(Align::Center), |ui| {
                            ui.label(row.number);
                        });
                    });
                });
            }
        });
        self.end = (shown.content_size.y - shown.inner_rect.height()).max(0.0);
    }

    fn chat(&mut self, ui: &mut egui::Ui) {
        let offset = self.scroll_offset(ui.ctx());
        let mut table = TableBuilder::new(ui)
            // Code lines are not wrapped, so the column clips them and keeps its width.
            .column(Column::remainder().clip(true))
            .cell_layout(Layout::top_down(Align::Min))
            .auto_shrink(false);
        if let Some(offset) = offset {
            table = table.vertical_scroll_offset(offset);
        }
        let shown = table.body(|mut body| {
            let width = body.widths()[0];
            let ui = body.ui_mut();
            let measured_for = (width, ui.ctx().pixels_per_point());
            if self.measured_for != measured_for {
                self.measured_for = measured_for;
                self.heights = (0..common::MESSAGES)
                    .map(|index| message_height(ui, &common::message(index), width))
                    .collect();
            }
            body.heterogeneous_rows(self.heights.iter().copied(), |mut row| {
                let message = common::message(row.index());
                row.col(|ui| show_message(ui, message));
            });
        });
        self.end = (shown.content_size.y - shown.inner_rect.height()).max(0.0);
    }
}

/// The height [`show_message`] takes in a column `width` wide.
fn message_height(ui: &egui::Ui, message: &common::Message, width: f32) -> f32 {
    let sender = ui.text_style_height(&TextStyle::Body);
    let text = message.text.clone();
    let body = match message.body {
        common::Body::Text => {
            let font = TextStyle::Body.resolve(ui.style());
            ui.fonts_mut(|fonts| fonts.layout(text, font, Color32::BLACK, width).size().y)
        }
        common::Body::Code => {
            let font = TextStyle::Monospace.resolve(ui.style());
            let lines = ui.fonts_mut(|fonts| fonts.layout_no_wrap(text, font, Color32::BLACK));
            lines.size().y + 2.0 * CODE_MARGIN
        }
    };
    sender + MESSAGE_GAP + body
}

fn show_message(ui: &mut egui::Ui, message: common::Message) {
    ui.spacing_mut().item_spacing.y = MESSAGE_GAP;
    ui.label(RichText::new(message.from).strong());
    match message.body {
        common::Body::Text => {
            ui.add(Label::new(message.text).wrap());
        }
        common::Body::Code => {
            egui::Frame::new()
                .fill(ui.visuals().code.bg_color)
                .inner_margin(CODE_MARGIN)
                .show(ui, |ui| {
                    ui.add(Label::new(RichText::new(message.text).monospace()).extend());
                });
        }
    }
}

impl eframe::App for App {
    fn ui(&mut self, ui: &mut egui::Ui, _frame: &mut eframe::Frame) {
        egui::CentralPanel::default().show(ui, |ui| match self.run.screen {
            common::Screen::Blank => {}
            common::Screen::Form => self.form(ui),
            common::Screen::List => self.list(ui),
            common::Screen::Chat => self.chat(ui),
        });
    }

    /// Once after each pass, before eframe paints and presents it. It is the last call eframe
    /// makes into the application for a picture.
    fn output_hook(&mut self, _ctx: &egui::Context, _output: &mut egui::FullOutput) {
        self.first_frame.get_or_insert_with(Instant::now);
        common::frame();
    }
}
