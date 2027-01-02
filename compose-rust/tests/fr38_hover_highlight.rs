//! The hover highlight colour role: its place among the roles, the value every design
//! system gives it, and a range background decoration that names it.
//!
//! What the Renderer draws it with is tested on its side under the same name.

use compose_rust::code::{CodeRange, Decoration, Decorations};
use compose_rust::protocol::{BatchEncoder, Mutation, PropertyValue, decode_batch};
use compose_rust::schema::{COLOR_ROLE_COUNT, ColorRole, ColorScheme, DesignSystem};
use compose_rust::tokens::{DESIGN_TOKENS, table};
use compose_rust::{DecorationKind, Paint, PropertyKind};

/// Role 46, after the diff roles, and in every design system and both schemes a colour
/// with some alpha and not all of it, so the text and the selection show through.
#[test]
fn fr38_hover_highlight_role_is_translucent() {
    assert_eq!(ColorRole::HoverHighlight as u16, 46);
    assert_eq!(COLOR_ROLE_COUNT, 48);
    assert_eq!(ColorRole::try_from(46), Ok(ColorRole::HoverHighlight));
    assert_eq!(DESIGN_TOKENS.len(), 7);
    for system in [
        DesignSystem::Material3,
        DesignSystem::Cupertino,
        DesignSystem::Fluent,
        DesignSystem::Gnome,
        DesignSystem::Breeze,
        DesignSystem::Deepin,
        DesignSystem::LiquidGlass,
    ] {
        for scheme in [ColorScheme::Light, ColorScheme::Dark] {
            let alpha = table(system)
                .color(ColorRole::HoverHighlight, scheme)
                .to_argb()
                >> 24;
            assert!(
                alpha > 0 && alpha < 0xff,
                "{system:?} {scheme:?}: the hover highlight has alpha {alpha:#04x}"
            );
        }
        // Every other role stays opaque, except the two stack frame highlights, which are
        // translucent for the same reason and are tested with their own requirement.
        for token in table(system).colors {
            if matches!(
                token.role,
                ColorRole::HoverHighlight
                    | ColorRole::StackFrameHighlight
                    | ColorRole::FocusedStackFrameHighlight
            ) {
                continue;
            }
            assert_eq!(
                token.light.to_argb() >> 24,
                0xff,
                "{system:?} {:?}",
                token.role
            );
            assert_eq!(
                token.dark.to_argb() >> 24,
                0xff,
                "{system:?} {:?}",
                token.role
            );
        }
    }
    // Fluent takes Code-OSS's own values.
    let fluent = table(DesignSystem::Fluent);
    assert_eq!(
        fluent
            .color(ColorRole::HoverHighlight, ColorScheme::Light)
            .to_argb(),
        0x26ad_d6ff
    );
    assert_eq!(
        fluent
            .color(ColorRole::HoverHighlight, ColorScheme::Dark)
            .to_argb(),
        0x4026_4f78
    );
}

/// A range background in the role is written with the role's tag and reads back as it
/// was, alone and inside a batch, and the role travels as a `Paint` like any other.
#[test]
fn fr38_a_range_background_in_the_hover_highlight_round_trips() {
    let range =
        Decoration::range_background(2, CodeRange::of(4, 3, 4, 11), ColorRole::HoverHighlight);
    assert_eq!(range.kind, DecorationKind::RangeBackground);
    assert_eq!(range.color, Some(ColorRole::HoverHighlight));
    let list = Decorations::new([range.clone()]);
    let record = list.as_bytes();
    assert_eq!(u16::from_le_bytes([record[8], record[9]]), 46);
    assert_eq!(list.decorations(), vec![range]);

    let mut encoder = BatchEncoder::default();
    encoder
        .encode(&Mutation::SetProp {
            node_id: 5,
            property: PropertyKind::Decorations,
            value: PropertyValue::Bytes(list.as_bytes()),
        })
        .unwrap();
    let batch = encoder.finish().unwrap().to_vec();
    assert_eq!(
        decode_batch(&batch).unwrap(),
        vec![Mutation::SetProp {
            node_id: 5,
            property: PropertyKind::Decorations,
            value: PropertyValue::Bytes(list.as_bytes()),
        }]
    );

    let paint = Paint::Role(ColorRole::HoverHighlight);
    assert_eq!(Paint::from_bits(paint.to_bits()), Some(paint));
}
