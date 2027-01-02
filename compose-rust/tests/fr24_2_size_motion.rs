//! A size motion, which moves a node's bounds while its children keep their own size, as it
//! reaches the wire: the modifier's tag and four words, the checks on what can be played,
//! the app-facing builder and the report that a run settled.
//!
//! Where the children sit while the bounds move, how long a run takes on screen and what
//! reduced motion does to it are the Renderer's, and are tested on its side.

mod support;

use compose_rust::codegen::{SIZE_MOTION_VECTOR, generate_mutation_vector};
use compose_rust::protocol::{
    BatchEncoder, HostEvent, Mutation, ProtocolError, decode_batch, encode_event,
};
use compose_rust::schema::{
    EventPayload, FieldSlot, FieldType, MODIFIER_SCHEMA, PropertyKind, modifier_extra_words,
};
use compose_rust::ui::*;
use compose_rust::{ComposeHost, MotionFinished};
use std::sync::{Arc, Mutex};
use support::Tree;

const MUTATIONS: &[u8] = include_bytes!("vectors/mutations.bin");

/// Where the first value word of a lone `SetModifier` record sits in its batch: after the
/// 12 byte envelope and the record's own 12 byte head.
const FIRST_WORD: usize = 24;

fn set(modifier: compose_rust::Modifier) -> Mutation<'static> {
    Mutation::SetModifier {
        node_id: 3,
        index: 0,
        modifier,
    }
}

fn encode(mutation: &Mutation<'_>) -> Vec<u8> {
    let mut encoder = BatchEncoder::default();
    encoder.encode(mutation).unwrap();
    encoder.finish().unwrap().to_vec()
}

fn start(content: impl Fn() + Send + Sync + 'static) -> (ComposeHost, Tree) {
    let mut host = ComposeHost::with_content(content);
    let mut tree = Tree::default();
    tree.apply(host.rebuild().expect("the first batch encodes"));
    (host, tree)
}

fn motion(
    duration_ms: f32,
    curve: Option<Timing>,
    width: bool,
    height: bool,
) -> compose_rust::Modifier {
    compose_rust::Modifier::SizeMotion {
        role: MotionRole::Standard,
        duration_ms,
        curve,
        width,
        height,
    }
}

