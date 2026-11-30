//! A line height that is a multiple of the font size, like CSS's unitless `line-height`:
//! the property, what each text-bearing widget sends for it, and the measure request that
//! carries it so text is measured at the height it is drawn at.
//!
//! The Renderer's half (a 20 sp text at 1.25 is drawn 25 dp a line and measured the same)
//! is tested on its side under the same names.

mod support;

use compose_rust::ComposeHost;
use compose_rust::measure::{
    MEASURE_RECORD_LEN, MeasureRequests, MeasureResult, TEXT_LINE_HEIGHT_AT,
    TEXT_LINE_HEIGHT_EM_AT, TEXT_SPAN_METRICS_COUNT_AT, TextConstraint, TextStyle,
    fake_measure_slices,
};
use compose_rust::protocol::{BatchEncoder, Mutation, PropertyValue, decode_batch};
use compose_rust::schema::{PropertyKind, SCHEMA_DESCRIPTOR};
use compose_rust::spans::TextSpans;
use compose_rust::ui::*;
use support::Tree;

fn start(content: impl Fn() + Send + Sync + 'static) -> Tree {
    let mut host = ComposeHost::with_content(content);
    let mut tree = Tree::default();
    tree.apply(host.rebuild().expect("the first batch encodes"));
    tree
}

/// The dump line of the first node whose line contains `needle`.
fn line_with<'a>(dump: &'a str, needle: &str) -> &'a str {
    dump.lines()
        .find(|line| line.contains(needle))
        .unwrap_or_else(|| panic!("no node with {needle} in\n{dump}"))
}

/// The property is tag 231, a float, found by its name, and last in the schema text.
#[test]
fn fr15_line_height_em_round_trips() {
    assert_eq!(PropertyKind::LineHeightEm as u16, 231);
    assert_eq!(PropertyKind::try_from(231), Ok(PropertyKind::LineHeightEm));
    assert_eq!(
        PropertyKind::from_name("line_height_em"),
        Ok(PropertyKind::LineHeightEm)
    );
    assert_eq!(
        PropertyKind::from_name("line_height"),
        Ok(PropertyKind::LineHeight),
        "the sp line height keeps its own name"
    );
    let properties = SCHEMA_DESCRIPTOR
        .split(';')
        .find_map(|section| section.strip_prefix("properties="))
        .expect("the schema text lists the properties");
    assert!(
        properties.split(',').any(|name| name == "line_height_em"),
        "the schema text names line_height_em"
    );

    let mut encoder = BatchEncoder::default();
    encoder
        .encode(&Mutation::SetProp {
            node_id: 3,
            property: PropertyKind::LineHeightEm,
            value: PropertyValue::Float(1.25),
        })
        .unwrap();
    let batch = encoder.finish().unwrap().to_vec();
    assert_eq!(
        decode_batch(&batch).expect("the batch decodes"),
        vec![Mutation::SetProp {
            node_id: 3,
            property: PropertyKind::LineHeightEm,
            value: PropertyValue::Float(1.25),
        }]
    );
}

#[test]
fn fr15_text_takes_line_height_em() {
    let tree = start(|| {
        Text!("relative", font_size = 20.0, line_height_em = 1.25);
        Text!("plain", font_size = 20.0);
    });
    let dump = tree.dump();
    let relative = line_with(&dump, "Text=\"relative\"");
    assert!(relative.contains("LineHeightEm=Float(1.25)"), "{dump}");
    let plain = line_with(&dump, "Text=\"plain\"");
    assert!(!plain.contains("LineHeightEm"), "{dump}");
}

#[test]
fn fr15_button_label_takes_line_height_em() {
    let tree = start(|| {
        Button!("Relative", || {}, font_size = 20.0, line_height_em = 1.25);
        Button!("Plain", || {});
    });
    let dump = tree.dump();
    let relative = line_with(&dump, "Text=\"Relative\"");
    assert!(relative.trim_start().starts_with("Button "), "{dump}");
    assert!(relative.contains("LineHeightEm=Float(1.25)"), "{dump}");
    let plain = line_with(&dump, "Text=\"Plain\"");
    assert!(!plain.contains("LineHeightEm"), "{dump}");
}

#[test]
fn fr15_chip_label_takes_line_height_em() {
    let tree = start(|| {
        Chip!("Relative", || {}, line_height_em = 1.2);
        Chip!("Plain", || {});
    });
    let dump = tree.dump();
    let relative = line_with(&dump, "Text=\"Relative\"");
    assert!(relative.trim_start().starts_with("Chip "), "{dump}");
    assert!(relative.contains("LineHeightEm=Float(1.2)"), "{dump}");
    let plain = line_with(&dump, "Text=\"Plain\"");
    assert!(!plain.contains("LineHeightEm"), "{dump}");
}

