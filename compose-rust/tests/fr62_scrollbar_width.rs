//! How a scroll container draws its scrollbar.
//!
//! The Host sends one property on the scroll container when the application asks for a
//! thin bar or for none. The bar itself, its thickness, colour and fading, is the
//! Renderer's, taken from the design system.

use compose_rust::ComposeHost;
use compose_rust::protocol::{Mutation, PropertyValue, decode_batch};
use compose_rust::runtime::*;
use compose_rust::schema::{DesignSystem, PropertyKind, Theme, WidgetKind};
use compose_rust::ui::*;
use std::cell::Cell;

thread_local! {
    static CHOICE: Cell<ScrollbarWidth> = const { Cell::new(ScrollbarWidth::Auto) };
}

#[Composable]
fn Strips() {
    ScrollRow!(scrollbar = CHOICE.with(Cell::get), {
        Box!(modifier = Modifier.width(390.0), {});
    });
    ScrollColumn!(scrollbar = CHOICE.with(Cell::get), {
        Text!("one");
    });
}

/// The `ScrollbarWidth` records the first frame wrote, with the widget of each node, after
/// the frame went through the wire encoding and back.
fn scrollbar_records(choice: ScrollbarWidth) -> Vec<(WidgetKind, i64)> {
    CHOICE.with(|cell| cell.set(choice));
    let mut host = ComposeHost::with_theme(Strips, Theme::unified(DesignSystem::Material3));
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
                property: PropertyKind::ScrollbarWidth,
                value,
            } => match value {
                PropertyValue::Integer(tag) => Some((widget_of(*node_id), *tag)),
                other => panic!("the scrollbar width travels as an integer tag, not {other:?}"),
            },
            _ => None,
        })
        .collect();
    CHOICE.with(|cell| cell.set(ScrollbarWidth::Auto));
    records
}

/// `Auto` is not sent, `Thin` travels as tag 1 and `None` as tag 2 of property 273, on
/// both scroll containers.
#[test]
fn fr62_scrollbar_width_round_trips() {
    assert_eq!(PropertyKind::ScrollbarWidth as u16, 273);
    assert_eq!(u16::from(ScrollbarWidth::Auto), 0);
    assert_eq!(u16::from(ScrollbarWidth::Thin), 1);
    assert_eq!(u16::from(ScrollbarWidth::None), 2);

    assert_eq!(
        scrollbar_records(ScrollbarWidth::Auto),
        Vec::<(WidgetKind, i64)>::new(),
        "the design system's bar is the default, and the default is not sent"
    );
    assert_eq!(
        scrollbar_records(ScrollbarWidth::Thin),
        vec![(WidgetKind::ScrollRow, 1), (WidgetKind::ScrollColumn, 1)],
    );
    assert_eq!(
        scrollbar_records(ScrollbarWidth::None),
        vec![(WidgetKind::ScrollRow, 2), (WidgetKind::ScrollColumn, 2)],
    );
    assert_eq!(ScrollbarWidth::try_from(2), Ok(ScrollbarWidth::None));
    assert_eq!(ScrollbarWidth::try_from(0), Err(()));
}
