//! Node pointer events: the 72-byte record, the subscription a node writes, and the
//! consume result a handler hands back.

mod support;

use compose_rust::boundary::{
    MutationBatch, STATUS_OK, compose_rust_host_dispatch_event, compose_rust_host_init,
    compose_rust_host_release_batch, compose_rust_host_shutdown,
};
use compose_rust::protocol::{HostEvent, ProtocolError, decode_event, encode_event};
use compose_rust::runtime::*;
use compose_rust::schema::{
    EventPayload, LoopMode, PROTOCOL_VERSION, PointerKind, PointerType, PropertyKind, SCHEMA_HASH,
    WheelDeltaMode,
};
use compose_rust::ui::*;
use compose_rust::{ComposeHost, Cursor, UserSelect};
use std::cell::{Cell, RefCell};
use std::sync::{Mutex, MutexGuard};
use support::Tree;

static LAUNCH: Mutex<()> = Mutex::new(());

fn launch_guard() -> MutexGuard<'static, ()> {
    LAUNCH
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner())
}

/// What the box was handed: the kind, the position, the buttons held, the button and the
/// click count.
type BoxRecord = (PointerKind, f32, f32, u32, u32, u32);

thread_local! {
    static SEEN: RefCell<Vec<BoxRecord>> = const { RefCell::new(Vec::new()) };
}

/// What the row that hears every kind was handed: the kind, the button, the buttons held,
/// the click count, whether Control was held, the wheel's travel and its unit.
type RowRecord = (PointerKind, u32, u32, u32, bool, f32, f32, WheelDeltaMode);

thread_local! {
    static ROW_SEEN: RefCell<Vec<RowRecord>> = const { RefCell::new(Vec::new()) };
}

#[Composable]
fn Screen() {
    Column!({
        // Subscribed to presses and moves. A press is consumed, a move is not.
        Box!(
            modifier = Modifier.cursor(Cursor::Grab).user_select(UserSelect::None),
            on_pointer = Some((
                PointerKinds::DOWN | PointerKinds::MOVE,
                |event: ::compose_rust::PointerEvent| {
                    SEEN.with(|seen| {
                        seen.borrow_mut().push((
                            event.kind(),
                            event.x(),
                            event.y(),
                            event.buttons(),
                            event.button(),
                            event.click_count(),
                        ));
                    });
                    if event.kind() == PointerKind::Down {
                        event.consume();
                    }
                }
            )),
            {
                Text!("subscribed");
            }
        );
        // Never subscribed.
        Box!({
            Text!("plain");
        });
        // Text takes a subscription too.
        Text!(
            "link",
            on_pointer = Some((PointerKinds::ENTER, |_: ::compose_rust::PointerEvent| {}))
        );
        // A subscription of no kinds is not one.
        Box!(
            on_pointer = Some((PointerKinds::NONE, |_: ::compose_rust::PointerEvent| {})),
            {
                Text!("empty mask");
            }
        );
        // A list row that hears every kind: a double press opens it, the secondary button
        // asks for its menu, and the menu is the row's own, so that one is consumed.
        Row!(
            on_pointer = Some((PointerKinds::ALL, |event: ::compose_rust::PointerEvent| {
                ROW_SEEN.with(|seen| {
                    seen.borrow_mut().push((
                        event.kind(),
                        event.button(),
                        event.buttons(),
                        event.click_count(),
                        event.ctrl_key(),
                        event.delta_x(),
                        event.delta_y(),
                        event.delta_mode(),
                    ));
                });
                if event.kind() == PointerKind::ContextMenu {
                    event.consume();
                }
            })),
            {
                Text!("row");
            }
        );
    });
}

fn pointer(kind: PointerKind, node_id: u32, handler_id: u64) -> HostEvent<'static> {
    HostEvent::new(
        node_id,
        handler_id,
        EventPayload::Pointer {
            kind,
            pointer_id: 1,
            pointer_type: PointerType::Mouse,
            x: 12.5,
            y: 3.0,
            buttons: 1,
            button: if kind == PointerKind::Down { 1 } else { 0 },
            modifiers: 0,
            click_count: if kind == PointerKind::Down { 2 } else { 0 },
            delta_x: 0.0,
            delta_y: 0.0,
            delta_mode: WheelDeltaMode::Pixel,
            timestamp_nanos: 42,
        },
    )
}

