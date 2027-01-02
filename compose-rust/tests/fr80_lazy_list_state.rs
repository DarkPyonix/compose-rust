//! A `LazyListState` scrolls a lazy list to an item with `ScrollTo` and reads where the
//! list is from the Renderer's `ScrollChanged` reports, while the list keeps composing only
//! the window the Renderer asks for.

mod support;

use compose_rust::ComposeHost;
use compose_rust::protocol::{HostEvent, Mutation, decode_batch};
use compose_rust::schema::{EventPayload, PropertyKind, scroll_to_flags};
use compose_rust::ui::*;
use support::Tree;

fn start(content: impl Fn() + Send + Sync + 'static) -> (ComposeHost, Tree, Vec<u8>) {
    let mut host = ComposeHost::with_content(content);
    let mut tree = Tree::default();
    let batch = host.rebuild().expect("the first batch encodes").to_vec();
    tree.apply(&batch);
    (host, tree, batch)
}

/// Delivers one event and returns the batch that answers it.
fn dispatch(host: &mut ComposeHost, tree: &mut Tree, event: HostEvent<'_>) -> Vec<u8> {
    let (batch, _) = host.dispatch(event).expect("the event is accepted");
    let batch = batch.to_vec();
    tree.apply(&batch);
    batch
}

fn click(host: &mut ComposeHost, tree: &mut Tree, label: &str) -> Vec<u8> {
    let (node, handler) = tree.find("Button", Some(label), 0, PropertyKind::OnClick);
    dispatch(
        host,
        tree,
        HostEvent::new(node, handler, EventPayload::Clicked),
    )
}

/// The `ScrollTo` records of a batch, as (node, item, flags, x, y).
fn scroll_tos(batch: &[u8]) -> Vec<(u32, u32, u32, f64, f64)> {
    decode_batch(batch)
        .expect("the batch decodes")
        .into_iter()
        .filter_map(|mutation| match mutation {
            Mutation::ScrollTo {
                node_id,
                item,
                flags,
                x_px,
                y_px,
            } => Some((node_id, item, flags, x_px, y_px)),
            _ => None,
        })
        .collect()
}

/// A report from a lazy list scrolled `offset` pixels into item `item` along its main axis,
/// with whether it can scroll (backward, forward). A lazy list does not know how long it is,
/// so its main axis maximum is -1.
fn lazy_report(
    node: u32,
    handler: u64,
    vertical: bool,
    item: u32,
    offset: f64,
    viewport: f64,
    (backward, forward): (bool, bool),
) -> HostEvent<'static> {
    let (x_px, y_px, max_x_px, max_y_px) = if vertical {
        (0.0, offset, 0.0, -1.0)
    } else {
        (offset, 0.0, -1.0, 0.0)
    };
    let (viewport_width_px, viewport_height_px) = if vertical {
        (240.0, viewport)
    } else {
        (viewport, 48.0)
    };
    HostEvent::new(
        node,
        handler,
        EventPayload::ScrollChanged {
            item,
            settled: true,
            can_scroll_backward: backward,
            can_scroll_forward: forward,
            x_px,
            y_px,
            max_x_px,
            max_y_px,
            viewport_width_px,
            viewport_height_px,
        },
    )
}

/// The state, printed by a `Text` on the same screen so a test reads it from the tree.
fn shown(state: &LazyListState) -> String {
    format!(
        "first={}/offset={:.0}/back={}/forward={}/viewport={:.0}",
        state.first_visible_item(),
        state.first_visible_item_offset(),
        state.can_scroll_backward(),
        state.can_scroll_forward(),
        state.viewport_size()
    )
}

/// The rows of the list that are composed, in order.
fn rows(tree: &Tree) -> Vec<String> {
    tree.texts()
        .into_iter()
        .filter(|text| text.starts_with("row "))
        .collect()
}

fn ten_thousand_rows() -> (ComposeHost, Tree, Vec<u8>) {
    start(|| {
        let state = remember_lazy_list_state();
        Column!({
            Text!(shown(&state));
            let end = state.clone();
            Button!("End", move || end.scroll_to_item(9999, 0.0));
            LazyColumn!(
                state = state.clone(),
                content = |list| {
                    list.items(10_000, |index| {
                        Text!(format!("row {index}"));
                    });
                }
            );
        });
    })
}

