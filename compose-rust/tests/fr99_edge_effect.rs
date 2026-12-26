//! Whether a scroll container shows the design system's edge effect.
//!
//! The effect is the Renderer's and the design system's. The Host sends one property, and
//! only to turn it off: a container that says nothing shows the effect its design system has.

use compose_rust::ComposeHost;
use compose_rust::protocol::{Mutation, PropertyValue, decode_batch};
use compose_rust::runtime::*;
use compose_rust::schema::{DesignSystem, PropertyKind, Theme, WidgetKind};
use compose_rust::ui::*;
use std::cell::Cell;

thread_local! {
    static CHOICE: Cell<EdgeEffect> = const { Cell::new(EdgeEffect::Auto) };
}

#[Composable]
fn Lists() {
    ScrollRow!(edge_effect = CHOICE.with(Cell::get), {
        Box!(modifier = Modifier.width(390.0), {});
    });
    ScrollColumn!(edge_effect = CHOICE.with(Cell::get), {
        Text!("one");
    });
    LazyColumn!(
        edge_effect = CHOICE.with(Cell::get),
        content = move |list| {
            list.items(3, |index| {
                Text!(format!("row {index}"));
            });
        }
    );
}

/// The `EdgeEffect` records the first frame wrote, with the widget of each node, after the
/// frame went through the wire encoding and back.
fn edge_effect_records(choice: EdgeEffect) -> Vec<(WidgetKind, i64)> {
    CHOICE.with(|cell| cell.set(choice));
    let mut host = ComposeHost::with_theme(Lists, Theme::unified(DesignSystem::Cupertino));
    let batch = host.rebuild().expect("the first frame encodes").to_vec();
    let mutations = decode_batch(&batch).expect("the first frame decodes");
    let widget_of = |id: u32| {
        mutations
            .iter()
            .find_map(|mutation| match mutation {
                Mutation::Create { node_id, widget } if *node_id == id => Some(*widget),
                _ => None,
            })
            .expect("every property is written on a node the frame created")
    };
    let records = mutations
        .iter()
        .filter_map(|mutation| match mutation {
            Mutation::SetProp {
                node_id,
                property: PropertyKind::EdgeEffect,
                value,
            } => match value {
                PropertyValue::Integer(tag) => Some((widget_of(*node_id), *tag)),
                other => panic!("the edge effect travels as an integer tag, not {other:?}"),
            },
            _ => None,
        })
        .collect();
    CHOICE.with(|cell| cell.set(EdgeEffect::Auto));
    records
}

/// `Auto` is not sent and `None` travels as tag 1 of property 279, on every container
/// that scrolls.
#[test]
fn fr99_edge_effect_is_sent_only_when_set() {
    assert_eq!(PropertyKind::EdgeEffect as u16, 279);
    assert_eq!(u16::from(EdgeEffect::Auto), 0);
    assert_eq!(u16::from(EdgeEffect::None), 1);

    assert_eq!(
        edge_effect_records(EdgeEffect::Auto),
        Vec::<(WidgetKind, i64)>::new(),
        "the design system's effect is the default, and the default is not sent"
    );
    assert_eq!(
        edge_effect_records(EdgeEffect::None),
        vec![
            (WidgetKind::ScrollRow, 1),
            (WidgetKind::ScrollColumn, 1),
            (WidgetKind::LazyColumn, 1),
        ],
    );
    assert_eq!(EdgeEffect::try_from(1), Ok(EdgeEffect::None));
    assert_eq!(EdgeEffect::try_from(0), Err(()));
}