fn batch_of(output: &MutationBatch) -> Vec<u8> {
    // SAFETY: a successful call returned a readable batch owned by the Host.
    unsafe { std::slice::from_raw_parts(output.ptr, output.len as usize) }.to_vec()
}

fn handshake() -> Vec<u8> {
    let mut bytes = Vec::with_capacity(12);
    bytes.extend_from_slice(&SCHEMA_HASH.to_le_bytes());
    bytes.extend_from_slice(&PROTOCOL_VERSION.to_le_bytes());
    bytes.extend_from_slice(&[LoopMode::Platform as u8, 0]);
    bytes
}

/// Runs `check` against the screen's tree on a thread of its own, as the Renderer's UI
/// thread is not the one that launched.
fn with_screen(check: impl FnOnce(&mut Tree) + Send + 'static) {
    let _launch = launch_guard();
    compose_rust::LaunchBuilder::new()
        .with_mode(LoopMode::Platform)
        .application(Screen);
    std::thread::spawn(move || {
        let handshake = handshake();
        let mut output = MutationBatch::default();
        // SAFETY: both buffers are live for the call.
        let status = unsafe {
            compose_rust_host_init(handshake.as_ptr(), handshake.len() as u32, &mut output)
        };
        assert_eq!(status, STATUS_OK);
        let mut tree = Tree::default();
        tree.apply(&batch_of(&output));
        // SAFETY: `output` is this test's own storage.
        unsafe { compose_rust_host_release_batch(&mut output) };
        check(&mut tree);
        compose_rust_host_shutdown();
    })
    .join()
    .unwrap();
}

fn dispatch(event: &HostEvent<'_>) -> i64 {
    let mut bytes = Vec::new();
    encode_event(event, &mut bytes).unwrap();
    let mut output = MutationBatch::default();
    // SAFETY: the event and the output are live for the call.
    let status = unsafe {
        compose_rust_host_dispatch_event(bytes.as_ptr(), bytes.len() as u32, &mut output)
    };
    assert_eq!(status, STATUS_OK);
    let result = output.result;
    // SAFETY: `output` is this test's own storage.
    unsafe { compose_rust_host_release_batch(&mut output) };
    result
}

#[test]
fn fr46_pointer_record_is_72_bytes_and_round_trips() {
    let event = pointer(PointerKind::Down, 7, 9);
    let mut bytes = Vec::new();
    encode_event(&event, &mut bytes).unwrap();
    assert_eq!(bytes.len(), 72);
    assert_eq!(
        u16::from_le_bytes([bytes[0], bytes[1]]),
        8,
        "the Pointer tag"
    );
    assert_eq!(u16::from_le_bytes([bytes[2], bytes[3]]), 72);
    assert_eq!(
        u32::from_le_bytes(bytes[16..20].try_into().unwrap()),
        4,
        "Down"
    );
    assert_eq!(
        f32::from_bits(u32::from_le_bytes(bytes[28..32].try_into().unwrap())),
        12.5
    );
    assert_eq!(
        u32::from_le_bytes(bytes[48..52].try_into().unwrap()),
        2,
        "click_count"
    );
    assert_eq!(u64::from_le_bytes(bytes[64..72].try_into().unwrap()), 42);
    assert_eq!(decode_event(&bytes).unwrap(), event);
}

#[test]
fn nfr7_unknown_pointer_kind_is_a_protocol_error() {
    let mut bytes = Vec::new();
    encode_event(&pointer(PointerKind::Move, 7, 9), &mut bytes).unwrap();
    bytes[16..20].copy_from_slice(&99_u32.to_le_bytes());
    assert_eq!(
        decode_event(&bytes),
        Err(ProtocolError::InvalidValueKind(99))
    );
    bytes[16..20].copy_from_slice(&0_u32.to_le_bytes());
    assert!(decode_event(&bytes).is_err(), "kind 0 names nothing");
}

