//! The debugger's stack frame colour roles: their place among the roles, the value every
//! design system gives them, and a line background decoration that names them.
//!
//! What the Renderer draws them with is tested on its side under the same names.

use compose_rust::code::{Decoration, Decorations};
use compose_rust::protocol::{BatchEncoder, Mutation, PropertyValue, decode_batch};
use compose_rust::schema::{COLOR_ROLE_COUNT, ColorRole, ColorScheme, DesignSystem};
use compose_rust::tokens::table;
use compose_rust::{DecorationKind, Paint, PropertyKind};

const SYSTEMS: [DesignSystem; 7] = [
    DesignSystem::Material3,
    DesignSystem::Cupertino,
    DesignSystem::Fluent,
    DesignSystem::Gnome,
    DesignSystem::Breeze,
    DesignSystem::Deepin,
    DesignSystem::LiquidGlass,
];

/// Code-OSS's defaults, as ARGB: (role, tag, light, dark).
const ROLES: [(ColorRole, u16, u32, u32); 2] = [
    (ColorRole::StackFrameHighlight, 47, 0x33ff_ff66, 0x33ff_ff00),
    (
        ColorRole::FocusedStackFrameHighlight,
        48,
        0x73ce_e7ce,
        0x4d7a_bd7a,
    ),
];

/// Roles 47 and 48 after the hover highlight, each with a translucent value in every
/// design system and both schemes, and each round tripping on the wire: as a `Paint`, and
/// as the colour of a line background inside a batch.
#[test]
fn fr97_stack_frame_roles_round_trip() {
    assert_eq!(COLOR_ROLE_COUNT, 48);
    for (role, tag, light, dark) in ROLES {
        assert_eq!(role as u16, tag);
        assert_eq!(ColorRole::try_from(tag), Ok(role));

        for system in SYSTEMS {
            let tokens = table(system);
            assert_eq!(
                tokens.color(role, ColorScheme::Light).to_argb(),
                light,
                "{system:?} light {role:?}"
            );
            assert_eq!(
                tokens.color(role, ColorScheme::Dark).to_argb(),
                dark,
                "{system:?} dark {role:?}"
            );
        }

        let paint = Paint::Role(role);
        assert_eq!(Paint::from_bits(paint.to_bits()), Some(paint));

        let line = Decoration::line_background(3, 7, 7, role);
        assert_eq!(line.kind, DecorationKind::LineBackground);
        assert_eq!(line.color, Some(role));
        let list = Decorations::new([line.clone()]);
        let record = list.as_bytes();
        assert_eq!(u16::from_le_bytes([record[8], record[9]]), tag);
        assert_eq!(list.decorations(), vec![line]);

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
    }
}
