//! Animations written with compose-rust's own API: `animate_*_as_state` and
//! `Modifier.graphics_layer`. The Renderer plays them; the Host sends one record and is not
//! involved again.

mod support;

use compose_rust::protocol::{Mutation, decode_batch};
use compose_rust::runtime::*;
use compose_rust::schema::Modifier as Wire;
use compose_rust::schema::WidgetKind;
use compose_rust::ui::*;
use compose_rust::{
    AnimatedProperty, AnimationSpec, ComposeHost, GraphicsLayer, KeyframeValue,
    animate_color_as_state, animate_float_as_state, animate_offset_as_state, entrance, transition,
};
use std::cell::Cell;
use support::Tree;

thread_local! {
    /// Per test thread: the tests in this file run in parallel, and a count shared between
    /// them would see the other test's compositions.
    static COMPOSED: Cell<usize> = const { Cell::new(0) };
}

#[Composable]
fn Fading(faded: MutableState<bool>) {
    COMPOSED.with(|composed| composed.set(composed.get() + 1));
    let target = if faded.get() { 0.0 } else { 1.0 };
    Box!(
        modifier = Modifier
            .size(40.0, 40.0)
            .animated_alpha(animate_float_as_state(target, AnimationSpec::STANDARD)),
        {}
    );
}

fn owned(batch: &[u8]) -> Vec<Mutation<'static>> {
    // Leaked: a test keeps a few small batches past the call that produced them.
    let bytes: &'static [u8] = std::boxed::Box::leak(batch.to_vec().into_boxed_slice());
    decode_batch(bytes).expect("the batch decodes")
}

