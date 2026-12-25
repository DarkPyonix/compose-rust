//! Canvas paths and anchored text, read back through the crate's public surface: the
//! builder writes a list, the decoder reads it, and the checked-in vector is what the
//! Renderer's decoder is tested against as well.

use compose_rust::drawing::{
    COMMAND_LEN, DrawCommand, DrawList, POINT_LEN, Path, PathFillType, PathStyle, PathVerb, Stroke,
    StrokeCap, StrokeJoin, TAG_PATH,
};
use compose_rust::protocol::ProtocolError;
use compose_rust::schema::{Alignment, ColorRole, Paint, TypeRole};

fn every_verb() -> Path {
    Path::new()
        .move_to(0.0, 100.0)
        .line_to(10.0, 90.0)
        .quadratic_to(20.0, 0.0, 40.0, 50.0)
        .cubic_to(50.0, 0.0, 70.0, 0.0, 80.0, 60.0)
        .close()
        .fill_type(PathFillType::EvenOdd)
}

fn path_command(list: &DrawList, index: usize) -> (u32, u32, u32, f32, PathStyle) {
    match list.decode().unwrap()[index] {
        DrawCommand::Path {
            data_offset,
            verb_count,
            point_count,
            stroke_width,
            style,
            ..
        } => (data_offset, verb_count, point_count, stroke_width, style),
        other => panic!("command {index} is {other:?}, not a path"),
    }
}

#[test]
fn fr17_path_round_trips_in_a_fixed_length_record() {
    let path = every_verb();
    let list = DrawList::builder()
        .stroke_path(
            &path,
            Paint::Role(ColorRole::Primary),
            Stroke::new(1.5)
                .cap(StrokeCap::Square)
                .join(StrokeJoin::Bevel),
        )
        .build();

    let commands = list.decode().unwrap();
    assert_eq!(commands.len(), 1);
    assert_eq!(commands[0].tag(), TAG_PATH);
    // One record, then the points, then one byte per verb, and nothing else.
    assert_eq!(
        list.as_bytes().len(),
        COMMAND_LEN + path.points().len() * POINT_LEN + path.verbs().len(),
    );
    let (data_offset, verb_count, point_count, stroke_width, style) = path_command(&list, 0);
    assert_eq!(
        data_offset as usize, COMMAND_LEN,
        "the data starts right after the record"
    );
    assert_eq!(stroke_width, 1.5);
    assert_eq!(
        style,
        PathStyle {
            fill_type: PathFillType::EvenOdd,
            cap: StrokeCap::Square,
            join: StrokeJoin::Bevel,
        },
    );
    let decoded = list.path_at(data_offset, verb_count, point_count).unwrap();
    assert_eq!(decoded.verbs(), path.verbs());
    assert_eq!(decoded.points(), path.points());
    assert_eq!(
        decoded.verbs(),
        [
            PathVerb::MoveTo,
            PathVerb::LineTo,
            PathVerb::QuadraticTo,
            PathVerb::CubicTo,
            PathVerb::Close,
        ],
    );
}

#[test]
fn fr17_path_vector_decodes_the_same_on_both_sides() {
    let list = DrawList::from_bytes(include_bytes!("vectors/canvas_path.bin").as_slice());
    let commands = list.decode().unwrap();

    let fill = PathStyle {
        fill_type: PathFillType::EvenOdd,
        cap: StrokeCap::Butt,
        join: StrokeJoin::Miter,
    };
    let stroke = PathStyle {
        fill_type: PathFillType::EvenOdd,
        cap: StrokeCap::Round,
        join: StrokeJoin::Round,
    };
    assert_eq!(
        commands,
        [
            DrawCommand::Path {
                paint: Paint::Asset(9),
                data_offset: 108,
                verb_count: 3,
                point_count: 4,
                stroke_width: 0.0,
                style: fill,
            },
            DrawCommand::Path {
                paint: Paint::Role(ColorRole::Primary),
                data_offset: 108,
                verb_count: 3,
                point_count: 4,
                stroke_width: 2.0,
                style: stroke,
            },
            DrawCommand::TextAt {
                paint: Paint::Role(ColorRole::OnSurfaceVariant),
                text_offset: 143,
                text_length: 3,
                x: 50.0,
                y: 25.0,
                type_role: TypeRole::Caption,
                alignment: Alignment::CenterEnd,
            },
        ],
    );
    let path = list.path_at(108, 3, 4).unwrap();
    assert_eq!(
        path.points(),
        [(0.0, 100.0), (0.0, 0.0), (100.0, 0.0), (100.0, 100.0)]
    );
    assert_eq!(
        path.verbs(),
        [PathVerb::MoveTo, PathVerb::CubicTo, PathVerb::Close]
    );
    assert_eq!(list.text_at(143, 3).unwrap(), "축");
}