#[test]
fn fr80_lazy_list_state_scrolls_to_the_end_and_composes_only_the_window() {
    let (mut host, mut tree, first) = ten_thousand_rows();
    assert!(scroll_tos(&first).is_empty(), "nothing was asked yet");
    assert_eq!(
        tree.texts()[0],
        "first=0/offset=0/back=false/forward=false/viewport=0"
    );
    let (list, range_handler) = tree.find("LazyColumn", None, 0, PropertyKind::OnRangeRequested);
    let (_, scroll_handler) = tree.find("LazyColumn", None, 0, PropertyKind::OnScrollChanged);

    // The Renderer shows the top of the list.
    dispatch(
        &mut host,
        &mut tree,
        HostEvent::new(
            list,
            range_handler,
            EventPayload::RangeRequested {
                start: 0,
                count: 15,
                first_visible: 0,
                focused: None,
            },
        ),
    );
    dispatch(
        &mut host,
        &mut tree,
        lazy_report(list, scroll_handler, true, 0, 0.0, 300.0, (false, true)),
    );
    assert_eq!(rows(&tree).len(), 15);
    assert_eq!(
        tree.texts()[0],
        "first=0/offset=0/back=false/forward=true/viewport=300"
    );

    // One request for the last item, on the list's node and down its main axis.
    let batch = click(&mut host, &mut tree, "End");
    assert_eq!(
        scroll_tos(&batch),
        vec![(list, 9999, scroll_to_flags::Y, 0.0, 0.0)]
    );

    // The Renderer stops at the end, asks for the window there and says where it is.
    dispatch(
        &mut host,
        &mut tree,
        HostEvent::new(
            list,
            range_handler,
            EventPayload::RangeRequested {
                start: 9985,
                count: 15,
                first_visible: 9993,
                focused: None,
            },
        ),
    );
    dispatch(
        &mut host,
        &mut tree,
        lazy_report(list, scroll_handler, true, 9993, 12.0, 300.0, (true, false)),
    );
    assert_eq!(
        tree.texts()[0],
        "first=9993/offset=12/back=true/forward=false/viewport=300"
    );
    let composed = rows(&tree);
    assert_eq!(
        composed.len(),
        15,
        "only the window is composed: {composed:?}"
    );
    assert_eq!(composed.first().map(String::as_str), Some("row 9985"));
    assert_eq!(composed.last().map(String::as_str), Some("row 9999"));
    // A box and a text per row in the window, and the few nodes around the list. Composing
    // the whole list would be twenty thousand.
    assert!(tree.node_count() <= 40, "{} nodes", tree.node_count());
}

#[test]
fn fr80_lazy_list_state_repeats_a_scroll_to_the_same_item() {
    let (mut host, mut tree, _) = ten_thousand_rows();
    let (list, _) = tree.find("LazyColumn", None, 0, PropertyKind::OnScrollChanged);
    let once = click(&mut host, &mut tree, "End");
    let twice = click(&mut host, &mut tree, "End");
    let expected = vec![(list, 9999, scroll_to_flags::Y, 0.0, 0.0)];
    assert_eq!(scroll_tos(&once), expected);
    assert_eq!(
        scroll_tos(&twice),
        expected,
        "the same request goes out again"
    );
}

/// Without a state the list neither hears scroll reports nor sends a request, so its
/// records are the ones it always had.
#[test]
fn fr80_lazy_list_without_a_state_sends_nothing_new() {
    let (_host, tree, first) = start(|| {
        Column!({
            LazyColumn!(content = |list| list.items(3, |_| {}));
            LazyRow!(content = |list| list.items(3, |_| {}));
            LazyGrid!(columns = 2, content = |list| list.items(3, |_| {}));
        });
    });
    for widget in ["LazyColumn", "LazyRow", "LazyGrid"] {
        assert!(
            tree.handled(widget, PropertyKind::OnScrollChanged)
                .is_empty(),
            "{widget} asked for scroll reports"
        );
        assert_eq!(
            tree.handled(widget, PropertyKind::OnRangeRequested).len(),
            1
        );
    }
    assert!(scroll_tos(&first).is_empty());
}

