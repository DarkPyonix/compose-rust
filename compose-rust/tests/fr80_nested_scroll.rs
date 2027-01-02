//! Nested scroll on the wire and at the handler: the 44-byte event, the handler property and
//! its phase mask, and the two `f32` a handler's answer comes back as.
//!
//! Which node hears a step, in which order and how the answer is cut to what was available
//! is the Renderer's, and is tested on its side.

mod support;

use compose_rust::ComposeHost;
use compose_rust::protocol::{
    HostEvent, Mutation, PropertyValue, ProtocolError, decode_batch, decode_event, encode_event,
};
use compose_rust::runtime::*;
use compose_rust::schema::{
    EVENT_SCHEMA, EventPayload, EventPayloadType, NestedScrollPhase, NestedScrollPointer,
    NestedScrollSource, PropertyKind,
};
use compose_rust::ui::*;
use std::cell::Cell;
use support::Tree;

const MUTATIONS: &[u8] = include_bytes!("vectors/mutations.bin");
const EVENTS: &[u8] = include_bytes!("vectors/events.bin");

/// Where the nested scroll sits in the event vector, after the back request and the
/// files-left event.
const NESTED_AT: usize = 2126;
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
    // `BackRequested` is the last event `develop` carried when this one was appended. Events
    // landed since then may sit between the two, but none may come after it.
    let back = EVENT_SCHEMA
        .iter()
        .position(|event| event.name == "BackRequested")
        .expect("BackRequested is in the event schema");
    assert!(
        at > back,
        "the event table is append only, so the nested scroll must stay after BackRequested"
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

    // The vector's record, byte for byte, with the back request still where it was before
    // and the three media events (40 bytes each) after it.
    // The three media events, the web view block and the power mode report follow it.
    assert_eq!(
        EVENTS.len(),
        NESTED_AT + NESTED_LEN + 3 * 40 + 568 + 20 + 47 + 43
    );
    assert_eq!(
        u16::from_le_bytes([EVENTS[2090], EVENTS[2091]]),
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
    // The media players' 19 records come after them (two creations, fourteen properties
    // and three commands), then two fonts named by address, the web view's 31 and a list
    // item's index.
    let later_records = 19 + 2 + 31 + 1;
    assert_eq!(
        (handler_at, mask_at),
        (
            Some(mutations.len() - later_records - 2),
            Some(mutations.len() - later_records - 1)
        ),
        "the two properties come after every older record, and the media records follow"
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

fn start(content: impl Fn() + Send + Sync + 'static) -> (ComposeHost, Tree) {
    let mut host = ComposeHost::with_content(content);
    let mut tree = Tree::default();
    tree.apply(host.rebuild().expect("the first batch encodes"));
    (host, tree)
}

/// Sends `event` as the Renderer does, applies the batch the call returns, and hands back the
/// kinds of record in that batch and the call's result.
fn dispatch(host: &mut ComposeHost, tree: &mut Tree, event: &HostEvent<'_>) -> (Vec<String>, i64) {
    let mut encoded = Vec::new();
    encode_event(event, &mut encoded).expect("the event encodes");
    let (batch, result) = host.dispatch_event(&encoded).expect("the event dispatches");
    let batch = batch.to_vec();
    tree.apply(&batch);
    (support::kinds(&batch), result)
}

/// A call's result read back as the two `f32` a handler took: x from the low 32 bits, y from
/// the high 32.
fn answer(result: i64) -> (f32, f32) {
    let bits = result as u64;
    (
        f32::from_bits(bits as u32),
        f32::from_bits((bits >> 32) as u32),
    )
}

/// A scroll step from a finger on a touch screen, as the Renderer sends it.
fn step(
    node: u32,
    handler: u64,
    phase: NestedScrollPhase,
    available_y: f32,
    consumed_y: f32,
) -> HostEvent<'static> {
    nested(
        node,
        handler,
        phase,
        NestedScrollSource::Drag,
        NestedScrollPointer::Touch,
        (0.0, available_y),
        (0.0, consumed_y),
    )
}

/// A handler that takes `3.5` and `-12.0` hands both back in the one `i64` the call returns,
/// x in the low 32 bits and y in the high 32. A handler that takes nothing returns 0, the
/// answer of a Host that never answers.
#[test]
fn fr80_nested_scroll_answer_is_two_f32_in_the_result() {
    let (mut host, mut tree) = start(|| {
        Column!({
            Box!(
                on_nested_scroll = Some((NestedScrollKinds::ALL, |event: NestedScroll| {
                    event.consume(3.5, -12.0);
                })),
                {
                    Text!("takes");
                }
            );
            Column!(
                on_nested_scroll = Some((NestedScrollKinds::ALL, |_: NestedScroll| {})),
                {
                    Text!("leaves");
                }
            );
        });
    });
    let (taker, taker_handler) = tree.find("Box", None, 0, PropertyKind::OnNestedScroll);
    let (_, result) = dispatch(
        &mut host,
        &mut tree,
        &step(
            taker,
            taker_handler,
            NestedScrollPhase::PreScroll,
            40.0,
            0.0,
        ),
    );
    assert_eq!(result as u64 & 0xffff_ffff, u64::from(3.5_f32.to_bits()));
    assert_eq!((result as u64) >> 32, u64::from((-12.0_f32).to_bits()));
    assert_eq!(answer(result), (3.5, -12.0));

    let leaver = tree.handled("Column", PropertyKind::OnNestedScroll);
    assert_eq!(leaver.len(), 1, "{}", tree.dump());
    let (node, handler) = leaver[0];
    let (_, result) = dispatch(
        &mut host,
        &mut tree,
        &step(node, handler, NestedScrollPhase::PostScroll, 40.0, 0.0),
    );
    assert_eq!(result, 0, "a handler that took nothing answers 0");

    // The answer of one call does not leak into the next.
    let (_, result) = dispatch(
        &mut host,
        &mut tree,
        &step(taker, taker_handler, NestedScrollPhase::Settled, 0.0, 0.0),
    );
    assert_eq!(answer(result), (3.5, -12.0));
    let (_, result) = dispatch(
        &mut host,
        &mut tree,
        &step(node, handler, NestedScrollPhase::Settled, 0.0, 0.0),
    );
    assert_eq!(result, 0);
}

/// Every `ui` container, the lazy lists among them, writes the handler and the mask when it is
/// given `on_nested_scroll`. A container given none, or given a mask of no phases, writes
/// neither, so a tree with no subscription sends exactly the bytes it sent before.
#[test]
fn fr80_ui_containers_take_on_nested_scroll() {
    fn kinds() -> NestedScrollKinds {
        NestedScrollKinds::PRE_SCROLL | NestedScrollKinds::POST_SCROLL | NestedScrollKinds::SETTLED
    }
    let (_host, tree) = start(|| {
        Column!(on_nested_scroll = Some((kinds(), |_: NestedScroll| {})), {
            Row!(on_nested_scroll = Some((kinds(), |_: NestedScroll| {})), {});
            Box!(on_nested_scroll = Some((kinds(), |_: NestedScroll| {})), {});
            Card!(on_nested_scroll = Some((kinds(), |_: NestedScroll| {})), {});
            Surface!(on_nested_scroll = Some((kinds(), |_: NestedScroll| {})), {});
            ScrollColumn!(on_nested_scroll = Some((kinds(), |_: NestedScroll| {})), {});
            ScrollRow!(on_nested_scroll = Some((kinds(), |_: NestedScroll| {})), {});
            SelectionContainer!(on_nested_scroll = Some((kinds(), |_: NestedScroll| {})), {});
            LazyColumn!(
                on_nested_scroll = Some((kinds(), |_: NestedScroll| {})),
                content = |list| list.item(|| {})
            );
            LazyRow!(
                on_nested_scroll = Some((kinds(), |_: NestedScroll| {})),
                content = |list| list.item(|| {})
            );
            LazyGrid!(
                columns = 2,
                on_nested_scroll = Some((kinds(), |_: NestedScroll| {})),
                content = |list| list.item(|| {})
            );
            // Not subscribed, and subscribed to nothing.
            Box!({});
            Box!(
                on_nested_scroll = Some((NestedScrollKinds::NONE, |_: NestedScroll| {})),
                {}
            );
            ScrollColumn!({});
        });
    });
    let dump = tree.dump();
    for widget in [
        "Column",
        "Row",
        "Card",
        "Surface",
        "ScrollColumn",
        "ScrollRow",
        "SelectionContainer",
        "LazyColumn",
        "LazyRow",
        "LazyGrid",
    ] {
        assert_eq!(
            tree.handled(widget, PropertyKind::OnNestedScroll).len(),
            1,
            "{widget} writes OnNestedScroll once: {dump}"
        );
    }
    assert_eq!(
        tree.handled("Box", PropertyKind::OnNestedScroll).len(),
        1,
        "of three boxes only the subscribed one writes the handler: {dump}"
    );
    assert_eq!(
        dump.matches("NestedScrollKinds=Integer(19)").count(),
        11,
        "PreScroll | PostScroll | Settled is 1 | 2 | 16: {dump}"
    );
    assert_eq!(dump.matches("NestedScrollKinds=").count(), 11, "{dump}");
    assert_eq!(
        [
            NestedScrollKinds::PRE_SCROLL,
            NestedScrollKinds::POST_SCROLL,
            NestedScrollKinds::PRE_FLING,
            NestedScrollKinds::POST_FLING,
            NestedScrollKinds::SETTLED,
            NestedScrollKinds::FLING_SCROLL,
            NestedScrollKinds::ALL,
        ]
        .map(NestedScrollKinds::bits),
        [1, 2, 4, 8, 16, 32, 0x3f]
    );
    assert!(kinds().contains(NestedScrollPhase::Settled));
    assert!(!kinds().contains(NestedScrollPhase::PreFling));
}

/// How far the cover is pulled open, in dp, past which letting go opens it all the way.
const OPEN_PAST: f32 = 40.0;
/// How far the cover moves when it opens all the way.
const OPEN: f32 = 200.0;

/// The pull-to-reveal of the issue: a cover above a scrolling column, opened by a pull past
/// the column's top and closed by a push back before the column scrolls. The cover's offset
/// and a line of text both read the pull, so the tree shows where it is.
fn reveal_screen() {
    let pull = remember(|| mutable_state_of(0.0_f32));
    Box!({
        Box!(modifier = Modifier.offset(0.0, pull.get()), {
            Text!(format!("pull={:.1}", pull.get()));
        });
        ScrollColumn!(
            modifier = Modifier.fill_max_size(),
            on_nested_scroll = Some((
                NestedScrollKinds::PRE_SCROLL
                    | NestedScrollKinds::POST_SCROLL
                    | NestedScrollKinds::SETTLED,
                move |event: NestedScroll| match event.phase() {
                    // While it is open, a finger pushing up closes the cover before the
                    // content moves.
                    NestedScrollPhase::PreScroll if pull.get() > 0.0 => {
                        let (_, dy) = event.available_dp();
                        let taken = dy.max(-pull.get());
                        if taken < 0.0 {
                            pull.set(pull.get() + taken);
                            event.consume_dp(0.0, taken);
                        }
                    }
                    // What is dragged down past the top is the pull.
                    NestedScrollPhase::PostScroll => {
                        let (_, dy) = event.available_dp();
                        if dy > 0.0 {
                            pull.set(pull.get() + dy);
                            event.consume_dp(0.0, dy);
                        }
                    }
                    NestedScrollPhase::Settled => {
                        pull.set(if pull.get() > OPEN_PAST { OPEN } else { 0.0 });
                    }
                    _ => {}
                },
            )),
            {
                Text!("content");
            }
        );
    });
}

fn pull_shown(tree: &Tree) -> String {
    tree.texts()
        .into_iter()
        .find(|text| text.starts_with("pull="))
        .expect("the pull is on screen")
}

/// A finger dragged down at the top of the column: the column has nothing to scroll, so the
/// Renderer sends what is left in `PostScroll`, the handler takes all of it, and the cover
/// moves by that much in the batch of the same call.
#[test]
fn fr80_nested_pull_to_reveal_opens_on_a_pull_past_the_top() {
    let (mut host, mut tree) = start(reveal_screen);
    let (column, handler) = tree.find("ScrollColumn", None, 0, PropertyKind::OnNestedScroll);
    assert_eq!(pull_shown(&tree), "pull=0.0");

    let mut pulled = 0.0;
    for dy in [12.0_f32, 18.0, 25.0] {
        // Before the column scrolls, nothing is open, so nothing is taken.
        let (records, result) = dispatch(
            &mut host,
            &mut tree,
            &step(column, handler, NestedScrollPhase::PreScroll, dy, 0.0),
        );
        assert_eq!(result, 0);
        assert!(records.is_empty(), "{records:?}");
        // The column is at its top and leaves the whole step.
        let (records, result) = dispatch(
            &mut host,
            &mut tree,
            &step(column, handler, NestedScrollPhase::PostScroll, dy, 0.0),
        );
        pulled += dy;
        assert_eq!(answer(result), (0.0, dy), "the pull past the top is taken");
        assert!(
            records.iter().any(|record| record == "SetModifier"),
            "the cover moves in the batch of the same call: {records:?}"
        );
        assert_eq!(pull_shown(&tree), format!("pull={pulled:.1}"));
    }

    // Let go past the threshold: the cover opens all the way.
    dispatch(
        &mut host,
        &mut tree,
        &step(column, handler, NestedScrollPhase::Settled, 0.0, 0.0),
    );
    assert_eq!(pull_shown(&tree), format!("pull={OPEN:.1}"));
}

/// A short pull is pushed back: `PreScroll` closes the cover before the column moves, takes
/// exactly what closing needs, and leaves the rest of the step to the content.
#[test]
fn fr80_nested_pull_to_reveal_closes_before_the_content_scrolls() {
    let (mut host, mut tree) = start(reveal_screen);
    let (column, handler) = tree.find("ScrollColumn", None, 0, PropertyKind::OnNestedScroll);
    dispatch(
        &mut host,
        &mut tree,
        &step(column, handler, NestedScrollPhase::PostScroll, 30.0, 0.0),
    );
    assert_eq!(pull_shown(&tree), "pull=30.0");

    // Pushing up by 12 closes the cover by 12 and the column gets nothing.
    let (_, result) = dispatch(
        &mut host,
        &mut tree,
        &step(column, handler, NestedScrollPhase::PreScroll, -12.0, 0.0),
    );
    assert_eq!(answer(result), (0.0, -12.0));
    assert_eq!(pull_shown(&tree), "pull=18.0");

    // Pushing up by 25 takes the 18 left to close it; the other 7 go to the column.
    let (_, result) = dispatch(
        &mut host,
        &mut tree,
        &step(column, handler, NestedScrollPhase::PreScroll, -25.0, 0.0),
    );
    assert_eq!(answer(result), (0.0, -18.0));
    assert_eq!(pull_shown(&tree), "pull=0.0");
    // The column took the 7 and nothing is left past its top.
    let (_, result) = dispatch(
        &mut host,
        &mut tree,
        &step(column, handler, NestedScrollPhase::PostScroll, 0.0, -7.0),
    );
    assert_eq!(result, 0);

    // Closed, the cover takes nothing more: the content scrolls.
    let (_, result) = dispatch(
        &mut host,
        &mut tree,
        &step(column, handler, NestedScrollPhase::PreScroll, -9.0, 0.0),
    );
    assert_eq!(result, 0);

    // A short pull let go springs back.
    let short = OPEN_PAST - 5.0;
    dispatch(
        &mut host,
        &mut tree,
        &step(column, handler, NestedScrollPhase::PostScroll, short, 0.0),
    );
    dispatch(
        &mut host,
        &mut tree,
        &step(column, handler, NestedScrollPhase::Settled, 0.0, 0.0),
    );
    assert_eq!(pull_shown(&tree), "pull=0.0");
}

/// A drag that scrolls the content down (the finger moving up) never opens the cover: its
/// steps are negative, and a push past the bottom is negative too.
#[test]
fn fr80_scrolling_down_never_reveals() {
    let (mut host, mut tree) = start(reveal_screen);
    let (column, handler) = tree.find("ScrollColumn", None, 0, PropertyKind::OnNestedScroll);
    for (pre, left) in [(-20.0_f32, 0.0_f32), (-35.0, 0.0), (-15.0, -6.0)] {
        let took = pre - left;
        let (records, result) = dispatch(
            &mut host,
            &mut tree,
            &step(column, handler, NestedScrollPhase::PreScroll, pre, 0.0),
        );
        assert_eq!(result, 0);
        assert!(records.is_empty(), "{records:?}");
        let (records, result) = dispatch(
            &mut host,
            &mut tree,
            &step(column, handler, NestedScrollPhase::PostScroll, left, took),
        );
        assert_eq!(result, 0, "nothing past the bottom is a pull");
        assert!(records.is_empty(), "{records:?}");
    }
    dispatch(
        &mut host,
        &mut tree,
        &step(column, handler, NestedScrollPhase::Settled, 0.0, 0.0),
    );
    assert_eq!(pull_shown(&tree), "pull=0.0");
}

thread_local! {
    /// Whether the outer handler takes from its own step this time.
    static OUTER_TAKES: Cell<bool> = const { Cell::new(false) };
    /// What the step made from inside that handler ended up answering.
    static INNER_TOOK: Cell<Option<(f32, f32)>> = const { Cell::new(None) };
}

/// A step made while another step's handler is still running answers for itself, so what
/// the Host reads back for the outer step is what the outer handler took, whichever of the
/// two took something.
///
/// The outer step goes through the Host's real dispatch. The Host cannot be entered again
/// from inside a handler (the boundary holds the Host borrowed for the whole call, and
/// `ComposeHost::dispatch_event` takes it by `&mut`), so the inner step is made with the
/// public constructor the Host uses, at the point a reentrant dispatch would make it. In
/// the first case the outer handler answers before the inner step exists, so a cell shared
/// between the two would be reset under it.
#[test]
fn fr80_nested_scroll_answer_belongs_to_its_own_event() {
    let (mut host, mut tree) = start(|| {
        Box!(
            on_nested_scroll = Some((NestedScrollKinds::ALL, |event: NestedScroll| {
                let outer_takes = OUTER_TAKES.with(Cell::get);
                if outer_takes {
                    event.consume(0.0, 7.0);
                }
                let inner = NestedScroll::new(
                    NestedScrollPhase::PreScroll,
                    NestedScrollSource::Drag,
                    NestedScrollPointer::Touch,
                    (0.0, 5.0),
                    (0.0, 0.0),
                );
                if !outer_takes {
                    inner.consume_all();
                }
                INNER_TOOK.with(|took| took.set(Some(inner.consumed())));
            })),
            {
                Text!("outer");
            }
        );
    });
    let (node, handler) = tree.find("Box", None, 0, PropertyKind::OnNestedScroll);
    for outer_takes in [true, false, true, false] {
        OUTER_TAKES.with(|takes| takes.set(outer_takes));
        INNER_TOOK.with(|took| took.set(None));
        let (_, result) = dispatch(
            &mut host,
            &mut tree,
            &step(node, handler, NestedScrollPhase::PreScroll, 40.0, 0.0),
        );
        let (outer, inner) = if outer_takes {
            ((0.0, 7.0), (0.0, 0.0))
        } else {
            ((0.0, 0.0), (0.0, 5.0))
        };
        assert_eq!(
            INNER_TOOK.with(Cell::get),
            Some(inner),
            "the inner step keeps what its handler took"
        );
        assert_eq!(
            answer(result),
            outer,
            "the outer step answers what the outer handler took, not the inner one"
        );
    }
}
