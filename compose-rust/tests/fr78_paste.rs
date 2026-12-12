//! A paste a text field asks about before it inserts: the event, the handler property, and
//! what a handler's `consume` answers the Renderer with.
//!
//! Catching the paste (the shortcut, the context menu, the platform's other ways) and
//! leaving the field as it was when the answer is a refusal are the Renderer's, and are
//! tested on its side under the same names. Here the Host's half.

mod support;

use compose_rust::ComposeHost;
use compose_rust::PasteRequest;
use compose_rust::clipboard::{ClipboardError, MAX_TEXT_BYTES, read_status};
use compose_rust::protocol::{HostEvent, ProtocolError, decode_event, encode_event};
use compose_rust::schema::{EVENT_SCHEMA, EventPayload, EventPayloadType, PropertyKind};
use compose_rust::ui::*;
use std::sync::Mutex;
use support::Tree;

const EVENTS: &[u8] = include_bytes!("vectors/events.bin");

/// Where the paste request sits in the event vector: after the files that left a drop
/// target, the last record.
const PASTE_AT: usize = 2114;
/// The header, the status and the length, the text's reference, and the 15 bytes of
/// "한글\n줄 🙂".
const PASTE_LEN: usize = 32 + 15;

fn paste(node_id: u32, handler_id: u64, text: &str) -> HostEvent<'_> {
    HostEvent::new(
        node_id,
        handler_id,
        EventPayload::PasteRequested {
            status: read_status::TEXT,
            len: text.len() as u32,
            text,
        },
    )
}

fn start(content: impl Fn() + Send + Sync + 'static) -> (ComposeHost, Tree) {
    let mut host = ComposeHost::with_content(content);
    let mut tree = Tree::default();
    tree.apply(host.rebuild().expect("the first batch encodes"));
    (host, tree)
}

/// The event is a 32-byte record under tag 73 followed by the text, the payload type is
/// `Paste`, and the handler travels as property 232. The record is the last one in the
/// checked-in vector, and a record of another length is a protocol error.
#[test]
fn fr78_paste_requested_round_trips() {
    assert_eq!(PropertyKind::OnPaste as u16, 232);
    assert_eq!(
        PropertyKind::from_name("on_paste"),
        Ok(PropertyKind::OnPaste)
    );
    let schema = EVENT_SCHEMA
        .iter()
        .find(|event| event.name == "PasteRequested")
        .expect("PasteRequested is in the event schema");
    assert_eq!(schema.tag, 73);
    assert_eq!(schema.payload, EventPayloadType::Paste);
    assert_eq!(
        EVENT_SCHEMA.last().map(|event| event.name),
        Some("PasteRequested"),
        "the event table is append only"
    );

    let event = paste(7, 9, "abc");
    let mut bytes = Vec::new();
    encode_event(&event, &mut bytes).unwrap();
    assert_eq!(bytes.len(), 32 + 3);
    assert_eq!(&bytes[0..2], &73_u16.to_le_bytes());
    assert_eq!(&bytes[2..4], &32_u16.to_le_bytes());
    assert_eq!(&bytes[16..20], &read_status::TEXT.to_le_bytes());
    assert_eq!(&bytes[20..24], &3_u32.to_le_bytes());
    assert_eq!(&bytes[32..], b"abc");
    assert_eq!(decode_event(&bytes), Ok(event));

    let vector = paste(8, 304, "한글\n줄 🙂");
    assert_eq!(
        EVENTS.len(),
        PASTE_AT + PASTE_LEN,
        "the paste is the last record"
    );
    assert_eq!(
        decode_event(&EVENTS[PASTE_AT..PASTE_AT + PASTE_LEN]),
        Ok(vector.clone())
    );
    let mut encoded = Vec::new();
    encode_event(&vector, &mut encoded).unwrap();
    assert_eq!(encoded, &EVENTS[PASTE_AT..PASTE_AT + PASTE_LEN]);

    let mut short = bytes.clone();
    short[2..4].copy_from_slice(&28_u16.to_le_bytes());
    assert!(decode_event(&short).is_err());
}

