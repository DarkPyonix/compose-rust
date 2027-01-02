//! A container is compiled once, not once for each place that calls it (#1469).
//!
//! The content and every handler have a type of their own at each call site, so a function
//! generic over them is compiled again there. This reads the symbols of the test binary
//! itself: `Row` is called from many places here and `Column` from one, and both must leave
//! the same number of functions behind.

#![cfg(any(target_os = "linux", target_os = "macos"))]

mod support;

use compose_rust::ComposeHost;
use compose_rust::ui::*;
use std::collections::BTreeSet;
use std::process::Command;
use support::Tree;

fn rows() {
    Row!({
        Text!("a");
    });
    Row!({
        Text!("b");
    });
    Row!(on_click = Some(|| {}), {
        Text!("c");
    });
    Row!(on_click = Some(|| {}), {
        Text!("d");
    });
    Row!(on_focus_gained = Some(|| {}), {
        Text!("e");
    });
    Row!({
        Row!({
            Text!("f");
        });
    });
}

fn symbols() -> BTreeSet<String> {
    let binary = std::env::current_exe().expect("the test binary has a path");
    let output = Command::new("nm")
        .arg(&binary)
        .output()
        .expect("nm is on the PATH");
    assert!(output.status.success(), "nm could not read {binary:?}");
    String::from_utf8_lossy(&output.stdout)
        .lines()
        .filter_map(|line| line.split_whitespace().last().map(str::to_owned))
        .collect()
}

#[test]
fn nfr17_a_container_is_compiled_once_however_often_it_is_called() {
    let mut host = ComposeHost::with_content(|| {
        Column!({
            rows();
        });
    });
    let mut tree = Tree::default();
    tree.apply(host.rebuild().expect("the first batch encodes"));

    let symbols = symbols();
    let count = |scope: &str| symbols.iter().filter(|name| name.contains(scope)).count();
    let (column, row) = (count("ColumnScope"), count("RowScope"));
    // `ScrollColumnScope`, `ScrollRowScope` and `FlowRowScope` are counted too: only the
    // last has no counterpart.
    let flow = count("FlowRowScope");
    assert!(column > 0, "the binary has no symbols to count");
    assert_eq!(
        row - flow,
        column,
        "Row is called from seven places and Column from one, so a copy for each call \
         would show here"
    );
}