#[test]
fn fr46_pointer_record_of_the_wrong_length_is_rejected() {
    let mut bytes = Vec::new();
    encode_event(&pointer(PointerKind::Move, 7, 9), &mut bytes).unwrap();
    bytes.truncate(68);
    bytes[2..4].copy_from_slice(&68_u16.to_le_bytes());
    assert_eq!(
        decode_event(&bytes),
        Err(ProtocolError::InvalidRecordLength)
    );
}

#[test]
fn fr46_kind_bits_are_one_shifted_by_the_tag_minus_one() {
    assert_eq!(PointerKinds::MOVE.bits(), 1);
    assert_eq!(PointerKinds::DOWN.bits(), 1 << 3);
    assert_eq!(PointerKinds::CONTEXT_MENU.bits(), 1 << 7);
    assert_eq!(PointerKinds::ALL.bits(), 0xff);
    assert!((PointerKinds::DOWN | PointerKinds::UP).contains(PointerKind::Up));
    assert!(!(PointerKinds::DOWN | PointerKinds::UP).contains(PointerKind::Move));
}

#[test]
fn fr46_button_bits_match_compose_pointer_buttons() {
    assert_eq!(
        [
            pointer_button::PRIMARY,
            pointer_button::SECONDARY,
            pointer_button::TERTIARY,
            pointer_button::BACK,
            pointer_button::FORWARD,
        ],
        [1, 2, 4, 8, 16]
    );
}

#[test]
fn fr46_unsubscribed_node_gets_no_pointer_modifier() {
    with_screen(|tree| {
        let dump = tree.dump();
        // Exactly three nodes subscribe, the Box, one Text and the Row: the others write
        // neither property.
        assert_eq!(dump.matches("PointerKinds=").count(), 3, "{dump}");
        assert!(
            dump.contains("PointerKinds=Integer(255)"),
            "every kind is 255: {dump}"
        );
        assert!(
            dump.contains("PointerKinds=Integer(9)"),
            "Down | Move is 8 | 1: {dump}"
        );
        let subscribed = dump
            .lines()
            .find(|line| line.contains("PointerKinds="))
            .unwrap();
        assert!(subscribed.starts_with("    Box"), "{dump}");
    });
}

#[test]
fn fr46_text_with_on_pointer_writes_on_pointer_and_pointer_kinds() {
    with_screen(|tree| {
        let dump = tree.dump();
        let text = dump
            .lines()
            .find(|line| line.contains("Text") && line.contains("PointerKinds="))
            .unwrap_or_else(|| panic!("no subscribed Text: {dump}"));
        let handled = tree.handled("Text", PropertyKind::OnPointer);
        assert_eq!(handled.len(), 1, "one Text writes OnPointer: {dump}");
        assert!(
            text.contains("PointerKinds=Integer(2)"),
            "Enter is 2: {text}"
        );
    });
}

#[test]
fn fr47_cursor_and_user_select_travel_only_where_set() {
    with_screen(|tree| {
        let dump = tree.dump();
        assert_eq!(dump.matches("Cursor=").count(), 1, "{dump}");
        assert_eq!(dump.matches("UserSelect=").count(), 1, "{dump}");
        assert!(dump.contains("Cursor=Integer(7)"), "Grab is 7: {dump}");
        assert!(dump.contains("UserSelect=Integer(1)"), "None is 1: {dump}");
    });
}

#[test]
fn fr46_handler_sees_the_record_and_its_consume_is_the_result() {
    with_screen(|tree| {
        SEEN.with(|seen| seen.borrow_mut().clear());
        let (node, handler) = tree.find("Box", None, 0, PropertyKind::OnPointer);
        let moved = dispatch(&pointer(PointerKind::Move, node, handler));
        let pressed = dispatch(&pointer(PointerKind::Down, node, handler));
        assert_eq!(moved, 0, "a move nobody consumed bubbles on");
        assert_eq!(pressed, 1, "a consumed press does not");
        SEEN.with(|seen| {
            assert_eq!(
                *seen.borrow(),
                vec![
                    (PointerKind::Move, 12.5, 3.0, 1, 0, 0),
                    (PointerKind::Down, 12.5, 3.0, 1, 1, 2),
                ]
            );
        });
    });
}