#[test]
fn fr15_text_field_takes_line_height_em() {
    let tree = start(|| {
        TextField!("relative", |_| {}, font_size = 20.0, line_height_em = 1.25);
        TextField!("plain", |_| {});
    });
    let dump = tree.dump();
    let relative = line_with(&dump, "Text=\"relative\"");
    assert!(relative.trim_start().starts_with("TextField "), "{dump}");
    assert!(relative.contains("LineHeightEm=Float(1.25)"), "{dump}");
    let plain = line_with(&dump, "Text=\"plain\"");
    assert!(!plain.contains("LineHeightEm"), "{dump}");
}

/// NaN, zero and a negative multiple are no multiple, so nothing is sent for them.
#[test]
fn fr15_line_height_em_unset_values_send_nothing() {
    let tree = start(|| {
        Text!("nan", line_height_em = f32::NAN);
        Text!("zero", line_height_em = 0.0);
        Text!("negative", line_height_em = -1.25);
        Text!("infinite", line_height_em = f32::INFINITY);
        Button!("nan button", || {}, line_height_em = f32::NAN);
        Chip!("zero chip", || {}, line_height_em = 0.0);
        TextField!("negative field", |_| {}, line_height_em = -2.0);
    });
    let dump = tree.dump();
    assert!(!dump.contains("LineHeightEm"), "{dump}");
}

/// The request record is 100 bytes, with the multiple at 96, after every field the record
/// had before it. A request that sets none writes NaN there.
#[test]
fn pr2_measure_record_carries_line_height_em() {
    assert_eq!(MEASURE_RECORD_LEN, 100);
    assert_eq!(TEXT_LINE_HEIGHT_EM_AT, 96);
    const { assert!(TEXT_SPAN_METRICS_COUNT_AT + 4 <= TEXT_LINE_HEIGHT_EM_AT) };
    const { assert!(TEXT_LINE_HEIGHT_EM_AT + 4 <= MEASURE_RECORD_LEN) };

    let mut requests = MeasureRequests::new();
    let relative = TextStyle {
        font_size: Some(20.0),
        line_height_em: Some(1.25),
        ..TextStyle::default()
    };
    requests.text(
        "relative",
        &TextSpans::default(),
        &relative,
        TextConstraint::MaxContent,
    );
    requests.text(
        "plain",
        &TextSpans::default(),
        &TextStyle::default(),
        TextConstraint::MaxContent,
    );
    let bytes = requests.encoded();
    let real = |at: usize| f32::from_le_bytes(bytes[at..at + 4].try_into().unwrap());
    assert_eq!(real(TEXT_LINE_HEIGHT_EM_AT), 1.25);
    assert!(real(MEASURE_RECORD_LEN + TEXT_LINE_HEIGHT_EM_AT).is_nan());
}

/// Measures `text` set at 20 sp with the given line heights, broken at `width`.
fn measure(text: &str, line_height: Option<f32>, line_height_em: Option<f32>) -> MeasureResult {
    let mut requests = MeasureRequests::new();
    let style = TextStyle {
        font_size: Some(20.0),
        line_height,
        line_height_em,
        ..TextStyle::default()
    };
    // The test measurer gives each letter half the font size: 10 dp at 20 sp, so a width
    // of 25 dp puts each two-letter word on its own line.
    requests.text(
        text,
        &TextSpans::default(),
        &style,
        TextConstraint::AtMost(25.0),
    );
    let mut results = [MeasureResult::REFUSED];
    assert_eq!(fake_measure_slices(requests.encoded(), &mut results), 0);
    results[0]
}

/// A 20 sp text at 1.25 is 25 dp a line in the request the Host sends, and the test
/// measurer answers with that height.
#[test]
fn fr40_line_height_em_travels_in_the_measure_request() {
    let one = measure("ab", None, Some(1.25));
    assert_eq!(one.line_count, 1);
    assert_eq!(one.height, 25.0);
    let two = measure("ab cd", None, Some(1.25));
    assert_eq!(two.line_count, 2);
    assert_eq!(two.height, 50.0);
}

/// Where both are set the multiple wins, and a multiple that is none leaves the sp line
/// height in charge.
#[test]
fn fr40_line_height_em_wins_over_line_height() {
    assert_eq!(measure("ab", Some(40.0), Some(1.25)).height, 25.0);
    for none in [f32::NAN, 0.0, -1.25] {
        assert_eq!(measure("ab", Some(40.0), Some(none)).height, 40.0, "{none}");
    }
    assert_eq!(measure("ab", Some(40.0), None).height, 40.0);

    // The writer leaves out a multiple that is none, so the record says NaN for it.
    let mut requests = MeasureRequests::new();
    let style = TextStyle {
        line_height: Some(40.0),
        line_height_em: Some(-1.0),
        ..TextStyle::default()
    };
    requests.text(
        "ab",
        &TextSpans::default(),
        &style,
        TextConstraint::MaxContent,
    );
    let bytes = requests.encoded();
    let real = |at: usize| f32::from_le_bytes(bytes[at..at + 4].try_into().unwrap());
    assert!(real(TEXT_LINE_HEIGHT_EM_AT).is_nan());
    assert_eq!(real(TEXT_LINE_HEIGHT_AT), 40.0);
}
