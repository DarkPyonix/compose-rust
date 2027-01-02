//! Files that entered a drop target and left it without a drop: the event, its handler
//! property and the handler on `FileDropTarget`.
//!
//! When the Renderer sends it (a move onto another node, out of the window, a cancelled
//! drag, and never after a drop) is the Renderer's to decide, and is tested on its side
//! under the same names. Here the Host's half: what each sequence of events the Renderer
//! sends reaches the application as.

mod support;

use compose_rust::ComposeHost;
use compose_rust::FileDrop;
use compose_rust::protocol::{HostEvent, ProtocolError, decode_event, encode_event};
use compose_rust::schema::{EVENT_SCHEMA, EventPayload, EventPayloadType, PropertyKind};
use compose_rust::ui::*;
use std::sync::Mutex;
use support::Tree;

const EVENTS: &[u8] = include_bytes!("vectors/events.bin");

/// Where the leave sits in the event vector: after the back request, the last record
/// before it.
const LEFT_AT: usize = 2110;
/// The web view block, the power mode report and the paste request, which come after the
/// leave.
const WEB_AND_POWER_LEN: usize = 568 + 20 + 47 + 43;
const LEFT_LEN: usize = 16;
/// The nested scroll and the three media events, the records after the leave.
const AFTER_LEFT_LEN: usize = 44 + 40 + 40 + 40;

fn start(content: impl Fn() + Send + Sync + 'static) -> (ComposeHost, Tree) {
    let mut host = ComposeHost::with_content(content);
    let mut tree = Tree::default();
    tree.apply(host.rebuild().expect("the first batch encodes"));
    (host, tree)
}

/// The event is the 16 byte header under tag 72 and the handler travels as property 230.
/// The record is in the checked-in vector after every older one, and a record with
/// anything after the header is a protocol error.
#[test]
fn fr27_files_left_round_trips() {
    assert_eq!(PropertyKind::OnFilesLeft as u16, 230);
    assert_eq!(
        PropertyKind::from_name("on_files_left"),
        Ok(PropertyKind::OnFilesLeft)
    );
    let schema = EVENT_SCHEMA
        .iter()
        .find(|event| event.name == "FilesLeft")
        .expect("FilesLeft is in the event schema");
    assert_eq!(schema.tag, 72);
    assert_eq!(schema.payload, EventPayloadType::None);
    let entered = EVENT_SCHEMA
        .iter()
        .find(|event| event.name == "FilesEntered")
        .unwrap();
    assert_eq!(
        entered.payload, schema.payload,
        "a leave carries what an entry carries: nothing"
    );

    let event = HostEvent::new(7, 9, EventPayload::FilesLeft);
    let mut bytes = Vec::new();
    encode_event(&event, &mut bytes).unwrap();
    assert_eq!(bytes.len(), LEFT_LEN);
    assert_eq!(&bytes[0..2], &72_u16.to_le_bytes());
    assert_eq!(&bytes[2..4], &16_u16.to_le_bytes());
    assert_eq!(&bytes[4..8], &7_u32.to_le_bytes());
    assert_eq!(&bytes[8..16], &9_u64.to_le_bytes());
    assert_eq!(decode_event(&bytes), Ok(event));

    let vector = HostEvent::new(19, 303, EventPayload::FilesLeft);
    assert_eq!(
        EVENTS.len(),
        LEFT_AT + LEFT_LEN + AFTER_LEFT_LEN + WEB_AND_POWER_LEN,
        "only the nested scroll, the media events, the web view block, the power mode report, the paste request and the image error follow the leave"
    );
    assert_eq!(
        decode_event(&EVENTS[LEFT_AT..LEFT_AT + LEFT_LEN]),
        Ok(vector.clone())
    );
    let mut encoded = Vec::new();
    encode_event(&vector, &mut encoded).unwrap();
    assert_eq!(encoded, &EVENTS[LEFT_AT..LEFT_AT + LEFT_LEN]);

    let mut long = encoded.clone();
    long[2..4].copy_from_slice(&20_u16.to_le_bytes());
    long.extend_from_slice(&[0; 4]);
    assert_eq!(decode_event(&long), Err(ProtocolError::InvalidRecordLength));
}