/// The row a list is made of: what a renderer sends for a double press, for the secondary
/// button and for a wheel reaches the handler as it was sent, and only the menu is consumed.
#[test]
fn fr46_row_hears_double_press_context_menu_and_wheel() {
    with_screen(|tree| {
        ROW_SEEN.with(|seen| seen.borrow_mut().clear());
        let (node_id, handler_id) = tree.find("Row", None, 0, PropertyKind::OnPointer);
        // The button, the buttons held, the click count and the modifiers, then the wheel.
        let send =
            |kind: PointerKind, press: (u32, u32, u32, u32), wheel: (f32, f32, WheelDeltaMode)| {
                dispatch(&HostEvent::new(
                    node_id,
                    handler_id,
                    EventPayload::Pointer {
                        kind,
                        pointer_id: 1,
                        pointer_type: PointerType::Mouse,
                        x: 40.0,
                        y: 8.0,
                        buttons: press.1,
                        button: press.0,
                        modifiers: press.3,
                        click_count: press.2,
                        delta_x: wheel.0,
                        delta_y: wheel.1,
                        delta_mode: wheel.2,
                        timestamp_nanos: 7,
                    },
                ))
            };
        let still = (0.0, 0.0, WheelDeltaMode::Pixel);
        let results = [
            send(PointerKind::Down, (1, 1, 1, 0), still),
            send(PointerKind::Up, (1, 0, 1, 0), still),
            send(PointerKind::Down, (1, 1, 2, 0), still),
            send(PointerKind::Up, (1, 0, 2, 0), still),
            // Control is 2 in the modifier mask, and the secondary button is 2 in `buttons`.
            send(PointerKind::ContextMenu, (0, 2, 0, 2), still),
            send(
                PointerKind::Wheel,
                (0, 0, 0, 0),
                (1.5, -3.0, WheelDeltaMode::Line),
            ),
        ];
        assert_eq!(results, [0, 0, 0, 0, 1, 0], "only the menu is consumed");
        let pixel = WheelDeltaMode::Pixel;
        ROW_SEEN.with(|seen| {
            assert_eq!(
                *seen.borrow(),
                vec![
                    (PointerKind::Down, 1, 1, 1, false, 0.0, 0.0, pixel),
                    (PointerKind::Up, 1, 0, 1, false, 0.0, 0.0, pixel),
                    (PointerKind::Down, 1, 1, 2, false, 0.0, 0.0, pixel),
                    (PointerKind::Up, 1, 0, 2, false, 0.0, 0.0, pixel),
                    (PointerKind::ContextMenu, 0, 2, 0, true, 0.0, 0.0, pixel),
                    (
                        PointerKind::Wheel,
                        0,
                        0,
                        0,
                        false,
                        1.5,
                        -3.0,
                        WheelDeltaMode::Line
                    ),
                ]
            );
        });
    });
}

thread_local! {
    /// Whether the nesting box's handler consumes its own event this time.
    static OUTER_CONSUMES: Cell<bool> = const { Cell::new(false) };
    /// What the event dispatched from inside that handler ended up as.
    static INNER_CONSUMED: Cell<Option<bool>> = const { Cell::new(None) };
    /// The press the keeping box's handler held on to past its call.
    static KEPT: RefCell<Option<::compose_rust::PointerEvent>> = const { RefCell::new(None) };
}

/// The event a dispatch made from inside a handler hands its own handler.
fn wheel_event(delta_y: f32) -> ::compose_rust::PointerEvent {
    ::compose_rust::PointerEvent::new(
        PointerKind::Wheel,
        1,
        PointerType::Mouse,
        0.0,
        0.0,
        0,
        0,
        0,
        0,
        0.0,
        delta_y,
        WheelDeltaMode::Pixel,
        0,
    )
}

