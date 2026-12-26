//! Two previews of the tool's own, which its tests export: a line of text that stands still and
//! an indicator that never does. They exist only in the build the tool makes of this crate.

use compose_rust::ui::*;
use compose_rust::{Preview, PreviewContext};

#[Preview(sizes = [Phone], schemes = [Light, Dark])]
fn still_preview(_ctx: &PreviewContext) {
    Text!("A line of text");
}

#[Preview(sizes = [Phone])]
fn endless_preview(_ctx: &PreviewContext) {
    IndeterminateProgressIndicator!();
}