/// A `LazyRow` scrolls sideways: the request moves x and the state reads the width. The
/// offset is layout dp, so at a display scale of 2 it travels as twice the pixels and a
/// report reads back as half.
#[test]
fn fr80_lazy_list_state_on_a_row_scrolls_along_x_in_pixels() {
    let (mut host, mut tree, _) = start(|| {
        let state = remember_lazy_list_state();
        Column!({
            Text!(shown(&state));
            let to = state.clone();
            Button!("Go", move || to.animate_scroll_to_item(3, 10.0));
            LazyRow!(
                state = state.clone(),
                content = |list| list.items(50, |_| {})
            );
        });
    });
    dispatch(
        &mut host,
        &mut tree,
        HostEvent::new(0, 0, EventPayload::DensityChanged { scale: 2.0 }),
    );
    let (list, handler) = tree.find("LazyRow", None, 0, PropertyKind::OnScrollChanged);
    let batch = click(&mut host, &mut tree, "Go");
    assert_eq!(
        scroll_tos(&batch),
        vec![(
            list,
            3,
            scroll_to_flags::X | scroll_to_flags::ANIMATE,
            20.0,
            0.0
        )]
    );
    dispatch(
        &mut host,
        &mut tree,
        lazy_report(list, handler, false, 3, 20.0, 640.0, (true, true)),
    );
    assert_eq!(
        tree.texts()[0],
        "first=3/offset=10/back=true/forward=true/viewport=320"
    );
}

/// A grid scrolls down like a column, and its items are counted cell by cell.
#[test]
fn fr80_lazy_list_state_on_a_grid_scrolls_along_y() {
    let (mut host, mut tree, _) = start(|| {
        let state = remember_lazy_list_state();
        Column!({
            let to = state.clone();
            Button!("Go", move || to.scroll_to_item(40, 0.0));
            LazyGrid!(
                columns = 2,
                state = state.clone(),
                content = |list| list.items(100, |_| {})
            );
        });
    });
    let (list, _) = tree.find("LazyGrid", None, 0, PropertyKind::OnScrollChanged);
    let batch = click(&mut host, &mut tree, "Go");
    assert_eq!(
        scroll_tos(&batch),
        vec![(list, 40, scroll_to_flags::Y, 0.0, 0.0)]
    );
}

/// A request made before the list is on screen waits for it and goes out in the batch that
/// creates the list, after the list's node exists.
#[test]
fn fr80_lazy_list_state_request_before_the_list_goes_with_its_first_batch() {
    let (_host, tree, first) = start(|| {
        let state = remember_lazy_list_state();
        state.scroll_to_item(42, 0.0);
        LazyColumn!(
            state = state.clone(),
            content = |list| list.items(100, |_| {})
        );
    });
    let (list, _) = tree.find("LazyColumn", None, 0, PropertyKind::OnScrollChanged);
    assert_eq!(
        scroll_tos(&first),
        vec![(list, 42, scroll_to_flags::Y, 0.0, 0.0)]
    );
    let records = decode_batch(&first).expect("the batch decodes");
    let created = records
        .iter()
        .position(|record| matches!(record, Mutation::Create { node_id, .. } if *node_id == list))
        .expect("the list is created");
    let scrolled = records
        .iter()
        .position(|record| matches!(record, Mutation::ScrollTo { .. }))
        .expect("the request is sent");
    assert!(created < scrolled, "the request names a node that exists");
}

/// Only the last request before a batch goes out: the list would end up there either way.
#[test]
fn fr80_lazy_list_state_last_request_before_a_batch_wins() {
    let (mut host, mut tree, _) = start(|| {
        let state = remember_lazy_list_state();
        Column!({
            let to = state.clone();
            Button!("Twice", move || {
                to.scroll_to_item(10, 0.0);
                to.scroll_to_item(20, 4.0);
            });
            LazyColumn!(
                state = state.clone(),
                content = |list| list.items(100, |_| {})
            );
        });
    });
    let (list, _) = tree.find("LazyColumn", None, 0, PropertyKind::OnScrollChanged);
    let batch = click(&mut host, &mut tree, "Twice");
    assert_eq!(
        scroll_tos(&batch),
        vec![(list, 20, scroll_to_flags::Y, 0.0, 4.0)]
    );
}
