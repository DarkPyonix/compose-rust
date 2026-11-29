//! What a code editor's hover carries beyond the place: the modifier keys held and where
//! the pointer is in the window.
//!
//! When the Renderer sends a hover (after a rest, again on a change of the held keys, and
//! on leaving) is the Renderer's, and is tested on its side under the same names. Here
//! the wire and what a handler is given.

use compose_rust::code::{CodeHover, Position};
use compose_rust::protocol::{HostEvent, decode_event, encode_event};
use compose_rust::schema::{EventPayload, HoverPhase};
use compose_rust::{Key, KeyEvent, Modifiers};

const EVENTS: &[u8] = include_bytes!("vectors/events.bin");

/// Where the hover sits in the event vector, and its length.
const HOVER_AT: usize = 407;
const HOVER_LEN: usize = 52;

fn hovered(phase: HoverPhase, modifiers: u32, x_dp: f32, y_dp: f32) -> EventPayload<'static> {
    EventPayload::CodeHovered {
        decoration: 42,
        line: 3,
        column: 5,
        phase,
        modifiers,
        x_dp,
        y_dp,
    }
}

fn wire(payload: EventPayload<'static>) -> Vec<u8> {
    let mut bytes = Vec::new();
    encode_event(&HostEvent::new(12, 20, payload), &mut bytes).unwrap();
    bytes
}

/// The held keys travel at byte 36 in the bits a key event uses, and a handler reads them
/// as `Modifiers`, the same value a key event with those keys gives.
#[test]
fn fr38_hover_reports_held_modifiers() {
    assert_eq!(
        [
            Modifiers::SHIFT,
            Modifiers::CTRL,
            Modifiers::ALT,
            Modifiers::META
        ],
        [1, 2, 4, 8]
    );
    let bytes = wire(hovered(
        HoverPhase::Rest,
        Modifiers::ALT | Modifiers::SHIFT,
        0.0,
        0.0,
    ));
    assert_eq!(bytes.len(), HOVER_LEN);
    assert_eq!(&bytes[2..4], &52_u16.to_le_bytes());
    assert_eq!(&bytes[36..40], &5_u32.to_le_bytes());
    // The reserved word is written as zero.
    assert_eq!(&bytes[48..52], &[0; 4]);

    let decoded = decode_event(&bytes).unwrap();
    let hover = CodeHover::from_payload(&decoded.payload).expect("a hover");
    assert!(hover.modifiers.alt());
    assert!(hover.modifiers.shift());
    assert!(!hover.modifiers.ctrl());
    assert!(!hover.modifiers.meta());
    assert_eq!(
        hover.modifiers,
        KeyEvent::new(Key::Other, true, false, true, false).modifiers(),
        "a hover and a key event with the same keys held agree"
    );

    // Every combination comes back as it went.
    for bits in 0..16 {
        let bytes = wire(hovered(HoverPhase::Rest, bits, 1.0, 2.0));
        let hover = CodeHover::from_payload(&decode_event(&bytes).unwrap().payload).unwrap();
        assert_eq!(hover.modifiers.bits(), bits);
        assert_eq!(hover.modifiers, Modifiers::from_bits(bits));
    }
}

/// A rest, then the same rest with Alt let go and the pointer where it was: two hovers
/// that differ in the held keys alone, each a `Rest`, so a handler that drew something
/// for Alt hears that it is no longer held.
#[test]
fn fr38_hover_resends_rest_when_modifiers_change() {
    let held_wire = wire(hovered(HoverPhase::Rest, Modifiers::ALT, 80.0, 40.0));
    let released_wire = wire(hovered(HoverPhase::Rest, 0, 80.0, 40.0));
    let held = decode_event(&held_wire).unwrap();
    let released = decode_event(&released_wire).unwrap();
    let held = CodeHover::from_payload(&held.payload).unwrap();
    let released = CodeHover::from_payload(&released.payload).unwrap();
    assert_eq!(held.phase, HoverPhase::Rest);
    assert_eq!(released.phase, HoverPhase::Rest);
    assert!(held.modifiers.alt());
    assert!(!released.modifiers.alt());
    assert_eq!(held.position, released.position);
    assert_eq!(held.pointer, released.pointer);
    assert_eq!(held.decoration, released.decoration);
    assert_ne!(held, released);
}

/// The pointer's place in the window in dp travels at bytes 40 and 44 on both phases and
/// is handed over as `pointer`. The record in the checked-in vector carries Alt and
/// (312.5, 96.25).
#[test]
fn fr38_hover_carries_window_position() {
    for phase in [HoverPhase::Rest, HoverPhase::Leave] {
        let bytes = wire(hovered(phase, 0, 312.5, -96.25));
        assert_eq!(&bytes[40..44], &312.5_f32.to_bits().to_le_bytes());
        assert_eq!(&bytes[44..48], &(-96.25_f32).to_bits().to_le_bytes());
        let hover = CodeHover::from_payload(&decode_event(&bytes).unwrap().payload).unwrap();
        assert_eq!(hover.phase, phase);
        assert_eq!(hover.pointer, (312.5, -96.25));
        assert_eq!(hover.position, Position::new(3, 5));
        assert_eq!(hover.decoration, Some(42));
    }

    let vector = HostEvent::new(
        12,
        20,
        EventPayload::CodeHovered {
            decoration: 42,
            line: 0,
            column: 4,
            phase: HoverPhase::Rest,
            modifiers: Modifiers::ALT,
            x_dp: 312.5,
            y_dp: 96.25,
        },
    );
    assert_eq!(
        decode_event(&EVENTS[HOVER_AT..HOVER_AT + HOVER_LEN]),
        Ok(vector.clone())
    );
    let mut encoded = Vec::new();
    encode_event(&vector, &mut encoded).unwrap();
    assert_eq!(encoded, &EVENTS[HOVER_AT..HOVER_AT + HOVER_LEN]);
    let hover = CodeHover::from_payload(&vector.payload).unwrap();
    assert_eq!(hover.pointer, (312.5, 96.25));
    assert!(hover.modifiers.alt());
}
