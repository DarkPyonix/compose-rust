//! The smallest application compose-rust-ios bundles: one line of text, and the mark the
//! simulator run waits for.

use compose_rust::runtime::*;
use compose_rust::ui::*;

#[Composable]
fn app() {
    remember(|| compose_rust::test_marker("ready"));
    Text!("Bundled outside the repository");
}

pub fn launch() {
    compose_rust::launch(app);
}

compose_rust::ios_main!(launch);
