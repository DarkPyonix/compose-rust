//! `Mask`, CSS `mask-image` as a modifier, and `SpanMetrics`, the size and letter spacing
//! runs of a text with no role set for themselves, as they reach the wire: the modifier's
//! tag and words, the table's bytes, the measure request's two new fields and the
//! app-facing API.
//!
//! What a mask covers and how a run is set at its own size is the Renderer's, and is
//! tested on its side.

mod support;

use compose_rust::ComposeHost;
use compose_rust::codegen::{MASK_VECTOR, generate_mutation_vector, span_metrics_vector};
use compose_rust::measure::{
    MEASURE_RECORD_LEN, MeasureRequests, TEXT_SPAN_FEATURES_LENGTH_AT, TEXT_SPAN_METRICS_COUNT_AT,
    TEXT_SPAN_METRICS_OFFSET_AT, TextConstraint, TextStyle,
};
use compose_rust::protocol::{BatchEncoder, Mutation, PropertyValue, ProtocolError, decode_batch};
use compose_rust::runtime::*;
use compose_rust::schema::{
    FieldSlot, FieldType, MODIFIER_SCHEMA, PropertyKind, WidgetKind, modifier_extra_words,
};
use compose_rust::spans::{
    SPAN_METRIC_FONT_SIZE_AT, SPAN_METRIC_LETTER_SPACING_AT, SPAN_METRIC_RESERVED_AT,
    SPAN_METRIC_SPAN_AT, SPAN_METRICS_ENTRY_LEN, SpanMetric, TextSpan, TextSpans,
    decode_metrics_table, encode_metrics_table,
};
use compose_rust::ui::*;
use support::Tree;

const MUTATIONS: &[u8] = include_bytes!("vectors/mutations.bin");

/// Where the first value word of a lone `SetModifier` record sits in its batch: after the
/// 12 byte envelope and the record's own 12 byte head.
const FIRST_WORD: usize = 24;

fn encode(mutation: &Mutation<'_>) -> Vec<u8> {
    let mut encoder = BatchEncoder::default();
    encoder.encode(mutation).unwrap();
    encoder.finish().unwrap().to_vec()
}

fn set_mask(modifier: compose_rust::Modifier) -> Mutation<'static> {
    Mutation::SetModifier {
        node_id: 7,
        index: 0,
        modifier,
    }
}

fn start(content: impl Fn() + Send + Sync + 'static) -> (ComposeHost, Tree) {
    let mut host = ComposeHost::with_content(content);
    let mut tree = Tree::default();
    tree.apply(host.rebuild().expect("the first batch encodes"));
    (host, tree)
}

