//! A lazy grid composes exactly the items the Renderer asks for, in order, and lets go of the
//! ones a moved window left behind.

mod support;

use compose_rust::ComposeHost;
use compose_rust::protocol::HostEvent;
use compose_rust::schema::{EventPayload, PropertyKind};
use compose_rust::ui::*;
use support::Tree;

fn cells(tree: &Tree) -> Vec<String> {
    tree.texts()
        .into_iter()
        .filter(|text| text.starts_with("cell "))
        .collect()
}

#[test]
fn fr25_a_grid_composes_the_window_it_is_asked_for_and_nothing_else() {
    let mut host = ComposeHost::with_content(|| {
        LazyGrid!(
            columns = 4,
            content = |list| {
                list.items(1000, |index| {
                    Text!(format!("cell {index}"));
                });
            }
        );
    });
    let mut tree = Tree::default();
    tree.apply(host.rebuild().expect("the first batch encodes"));
    assert!(cells(&tree).is_empty(), "nothing was asked for yet");
    let empty = tree.node_count();
    let (grid, handler) = tree.find("LazyGrid", None, 0, PropertyKind::OnRangeRequested);

    // The top, a window that overlaps it, one far away, and the end.
    for (start, count) in [(0, 24), (8, 24), (500, 32), (976, 24)] {
        let (batch, _) = host
            .dispatch(HostEvent::new(
                grid,
                handler,
                EventPayload::RangeRequested {
                    start,
                    count,
                    first_visible: start,
                    focused: None,
                },
            ))
            .expect("the event is accepted");
        tree.apply(batch);
        let wanted: Vec<String> = (start..start + count)
            .map(|i| format!("cell {i}"))
            .collect();
        assert_eq!(cells(&tree), wanted, "the window from {start}");
        // A box and a text for each item.
        assert_eq!(tree.node_count(), empty + 2 * wanted.len());
    }
}
