//! What a lazy list composes when its items move, and while one of them holds the focus.

mod support;

use std::sync::atomic::{AtomicUsize, Ordering};
use std::sync::{Arc, Mutex};

use compose_rust::ComposeHost;
use compose_rust::protocol::{
    HostEvent, Mutation, PropertyValue, decode_batch, decode_event, encode_event,
};
use compose_rust::runtime::{mutable_state_of, remember};
use compose_rust::schema::{EventPayload, PropertyKind};
use compose_rust::ui::*;
use support::Tree;

struct Screen {
    host: ComposeHost,
    tree: Tree,
}

impl Screen {
    fn new(content: impl Fn() + Send + Sync + 'static) -> Self {
        let mut host = ComposeHost::with_content(content);
        let mut tree = Tree::default();
        let batch = host.rebuild().expect("the first batch encodes").to_vec();
        tree.apply(&batch);
        Self { host, tree }
    }

    fn send(&mut self, node: u32, handler: u64, payload: EventPayload<'_>) -> Vec<u8> {
        let (batch, _) = self
            .host
            .dispatch(HostEvent::new(node, handler, payload))
            .expect("the event is accepted");
        let batch = batch.to_vec();
        self.tree.apply(&batch);
        batch
    }

    fn ask(&mut self, start: u32, count: u32, first_visible: u32, focused: Option<u32>) -> Vec<u8> {
        let (list, handler) = self
            .tree
            .find("LazyColumn", None, 0, PropertyKind::OnRangeRequested);
        self.send(
            list,
            handler,
            EventPayload::RangeRequested {
                start,
                count,
                first_visible,
                focused,
            },
        )
    }

    fn click(&mut self, label: &str) -> Vec<u8> {
        let (node, handler) = self
            .tree
            .find("Button", Some(label), 0, PropertyKind::OnClick);
        self.send(node, handler, EventPayload::Clicked)
    }

    fn rows(&self) -> Vec<String> {
        self.tree
            .texts()
            .into_iter()
            .filter(|text| text.starts_with("row "))
            .collect()
    }
}

/// The indices a batch gives to items, in the order it gives them.
fn indices(batch: &[u8]) -> Vec<i64> {
    decode_batch(batch)
        .expect("the batch decodes")
        .into_iter()
        .filter_map(|mutation| match mutation {
            Mutation::SetProp {
                property: PropertyKind::ItemIndex,
                value: PropertyValue::Integer(index),
                ..
            } => Some(index),
            _ => None,
        })
        .collect()
}

/// A thousand keyed rows, a button that puts 200 before them, one that takes those away
/// again and one that adds a row at the end. Counts the calls of the key function.
fn thousand(looked: Arc<AtomicUsize>) -> Screen {
    Screen::new(move || {
        let keys = remember(|| mutable_state_of((0..1000).collect::<Vec<u32>>()));
        Column!({
            Button!("Before", move || {
                keys.set((5000..5200).chain(keys.get()).collect());
            });
            Button!("Back", move || keys.set(keys.get().split_off(200)));
            Button!("After", move || {
                let mut more = keys.get();
                more.push(9000);
                keys.set(more);
            });
            let now = keys.get();
            let shown = now.clone();
            let looked = Arc::clone(&looked);
            LazyColumn!(
                content = |list| {
                    list.items_keyed(
                        now.len(),
                        move |index| {
                            looked.fetch_add(1, Ordering::Relaxed);
                            now[index].to_string()
                        },
                        move |index| {
                            Text!(format!("row {}", shown[index]));
                        },
                    );
                }
            );
        });
    })
}

