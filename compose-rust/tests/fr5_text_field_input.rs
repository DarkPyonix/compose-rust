//! A masked text field and the soft keyboard a field asks for, as they reach the wire.
//!
//! Each is written only when it differs from the default, so a plain field sends what it
//! always did. Turning one back off on a later frame clears the property on the same node,
//! which keeps its text and caret. How the field draws, copies and announces itself is the
//! Renderer's, and is tested on its side.

use compose_rust::ComposeHost;
use compose_rust::protocol::{Mutation, PropertyValue, decode_batch};
use compose_rust::runtime::*;
use compose_rust::schema::{DesignSystem, PropertyKind, TextInputKind, Theme, WidgetKind};
use compose_rust::ui::*;
use std::cell::Cell;

const MUTATIONS: &[u8] = include_bytes!("vectors/mutations.bin");

const KINDS: [(TextInputKind, u8); 6] = [
    (TextInputKind::Text, 0),
    (TextInputKind::Number, 1),
    (TextInputKind::Decimal, 2),
    (TextInputKind::Phone, 3),
    (TextInputKind::Email, 4),
    (TextInputKind::Uri, 5),
];

thread_local! {
    static KIND: Cell<TextInputKind> = const { Cell::new(TextInputKind::Text) };
}

/// The records a frame wrote for the two properties, as (node, property, value).
fn field_records(mutations: &[Mutation<'_>]) -> Vec<(u32, PropertyKind, Option<i64>)> {
    mutations
        .iter()
        .filter_map(|mutation| match mutation {
            Mutation::SetProp {
                node_id,
                property:
                    property @ (PropertyKind::TextFieldObscured | PropertyKind::TextFieldInputKind),
                value,
            } => {
                let value = match value {
                    PropertyValue::Bool(flag) => Some(i64::from(*flag)),
                    PropertyValue::Integer(tag) => Some(*tag),
                    PropertyValue::None => None,
                    other => panic!("{property:?} travelled as {other:?}"),
                };
                Some((*node_id, *property, value))
            }
            _ => None,
        })
        .collect()
}

fn text_field_node(mutations: &[Mutation<'_>]) -> u32 {
    mutations
        .iter()
        .find_map(|mutation| match mutation {
            Mutation::Create {
                node_id,
                widget: WidgetKind::TextField,
            } => Some(*node_id),
            _ => None,
        })
        .expect("the frame creates a text field")
}

fn creates_or_removes(mutations: &[Mutation<'_>]) -> bool {
    mutations
        .iter()
        .any(|mutation| matches!(mutation, Mutation::Create { .. } | Mutation::Remove { .. }))
}

#[Composable]
fn Obscurable(obscured: MutableState<bool>) {
    TextField!("abc", |_| {}, obscured = obscured.get());
}

/// Masking travels as property 255, a boolean, written only when true.
#[test]
fn fr5_obscured_emits_property_255() {
    assert_eq!(PropertyKind::TextFieldObscured as u16, 255);
    assert_eq!(
        PropertyKind::try_from(255),
        Ok(PropertyKind::TextFieldObscured)
    );
    assert_eq!(
        PropertyKind::from_name("text_field_obscured"),
        Ok(PropertyKind::TextFieldObscured)
    );

    let on = mutable_state_of(true);
    let mut host = ComposeHost::with_content(move || Obscurable(on));
    let first = host.rebuild().expect("the first frame encodes").to_vec();
    let first = decode_batch(&first).expect("the first frame decodes");
    let node = text_field_node(&first);
    assert_eq!(
        field_records(&first),
        vec![(node, PropertyKind::TextFieldObscured, Some(1))]
    );
}

/// A field that never asks for either writes neither record.
#[test]
fn fr5_obscured_plain_field_writes_no_record() {
    let off = mutable_state_of(false);
    let mut host = ComposeHost::with_content(move || Obscurable(off));
    let first = host.rebuild().expect("the first frame encodes").to_vec();
    let first = decode_batch(&first).expect("the first frame decodes");
    assert_eq!(field_records(&first), vec![]);
}

/// Turning masking off and on again changes only the property on the same node: no node is
/// created or removed and the text is not sent again, so the Renderer keeps its value.
#[test]
fn fr5_obscured_toggle_keeps_the_node() {
    let on = mutable_state_of(true);
    let mut host = ComposeHost::with_content(move || Obscurable(on));
    let first = host.rebuild().expect("the first frame encodes").to_vec();
    let node = text_field_node(&decode_batch(&first).expect("the first frame decodes"));

    on.set(false);
    let cleared = host
        .render_frame(1)
        .expect("the second frame encodes")
        .to_vec();
    let cleared = decode_batch(&cleared).expect("the second frame decodes");
    assert!(
        !creates_or_removes(&cleared),
        "unmasking recreated a node: {cleared:?}"
    );
    assert!(
        !cleared
            .iter()
            .any(|mutation| matches!(mutation, Mutation::SetText { .. })),
        "unmasking sent the text again: {cleared:?}"
    );
    assert_eq!(
        field_records(&cleared),
        vec![(node, PropertyKind::TextFieldObscured, None)]
    );

    on.set(true);
    let back = host
        .render_frame(2)
        .expect("the third frame encodes")
        .to_vec();
    let back = decode_batch(&back).expect("the third frame decodes");
    assert!(
        !creates_or_removes(&back),
        "masking recreated a node: {back:?}"
    );
    assert_eq!(
        field_records(&back),
        vec![(node, PropertyKind::TextFieldObscured, Some(1))]
    );
}

/// The checked-in vector carries a masked field.
#[test]
fn fr5_obscured_matches_the_protocol_vector() {
    let vector = decode_batch(MUTATIONS).expect("the mutation vector decodes");
    assert!(vector.contains(&Mutation::Create {
        node_id: 28,
        widget: WidgetKind::TextField,
    }));
    assert!(vector.contains(&Mutation::SetProp {
        node_id: 28,
        property: PropertyKind::TextFieldObscured,
        value: PropertyValue::Bool(true),
    }));
}

#[Composable]
fn Keyboarded(count: MutableState<i32>) {
    let _ = count.get();
    TextField!("", |_| {}, input_kind = KIND.with(Cell::get));
}

fn input_kind_records(kind: TextInputKind) -> Vec<(u32, PropertyKind, Option<i64>)> {
    KIND.with(|cell| cell.set(kind));
    let count = mutable_state_of(0);
    let mut host = ComposeHost::with_theme(
        move || Keyboarded(count),
        Theme::unified(DesignSystem::Material3),
    );
    let first = host.rebuild().expect("the first frame encodes").to_vec();
    let records = field_records(&decode_batch(&first).expect("the first frame decodes"));
    KIND.with(|cell| cell.set(TextInputKind::Text));
    records
}

/// The keyboard kind travels as property 256, its tag, and each tag is the one the
/// protocol names: 0 Text to 5 Uri.
#[test]
fn fr5_input_kind_tags_are_zero_to_five() {
    assert_eq!(PropertyKind::TextFieldInputKind as u16, 256);
    assert_eq!(
        PropertyKind::try_from(256),
        Ok(PropertyKind::TextFieldInputKind)
    );
    assert_eq!(
        PropertyKind::from_name("text_field_input_kind"),
        Ok(PropertyKind::TextFieldInputKind)
    );
    assert_eq!(TextInputKind::default(), TextInputKind::Text);
    for (kind, tag) in KINDS {
        assert_eq!(kind.wire(), tag, "{kind:?}");
        assert_eq!(TextInputKind::from_wire(tag), kind, "{tag}");
    }
}

/// Every kind but `Text` is written on the field as its tag; `Text` is the default and is
/// not written.
#[test]
fn fr5_input_kind_emits_property_256() {
    assert_eq!(input_kind_records(TextInputKind::Text), vec![]);
    for (kind, tag) in KINDS.into_iter().skip(1) {
        let records = input_kind_records(kind);
        assert_eq!(records.len(), 1, "{kind:?}: {records:?}");
        assert_eq!(
            (records[0].1, records[0].2),
            (PropertyKind::TextFieldInputKind, Some(i64::from(tag))),
            "{kind:?}"
        );
    }
}

/// A tag this side does not know is read as `Text`.
#[test]
fn fr5_input_kind_unknown_tag_is_text() {
    for tag in 6..=u8::MAX {
        assert_eq!(TextInputKind::from_wire(tag), TextInputKind::Text, "{tag}");
    }
}

/// The checked-in vector pins every tag from 0 to 5 on property 256.
#[test]
fn fr5_input_kind_matches_the_protocol_vector() {
    let vector = decode_batch(MUTATIONS).expect("the mutation vector decodes");
    for (_, tag) in KINDS {
        assert!(
            vector.contains(&Mutation::SetProp {
                node_id: 28,
                property: PropertyKind::TextFieldInputKind,
                value: PropertyValue::Integer(i64::from(tag)),
            }),
            "the vector lacks input kind {tag}"
        );
    }
}
