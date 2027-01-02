//! A standalone `Icon` drawn from an `IconRole`: the role travels on the same `Icon`
//! property a button and a navigation destination carry it on, so the Renderer draws the
//! design system's artwork for it with no asset registered.

use compose_rust::ComposeHost;
use compose_rust::protocol::{Mutation, PropertyValue, decode_batch};
use compose_rust::runtime::*;
use compose_rust::schema::{PropertyKind, WidgetKind};
use compose_rust::ui::*;

const ERROR: Paint = Paint::Role(ColorRole::Error);

#[Composable]
fn Icons() {
    Row!({
        RoleIcon!(IconRole::Warning, color = ERROR);
        RoleIcon!(IconRole::Search);
    });
}

/// What `RoleIcon` sends: an `Icon` node with the role's tag and the colour, and no asset.
#[test]
fn fr16_role_icon_sends_its_role_on_the_icon_property() {
    let mut host = ComposeHost::with_content(Icons);
    let batch = host.rebuild().expect("the first batch encodes").to_vec();
    let mutations = decode_batch(&batch).expect("the batch decodes");

    assert!(
        !mutations
            .iter()
            .any(|mutation| matches!(mutation, Mutation::RegisterAsset { .. })),
        "a role needs no asset: {mutations:?}"
    );

    let icons: Vec<u32> = mutations
        .iter()
        .filter_map(|mutation| match mutation {
            Mutation::Create {
                node_id,
                widget: WidgetKind::Icon,
            } => Some(*node_id),
            _ => None,
        })
        .collect();
    assert_eq!(icons.len(), 2, "{mutations:?}");
    let props_of = |id: u32| -> Vec<(PropertyKind, PropertyValue)> {
        mutations
            .iter()
            .filter_map(|mutation| match mutation {
                Mutation::SetProp {
                    node_id,
                    property,
                    value,
                } if *node_id == id => Some((*property, value.clone())),
                _ => None,
            })
            .collect()
    };

    let warning = props_of(icons[0]);
    assert!(
        warning.contains(&(
            PropertyKind::Icon,
            PropertyValue::Integer(i64::from(u16::from(IconRole::Warning)))
        )),
        "{warning:?}"
    );
    assert!(
        warning.contains(&(
            PropertyKind::Color,
            PropertyValue::Integer(ERROR.to_bits() as i64)
        )),
        "{warning:?}"
    );
    for props in [&warning, &props_of(icons[1])] {
        assert!(
            !props
                .iter()
                .any(|(kind, _)| matches!(kind, PropertyKind::Asset | PropertyKind::IconAsset)),
            "a role icon names no asset: {props:?}"
        );
    }

    let search = props_of(icons[1]);
    assert!(
        search.contains(&(
            PropertyKind::Icon,
            PropertyValue::Integer(i64::from(u16::from(IconRole::Search)))
        )),
        "{search:?}"
    );
}