/// The tag is 49 and the value four words: the role and the length, the curve's kind and
/// the axes, then the curve's four numbers. Every curve comes back as it went, the
/// checked-in vector carries one, and each value that cannot be played is refused.
#[test]
fn fr24_2_size_motion_round_trips() {
    let schema = MODIFIER_SCHEMA
        .iter()
        .find(|variant| variant.name == "SizeMotion")
        .expect("the schema names SizeMotion");
    assert_eq!(schema.tag, 49);
    assert_eq!(modifier_extra_words(49), Some(2));
    let layout: Vec<_> = schema
        .fields
        .iter()
        .map(|field| (field.name, field.ty, field.slot))
        .collect();
    assert_eq!(
        layout,
        vec![
            ("role", FieldType::Role("MotionRole"), FieldSlot::FirstLow),
            ("durationMs", FieldType::Float, FieldSlot::FirstHigh),
            ("timing", FieldType::U32, FieldSlot::SecondLow),
            ("flags", FieldType::U32, FieldSlot::SecondHigh),
            ("curveA", FieldType::Float, FieldSlot::ThirdLow),
            ("curveB", FieldType::Float, FieldSlot::ThirdHigh),
            ("curveC", FieldType::Float, FieldSlot::FourthLow),
            ("curveD", FieldType::Float, FieldSlot::FourthHigh),
        ]
    );

    let curves = [
        Some(Timing::Linear),
        Some(Timing::CubicBezier {
            x1: 0.2,
            y1: 0.0,
            x2: 0.0,
            y2: 1.0,
        }),
        Some(Timing::Steps {
            count: 4,
            position: StepPosition::JumpEnd,
        }),
        Some(Timing::Spring {
            stiffness: 400.0,
            damping_ratio: 0.8,
        }),
    ];
    for curve in curves {
        let mutation = set(motion(400.0, curve, true, false));
        let bytes = encode(&mutation);
        assert_eq!(decode_batch(&bytes).unwrap(), vec![mutation], "{curve:?}");
    }

    // The role's own length and curve: NaN and kind 0. NaN is never equal to itself, so
    // the length is compared by its bits.
    let bytes = encode(&set(motion(f32::NAN, None, true, true)));
    let record_len = u16::from_le_bytes([bytes[14], bytes[15]]);
    assert_eq!(
        record_len, 44,
        "the 28 bytes every modifier has and two words more"
    );
    match &decode_batch(&bytes).unwrap()[..] {
        [
            Mutation::SetModifier {
                modifier:
                    compose_rust::Modifier::SizeMotion {
                        role: MotionRole::Standard,
                        duration_ms,
                        curve: None,
                        width: true,
                        height: true,
                    },
                ..
            },
        ] => assert!(duration_ms.is_nan()),
        other => panic!("{other:?}"),
    }

    // The words, in order: the role and the length, the kind and step position and the
    // axes, the four numbers.
    let bytes = encode(&set(motion(
        250.0,
        Some(Timing::Steps {
            count: 3,
            position: StepPosition::JumpNone,
        }),
        false,
        true,
    )));
    let word = |at: usize| &bytes[FIRST_WORD + at..FIRST_WORD + at + 4];
    assert_eq!(word(0), &(MotionRole::Standard as u32).to_le_bytes());
    assert_eq!(word(4), &250.0_f32.to_le_bytes());
    assert_eq!(word(8), &[3, StepPosition::JumpNone as u8, 0, 0]);
    assert_eq!(word(12), &2_u32.to_le_bytes(), "only the height bit");
    assert_eq!(
        word(16),
        &3.0_f32.to_le_bytes(),
        "the count as a whole number"
    );
    assert_eq!(&bytes[FIRST_WORD + 20..FIRST_WORD + 32], &[0; 12]);

    // What cannot be played is refused rather than read.
    let base = encode(&set(motion(
        400.0,
        Some(Timing::CubicBezier {
            x1: 0.2,
            y1: 0.0,
            x2: 0.0,
            y2: 1.0,
        }),
        true,
        false,
    )));
    let refused = |name: &str, change: &dyn Fn(&mut Vec<u8>)| {
        let mut bytes = base.clone();
        change(&mut bytes);
        assert_eq!(
            decode_batch(&bytes),
            Err(ProtocolError::InvalidModifier(49)),
            "{name} was read as a value"
        );
    };
    let put = |bytes: &mut Vec<u8>, at: usize, value: &[u8]| {
        bytes[FIRST_WORD + at..FIRST_WORD + at + value.len()].copy_from_slice(value);
    };
    refused("no axis", &|bytes| put(bytes, 12, &0_u32.to_le_bytes()));
    refused("an unknown axis bit", &|bytes| {
        put(bytes, 12, &5_u32.to_le_bytes())
    });
    refused("a negative length", &|bytes| {
        put(bytes, 4, &(-1.0_f32).to_le_bytes())
    });
    refused("an infinite length", &|bytes| {
        put(bytes, 4, &f32::INFINITY.to_le_bytes())
    });
    refused("an unknown curve kind", &|bytes| put(bytes, 8, &[9]));
    refused("a step position on a bezier", &|bytes| put(bytes, 9, &[1]));
    refused("a reserved curve byte", &|bytes| put(bytes, 10, &[1]));
    refused("a bezier x above 1", &|bytes| {
        put(bytes, 16, &1.5_f32.to_le_bytes())
    });
    refused("an unknown role", &|bytes| {
        put(bytes, 0, &0_u32.to_le_bytes())
    });
    refused("a step count that is not whole", &|bytes| {
        put(bytes, 8, &[3, StepPosition::JumpEnd as u8]);
        put(bytes, 16, &2.5_f32.to_le_bytes());
        put(bytes, 20, &[0; 12]);
    });
    refused("one step that jumps at neither end", &|bytes| {
        put(bytes, 8, &[3, StepPosition::JumpNone as u8]);
        put(bytes, 16, &1.0_f32.to_le_bytes());
        put(bytes, 20, &[0; 12]);
    });
    refused("a spring of no stiffness", &|bytes| {
        put(bytes, 8, &[4]);
        put(bytes, 16, &0.0_f32.to_le_bytes());
        put(bytes, 20, &0.8_f32.to_le_bytes());
        put(bytes, 24, &[0; 8]);
    });
    refused("a linear curve with numbers", &|bytes| put(bytes, 8, &[1]));

    let wanted = Mutation::SetModifier {
        node_id: 4,
        index: 1,
        modifier: SIZE_MOTION_VECTOR,
    };
    assert!(
        decode_batch(&generate_mutation_vector().unwrap())
            .unwrap()
            .contains(&wanted)
    );
    assert!(
        decode_batch(MUTATIONS).unwrap().contains(&wanted),
        "the checked-in vector is the generated one; regenerate it with codegen"
    );
}

