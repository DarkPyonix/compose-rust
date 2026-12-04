//! `compose-rust-ios`: bundles a compose-rust application for iOS and runs it on the
//! simulator.
//!
//! ```text
//! compose-rust-ios build [--manifest-path <Cargo.toml>] [--target sim|device] [--release]
//!                        [--ipa] [--renderer <path>] [--sign-command <command>]
//! compose-rust-ios run <App.app> [--device <name>] [--runtime <version>] [--env KEY=VALUE]
//!                      [--arg <value>] [--screenshot <path>] [--screenshot-every <ms>]
//!                      [--frames <n>] [--timeout <seconds>] [--expect-mark <name>]
//!                      [--allow-protocol-error] [--keep-running] [--erase] [--out <dir>]
//! ```
//!
//! `build` reads the application's `Dioxus.toml`, builds its crate as a static library,
//! fetches the renderer published for the compose-rust version it depends on (checked by
//! sha256 and by schema hash), links the two with a generated `main`, writes the
//! `Info.plist`, and signs the bundle. Uploading to App Store Connect is left to the
//! application's own CI, which holds the credentials.
//!
//! `run` installs a bundle on a simulator, launches it with the renderer's test markers on,
//! and waits for its first frame and for the marks the application prints.

pub mod args;
pub mod bundle;
pub mod config;
pub mod outcome;
pub mod plist;
pub mod process;
pub mod renderer;
pub mod run;
pub mod sha;
pub mod simctl;
pub mod time;

/// A fresh directory for a unit test, under the workspace's `target/` so a test run
/// leaves nothing outside the checkout.
#[cfg(test)]
pub(crate) fn scratch(name: &str) -> std::path::PathBuf {
    let dir = std::path::Path::new(env!("CARGO_MANIFEST_DIR"))
        .join("../../target/compose-rust-ios-tests")
        .join(format!("{name}-{}", std::process::id()));
    let _ = std::fs::remove_dir_all(&dir);
    std::fs::create_dir_all(&dir).expect("the test scratch directory can be made");
    dir
}
