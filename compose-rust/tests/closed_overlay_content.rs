//! `Dialog`, `Sheet` and `Popover` compose their content only while they are open.

mod support;

use compose_rust::ComposeHost;
use compose_rust::runtime::*;
use compose_rust::ui::*;
use std::cell::Cell;
use support::{Tree, kinds};

thread_local! {
    /// The state the content remembered last.
    static OWN: Cell<Option<MutableState<i32>>> = const { Cell::new(None) };
}

/// Content with a state of its own beside one the caller keeps.
#[Composable]
fn Counters(kept: MutableState<i32>) {
    let own = remember(|| {
        let own = mutable_state_of(0);
        OWN.with(|seen| seen.set(Some(own)));
        own
    });
    Text!(format!("kept {}", kept.get()));
    Text!(format!("own {}", own.get()));
}

#[derive(Clone, Copy)]
struct States {
    open: MutableState<bool>,
    kept: MutableState<i32>,
}

fn dialog(states: States) {
    Dialog!(states.open.get(), || {}, {
        Counters(states.kept);
    });
}

fn sheet(states: States) {
    Sheet!(states.open.get(), || {}, {
        Counters(states.kept);
    });
}

fn popover(states: States) {
    Popover!(
        states.open.get(),
        || {},
        anchor = Some(|| {
            Text!("anchor");
        }),
        {
            Counters(states.kept);
        }
    );
}

fn frame(host: &mut ComposeHost, tree: &mut Tree) -> Vec<String> {
    let batch = host.render_frame(0).expect("the frame encodes").to_vec();
    tree.apply(&batch);
    kinds(&batch)
}

fn count(records: &[String], kind: &str) -> usize {
    records.iter().filter(|record| *record == kind).count()
}

/// Opens, closes and reopens the overlay. `always` is what the tree holds while it is
/// closed, and the content is the two texts of `Counters`.
fn opens_and_closes(overlay: fn(States), always: &[&str]) {
    let states = States {
        open: mutable_state_of(false),
        kept: mutable_state_of(0),
    };
    let mut host = ComposeHost::with_content(move || overlay(states));
    let mut tree = Tree::default();
    let first = host.rebuild().expect("the first batch encodes").to_vec();
    tree.apply(&first);
    assert_eq!(tree.widgets(), always, "closed: {}", tree.dump());
    assert_eq!(count(&kinds(&first), "Create"), always.len());

    states.kept.set(1);
    let records = frame(&mut host, &mut tree);
    assert!(
        records.is_empty(),
        "a state only closed content reads sent {records:?}"
    );

    states.open.set(true);
    let records = frame(&mut host, &mut tree);
    assert_eq!(count(&records, "Create"), 2, "{records:?}");
    assert_eq!(tree.node_count(), always.len() + 2, "{}", tree.dump());
    assert!(
        tree.texts()
            .ends_with(&["kept 1".to_owned(), "own 0".to_owned()])
    );

    let own = OWN
        .with(Cell::get)
        .expect("the content remembered its state");
    own.set(5);
    states.kept.set(5);
    let records = frame(&mut host, &mut tree);
    assert_eq!(count(&records, "Create"), 0, "{records:?}");
    assert!(
        tree.texts()
            .ends_with(&["kept 5".to_owned(), "own 5".to_owned()])
    );

    states.open.set(false);
    let records = frame(&mut host, &mut tree);
    assert_eq!(count(&records, "Create"), 0, "{records:?}");
    assert_eq!(tree.widgets(), always, "closed again: {}", tree.dump());

    states.open.set(true);
    let records = frame(&mut host, &mut tree);
    assert_eq!(count(&records, "Create"), 2, "{records:?}");
    assert!(
        tree.texts()
            .ends_with(&["kept 5".to_owned(), "own 0".to_owned()]),
        "state outside the content stays and state inside it starts again: {:?}",
        tree.texts()
    );
}

#[test]
fn fr15_2_3_a_dialog_composes_its_content_only_while_open() {
    opens_and_closes(dialog, &["Dialog"]);
}

#[test]
fn fr21_3_a_sheet_composes_its_content_only_while_open() {
    opens_and_closes(sheet, &["Sheet"]);
}

/// The anchor is on screen whether the popover is open or not.
#[test]
fn fr77_a_popover_composes_its_content_only_while_open() {
    opens_and_closes(popover, &["Popover", "Text"]);
}
