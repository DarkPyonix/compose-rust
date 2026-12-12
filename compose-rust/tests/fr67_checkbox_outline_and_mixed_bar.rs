//! A `Checkbox` can name the width of its border, whether a mixed box is filled, and the
//! shape of the bar a mixed box draws. Each is sent only when it was given, so a checkbox
//! that gives none reaches the Renderer exactly as it did before, and one that stops giving
//! them sends a removal for each.

mod support;

use compose_rust::ComposeHost;
use compose_rust::protocol::{HostEvent, Mutation, PropertyValue, decode_batch};
use compose_rust::runtime::*;
use compose_rust::schema::{EventPayload, PropertyKind};
use compose_rust::ui::*;
use support::Tree;

const INK: Paint = Paint::Literal(Color::rgb(0x1c1b19));

/// One `SetProp` record, owned, so it outlives the batch it was read from.
#[derive(Debug, PartialEq)]
enum Sent {
    Float(f32),
    Bool(bool),
    Bytes(Vec<u8>),
    Removed,
    Other(String),
}

/// The records `batch` writes for `property`.
fn records(batch: &[u8], property: PropertyKind) -> Vec<Sent> {
    decode_batch(batch)
        .expect("the batch decodes")
        .iter()
        .filter_map(|mutation| match mutation {
            Mutation::SetProp {
                property: written,
                value,
                ..
            } if *written == property => Some(match value {
                PropertyValue::Float(value) => Sent::Float(*value),
                PropertyValue::Bool(value) => Sent::Bool(*value),
                PropertyValue::Bytes(bytes) => Sent::Bytes(bytes.to_vec()),
                PropertyValue::None => Sent::Removed,
                other => Sent::Other(format!("{other:?}")),
            }),
            _ => None,
        })
        .collect()
}

/// The 12 bytes a mixed bar travels as: thickness, inset and radius, each an f32's bits,
/// little-endian.
fn bar_bytes(thickness: f32, inset: f32, radius: f32) -> Vec<u8> {
    let mut bytes = thickness.to_bits().to_le_bytes().to_vec();
    bytes.extend_from_slice(&inset.to_bits().to_le_bytes());
    bytes.extend_from_slice(&radius.to_bits().to_le_bytes());
    bytes
}

#[Composable]
fn Plain() {
    Column!({
        Checkbox!(true, |_| {});
        Checkbox!(
            false,
            |_| {},
            indeterminate = true,
            container_color = INK,
            outline_color = INK,
            size = 18.0
        );
    });
}

/// A checkbox that gives none of the three writes none of the properties, whatever else
/// it gives.
#[test]
fn fr67_checkbox_sends_no_outline_width_or_mixed_shape_unless_given() {
    let mut host = ComposeHost::with_content(Plain);
    let batch = host.rebuild().expect("the first batch encodes").to_vec();
    assert_eq!(records(&batch, PropertyKind::OutlineWidth), []);
    assert_eq!(records(&batch, PropertyKind::MixedFill), []);
    assert_eq!(records(&batch, PropertyKind::MixedBar), []);
}

#[Composable]
fn Given() {
    let given = remember(|| mutable_state_of(true));
    Column!({
        let drop = given;
        Row!(on_click = Some(move || drop.set(false)), {
            Text!("drop");
        });
        let on = given.get();
        Checkbox!(
            false,
            |_| {},
            indeterminate = true,
            container_color = INK,
            outline_color = INK,
            size = 18.0,
            outline_width = on.then_some(1.5_f32),
            mixed_fill = on.then_some(false),
            mixed_bar = on.then_some((2.0_f32, 3.0_f32, 1.0_f32)),
        );
    });
}

/// The width is property 276 as its f32, the fill is property 277 as a boolean, and the
/// bar is property 278 as three f32s' bits. Taking them away sends one removal each.
#[test]
fn fr67_checkbox_outline_width_and_mixed_shape_travel_with_their_bytes() {
    assert_eq!(PropertyKind::OutlineWidth as u16, 276);
    assert_eq!(PropertyKind::MixedFill as u16, 277);
    assert_eq!(PropertyKind::MixedBar as u16, 278);
    assert_eq!(PropertyKind::try_from(276), Ok(PropertyKind::OutlineWidth));
    assert_eq!(PropertyKind::try_from(277), Ok(PropertyKind::MixedFill));
    assert_eq!(PropertyKind::try_from(278), Ok(PropertyKind::MixedBar));
    assert_eq!(
        PropertyKind::from_name("outline_width"),
        Ok(PropertyKind::OutlineWidth)
    );
    assert_eq!(
        PropertyKind::from_name("mixed_fill"),
        Ok(PropertyKind::MixedFill)
    );
    assert_eq!(
        PropertyKind::from_name("mixed_bar"),
        Ok(PropertyKind::MixedBar)
    );

    let mut host = ComposeHost::with_content(Given);
    let mut tree = Tree::default();
    let first = host.rebuild().expect("the first batch encodes").to_vec();
    tree.apply(&first);
    assert_eq!(
        records(&first, PropertyKind::OutlineWidth),
        [Sent::Float(1.5)]
    );
    assert_eq!(
        records(&first, PropertyKind::MixedFill),
        [Sent::Bool(false)]
    );
    assert_eq!(
        records(&first, PropertyKind::MixedBar),
        [Sent::Bytes(bar_bytes(2.0, 3.0, 1.0))]
    );

    let (node_id, handler_id) = tree.handled("Row", PropertyKind::OnClick)[0];
    let (batch, _) = host
        .dispatch(HostEvent::new(node_id, handler_id, EventPayload::Clicked))
        .expect("the click is accepted");
    let mut batches = vec![batch.to_vec()];
    batches.push(host.render_frame(0).expect("the frame encodes").to_vec());
    let mut removed = Vec::new();
    for batch in &batches {
        tree.apply(batch);
        removed.extend(records(batch, PropertyKind::OutlineWidth));
        removed.extend(records(batch, PropertyKind::MixedFill));
        removed.extend(records(batch, PropertyKind::MixedBar));
    }
    assert_eq!(removed, [Sent::Removed, Sent::Removed, Sent::Removed]);
}
