//! Repeating keyframe animations written with `Modifier.keyframes`: one record when the node
//! first carries one, nothing while the Renderer plays it, a cancel when it is taken away,
//! and nothing at all while the platform asks for reduced motion.

mod support;

use compose_rust::protocol::{BatchEncoder, HostEvent, Mutation, decode_batch};
use compose_rust::runtime::*;
use compose_rust::schema::Modifier as Wire;
use compose_rust::schema::WidgetKind;
use compose_rust::ui::*;
use compose_rust::{
    AnimatedProperty, Animation, AnimationControl, AnimationEvents, ComposeHost, EventPayload,
    FillMode, Keyframe, KeyframeAnimation, KeyframeAt, KeyframeError, KeyframeValue, PlayState,
    PlaybackDirection, ReducedMotion, Repeat, StepPosition, Timing, TransformFunction,
};
use std::borrow::Cow;
use std::cell::Cell;
use support::Tree;

thread_local! {
    /// Per test thread: the tests in this file run in parallel, and a count shared between
    /// them would see the other tests' compositions.
    static COMPOSED: Cell<usize> = const { Cell::new(0) };
}

/// A breath: the scale goes from 1 to 1.05 and back over 2.4 s, for as long as it is there.
fn breathe() -> KeyframeAnimation {
    KeyframeAnimation::scale([(0.0, 1.0), (0.5, 1.05), (1.0, 1.0)])
        .expect("the offsets start at 0, end at 1 and never go back")
        .duration_ms(2400.0)
        .repeat(Repeat::Forever)
}

/// A blink whose first keyframe is not the node's own opacity, so the value reduced motion
/// shows can be told apart from it.
fn blink() -> KeyframeAnimation {
    KeyframeAnimation::alpha([(0.0, 0.4), (0.5, 1.0), (1.0, 0.4)])
        .expect("the offsets start at 0, end at 1 and never go back")
        .duration_ms(1200.0)
}

#[Composable]
fn Breathing() {
    COMPOSED.with(|composed| composed.set(composed.get() + 1));
    Box!(modifier = Modifier.size(40.0, 40.0).keyframes(breathe()), {
    });
}

#[Composable]
fn MaybeBreathing(animated: MutableState<bool>, shown: MutableState<bool>) {
    Column!({
        if shown.get() {
            let modifier = Modifier.size(40.0, 40.0);
            let modifier = if animated.get() {
                modifier.keyframes(breathe())
            } else {
                modifier
            };
            Box!(modifier = modifier, {});
        }
    });
}

