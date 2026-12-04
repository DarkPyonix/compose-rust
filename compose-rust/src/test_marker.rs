//! Fixed lines on standard error that a test harness waits on.
//!
//! `compose-rust-ios run` launches an application with `COMPOSE_RUST_TEST_MARKERS=1` and
//! decides what happened from lines of the form `compose-rust: <what>`. The renderer writes
//! `host-init`, `first-frame` and `protocol-error`; an application writes its own with
//! [`test_marker`], so a harness can wait for "the list is on screen" rather than for a
//! fixed number of seconds.

use std::ffi::OsStr;
use std::io::Write;
use std::sync::atomic::{AtomicU8, Ordering};

/// The environment variable that turns the markers on.
pub const TEST_MARKERS_ENV: &str = "COMPOSE_RUST_TEST_MARKERS";

const UNKNOWN: u8 = 0;
const OFF: u8 = 1;
const ON: u8 = 2;

static STATE: AtomicU8 = AtomicU8::new(UNKNOWN);

/// Writes `compose-rust: mark <name>` on standard error when the markers are on.
///
/// The environment is read once, by the first call. After that a call with the markers
/// off is one atomic load, so a marker can stay in shipping code.
///
/// ```no_run
/// compose_rust::test_marker("ready");
/// ```
pub fn test_marker(name: &str) {
    if !enabled() {
        return;
    }
    let mut stderr = std::io::stderr().lock();
    let _ = write_marker(&mut stderr, name);
    let _ = stderr.flush();
}

fn enabled() -> bool {
    match STATE.load(Ordering::Relaxed) {
        ON => true,
        OFF => false,
        _ => {
            let on = markers_requested(std::env::var_os(TEST_MARKERS_ENV).as_deref());
            STATE.store(if on { ON } else { OFF }, Ordering::Relaxed);
            on
        }
    }
}

/// On when the variable is set to anything but nothing or `0`.
fn markers_requested(value: Option<&OsStr>) -> bool {
    match value {
        None => false,
        Some(value) => !value.is_empty() && value != "0",
    }
}

/// One marker line. A line break in the name would end the marker early and start a line
/// the harness does not understand, so it becomes a space.
fn write_marker(out: &mut impl Write, name: &str) -> std::io::Result<()> {
    let name: String = name
        .chars()
        .map(|c| if c == '\n' || c == '\r' { ' ' } else { c })
        .collect();
    writeln!(out, "compose-rust: mark {name}")
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn fr95_test_marker_prints_only_when_asked() {
        assert!(!markers_requested(None));
        assert!(!markers_requested(Some(OsStr::new(""))));
        assert!(!markers_requested(Some(OsStr::new("0"))));
        assert!(markers_requested(Some(OsStr::new("1"))));
        assert!(markers_requested(Some(OsStr::new("yes"))));

        let mut out = Vec::new();
        write_marker(&mut out, "ready").unwrap();
        write_marker(&mut out, "two\nlines").unwrap();
        assert_eq!(
            String::from_utf8(out).unwrap(),
            "compose-rust: mark ready\ncompose-rust: mark two lines\n"
        );
    }
}