/// The handler hears the text the field would insert, and a handler that leaves the
/// request alone answers 0, which lets the field insert it.
#[test]
fn fr78_paste_requested_before_insert() {
    static HEARD: Mutex<Vec<String>> = Mutex::new(Vec::new());
    let (mut host, tree) = start(|| {
        TextField!(
            "",
            |_| {},
            on_paste = Some(|request: PasteRequest| {
                HEARD
                    .lock()
                    .unwrap()
                    .push(request.text().unwrap().to_owned());
            }),
        );
    });
    let handled = tree.handled("TextField", PropertyKind::OnPaste);
    assert_eq!(handled.len(), 1, "the field writes its paste handler");
    let (node_id, handler_id) = handled[0];

    let (_, result) = host
        .dispatch(paste(node_id, handler_id, "한글\n줄 🙂"))
        .expect("the paste request is accepted");
    assert_eq!(result, 0, "a request left alone lets the field insert");
    assert_eq!(*HEARD.lock().unwrap(), vec!["한글\n줄 🙂".to_owned()]);
}

/// A handler that consumes the request answers 1, which tells the field to drop the paste.
#[test]
fn fr78_refused_paste_leaves_field_unchanged() {
    let (mut host, tree) = start(|| {
        TextField!(
            "",
            |_| {},
            on_paste = Some(|request: PasteRequest| {
                if request.text().is_ok_and(|text| text.contains('\0')) {
                    request.consume();
                }
            }),
        );
    });
    let (node_id, handler_id) = tree.handled("TextField", PropertyKind::OnPaste)[0];

    let (_, result) = host
        .dispatch(paste(node_id, handler_id, "binary\0data"))
        .expect("the paste request is accepted");
    assert_eq!(result, 1, "a refused paste answers 1");
    let (_, result) = host
        .dispatch(paste(node_id, handler_id, "plain"))
        .expect("the paste request is accepted");
    assert_eq!(result, 0, "the same handler lets another paste through");
}

/// Text over the clipboard limit is not carried. The handler is told it was too long and
/// how long, as a clipboard read is, and can refuse it without seeing part of it.
#[test]
fn fr78_too_long_paste_reports_its_length() {
    static SEEN: Mutex<Vec<(Result<String, ClipboardError>, usize)>> = Mutex::new(Vec::new());
    let (mut host, tree) = start(|| {
        TextField!(
            "",
            |_| {},
            on_paste = Some(|request: PasteRequest| {
                SEEN.lock()
                    .unwrap()
                    .push((request.text().map(str::to_owned), request.len()));
                request.consume();
            }),
        );
    });
    let (node_id, handler_id) = tree.handled("TextField", PropertyKind::OnPaste)[0];
    let len = MAX_TEXT_BYTES as u32 + 1;
    let (_, result) = host
        .dispatch(HostEvent::new(
            node_id,
            handler_id,
            EventPayload::PasteRequested {
                status: read_status::TOO_LONG,
                len,
                text: "",
            },
        ))
        .expect("the paste request is accepted");
    assert_eq!(result, 1);
    assert_eq!(
        *SEEN.lock().unwrap(),
        vec![(
            Err(ClipboardError::TooLong { len: len as usize }),
            len as usize
        )]
    );

    // A status that is neither text nor too long is not guessed at.
    let refused = host.dispatch(HostEvent::new(
        node_id,
        handler_id,
        EventPayload::PasteRequested {
            status: read_status::NONE,
            len: 0,
            text: "",
        },
    ));
    assert!(matches!(refused, Err(ProtocolError::InvalidValueKind(_))));
}

/// A field without `on_paste` writes no paste handler, so the Renderer has nothing to ask
/// and pastes as it always did.
#[test]
fn fr78_field_without_on_paste_pastes_as_before() {
    let (_host, tree) = start(|| {
        TextField!("", |_| {});
    });
    assert!(tree.handled("TextField", PropertyKind::OnPaste).is_empty());
    assert_eq!(
        tree.handled("TextField", PropertyKind::OnValueChange).len(),
        1
    );
}