#[Composable]
fn Blinking(shown: MutableState<bool>) {
    Column!({
        if shown.get() {
            Box!(
                modifier = Modifier.size(40.0, 40.0).alpha(0.9).keyframes(blink()),
                {}
            );
        }
    });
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

fn started(mutations: &[Mutation<'static>]) -> Vec<Animation<'static>> {
    mutations
        .iter()
        .filter_map(|mutation| match mutation {
            Mutation::StartAnimation(animation) => Some(animation.clone()),
            _ => None,
        })
        .collect()
}

fn controls(mutations: &[Mutation<'_>]) -> Vec<(u32, u32, AnimatedProperty, u8, AnimationControl)> {
    mutations
        .iter()
        .filter_map(|mutation| match mutation {
            Mutation::ControlAnimation {
                node_id,
                animation_id,
                property,
                slot,
                op,
                ..
            } => Some((*node_id, *animation_id, *property, *slot, *op)),
            _ => None,
        })
        .collect()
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

fn frame(host: &mut ComposeHost, tree: &mut Tree, number: u64) -> Vec<Mutation<'static>> {
    let batch = host
        .render_frame(number * 16_666_667)
        .expect("the frame encodes")
        .to_vec();
    tree.apply(&batch);
    owned(&batch)
}

fn reduced_motion(
    host: &mut ComposeHost,
    tree: &mut Tree,
    state: ReducedMotion,
) -> Vec<Mutation<'static>> {
    let (batch, _) = host
        .dispatch(HostEvent::new(
            0,
            0,
            EventPayload::ReducedMotionChanged(state),
        ))
        .expect("the report is taken");
    let batch = batch.to_vec();
    tree.apply(&batch);
    owned(&batch)
}

fn record_bytes(animation: Animation<'static>) -> Vec<u8> {
    let mut encoder = BatchEncoder::default();
    encoder
        .encode(&Mutation::StartAnimation(animation))
        .expect("the record encodes");
    encoder.finish().expect("the batch encodes").to_vec()
}

fn scale(value: f32) -> KeyframeValue {
    KeyframeValue::Transform(Cow::Owned(vec![TransformFunction::scale(value, value)]))
}

/// The breath is one `StartAnimation`, in the batch that first composes the node, and its
/// bytes are those of the record written out by hand: a transform in the first slot above
/// a transition's, played forever, about the middle, over the node's own transform, which
/// is the first keyframe's.
#[test]
fn fr41_4_keyframes_emit_one_start_record() {
    let (_, _, first) = start(Breathing);
    let boxed = node_of(&first, WidgetKind::Box);
    let started = started(&first);
    assert_eq!(started.len(), 1, "one record: {first:?}");

    let keyframe = |offset: f32, value: f32| Keyframe {
        offset,
        timing: Timing::Linear,
        from_presented: false,
        value: scale(value),
    };
    let expected = Animation {
        node_id: boxed,
        animation_id: 1,
        property: AnimatedProperty::Transform,
        slot: 1,
        direction: PlaybackDirection::Normal,
        fill: FillMode::None,
        play_state: PlayState::Running,
        interpolation: None,
        start_time_nanos: 0,
        delay_ms: 0.0,
        duration_ms: 2400.0,
        iterations: f32::INFINITY,
        origin_x: 0.5,
        origin_y: 0.5,
        events: AnimationEvents::NONE,
        keyframes: Cow::Owned(vec![
            keyframe(0.0, 1.0),
            keyframe(0.5, 1.05),
            keyframe(1.0, 1.0),
        ]),
    };
    assert_eq!(started[0], expected);
    assert_eq!(record_bytes(started[0].clone()), record_bytes(expected));

    let identity = Wire::Transform {
        a: 1.0,
        b: 0.0,
        c: 0.0,
        d: 1.0,
        e: 0.0,
        f: 0.0,
        origin_x: 0.5,
        origin_y: 0.5,
    };
    assert!(
        first.iter().any(|mutation| matches!(
            mutation,
            Mutation::SetModifier { node_id, modifier, .. }
                if *node_id == boxed && *modifier == identity
        )),
        "the node's own transform is the first keyframe's: {first:?}"
    );
}

/// Ten seconds of frames after the start carry nothing, and nothing is composed again: the
/// Renderer plays every iteration on its own clock.
#[test]
fn fr41_4_keyframes_play_without_batches() {
    let (mut host, mut tree, first) = start(Breathing);
    assert_eq!(started(&first).len(), 1);
    let composed = COMPOSED.with(Cell::get);
    for number in 1..=600_u64 {
        let batch = frame(&mut host, &mut tree, number);
        assert!(batch.is_empty(), "frame {number} carried {batch:?}");
    }
    assert_eq!(
        composed,
        COMPOSED.with(Cell::get),
        "the composable was composed again while the Renderer played"
    );
}

/// Taking the modifier away sends one cancel for the animation that was started, and starts
/// nothing. Putting it back starts it again, and a node that leaves the tree with one cancels
/// it too.
#[test]
fn fr41_4_removing_keyframes_cancels() {
    let animated = mutable_state_of(true);
    let shown = mutable_state_of(true);
    let (animated_state, shown_state) = (animated, shown);
    let (mut host, mut tree, first) = start(move || MaybeBreathing(animated_state, shown_state));
    let boxed = node_of(&first, WidgetKind::Box);
    let playing = started(&first);
    assert_eq!(playing.len(), 1);

    animated.set(false);
    let batch = frame(&mut host, &mut tree, 1);
    assert_eq!(
        controls(&batch),
        vec![(
            boxed,
            playing[0].animation_id,
            AnimatedProperty::Transform,
            1,
            AnimationControl::Cancel
        )],
        "one cancel: {batch:?}"
    );
    assert!(started(&batch).is_empty(), "nothing started: {batch:?}");

    animated.set(true);
    let batch = frame(&mut host, &mut tree, 2);
    let again = started(&batch);
    assert_eq!(again.len(), 1, "put back, it starts again: {batch:?}");

    shown.set(false);
    let batch = frame(&mut host, &mut tree, 3);
    assert_eq!(
        controls(&batch),
        vec![(
            boxed,
            again[0].animation_id,
            AnimatedProperty::Transform,
            1,
            AnimationControl::Cancel
        )],
        "the node left the tree: {batch:?}"
    );
}

/// While reduced motion is on, a node composed with a keyframe animation starts nothing and
/// shows the first keyframe's value, over its own. Once it is off, the animation starts over
/// the node's own value.
#[test]
fn fr41_4_keyframes_respect_reduced_motion() {
    let shown = mutable_state_of(false);
    let state = shown;
    let (mut host, mut tree, _) = start(move || Blinking(state));
    reduced_motion(&mut host, &mut tree, ReducedMotion::On);

    shown.set(true);
    let batch = frame(&mut host, &mut tree, 1);
    let boxed = node_of(&batch, WidgetKind::Box);
    assert!(started(&batch).is_empty(), "nothing starts: {batch:?}");
    assert!(
        batch.iter().any(|mutation| matches!(
            mutation,
            Mutation::SetModifier { node_id, modifier: Wire::Alpha(alpha), .. }
                if *node_id == boxed && *alpha == 0.4
        )),
        "the first keyframe's value is drawn: {batch:?}"
    );
    for number in 2..=61_u64 {
        let batch = frame(&mut host, &mut tree, number);
        assert!(batch.is_empty(), "frame {number} carried {batch:?}");
    }

    let batch = reduced_motion(&mut host, &mut tree, ReducedMotion::Off);
    let playing = started(&batch);
    assert_eq!(playing.len(), 1, "turned off, it starts: {batch:?}");
    assert_eq!(playing[0].node_id, boxed);
    assert_eq!(playing[0].property, AnimatedProperty::Alpha);
    assert_eq!(playing[0].slot, 1);
    assert!(
        batch.iter().any(|mutation| matches!(
            mutation,
            Mutation::SetModifier { node_id, modifier: Wire::Alpha(alpha), .. }
                if *node_id == boxed && *alpha == 0.9
        )),
        "it plays over the node's own opacity: {batch:?}"
    );

    let batch = reduced_motion(&mut host, &mut tree, ReducedMotion::On);
    assert_eq!(
        controls(&batch),
        vec![(
            boxed,
            playing[0].animation_id,
            AnimatedProperty::Alpha,
            1,
            AnimationControl::Cancel
        )],
        "turned on again, it stops: {batch:?}"
    );
}

/// Two animations on one node each take a slot of their own for their property, and offsets
/// that do not start at 0, end at 1 or keep going forward are refused when the value is made.
#[Composable]
fn BreathingBlinkingWaving() {
    let wave = KeyframeAnimation::rotation([
        KeyframeAt::new(0.0, 0.0),
        KeyframeAt::timed(
            0.5,
            20.0,
            Timing::Steps {
                count: 2,
                position: StepPosition::JumpEnd,
            },
        ),
        KeyframeAt::new(1.0, 0.0),
    ])
    .expect("the offsets start at 0, end at 1 and never go back")
    .direction(PlaybackDirection::Alternate)
    .origin(0.5, 1.0);
    Box!(
        modifier = Modifier
            .size(40.0, 40.0)
            .keyframes(breathe())
            .keyframes(blink())
            .keyframes(wave),
        {}
    );
}

#[test]
fn fr41_4_keyframes_take_their_own_slots_and_check_their_offsets() {
    let (_, _, first) = start(BreathingBlinkingWaving);
    let keys: Vec<_> = started(&first)
        .iter()
        .map(|animation| (animation.property, animation.slot))
        .collect();
    assert_eq!(
        keys,
        vec![
            (AnimatedProperty::Transform, 1),
            (AnimatedProperty::Alpha, 1),
            (AnimatedProperty::Transform, 2),
        ]
    );
    let wave = &started(&first)[2];
    assert_eq!((wave.origin_x, wave.origin_y), (0.5, 1.0));
    assert_eq!(wave.direction, PlaybackDirection::Alternate);
    assert_eq!(wave.keyframes[0].timing, Timing::Linear);
    assert!(matches!(
        wave.keyframes[1].timing,
        Timing::Steps { count: 2, .. }
    ));

    assert_eq!(
        KeyframeAnimation::alpha([(0.0, 1.0)]),
        Err(KeyframeError::TooFew)
    );
    assert_eq!(
        KeyframeAnimation::alpha([(0.1, 1.0), (1.0, 0.0)]),
        Err(KeyframeError::FirstNotAtZero)
    );
    assert_eq!(
        KeyframeAnimation::alpha([(0.0, 1.0), (0.9, 0.0)]),
        Err(KeyframeError::LastNotAtOne)
    );
    assert_eq!(
        KeyframeAnimation::alpha([(0.0, 1.0), (0.6, 0.5), (0.4, 0.2), (1.0, 0.0)]),
        Err(KeyframeError::Decreasing { index: 2 })
    );
    assert_eq!(
        KeyframeAnimation::translation([(0.0, (0.0, 0.0)), (1.0, (f32::NAN, 4.0))]),
        Err(KeyframeError::NotFinite { index: 1 })
    );
    assert_eq!(
        KeyframeAnimation::background([
            (0.0, Paint::Asset(3)),
            (1.0, Paint::Role(ColorRole::Primary))
        ]),
        Err(KeyframeError::NotAColour { index: 0 })
    );
}