fn node_of(mutations: &[Mutation<'_>], widget: WidgetKind) -> u32 {
    mutations
        .iter()
        .find_map(|mutation| match mutation {
            Mutation::Create {
                node_id,
                widget: kind,
            } if *kind == widget => Some(*node_id),
            _ => None,
        })
        .unwrap_or_else(|| panic!("no {widget:?} was created"))
}

fn start(
    content: impl Fn() + Send + Sync + 'static,
) -> (ComposeHost, Tree, Vec<Mutation<'static>>) {
    let mut host = ComposeHost::with_content(content);
    let mut tree = Tree::default();
    let batch = host.rebuild().expect("the first batch encodes").to_vec();
    tree.apply(&batch);
    (host, tree, owned(&batch))
}

/// A change of target is one batch holding the new underlying value and one transition,
/// the same `StartAnimation` a Host would write by hand for the same change.
#[test]
fn fr41_compose_api_emits_the_same_records() {
    let faded = mutable_state_of(false);
    let state = faded;
    let (mut host, mut tree, first) = start(move || Fading(state));
    assert!(
        !first
            .iter()
            .any(|mutation| matches!(mutation, Mutation::StartAnimation(_))),
        "the first value is where the node starts, not a change to animate"
    );
    let boxed = node_of(&first, WidgetKind::Box);

    faded.set(true);
    let batch = host
        .render_frame(16_666_667)
        .expect("the frame encodes")
        .to_vec();
    tree.apply(&batch);
    let changed = owned(&batch);
    let started: Vec<_> = changed
        .iter()
        .filter_map(|mutation| match mutation {
            Mutation::StartAnimation(animation) => Some(animation.clone()),
            _ => None,
        })
        .collect();
    assert_eq!(started.len(), 1, "one transition: {changed:?}");
    let expected = transition(
        boxed,
        started[0].animation_id,
        AnimatedProperty::Alpha,
        KeyframeValue::Alpha(1.0),
        KeyframeValue::Alpha(0.0),
        AnimationSpec::STANDARD,
    );
    assert_eq!(started[0], expected);
    assert!(
        changed.iter().any(|mutation| matches!(
            mutation,
            Mutation::SetModifier { node_id, modifier: Wire::Alpha(value), .. }
                if *node_id == boxed && *value == 0.0
        )),
        "the underlying value is the target: {changed:?}"
    );
    assert!(
        changed.iter().all(|mutation| matches!(
            mutation,
            Mutation::StartAnimation(_) | Mutation::SetModifier { .. }
        )),
        "nothing else goes out: {changed:?}"
    );
}

/// Every later value of an `animate_*_as_state` starts from the one before it: the first
/// keyframe holds the previous value and is marked from what is presented, so with nothing
/// playing the Renderer starts there, and a change mid-way carries on from the screen. The
/// node's underlying value is already the new target, so it cannot be where it starts.
#[test]
fn fr41_4_animate_as_state_starts_from_the_previous_value() {
    let faded = mutable_state_of(false);
    let state = faded;
    let (mut host, _, first) = start(move || Fading(state));
    let boxed = node_of(&first, WidgetKind::Box);
    let started = |changed: &[Mutation<'static>]| -> Vec<_> {
        changed
            .iter()
            .filter_map(|mutation| match mutation {
                Mutation::StartAnimation(animation) if animation.node_id == boxed => {
                    Some(animation.clone())
                }
                _ => None,
            })
            .collect()
    };

    faded.set(true);
    let changed = owned(host.render_frame(16_666_667).expect("the frame encodes"));
    let out = started(&changed);
    assert_eq!(out.len(), 1, "{changed:?}");
    assert!(out[0].keyframes[0].from_presented);
    assert_eq!(
        out[0].keyframes[0].value,
        KeyframeValue::Alpha(1.0),
        "from the first value"
    );
    assert_eq!(out[0].keyframes[1].value, KeyframeValue::Alpha(0.0));

    faded.set(false);
    let changed = owned(host.render_frame(33_333_333).expect("the frame encodes"));
    let back = started(&changed);
    assert_eq!(back.len(), 1, "{changed:?}");
    assert_eq!(
        back[0].keyframes[0].value,
        KeyframeValue::Alpha(0.0),
        "from the second value"
    );
    assert_eq!(back[0].keyframes[1].value, KeyframeValue::Alpha(1.0));
}

/// While the Renderer plays it, nothing is composed again and no frame carries anything:
/// a transition is one batch, and none follow it.
#[test]
fn fr41_compose_api_animation_does_not_recompose() {
    let faded = mutable_state_of(false);
    let state = faded;
    let (mut host, mut tree, _) = start(move || Fading(state));
    faded.set(true);
    let batch = host
        .render_frame(16_666_667)
        .expect("the frame encodes")
        .to_vec();
    tree.apply(&batch);
    let composed = COMPOSED.with(Cell::get);
    for frame in 2..=61_u64 {
        let batch = owned(
            host.render_frame(frame * 16_666_667)
                .expect("the frame encodes"),
        );
        assert!(batch.is_empty(), "frame {frame} carried {batch:?}");
    }
    assert_eq!(
        composed,
        COMPOSED.with(Cell::get),
        "the composable was composed again while the Renderer played"
    );
}

#[Composable]
fn Turned() {
    Box!(
        modifier = Modifier.size(40.0, 40.0).graphics_layer(GraphicsLayer {
            rotation_z: 90.0,
            scale_x: 2.0,
            scale_y: 3.0,
            translation_x: 5.0,
            translation_y: -1.0,
            transform_origin: (0.0, 1.0),
            alpha: 0.25,
        }),
        {}
    );
}

/// A graphics layer goes out as the transform and the opacity it describes: scaled, then
/// turned about its origin, then moved, and faded as one group.
#[test]
fn fr41_compose_api_graphics_layer_is_a_transform_and_an_alpha() {
    let (_, _, first) = start(Turned);
    let boxed = node_of(&first, WidgetKind::Box);
    let modifiers: Vec<_> = first
        .iter()
        .filter_map(|mutation| match mutation {
            Mutation::SetModifier {
                node_id, modifier, ..
            } if *node_id == boxed => Some(modifier.clone()),
            _ => None,
        })
        .collect();
    let Some(Wire::Transform {
        a,
        b,
        c,
        d,
        e,
        f,
        origin_x,
        origin_y,
    }) = modifiers
        .iter()
        .find(|modifier| matches!(modifier, Wire::Transform { .. }))
        .cloned()
    else {
        panic!("no Transform in {modifiers:?}");
    };
    for (value, expected) in [(a, 0.0), (b, 2.0), (c, -3.0), (d, 0.0), (e, 5.0), (f, -1.0)] {
        assert!((value - expected).abs() < 1e-5, "{value} != {expected}");
    }
    assert_eq!((origin_x, origin_y), (0.0, 1.0));
    assert!(modifiers.contains(&Wire::Alpha(0.25)), "{modifiers:?}");
}

#[Composable]
fn Moving(moved: MutableState<bool>) {
    let (offset, colour) = if moved.get() {
        ((24.0, 8.0), Paint::Role(ColorRole::Primary))
    } else {
        ((0.0, 0.0), Paint::Role(ColorRole::Surface))
    };
    Box!(
        modifier = Modifier
            .size(40.0, 40.0)
            .animated_offset(animate_offset_as_state(offset, AnimationSpec::STANDARD))
            .animated_background(animate_color_as_state(colour, AnimationSpec::STANDARD)),
        {}
    );
}

/// A translation and a background are animated the same way: one transition each, to
/// the new target, and the target is the node's underlying value.
#[test]
fn fr41_compose_api_offset_and_colour_are_one_transition_each() {
    let moved = mutable_state_of(false);
    let state = moved;
    let (mut host, _, first) = start(move || Moving(state));
    let boxed = node_of(&first, WidgetKind::Box);
    moved.set(true);
    let changed = owned(host.render_frame(16_666_667).expect("the frame encodes"));
    let properties: Vec<_> = changed
        .iter()
        .filter_map(|mutation| match mutation {
            Mutation::StartAnimation(animation) if animation.node_id == boxed => {
                Some(animation.property)
            }
            _ => None,
        })
        .collect();
    assert_eq!(properties.len(), 2, "{changed:?}");
    assert!(properties.contains(&AnimatedProperty::Transform));
    assert!(properties.contains(&AnimatedProperty::Background));
    assert!(
        changed.iter().any(|mutation| matches!(
            mutation,
            Mutation::SetModifier {
                modifier: Wire::Background(Paint::Role(ColorRole::Primary)),
                ..
            }
        )),
        "{changed:?}"
    );
}

/// A 3D matrix is written with the same authoring API as every other value: a transition to
/// a `Matrix3D` keyframe on the `Transform3D` property, here along a spring. The record
/// carries no origin of its own (the node's `Transform3D` modifier has it), starts from what
/// is presented, and travels as the bytes the Renderer reads.
#[test]
fn fr41_compose_api_animates_a_3d_matrix() {
    use compose_rust::protocol::BatchEncoder;
    use compose_rust::{Timing, spring_settle_ms};
    let (sin, cos) = 45.0_f32.to_radians().sin_cos();
    // `rotateY(45deg)`, column-major.
    let turned = [
        cos, 0.0, -sin, 0.0, //
        0.0, 1.0, 0.0, 0.0, //
        sin, 0.0, cos, 0.0, //
        0.0, 0.0, 0.0, 1.0,
    ];
    let spec = AnimationSpec::spring(400.0, 0.75);
    let animation = transition(
        7,
        3,
        AnimatedProperty::Transform3D,
        KeyframeValue::Matrix3D([
            1.0, 0.0, 0.0, 0.0, //
            0.0, 1.0, 0.0, 0.0, //
            0.0, 0.0, 1.0, 0.0, //
            0.0, 0.0, 0.0, 1.0,
        ]),
        KeyframeValue::Matrix3D(turned),
        spec,
    );
    assert_eq!(animation.property, AnimatedProperty::Transform3D);
    assert_eq!((animation.origin_x, animation.origin_y), (0.0, 0.0));
    assert_eq!(animation.interpolation, None);
    assert_eq!(animation.duration_ms, spring_settle_ms(400.0, 0.75));
    assert_eq!(animation.keyframes.len(), 2);
    assert!(animation.keyframes[0].from_presented);
    assert_eq!(
        animation.keyframes[0].timing,
        Timing::Spring {
            stiffness: 400.0,
            damping_ratio: 0.75
        }
    );
    assert_eq!(
        animation.keyframes[1].value,
        KeyframeValue::Matrix3D(turned)
    );

    let record = Mutation::StartAnimation(animation);
    let mut encoder = BatchEncoder::default();
    encoder.encode(&record).expect("the record encodes");
    let bytes = encoder.finish().expect("the batch encodes").to_vec();
    assert_eq!(decode_batch(&bytes), Ok(vec![record]));
}

#[Composable]
fn Appearing(shown: MutableState<bool>, ticks: MutableState<u32>) {
    // Read only so that changing it composes this again with the same values.
    let _ = ticks.get();
    let target = if shown.get() { 1.0 } else { 0.5 };
    Box!(
        modifier = Modifier
            .size(40.0, 40.0)
            .animated_alpha(animate_float_as_state(target, AnimationSpec::STANDARD).initial(0.0)),
        {}
    );
}

fn started(mutations: &[Mutation<'static>]) -> Vec<compose_rust::schema::Animation<'static>> {
    mutations
        .iter()
        .filter_map(|mutation| match mutation {
            Mutation::StartAnimation(animation) => Some(animation.clone()),
            _ => None,
        })
        .collect()
}

/// A node created with an initial value carries its target as the underlying value and
/// one entrance in the batch that creates it: from the initial value, not from what is
/// presented, held backwards, starting on the first frame that draws it.
#[test]
fn fr41_compose_api_initial_value_starts_in_the_creating_batch() {
    use compose_rust::schema::FillMode;
    let (shown, ticks) = (mutable_state_of(true), mutable_state_of(0_u32));
    let (_, _, first) = start(move || Appearing(shown, ticks));
    let boxed = node_of(&first, WidgetKind::Box);
    let entrances = started(&first);
    assert_eq!(entrances.len(), 1, "one entrance: {first:?}");
    let animation = &entrances[0];
    assert_eq!(animation.node_id, boxed);
    assert_eq!(animation.property, AnimatedProperty::Alpha);
    assert_eq!(animation.fill, FillMode::Backwards);
    assert_eq!(animation.start_time_nanos, 0);
    assert_eq!(animation.slot, 0);
    assert_eq!(animation.keyframes.len(), 2);
    assert!(!animation.keyframes[0].from_presented);
    assert_eq!(animation.keyframes[0].value, KeyframeValue::Alpha(0.0));
    assert_eq!(animation.keyframes[1].value, KeyframeValue::Alpha(1.0));
    let expected = entrance(
        boxed,
        animation.animation_id,
        AnimatedProperty::Alpha,
        KeyframeValue::Alpha(0.0),
        KeyframeValue::Alpha(1.0),
        AnimationSpec::STANDARD,
    );
    assert_eq!(*animation, expected);
    assert!(
        first.iter().any(|mutation| matches!(
            mutation,
            Mutation::SetModifier { node_id, modifier: Wire::Alpha(value), .. }
                if *node_id == boxed && *value == 1.0
        )),
        "the underlying value is the target: {first:?}"
    );
}

/// The entrance plays once, for the node that was created. Composing it again sends
/// nothing, and a new target is the same single transition from what is presented that a
/// value without an initial one gets.
#[test]
fn fr41_initial_value_applies_only_when_the_node_is_created() {
    let (shown, ticks) = (mutable_state_of(true), mutable_state_of(0_u32));
    let (mut host, mut tree, first) = start(move || Appearing(shown, ticks));
    let boxed = node_of(&first, WidgetKind::Box);
    assert_eq!(started(&first).len(), 1);

    ticks.set(1);
    let batch = host
        .render_frame(16_666_667)
        .expect("the frame encodes")
        .to_vec();
    tree.apply(&batch);
    let again = owned(&batch);
    assert!(
        again.is_empty(),
        "composed again, nothing goes out: {again:?}"
    );

    shown.set(false);
    let batch = host
        .render_frame(2 * 16_666_667)
        .expect("the frame encodes")
        .to_vec();
    tree.apply(&batch);
    let changed = owned(&batch);
    let transitions = started(&changed);
    assert_eq!(transitions.len(), 1, "one transition: {changed:?}");
    let expected = transition(
        boxed,
        transitions[0].animation_id,
        AnimatedProperty::Alpha,
        KeyframeValue::Alpha(1.0),
        KeyframeValue::Alpha(0.5),
        AnimationSpec::STANDARD,
    );
    assert_eq!(transitions[0], expected);
    assert!(transitions[0].keyframes[0].from_presented);
}

#[Composable]
fn Plain(animated: bool) {
    let modifier = Modifier.size(40.0, 40.0);
    let modifier = if animated {
        modifier.animated_alpha(animate_float_as_state(0.5, AnimationSpec::STANDARD))
    } else {
        modifier.alpha(0.5)
    };
    Box!(modifier = modifier, {});
}

/// Without an initial value the first value is still only where the node starts: the
/// creating batch is byte for byte the one a plain opacity writes, with no animation in it.
#[test]
fn fr41_without_an_initial_value_nothing_changes() {
    let first_batch = |animated: bool| {
        let mut host = ComposeHost::with_content(move || Plain(animated));
        host.rebuild().expect("the first batch encodes").to_vec()
    };
    let animated = first_batch(true);
    let plain = first_batch(false);
    assert!(started(&owned(&animated)).is_empty());
    assert_eq!(animated, plain, "the same bytes as a plain opacity");
}
