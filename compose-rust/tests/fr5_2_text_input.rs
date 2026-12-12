//! Text an input method gives a focused node that is not a text field, as it reaches the
//! wire and the handler: the event and its phase word, the handler property, and what the
//! handler is given.
//!
//! When the Renderer opens an input session and which phases it sends is the Renderer's,
//! and is tested on its side.

mod support;

use compose_rust::ComposeHost;
use compose_rust::protocol::{HostEvent, ProtocolError, decode_event, encode_event};
use compose_rust::schema::{EVENT_SCHEMA, EventPayload, EventPayloadType, PropertyKind};
use compose_rust::ui::*;
use std::sync::Mutex;
use support::Tree;

/// The record the Kotlin side encodes in `fr5_2_text_input_round_trips` too: node 5, handler
/// 40, phase 1 and the text "한글", byte for byte.
const SHARED_RECORD: [u8; 34] = [
    89, 0, 28, 0, // tag and record length
    5, 0, 0, 0, // node
    40, 0, 0, 0, 0, 0, 0, 0, // handler
    1, 0, 0, 0, // phase
    28, 0, 0, 0, // the text's offset from the start of the record
    6, 0, 0, 0, // the text's length in bytes
    0xED, 0x95, 0x9C, 0xEA, 0xB8, 0x80, // 한글
];

fn text_input(node_id: u32, handler_id: u64, phase: u32, text: &str) -> HostEvent<'_> {
    HostEvent::new(node_id, handler_id, EventPayload::TextInput { phase, text })
}

fn start(content: impl Fn() + Send + Sync + 'static) -> (ComposeHost, Tree) {
    let mut host = ComposeHost::with_content(content);
    let mut tree = Tree::default();
    tree.apply(host.rebuild().expect("the first batch encodes"));
    (host, tree)
}

/// The event is 28 bytes under its tag, the header, the phase word and a reference to the
/// text behind the record, and the handler travels as its own property. Every phase
/// round-trips; a fifth phase and a record of another length are protocol errors.
#[test]
fn fr5_2_text_input_round_trips() {
    assert_eq!(PropertyKind::OnTextInput as u16, 274);
    assert_eq!(
        PropertyKind::from_name("on_text_input"),
        Ok(PropertyKind::OnTextInput)
    );
    let schema = EVENT_SCHEMA
        .iter()
        .find(|event| event.name == "TextInput")
        .expect("TextInput is in the event schema");
    assert_eq!(schema.tag, 89);
    assert_eq!(schema.payload, EventPayloadType::TextInput);
    let at = EVENT_SCHEMA
        .iter()
        .position(|event| event.name == "TextInput")
        .unwrap();
    assert_eq!(
        EVENT_SCHEMA[at - 1].name,
        "PowerModeChanged",
        "the event table is append only, so text input stays where it was appended"
    );

    for (phase, text) in [(0, ""), (1, "하"), (2, "한"), (2, ""), (3, "a")] {
        let event = text_input(7, 9, phase, text);
        let mut bytes = Vec::new();
        encode_event(&event, &mut bytes).unwrap();
        assert_eq!(bytes.len(), 28 + text.len());
        assert_eq!(&bytes[0..2], &89_u16.to_le_bytes());
        assert_eq!(&bytes[2..4], &28_u16.to_le_bytes());
        assert_eq!(&bytes[4..8], &7_u32.to_le_bytes());
        assert_eq!(&bytes[8..16], &9_u64.to_le_bytes());
        assert_eq!(&bytes[16..20], &phase.to_le_bytes());
        assert_eq!(&bytes[20..24], &28_u32.to_le_bytes());
        assert_eq!(&bytes[24..28], &(text.len() as u32).to_le_bytes());
        assert_eq!(&bytes[28..], text.as_bytes());
        assert_eq!(decode_event(&bytes), Ok(event));
    }

    let shared = text_input(5, 40, 1, "한글");
    let mut encoded = Vec::new();
    encode_event(&shared, &mut encoded).unwrap();
    assert_eq!(encoded, SHARED_RECORD);
    assert_eq!(decode_event(&SHARED_RECORD), Ok(shared));

    // A phase no input method state has.
    for unknown in [4_u32, 0x1_0000] {
        let mut bytes = SHARED_RECORD.to_vec();
        bytes[16..20].copy_from_slice(&unknown.to_le_bytes());
        assert!(
            matches!(
                decode_event(&bytes),
                Err(ProtocolError::InvalidValueKind(_))
            ),
            "phase {unknown} was read as {:?}",
            decode_event(&bytes)
        );
    }
    // A record of another length.
    let mut long = SHARED_RECORD.to_vec();
    long[2..4].copy_from_slice(&32_u16.to_le_bytes());
    assert_eq!(decode_event(&long), Err(ProtocolError::InvalidRecordLength));
}