/// Every `SpanMetrics` value written to `node`: the table, or `None` for a record that
/// clears it.
fn metrics_writes(mutations: &[Mutation<'_>], node: u32) -> Vec<Option<Vec<u8>>> {
    mutations
        .iter()
        .filter_map(|mutation| match mutation {
            Mutation::SetProp {
                node_id,
                property: PropertyKind::SpanMetrics,
                value,
            } if *node_id == node => match value {
                PropertyValue::Bytes(bytes) => Some(Some(bytes.to_vec())),
                PropertyValue::None => Some(None),
                other => panic!("SpanMetrics is a blob, not {other:?}"),
            },
            _ => None,
        })
        .collect()
}

/// The `Text` nodes `mutations` creates, in order.
fn text_nodes(mutations: &[Mutation<'_>]) -> Vec<u32> {
    mutations
        .iter()
        .filter_map(|mutation| match mutation {
            Mutation::Create {
                node_id,
                widget: WidgetKind::Text,
            } => Some(*node_id),
            _ => None,
        })
        .collect()
}

/// The modifier is tag 46 with a value of three words: the brush and the flags, the size,
/// the position. It comes back as it went, the checked-in vector carries one, and a repeat
/// or a size mode CSS does not have, or a reserved byte that is set, is refused.
#[test]
fn fr10_mask_modifier_round_trips() {
    let schema = MODIFIER_SCHEMA
        .iter()
        .find(|variant| variant.name == "Mask")
        .expect("the schema names Mask");
    assert_eq!(schema.tag, 46);
    assert_eq!(modifier_extra_words(46), Some(1));
    let layout: Vec<_> = schema
        .fields
        .iter()
        .map(|field| (field.name, field.ty, field.slot))
        .collect();
    assert_eq!(
        layout,
        vec![
            ("brush", FieldType::U32, FieldSlot::FirstLow),
            ("flags", FieldType::U32, FieldSlot::FirstHigh),
            ("sizeWidth", FieldType::Float, FieldSlot::SecondLow),
            ("sizeHeight", FieldType::Float, FieldSlot::SecondHigh),
            ("posX", FieldType::Float, FieldSlot::ThirdLow),
            ("posY", FieldType::Float, FieldSlot::ThirdHigh),
        ]
    );

    let mutation = set_mask(compose_rust::Modifier::Mask {
        brush: 42,
        repeat: 3,
        size_mode: 2,
        size_width: 120.0,
        size_height: 64.0,
        pos_x: 8.0,
        pos_y: -4.0,
    });
    let bytes = encode(&mutation);
    assert_eq!(decode_batch(&bytes).unwrap(), vec![mutation]);
    // The brush in the low half of the first word, the repeat and the size mode in the
    // two bytes after it, the two bytes above them zero.
    assert_eq!(&bytes[FIRST_WORD..FIRST_WORD + 4], &42_u32.to_le_bytes());
    assert_eq!(&bytes[FIRST_WORD + 4..FIRST_WORD + 8], &[3, 2, 0, 0]);
    assert_eq!(
        &bytes[FIRST_WORD + 8..FIRST_WORD + 24],
        [120.0_f32, 64.0, 8.0, -4.0]
            .iter()
            .flat_map(|value| value.to_le_bytes())
            .collect::<Vec<_>>()
            .as_slice()
    );

    for (at, bad) in [
        (FIRST_WORD + 4, 6_u8),
        (FIRST_WORD + 5, 4),
        (FIRST_WORD + 6, 1),
        (FIRST_WORD + 7, 1),
    ] {
        let mut refused = bytes.clone();
        refused[at] = bad;
        assert_eq!(
            decode_batch(&refused),
            Err(ProtocolError::InvalidModifier(46)),
            "{bad} at byte {at} was read as a value"
        );
    }

    let wanted = Mutation::SetModifier {
        node_id: 4,
        index: 0,
        modifier: MASK_VECTOR,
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

/// `Modifier::mask` writes one `Mask` record with every field the API was given, and an
/// update that moves only the mask sends that record and nothing else.
#[test]
fn fr49_mask_change_sends_one_modifier() {
    let pos_x = mutable_state_of(0.0_f32);
    let state = pos_x;
    let (mut host, mut tree) = start(move || {
        let mask = Mask::new(9)
            .repeat(MaskRepeat::NoRepeat)
            .size(40.0, 20.0)
            .position(state.get(), 6.0);
        Box!(modifier = Modifier.mask(mask), {
            Text!("child");
        });
    });
    let first = format!(
        "{:?}",
        compose_rust::Modifier::Mask {
            brush: 9,
            repeat: 3,
            size_mode: 3,
            size_width: 40.0,
            size_height: 20.0,
            pos_x: 0.0,
            pos_y: 6.0,
        }
    );
    assert!(tree.dump().contains(&first), "{}", tree.dump());

    pos_x.set(12.0);
    let batch = host.render_frame(0).expect("the update encodes").to_vec();
    let mutations = decode_batch(&batch).expect("the update decodes");
    tree.apply(&batch);
    assert_eq!(mutations.len(), 1, "{mutations:?}");
    assert!(
        matches!(
            mutations[0],
            Mutation::SetModifier {
                modifier: compose_rust::Modifier::Mask {
                    brush: 9,
                    repeat: 3,
                    size_mode: 3,
                    pos_x,
                    pos_y,
                    ..
                },
                ..
            } if pos_x == 12.0 && pos_y == 6.0
        ),
        "{mutations:?}"
    );
    assert_eq!(tree.texts(), vec!["child".to_owned()]);
}

/// A mask is made from a registered brush, never from a colour, and a bare one is what CSS
/// draws for a bare `mask-image`: repeated, at its own size, from the corner.
#[test]
fn fr49_mask_is_made_from_a_registered_brush() {
    assert_eq!(Mask::of(Paint::Asset(5)), Some(Mask::new(5)));
    assert_eq!(Mask::of(Paint::Role(ColorRole::Primary)), None);
    let bare = Mask::new(5);
    assert_eq!(bare.repeat, MaskRepeat::Repeat);
    assert_eq!(bare.size_mode, MaskSize::Auto);
    assert_eq!((bare.pos_x, bare.pos_y), (0.0, 0.0));
    let contained = bare.size_mode(MaskSize::Contain);
    assert_eq!(contained.size_mode, MaskSize::Contain);
    assert_eq!(
        [
            MaskRepeat::Repeat,
            MaskRepeat::RepeatX,
            MaskRepeat::RepeatY,
            MaskRepeat::NoRepeat,
            MaskRepeat::Space,
            MaskRepeat::Round,
        ]
        .map(|repeat| repeat as u8),
        [0, 1, 2, 3, 4, 5]
    );
    assert_eq!(
        [
            MaskSize::Auto,
            MaskSize::Cover,
            MaskSize::Contain,
            MaskSize::Explicit,
        ]
        .map(|size| size as u8),
        [0, 1, 2, 3]
    );
}

/// The table byte for byte, back again, and the tables the Renderer refuses refused here
/// too: a run named twice, a reserved word that is set, and a count the bytes do not hold.
#[test]
fn fr40_span_metrics_round_trip() {
    assert_eq!(PropertyKind::SpanMetrics as u16, 218);
    assert_eq!(PropertyKind::try_from(218), Ok(PropertyKind::SpanMetrics));
    assert_eq!(
        PropertyKind::from_name("span_metrics"),
        Ok(PropertyKind::SpanMetrics)
    );
    assert_eq!(SPAN_METRICS_ENTRY_LEN, 16);
    assert_eq!(
        (
            SPAN_METRIC_SPAN_AT,
            SPAN_METRIC_FONT_SIZE_AT,
            SPAN_METRIC_LETTER_SPACING_AT,
            SPAN_METRIC_RESERVED_AT
        ),
        (0, 4, 8, 12)
    );

    let entries = [
        SpanMetric::font_size(0, 28.0),
        SpanMetric::letter_spacing(1, 2.0),
    ];
    let blob = encode_metrics_table(&entries).expect("two entries are a table");
    let mut expected = 2_u32.to_le_bytes().to_vec();
    for (span, size, spacing) in [(0_u32, 28.0_f32, f32::NAN), (1, f32::NAN, 2.0)] {
        expected.extend_from_slice(&span.to_le_bytes());
        expected.extend_from_slice(&size.to_le_bytes());
        expected.extend_from_slice(&spacing.to_le_bytes());
        expected.extend_from_slice(&0_u32.to_le_bytes());
    }
    assert_eq!(&blob[..], expected.as_slice());

    let decoded = decode_metrics_table(&blob).expect("the table decodes");
    assert_eq!(decoded.len(), 2);
    assert_eq!((decoded[0].span, decoded[0].font_size), (0, 28.0));
    assert!(decoded[0].letter_spacing.is_nan());
    assert_eq!((decoded[1].span, decoded[1].letter_spacing), (1, 2.0));
    assert!(decoded[1].font_size.is_nan());

    let twice = encode_metrics_table(&[
        SpanMetric::font_size(0, 20.0),
        SpanMetric::font_size(0, 24.0),
    ])
    .unwrap();
    assert_eq!(decode_metrics_table(&twice), None);
    let mut reserved = blob.to_vec();
    reserved[4 + SPAN_METRIC_RESERVED_AT] = 1;
    assert_eq!(decode_metrics_table(&reserved), None);
    assert_eq!(decode_metrics_table(&blob[..blob.len() - 4]), None);
    let mut overcounted = blob.to_vec();
    overcounted[..4].copy_from_slice(&u32::MAX.to_le_bytes());
    assert_eq!(decode_metrics_table(&overcounted), None);
    assert_eq!(encode_metrics_table(&[]), None);
    assert_eq!(decode_metrics_table(&[]), Some(Vec::new()));

    // Through the batch encoder and back.
    let mutation = Mutation::SetProp {
        node_id: 24,
        property: PropertyKind::SpanMetrics,
        value: PropertyValue::Bytes(&blob),
    };
    assert_eq!(decode_batch(&encode(&mutation)).unwrap(), vec![mutation]);

    // The checked-in vector carries the vector's table on text node 24, which has five
    // runs, so the Kotlin decoder is held to the same bytes.
    let vector_table = encode_metrics_table(&span_metrics_vector()).unwrap();
    assert_eq!(
        metrics_writes(
            &decode_batch(&generate_mutation_vector().unwrap()).unwrap(),
            24
        ),
        vec![Some(vector_table.to_vec())]
    );
    assert_eq!(
        metrics_writes(&decode_batch(MUTATIONS).unwrap(), 24),
        vec![Some(vector_table.to_vec())],
        "the checked-in vector is the generated one; regenerate it with codegen"
    );
}

#[Composable]
fn SizedRuns(big: MutableState<bool>) {
    let spans = TextSpans::new([TextSpan::new(0, 5), TextSpan::new(5, 6)]);
    let spans = if big.get() {
        spans.with_metrics([SpanMetric::font_size(1, 28.0)])
    } else {
        spans.with_metrics([])
    };
    Column!({
        Text!("body large!", type_role = TypeRole::None, spans = spans);
        Text!(
            "plain runs",
            spans = TextSpans::new([TextSpan::new(0, 5), TextSpan::new(5, 5)])
        );
    });
}

/// A text whose runs set sizes sends the table once, a text whose runs set none sends no
/// record at all, and a table that goes away is cleared.
#[test]
fn fr40_span_metrics_write_one_property_only_when_set() {
    let big = mutable_state_of(true);
    let state = big;
    let mut host = ComposeHost::with_content(move || SizedRuns(state));
    let first = host.rebuild().unwrap().to_vec();
    let first = decode_batch(&first).unwrap();
    let texts = text_nodes(&first);
    assert_eq!(texts.len(), 2);
    let table = encode_metrics_table(&[SpanMetric::font_size(1, 28.0)]).unwrap();
    assert_eq!(metrics_writes(&first, texts[0]), vec![Some(table.to_vec())]);
    assert!(
        metrics_writes(&first, texts[1]).is_empty(),
        "runs that set nothing send no record"
    );

    big.set(false);
    let cleared = host.render_frame(1).unwrap().to_vec();
    assert_eq!(
        metrics_writes(&decode_batch(&cleared).unwrap(), texts[0]),
        vec![None],
        "a table that goes away is cleared once"
    );
}

/// The request record is 100 bytes, with where the runs' metrics start at 88 and how many
/// there are at 92. The entries travel without the count the property's blob opens with,
/// and a text whose runs set nothing sends a count of zero.
#[test]
fn pr2_measure_record_carries_span_metrics() {
    assert_eq!(MEASURE_RECORD_LEN, 100);
    assert_eq!(TEXT_SPAN_METRICS_OFFSET_AT, 88);
    assert_eq!(TEXT_SPAN_METRICS_COUNT_AT, 92);
    const { assert!(TEXT_SPAN_FEATURES_LENGTH_AT + 4 <= TEXT_SPAN_METRICS_OFFSET_AT) };

    let sized = TextSpans::new([TextSpan::new(0, 4), TextSpan::new(4, 4)])
        .with_metrics([SpanMetric::new(1, 28.0, 2.0)]);
    let mut requests = MeasureRequests::new();
    let style = TextStyle::default();
    requests.text("abcdEFGH", &sized, &style, TextConstraint::MaxContent);
    requests.text(
        "abcdEFGH",
        &TextSpans::new([TextSpan::new(0, 4), TextSpan::new(4, 4)]),
        &style,
        TextConstraint::MaxContent,
    );
    let bytes = requests.encoded();
    let word = |at: usize| u32::from_le_bytes(bytes[at..at + 4].try_into().unwrap());
    let real = |at: usize| f32::from_le_bytes(bytes[at..at + 4].try_into().unwrap());

    let at = word(TEXT_SPAN_METRICS_OFFSET_AT) as usize;
    assert_eq!(word(TEXT_SPAN_METRICS_COUNT_AT), 1);
    assert!(
        at >= 2 * MEASURE_RECORD_LEN,
        "the entries sit after the records"
    );
    assert_eq!(
        &bytes[at..at + SPAN_METRICS_ENTRY_LEN],
        &sized.metrics_table()[4..],
        "the request carries the property's entries, without its count"
    );
    assert_eq!(word(at + SPAN_METRIC_SPAN_AT), 1);
    assert_eq!(real(at + SPAN_METRIC_FONT_SIZE_AT), 28.0);
    assert_eq!(real(at + SPAN_METRIC_LETTER_SPACING_AT), 2.0);

    assert_eq!(
        word(MEASURE_RECORD_LEN + TEXT_SPAN_METRICS_COUNT_AT),
        0,
        "a text whose runs set nothing sends no entries"
    );
}