#[Composable]
fn NestingScreen() {
    Column!({
        // Its handler dispatches a wheel while its own press is still being handled, and
        // decides the opposite for the wheel of what it decides for the press.
        Box!(
            on_pointer = Some((PointerKinds::DOWN, |event: ::compose_rust::PointerEvent| {
                let outer_consumes = OUTER_CONSUMES.with(Cell::get);
                if outer_consumes {
                    event.consume();
                }
                let inner = wheel_event(4.0);
                if !outer_consumes {
                    inner.consume();
                }
                INNER_CONSUMED.with(|seen| seen.set(Some(inner.consumed())));
            })),
            {
                Text!("nesting");
            }
        );
        // Keeps the first press it is handed and never consumes a press; consumes every
        // release.
        Row!(
            on_pointer = Some((
                PointerKinds::DOWN | PointerKinds::UP,
                |event: ::compose_rust::PointerEvent| {
                    if event.kind() == PointerKind::Down {
                        KEPT.with(|kept| {
                            kept.borrow_mut().get_or_insert_with(|| event.clone());
                        });
                    } else {
                        event.consume();
                    }
                }
            )),
            {
                Text!("keeping");
            }
        );
    });
}

fn start_nesting() -> (ComposeHost, Tree) {
    let mut host = ComposeHost::with_content(NestingScreen);
    let mut tree = Tree::default();
    tree.apply(host.rebuild().expect("the first batch encodes"));
    (host, tree)
}

fn dispatch_on(host: &mut ComposeHost, event: &HostEvent<'_>) -> i64 {
    let mut bytes = Vec::new();
    encode_event(event, &mut bytes).unwrap();
    let (_, result) = host.dispatch_event(&bytes).expect("the event dispatches");
    result
}

/// An event made while another's handler is still running gets its own consumed flag, so
/// what the Host reads back for the outer event is what the outer handler decided, whichever
/// way each of the two decided.
///
/// The outer press goes through the Host's real dispatch. The Host cannot be entered again
/// from inside a handler (the boundary holds the Host borrowed for the whole call, and
/// `ComposeHost::dispatch_event` takes it by `&mut`), so the inner event is made with the
/// public constructor the Host uses, at the point a reentrant dispatch would make it.
#[test]
fn fr46_nested_event_does_not_clobber_the_outer_consumed_flag() {
    let (mut host, tree) = start_nesting();
    let (node, handler) = tree.find("Box", None, 0, PropertyKind::OnPointer);
    for outer_consumes in [true, false, true, false] {
        OUTER_CONSUMES.with(|flag| flag.set(outer_consumes));
        INNER_CONSUMED.with(|seen| seen.set(None));
        let result = dispatch_on(&mut host, &pointer(PointerKind::Down, node, handler));
        assert_eq!(
            INNER_CONSUMED.with(Cell::get),
            Some(!outer_consumes),
            "the inner event keeps what its handler decided"
        );
        assert_eq!(
            result,
            i64::from(outer_consumes),
            "the outer press reads back what the outer handler decided, not the inner one"
        );
    }
}

/// An event a handler keeps past its call keeps its own flag: later events, consumed or
/// not, do not change it, and consuming it late changes nothing a later event answers.
#[test]
fn fr46_kept_event_keeps_its_own_consumed_flag() {
    KEPT.with(|kept| kept.borrow_mut().take());
    let (mut host, tree) = start_nesting();
    let (node, handler) = tree.find("Row", None, 0, PropertyKind::OnPointer);

    assert_eq!(
        dispatch_on(&mut host, &pointer(PointerKind::Down, node, handler)),
        0
    );
    let kept = KEPT
        .with(|kept| kept.borrow().clone())
        .expect("the handler kept its press");
    assert!(!kept.consumed());

    assert_eq!(
        dispatch_on(&mut host, &pointer(PointerKind::Up, node, handler)),
        1,
        "the release is consumed"
    );
    assert!(
        !kept.consumed(),
        "consuming a later event does not consume the kept one"
    );

    kept.consume();
    assert_eq!(
        dispatch_on(&mut host, &pointer(PointerKind::Down, node, handler)),
        0,
        "a kept event consumed late does not answer for a new one"
    );
    assert!(
        kept.consumed(),
        "a new event does not reset the kept one's flag"
    );

    // Made outside any dispatch: a fresh event starts unconsumed and stays apart.
    let fresh = wheel_event(1.0);
    assert!(!fresh.consumed());
    fresh.consume();
    assert!(kept.consumed() && fresh.consumed());
    KEPT.with(|kept| kept.borrow_mut().take());
}
