//! Prints `mark background` and `mark foreground` as the Host learns the application left
//! the screen and came back, read through the public lifecycle API.

use compose_rust::runtime::*;
use compose_rust::ui::*;
use compose_rust::{
    AppLifecycle, AppLifecycleSubscription, app_lifecycle, subscribe_app_lifecycle,
};
use std::sync::{Arc, OnceLock};

static SUBSCRIPTION: OnceLock<AppLifecycleSubscription> = OnceLock::new();

#[Composable]
fn app() {
    remember(|| {
        SUBSCRIPTION.get_or_init(|| {
            subscribe_app_lifecycle(Arc::new(|| match app_lifecycle() {
                AppLifecycle::Background => compose_rust::test_marker("background"),
                AppLifecycle::Foreground => compose_rust::test_marker("foreground"),
            }))
        });
        compose_rust::test_marker("ready");
    });
    Text!("Send me to the background and back");
}

pub fn launch() {
    compose_rust::launch(app);
}

compose_rust::ios_main!(launch);