#[test]
fn fr17_fill_and_stroke_share_one_path_data() {
    let path = every_verb();
    let both = DrawList::builder()
        .path(
            &path,
            Some(Paint::Role(ColorRole::PrimaryContainer)),
            Some((Paint::Role(ColorRole::Primary), Stroke::new(2.0).round())),
        )
        .build();
    let stroke_only = DrawList::builder()
        .stroke_path(&path, Paint::Role(ColorRole::Primary), Stroke::new(2.0))
        .build();

    let (fill_offset, _, _, fill_width, _) = path_command(&both, 0);
    let (stroke_offset, _, _, stroke_width, style) = path_command(&both, 1);
    assert_eq!(
        fill_offset, stroke_offset,
        "both records point at the same data"
    );
    assert_eq!(fill_width, 0.0, "the fill comes first and fills");
    assert_eq!(stroke_width, 2.0);
    assert_eq!(
        (style.cap, style.join),
        (StrokeCap::Round, StrokeJoin::Round)
    );
    // Two records but one copy of the data: exactly one record longer than a stroke alone.
    assert_eq!(
        both.as_bytes().len(),
        stroke_only.as_bytes().len() + COMMAND_LEN
    );
}

/// The first eight bytes of a `Line` record, `Primary` paint included, written as two
/// points: a list read by "records end where they stop decoding" would find a line here.
#[test]
fn fr17_records_end_at_the_first_data_offset() {
    let header = f32::from_bits(u32::from(1_u16) | (36_u32 << 16));
    let paint_low = f32::from_bits(ColorRole::Primary as u32);
    let paint_high = f32::from_bits(1);
    let path = Path::new()
        .move_to(header, paint_low)
        .line_to(paint_high, 0.0)
        .line_to(0.0, 0.0)
        .line_to(1.0, 1.0)
        .line_to(2.0, 2.0);
    let list = DrawList::builder()
        .stroke_path(&path, Paint::Role(ColorRole::Primary), Stroke::new(1.0))
        .build();
    let data = &list.as_bytes()[COMMAND_LEN..];
    assert_eq!(
        DrawList::from_bytes(data).decode().unwrap()[0].tag(),
        1,
        "the point data on its own reads as a Line record, which is the case under test",
    );

    let commands = list.decode().unwrap();

    assert_eq!(commands.len(), 1, "{commands:?}");
    assert_eq!(commands[0].tag(), TAG_PATH);
}

#[test]
fn fr17_text_without_alignment_keeps_top_start() {
    let list = DrawList::builder()
        .text_at(
            Paint::Role(ColorRole::OnSurface),
            "0",
            1.0,
            2.0,
            TypeRole::Caption,
        )
        .text(
            Paint::Role(ColorRole::OnSurface),
            "100",
            3.0,
            4.0,
            TypeRole::Caption,
            Alignment::CenterEnd,
        )
        .build();
    let alignment_word = |record: usize| {
        let at = record * COMMAND_LEN + 12 + 5 * 4;
        u32::from_le_bytes(list.as_bytes()[at..at + 4].try_into().unwrap())
    };

    // `text_at` writes the zero every list from before alignment carries.
    assert_eq!(alignment_word(0), 0);
    assert_eq!(alignment_word(1), Alignment::CenterEnd as u32);
    let alignments: Vec<_> = list
        .decode()
        .unwrap()
        .into_iter()
        .map(|command| match command {
            DrawCommand::TextAt { alignment, .. } => alignment,
            other => panic!("{other:?}"),
        })
        .collect();
    assert_eq!(alignments, [Alignment::TopStart, Alignment::CenterEnd]);
}

#[test]
fn fr17_monotone_curve_stays_between_its_points() {
    let points = [
        (0.0, 0.0),
        (1.0, 10.0),
        (2.0, 10.0),
        (3.0, 0.0),
        (4.0, 0.0),
        (5.0, 8.0),
    ];
    let path = Path::monotone_cubic_through(&points);

    assert_eq!(path.verbs()[0], PathVerb::MoveTo);
    assert_eq!(path.verbs().len(), points.len());
    // Every control point of a segment lies within the segment's own vertical range, so
    // the curve, which stays inside the hull of its control points, cannot overshoot.
    let controls = path.points();
    for (segment, pair) in points.windows(2).enumerate() {
        let low = pair[0].1.min(pair[1].1);
        let high = pair[0].1.max(pair[1].1);
        for &(_, y) in &controls[1 + segment * 3..1 + segment * 3 + 3] {
            assert!(
                (low - 1e-4..=high + 1e-4).contains(&y),
                "segment {segment} has a control point at {y}, outside {low}..{high}",
            );
        }
    }
}