/// `Box`, `Column` and `Row` given a handler write it as `OnTextInput`; one given none
/// writes nothing, so the Renderer opens no input session for it.
#[test]
fn fr5_2_on_text_input_travels_as_a_handler_property() {
    let (_host, tree) = start(|| {
        Column!(on_text_input = Some(|_: TextInput| {}), {
            Box!(on_text_input = Some(|_: TextInput| {}));
            Row!(on_text_input = Some(|_: TextInput| {}));
            Row!();
            Box!(on_key_down = Some(|_: KeyEvent| {}));
        });
    });
    assert_eq!(tree.handled("Column", PropertyKind::OnTextInput).len(), 1);
    assert_eq!(tree.handled("Box", PropertyKind::OnTextInput).len(), 1);
    assert_eq!(tree.handled("Row", PropertyKind::OnTextInput).len(), 1);

    let (_host, tree) = start(|| {
        Box!(on_key_down = Some(|_: KeyEvent| {}), {
            Text!("terminal");
        });
    });
    assert!(tree.handled("Box", PropertyKind::OnTextInput).is_empty());
}

/// The handler is given the phase and the text as they came, and a phase no variant has is
/// refused before the handler runs.
#[test]
fn fr5_2_text_input_reaches_the_handler() {
    static HEARD: Mutex<Vec<(TextInputPhase, String)>> = Mutex::new(Vec::new());
    let (mut host, tree) = start(|| {
        Box!(
            on_text_input = Some(|event: TextInput| {
                HEARD
                    .lock()
                    .unwrap()
                    .push((event.phase(), event.text().to_owned()));
            })
        );
    });
    let (node_id, handler_id) = tree.handled("Box", PropertyKind::OnTextInput)[0];

    for (phase, text) in [
        (0, ""),
        (1, "ㅎ"),
        (1, "하"),
        (1, "한"),
        (2, "한"),
        (3, "a"),
    ] {
        host.dispatch(text_input(node_id, handler_id, phase, text))
            .expect("the text input is accepted");
    }
    assert_eq!(
        *HEARD.lock().unwrap(),
        vec![
            (TextInputPhase::CompositionStart, String::new()),
            (TextInputPhase::CompositionUpdate, "ㅎ".to_owned()),
            (TextInputPhase::CompositionUpdate, "하".to_owned()),
            (TextInputPhase::CompositionUpdate, "한".to_owned()),
            (TextInputPhase::CompositionEnd, "한".to_owned()),
            (TextInputPhase::Commit, "a".to_owned()),
        ]
    );

    assert!(
        host.dispatch(text_input(node_id, handler_id, 4, "x"))
            .is_err(),
        "a phase no variant has is refused"
    );
    assert_eq!(HEARD.lock().unwrap().len(), 6);

    for phase in [
        TextInputPhase::CompositionStart,
        TextInputPhase::CompositionUpdate,
        TextInputPhase::CompositionEnd,
        TextInputPhase::Commit,
    ] {
        assert_eq!(TextInputPhase::from_wire(phase.to_wire()), Some(phase));
    }
    assert_eq!(TextInputPhase::from_wire(4), None);
}

/// A container given a caret writes it as one 16-byte `TextInputCaret`, four `f32` in dp in
/// the order x, y, width, height; one given none writes nothing.
#[test]
fn fr5_2_text_input_caret_travels_as_sixteen_bytes() {
    use compose_rust::protocol::{Mutation, PropertyValue, decode_batch};
    assert_eq!(PropertyKind::TextInputCaret as u16, 275);
    assert_eq!(
        PropertyKind::from_name("text_input_caret"),
        Ok(PropertyKind::TextInputCaret)
    );

    let mut host = ComposeHost::with_content(|| {
        Column!({
            Box!(
                on_text_input = Some(|_: TextInput| {}),
                text_input_caret = Some([12.0, 4.5, 1.0, 18.0])
            );
            Row!(on_text_input = Some(|_: TextInput| {}));
        });
    });
    let batch = host.rebuild().expect("the first batch encodes").to_vec();
    let carets: Vec<Vec<u8>> = decode_batch(&batch)
        .expect("the batch decodes")
        .into_iter()
        .filter_map(|mutation| match mutation {
            Mutation::SetProp {
                property: PropertyKind::TextInputCaret,
                value: PropertyValue::Bytes(bytes),
                ..
            } => Some(bytes.to_vec()),
            _ => None,
        })
        .collect();
    let mut expected = Vec::new();
    for value in [12.0_f32, 4.5, 1.0, 18.0] {
        expected.extend_from_slice(&value.to_le_bytes());
    }
    assert_eq!(
        carets,
        vec![expected],
        "only the box that was given a caret sends one"
    );
}
