//! Nested scroll on the wire and at the handler: the 44-byte event, the handler property and
//! its phase mask, and the two `f32` a handler's answer comes back as.
//!
//! Which node hears a step, in which order and how the answer is cut to what was available
//! is the Renderer's, and is tested on its side.

use compose_rust::protocol::{
    HostEvent, Mutation, PropertyValue, ProtocolError, decode_batch, decode_event, encode_event,
};
use compose_rust::schema::{
    EVENT_SCHEMA, EventPayload, EventPayloadType, NestedScrollPhase, NestedScrollPointer,
    NestedScrollSource, PropertyKind,
};

const MUTATIONS: &[u8] = include_bytes!("vectors/mutations.bin");
const EVENTS: &[u8] = include_bytes!("vectors/events.bin");

/// Where the nested scroll sits in the event vector, after the back request.
const NESTED_AT: usize = 2082;
const NESTED_LEN: usize = 44;

fn nested(
    node_id: u32,
    handler_id: u64,
    phase: NestedScrollPhase,
    source: NestedScrollSource,
    pointer_type: NestedScrollPointer,
    available: (f32, f32),
    consumed: (f32, f32),
) -> HostEvent<'static> {
    HostEvent::new(
        node_id,
        handler_id,
        EventPayload::NestedScroll {
            phase,
            source,
            pointer_type,
            available_x: available.0,
            available_y: available.1,
            consumed_x: consumed.0,
            consumed_y: consumed.1,
        },
    )
}

/// The record in the checked-in event vector: a finger's pull past the top of a column.
fn vector_event() -> HostEvent<'static> {
    nested(
        1,
        116,
        NestedScrollPhase::PostScroll,
        NestedScrollSource::Drag,
        NestedScrollPointer::Touch,
        (-1.25, 37.5),
        (0.5, 12.5),
    )
}

fn word(bytes: &[u8], at: usize) -> u32 {
    u32::from_le_bytes(bytes[at..at + 4].try_into().unwrap())
}

fn float(bytes: &[u8], at: usize) -> f32 {
    f32::from_bits(word(bytes, at))
}