#[test]
fn fr8_the_host_moves_the_window_with_its_first_visible_item() {
    let mut screen = thousand(Arc::default());
    let batch = screen.ask(96, 28, 100, None);
    assert_eq!(indices(&batch), (96..124).collect::<Vec<i64>>());
    let shown = screen.rows();
    assert_eq!(shown.first().map(String::as_str), Some("row 96"));
    let nodes = screen.tree.node_count();

    let batch = screen.click("Before");
    assert_eq!(screen.rows(), shown, "the same rows in the same order");
    assert_eq!(indices(&batch), (296..324).collect::<Vec<i64>>());
    let made = decode_batch(&batch).unwrap().into_iter().any(|mutation| {
        matches!(
            mutation,
            Mutation::Create { .. } | Mutation::Remove { .. } | Mutation::Move { .. }
        )
    });
    assert!(!made, "every row keeps its node");

    // The Renderer asks for the window it now finds itself in, which it already has.
    screen.ask(296, 28, 300, None);
    assert_eq!(screen.rows(), shown);

    let batch = screen.click("Back");
    assert_eq!(screen.rows(), shown);
    assert_eq!(indices(&batch), (96..124).collect::<Vec<i64>>());
    assert_eq!(screen.tree.node_count(), nodes);
}

#[test]
fn fr8_the_host_leaves_a_window_at_the_first_item() {
    let mut screen = thousand(Arc::default());
    screen.ask(0, 20, 0, None);
    screen.click("Before");
    assert_eq!(
        screen.rows().first().map(String::as_str),
        Some("row 5000"),
        "a list at its top shows what was put there"
    );
    assert_eq!(screen.rows().len(), 20);
}

#[test]
fn fr8_appending_looks_up_one_key() {
    let looked: Arc<AtomicUsize> = Arc::default();
    let mut screen = thousand(Arc::clone(&looked));
    screen.ask(96, 28, 100, None);
    looked.store(0, Ordering::Relaxed);
    screen.click("After");
    assert_eq!(
        looked.load(Ordering::Relaxed),
        28 + 1,
        "a key for each of the 28 items composed, and one to find the place"
    );
}

#[test]
fn fr8_a_focused_item_stays_while_out_of_sight() {
    let heard: Arc<Mutex<Vec<String>>> = Arc::default();
    let said = Arc::clone(&heard);
    let mut screen = Screen::new(move || {
        let said = Arc::clone(&said);
        LazyColumn!(
            content = |list| {
                list.items(1000, move |index| {
                    Text!(format!("row {index}"));
                    if index == 3 {
                        let said = Arc::clone(&said);
                        TextField!("", move |text: String| {
                            said.lock().unwrap().push(text);
                        });
                    }
                });
            }
        );
    });
    screen.ask(0, 20, 0, Some(3));
    assert_eq!(screen.rows().len(), 20, "in the window it is not one more");
    let (field, handler) = screen
        .tree
        .find("TextField", None, 0, PropertyKind::OnValueChange);

    screen.ask(980, 20, 984, Some(3));
    let rows = screen.rows();
    assert_eq!(rows.len(), 21);
    assert_eq!(rows[0], "row 3");
    assert_eq!(rows[1], "row 980");
    let still = screen
        .tree
        .find("TextField", None, 0, PropertyKind::OnValueChange);
    assert_eq!(still, (field, handler), "the same field");
    screen.send(field, handler, EventPayload::TextChanged("hello"));
    assert_eq!(*heard.lock().unwrap(), ["hello"]);

    screen.ask(980, 20, 984, None);
    assert_eq!(screen.rows().len(), 20, "the focus moved elsewhere");
}

#[test]
fn fr8_range_records_round_trip_through_the_protocol_vectors() {
    let bytes = &include_bytes!("vectors/events.bin")[162..194];
    let expected = HostEvent::new(
        10,
        16,
        EventPayload::RangeRequested {
            start: 100,
            count: 20,
            first_visible: 104,
            focused: Some(3),
        },
    );
    assert_eq!(decode_event(bytes).unwrap(), expected);
    let mut encoded = Vec::new();
    encode_event(&expected, &mut encoded).unwrap();
    assert_eq!(encoded, bytes);

    let nowhere = HostEvent::new(
        10,
        16,
        EventPayload::RangeRequested {
            start: 100,
            count: 20,
            first_visible: 104,
            focused: None,
        },
    );
    encoded.clear();
    encode_event(&nowhere, &mut encoded).unwrap();
    assert_eq!(encoded[28..], [0xff; 4]);
    assert_eq!(decode_event(&encoded).unwrap(), nowhere);

    assert_eq!(PropertyKind::ItemIndex as u16, 282);
    assert_eq!(
        indices(include_bytes!("vectors/mutations.bin")),
        [104],
        "the checked-in batch gives one item its index"
    );
}
