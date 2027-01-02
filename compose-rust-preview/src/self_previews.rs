//! Previews of the tool's own, which its tests export: a line of text that stands still, an
//! indicator that never does, and a line in a font that is registered or set aside. They exist
//! only in the build the tool makes of this crate.

use compose_rust::schema::{AssetKind, TypeRole};
use compose_rust::ui::*;
use compose_rust::{FontRef, FontRefs, Preview, PreviewContext, asset, lazy_asset};

static ROBOTO: &[u8] = include_bytes!("../../samples/chat/assets/Roboto-Regular.ttf");

#[Preview(sizes = [Phone], schemes = [Light, Dark])]
fn still_preview(_ctx: &PreviewContext) {
    Text!("A line of text");
}

#[Preview(sizes = [Phone])]
fn endless_preview(_ctx: &PreviewContext) {
    IndeterminateProgressIndicator!();
}

#[Preview(sizes = [Phone])]
fn registered_font_preview(_ctx: &PreviewContext) {
    line_in(FontRef::Asset(asset(AssetKind::Font, ROBOTO)));
}

#[Preview(sizes = [Phone])]
fn late_font_preview(_ctx: &PreviewContext) {
    line_in(FontRef::LazyAsset(lazy_asset(AssetKind::Font, ROBOTO)));
}

fn line_in(font: FontRef) {
    let font = FontRefs::new([font]);
    Text!("A line of text", type_role = TypeRole::None, font = font);
}