/// The builder sends the length and the curve it was given beside the role, on the axes it
/// was given, and the role's own where it was given none.
#[test]
fn fr24_2_size_motion_takes_an_explicit_duration() {
    let (_host, tree) = start(|| {
        Row!({
            Column!(
                modifier = Modifier.width(240.0).size_motion(
                    SizeMotion::new(MotionRole::Slow)
                        .duration_ms(400.0)
                        .curve(Timing::Linear)
                        .width_only(),
                ),
                {
                    Text!("wide");
                }
            );
            Column!(
                modifier = Modifier.size_motion(SizeMotion::new(MotionRole::Quick)),
                {}
            );
        });
    });
    let dump = tree.dump();
    assert!(
        dump.contains(
            "SizeMotion { role: Slow, duration_ms: 400.0, curve: Some(Linear), width: true, \
             height: false }"
        ),
        "{dump}"
    );
    assert!(
        dump.contains(
            "SizeMotion { role: Quick, duration_ms: NaN, curve: None, width: true, height: true }"
        ),
        "{dump}"
    );
    assert_eq!(dump.matches("SizeMotion").count(), 2, "{dump}");

    // A length the Renderer could not play is never sent.
    let (_host, tree) = start(|| {
        Column!(
            modifier = Modifier.size_motion(SizeMotion::new(MotionRole::Quick).duration_ms(-5.0)),
            {}
        );
    });
    assert!(!tree.dump().contains("SizeMotion"), "{}", tree.dump());
}

/// A node with a size motion and a motion handler hears each report the Renderer sends for
/// it, once, with the size the run settled at; a node without the handler writes none.
#[test]
fn fr24_2_size_motion_reports_finished() {
    let seen: Arc<Mutex<Vec<MotionFinished>>> = Arc::new(Mutex::new(Vec::new()));
    let sink = Arc::clone(&seen);
    let (mut host, tree) = start(move || {
        let sink = Arc::clone(&sink);
        Column!(
            modifier = Modifier
                .width(72.0)
                .size_motion(SizeMotion::new(MotionRole::Standard).width_only()),
            on_motion_finished = Some(move |finished: ::compose_rust::MotionFinished| sink
                .lock()
                .unwrap()
                .push(finished)),
            {
                Text!("collapsed");
            }
        );
    });
    let handled = tree.handled("Column", PropertyKind::OnMotionFinished);
    assert_eq!(handled.len(), 1, "{}", tree.dump());
    let (node_id, handler_id) = handled[0];

    let mut wire = Vec::new();
    encode_event(
        &HostEvent::new(
            node_id,
            handler_id,
            EventPayload::MotionFinished {
                width_dp: 72.0,
                height_dp: 40.0,
            },
        ),
        &mut wire,
    )
    .unwrap();
    host.dispatch_event(&wire)
        .expect("the encoded report is accepted");
    assert_eq!(
        *seen.lock().unwrap(),
        vec![MotionFinished {
            width_dp: 72.0,
            height_dp: 40.0,
        }]
    );

    let mut host = ComposeHost::with_content(|| {
        Column!(
            modifier = Modifier.size_motion(SizeMotion::new(MotionRole::Standard)),
            {}
        );
    });
    let batch = host.rebuild().expect("the first batch encodes").to_vec();
    assert!(
        !decode_batch(&batch)
            .unwrap()
            .iter()
            .any(|mutation| matches!(
                mutation,
                Mutation::SetProp {
                    property: PropertyKind::OnMotionFinished,
                    ..
                }
            )),
        "a node with no handler wrote one"
    );
}