/// Every case the Renderer reports, as the Host's decoder sees it.
#[test]
fn fr17_bad_path_decodes_to_invalid_draw_command() {
    let good = DrawList::builder()
        .line(Paint::Role(ColorRole::Primary), 0.0, 0.0, 1.0, 1.0, 1.0)
        .stroke_path(
            &Path::new().move_to(0.0, 0.0).line_to(5.0, 5.0),
            Paint::Role(ColorRole::Primary),
            Stroke::new(1.0),
        )
        .text(
            Paint::Role(ColorRole::OnSurface),
            "a",
            0.0,
            0.0,
            TypeRole::Caption,
            Alignment::Center,
        )
        .build();
    good.decode()
        .expect("the list every case breaks one thing in");
    let bytes = good.as_bytes().to_vec();
    let path_record = COMMAND_LEN;
    let text_record = 2 * COMMAND_LEN;
    let data = 3 * COMMAND_LEN;
    let verbs = data + 2 * POINT_LEN;
    let word = |record: usize, word: usize| record + 12 + word * 4;

    let put = |bytes: &mut Vec<u8>, at: usize, value: u32| {
        bytes[at..at + 4].copy_from_slice(&value.to_le_bytes())
    };
    type Case = (&'static str, Box<dyn Fn(&mut Vec<u8>)>, u32, Option<u32>);
    let cases: Vec<Case> = vec![
        (
            "verb 0",
            Box::new(move |b: &mut Vec<u8>| b[verbs + 1] = 0),
            1,
            Some(1),
        ),
        (
            "verb 6",
            Box::new(move |b: &mut Vec<u8>| b[verbs + 1] = 6),
            1,
            Some(1),
        ),
        (
            "more points than the verbs use",
            Box::new(move |b: &mut Vec<u8>| b[verbs + 1] = PathVerb::Close as u8),
            1,
            None,
        ),
        (
            "fewer points than the verbs use",
            Box::new(move |b: &mut Vec<u8>| b[verbs + 1] = PathVerb::QuadraticTo as u8),
            1,
            Some(1),
        ),
        (
            "a first verb that is not MoveTo",
            Box::new(move |b: &mut Vec<u8>| b[verbs] = PathVerb::LineTo as u8),
            1,
            Some(0),
        ),
        (
            "data past the end of the list",
            Box::new(move |b: &mut Vec<u8>| put(b, word(path_record, 1), 1_000)),
            1,
            None,
        ),
        (
            "a point count that overflows",
            Box::new(move |b: &mut Vec<u8>| put(b, word(path_record, 2), u32::MAX)),
            1,
            None,
        ),
        (
            "a coordinate that is not finite",
            Box::new(move |b: &mut Vec<u8>| {
                b[data..data + 4].copy_from_slice(&f32::NAN.to_le_bytes())
            }),
            1,
            None,
        ),
        (
            "a negative stroke width",
            Box::new(move |b: &mut Vec<u8>| put(b, word(path_record, 3), (-1.0_f32).to_bits())),
            1,
            None,
        ),
        (
            "a stroke width that is not finite",
            Box::new(move |b: &mut Vec<u8>| put(b, word(path_record, 3), f32::INFINITY.to_bits())),
            1,
            None,
        ),
        (
            "an unknown fill type",
            Box::new(move |b: &mut Vec<u8>| put(b, word(path_record, 4), 3)),
            1,
            None,
        ),
        (
            "an unknown cap",
            Box::new(move |b: &mut Vec<u8>| put(b, word(path_record, 4), 4 << 8)),
            1,
            None,
        ),
        (
            "a style with its fourth byte set",
            Box::new(move |b: &mut Vec<u8>| put(b, word(path_record, 4), 1 << 24)),
            1,
            None,
        ),
        (
            "a reserved word that is not zero",
            Box::new(move |b: &mut Vec<u8>| put(b, word(path_record, 5), 1)),
            1,
            None,
        ),
        (
            "an unknown text alignment",
            Box::new(move |b: &mut Vec<u8>| put(b, word(text_record, 5), 10)),
            2,
            None,
        ),
        (
            "a tag that names no command",
            Box::new(|b: &mut Vec<u8>| b[0..2].copy_from_slice(&9_u16.to_le_bytes())),
            0,
            None,
        ),
        (
            "a record whose length is not 36",
            Box::new(move |b: &mut Vec<u8>| {
                b[path_record + 2..path_record + 4].copy_from_slice(&40_u16.to_le_bytes())
            }),
            1,
            None,
        ),
        (
            "the retired PolylineRef tag",
            Box::new(|b: &mut Vec<u8>| b[0..2].copy_from_slice(&6_u16.to_le_bytes())),
            0,
            None,
        ),
    ];
    for (case, break_it, command, verb) in cases {
        let mut broken = bytes.clone();
        break_it(&mut broken);
        assert_eq!(
            DrawList::from_bytes(broken).decode(),
            Err(ProtocolError::InvalidDrawCommand { command, verb }),
            "{case}",
        );
    }
}