/// A target given `on_files_left` writes it as `OnFilesLeft`.
#[test]
fn fr27_on_files_left_travels_as_a_handler_property() {
    let (_host, tree) = start(|| {
        FileDropTarget!(|_: FileDrop| {}, on_files_left = Some(|| {}), {
            Text!("drop here");
        });
    });
    assert_eq!(
        tree.handled("FileDropTarget", PropertyKind::OnFilesLeft)
            .len(),
        1
    );
}

/// What one target heard, in order.
static HEARD: Mutex<Vec<&'static str>> = Mutex::new(Vec::new());

fn heard() -> Vec<&'static str> {
    std::mem::take(&mut *HEARD.lock().unwrap())
}

fn hear(what: &'static str) {
    HEARD.lock().unwrap().push(what);
}

/// Two targets side by side, each telling `HEARD` what reached it.
fn two_targets() {
    Row!({
        FileDropTarget!(
            |_: FileDrop| hear("A dropped"),
            on_files_entered = Some(|| hear("A entered")),
            on_files_left = Some(|| hear("A left")),
            {
                Text!("A");
            }
        );
        FileDropTarget!(
            |_: FileDrop| hear("B dropped"),
            on_files_entered = Some(|| hear("B entered")),
            on_files_left = Some(|| hear("B left")),
            {
                Text!("B");
            }
        );
    });
}

/// The handlers of the `nth` target, as (node, entered, left, dropped).
fn target(tree: &Tree, nth: usize) -> (u32, u64, u64, u64) {
    let entered = tree.handled("FileDropTarget", PropertyKind::OnFilesEntered)[nth];
    let left = tree.handled("FileDropTarget", PropertyKind::OnFilesLeft)[nth];
    let dropped = tree.handled("FileDropTarget", PropertyKind::OnFilesDropped)[nth];
    assert_eq!(entered.0, left.0);
    assert_eq!(entered.0, dropped.0);
    (entered.0, entered.1, left.1, dropped.1)
}

/// The tests below share `HEARD`, so they take turns.
static SERIAL: Mutex<()> = Mutex::new(());

/// An entry and then a leave reach the target's two handlers once each, in that order.
#[test]
fn fr27_files_that_leave_without_a_drop_report_left() {
    let _turn = SERIAL.lock().unwrap_or_else(|poison| poison.into_inner());
    let (mut host, tree) = start(two_targets);
    heard();
    let (node, entered, left, _) = target(&tree, 0);
    host.dispatch(HostEvent::new(node, entered, EventPayload::FilesEntered))
        .expect("the entry is accepted");
    host.dispatch(HostEvent::new(node, left, EventPayload::FilesLeft))
        .expect("the leave is accepted");
    assert_eq!(heard(), ["A entered", "A left"]);
}

/// An entry and then a drop reach the drop handler and never the leave handler.
#[test]
fn fr27_a_drop_sends_no_left() {
    let _turn = SERIAL.lock().unwrap_or_else(|poison| poison.into_inner());
    let (mut host, tree) = start(two_targets);
    heard();
    let (node, entered, _, dropped) = target(&tree, 0);
    host.dispatch(HostEvent::new(node, entered, EventPayload::FilesEntered))
        .expect("the entry is accepted");
    host.dispatch(HostEvent::new(
        node,
        dropped,
        EventPayload::FilesDropped("/home/one.txt"),
    ))
    .expect("the drop is accepted");
    assert_eq!(heard(), ["A entered", "A dropped"]);
}

/// Moving from the first target to the second is a leave of the first and then an entry
/// of the second, each heard by its own target.
#[test]
fn fr27_moving_between_targets_leaves_the_first() {
    let _turn = SERIAL.lock().unwrap_or_else(|poison| poison.into_inner());
    let (mut host, tree) = start(two_targets);
    heard();
    let (a, a_entered, a_left, _) = target(&tree, 0);
    let (b, b_entered, _, _) = target(&tree, 1);
    assert_ne!(a, b);
    host.dispatch(HostEvent::new(a, a_entered, EventPayload::FilesEntered))
        .expect("the entry is accepted");
    host.dispatch(HostEvent::new(a, a_left, EventPayload::FilesLeft))
        .expect("the leave is accepted");
    host.dispatch(HostEvent::new(b, b_entered, EventPayload::FilesEntered))
        .expect("the entry is accepted");
    assert_eq!(heard(), ["A entered", "A left", "B entered"]);
}