/// The event is 44 bytes under tag 15, and the handler and the mask travel as properties
/// 74 and 233. All three are in the checked-in vectors after every older record, which keep
/// their bytes and their places.
#[test]
fn fr80_nested_scroll_records_round_trip_through_the_protocol_vectors() {
    assert_eq!(PropertyKind::OnNestedScroll as u16, 74);
    assert_eq!(PropertyKind::NestedScrollKinds as u16, 233);
    assert_eq!(
        PropertyKind::from_name("on_nested_scroll"),
        Ok(PropertyKind::OnNestedScroll)
    );
    assert_eq!(
        PropertyKind::from_name("nested_scroll_kinds"),
        Ok(PropertyKind::NestedScrollKinds)
    );
    let at = EVENT_SCHEMA
        .iter()
        .position(|event| event.name == "NestedScroll")
        .expect("NestedScroll is in the event schema");
    assert_eq!(EVENT_SCHEMA[at].tag, 15);
    assert_eq!(EVENT_SCHEMA[at].payload, EventPayloadType::NestedScroll);
    assert_eq!(
        EVENT_SCHEMA[at - 1].name,
        "BackRequested",
        "the event table is append only, so the nested scroll stays where it was appended"
    );
    assert_eq!(
        [
            NestedScrollPhase::PreScroll,
            NestedScrollPhase::PostScroll,
            NestedScrollPhase::PreFling,
            NestedScrollPhase::PostFling,
            NestedScrollPhase::Settled,
        ]
        .map(u16::from),
        [1, 2, 3, 4, 5]
    );
    assert_eq!(
        [
            NestedScrollSource::Drag,
            NestedScrollSource::Wheel,
            NestedScrollSource::Fling,
        ]
        .map(u16::from),
        [1, 2, 3]
    );
    assert_eq!(
        [
            NestedScrollPointer::None,
            NestedScrollPointer::Mouse,
            NestedScrollPointer::Touch,
            NestedScrollPointer::Pen,
            NestedScrollPointer::Trackpad,
        ]
        .map(u16::from),
        [0, 1, 2, 3, 4]
    );

    // Every word in its place.
    let event = nested(
        7,
        9,
        NestedScrollPhase::PostFling,
        NestedScrollSource::Fling,
        NestedScrollPointer::Trackpad,
        (-300.5, 1200.25),
        (4.0, -8.5),
    );
    let mut bytes = Vec::new();
    encode_event(&event, &mut bytes).unwrap();
    assert_eq!(bytes.len(), NESTED_LEN);
    assert_eq!(&bytes[0..2], &15_u16.to_le_bytes(), "the event tag is 15");
    assert_eq!(&bytes[2..4], &44_u16.to_le_bytes());
    assert_eq!(&bytes[4..8], &7_u32.to_le_bytes());
    assert_eq!(&bytes[8..16], &9_u64.to_le_bytes());
    assert_eq!(word(&bytes, 16), 4, "PostFling");
    assert_eq!(word(&bytes, 20), 3, "Fling");
    assert_eq!(word(&bytes, 24), 4, "Trackpad");
    assert_eq!(float(&bytes, 28), -300.5);
    assert_eq!(float(&bytes, 32), 1200.25);
    assert_eq!(float(&bytes, 36), 4.0);
    assert_eq!(float(&bytes, 40), -8.5);
    assert_eq!(decode_event(&bytes), Ok(event));

    // The vector's record, byte for byte, with the back request still where it was before.
    assert_eq!(EVENTS.len(), NESTED_AT + NESTED_LEN);
    assert_eq!(
        u16::from_le_bytes([EVENTS[2062], EVENTS[2063]]),
        70,
        "the back request keeps its place"
    );
    assert_eq!(
        decode_event(&EVENTS[NESTED_AT..NESTED_AT + NESTED_LEN]),
        Ok(vector_event())
    );
    let mut encoded = Vec::new();
    encode_event(&vector_event(), &mut encoded).unwrap();
    assert_eq!(encoded, &EVENTS[NESTED_AT..NESTED_AT + NESTED_LEN]);

    let mutations = decode_batch(MUTATIONS).expect("the mutation vector decodes");
    let handler = Mutation::SetProp {
        node_id: 1,
        property: PropertyKind::OnNestedScroll,
        value: PropertyValue::Integer(116),
    };
    let mask = Mutation::SetProp {
        node_id: 1,
        property: PropertyKind::NestedScrollKinds,
        value: PropertyValue::Integer(19),
    };
    let handler_at = mutations.iter().position(|m| *m == handler);
    let mask_at = mutations.iter().position(|m| *m == mask);
    assert_eq!(
        (handler_at, mask_at),
        (Some(mutations.len() - 2), Some(mutations.len() - 1)),
        "the two properties are the last records, after every older one"
    );
}

/// A phase, a source or an input this Host has no name for, and a record of any length but
/// 44, are protocol errors: the record is refused and nothing is guessed.
#[test]
fn fr80_nested_scroll_decoder_rejects_unknown_values() {
    let mut good = Vec::new();
    encode_event(&vector_event(), &mut good).unwrap();
    for (at, unknown) in [
        (16, 0_u32),
        (16, 6),
        (16, 0x1_0001),
        (20, 0),
        (20, 4),
        (24, 5),
        (24, 0xffff_ffff),
    ] {
        let mut bytes = good.clone();
        bytes[at..at + 4].copy_from_slice(&unknown.to_le_bytes());
        assert!(
            matches!(
                decode_event(&bytes),
                Err(ProtocolError::InvalidValueKind(_))
            ),
            "word {at} = {unknown} was read as {:?}",
            decode_event(&bytes)
        );
    }
    // `None` is a real input, not an unknown one.
    let mut keyboard = good.clone();
    keyboard[24..28].copy_from_slice(&0_u32.to_le_bytes());
    assert!(matches!(
        decode_event(&keyboard),
        Ok(HostEvent {
            payload: EventPayload::NestedScroll {
                pointer_type: NestedScrollPointer::None,
                ..
            },
            ..
        })
    ));

    for len in [40_usize, 48] {
        let mut bytes = good.clone();
        bytes.resize(len, 0);
        bytes[2..4].copy_from_slice(&(len as u16).to_le_bytes());
        assert_eq!(
            decode_event(&bytes),
            Err(ProtocolError::InvalidRecordLength),
            "a record of {len} bytes"
        );
    }
}
