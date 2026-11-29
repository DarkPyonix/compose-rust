//! Animations the Renderer plays on its own frame clock, and the platform's reduced motion
//! setting.
//!
//! An animation is described once and played to its end by the Renderer. Nothing crosses
//! the boundary while it plays unless it asked for events, and the value it shows at any
//! moment is never sent back: animation state is the Renderer's.
//!
//! [`start_animation`] and [`control_animation`] queue the record for the next batch, the
//! way a message or a notification is queued, so they can be called from an event handler,
//! a component or a worker thread alike. A runtime that writes the tree itself can write
//! [`Mutation::StartAnimation`] into its batch directly; the result is the same record.
//!
//! [`Mutation::StartAnimation`]: crate::protocol::Mutation::StartAnimation

use crate::protocol::Mutation;
use crate::runtime::callback_context::{Subscribed, deliver_each, subscribe, unsubscribe};
use crate::schema::{
    AnimatedProperty, Animation, AnimationControl, AnimationEventKind, ReducedMotion,
    TransformFunction,
};
use std::cell::{Cell, RefCell};
use std::rc::Rc;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex, MutexGuard};

/// One moment the Renderer reported about an animation it is playing.
#[derive(Clone, Copy, Debug, PartialEq)]
pub struct AnimationMoment {
    /// The node the animation plays on.
    pub node_id: u32,
    pub animation_id: u32,
    pub kind: AnimationEventKind,
    pub property: AnimatedProperty,
    pub slot: u8,
    pub iteration: u32,
    /// Active time without the delay, in ms, which is CSS's `elapsedTime`.
    pub elapsed_ms: f32,
    /// The frame it happened in, on the Renderer's frame clock. For `Ready`, the start
    /// time the animation was given.
    pub time_nanos: u64,
}

enum Command {
    Start(Animation<'static>),
    Control {
        node_id: u32,
        animation_id: u32,
        property: AnimatedProperty,
        slot: u8,
        op: AnimationControl,
        at_time_nanos: u64,
    },
}

/// Records waiting for the next batch. Shared across threads, because a worker may start
/// an animation as well as a handler can.
static QUEUE: Mutex<Vec<Command>> = Mutex::new(Vec::new());

/// Whether the queue has anything in it, read without the lock. Almost every batch finds
/// nothing, and then looking costs one atomic load.
static PENDING: AtomicBool = AtomicBool::new(false);

fn queue() -> MutexGuard<'static, Vec<Command>> {
    QUEUE.lock().unwrap_or_else(|poison| poison.into_inner())
}

fn submit(command: Command) {
    queue().push(command);
    PENDING.store(true, Ordering::Release);
    // Inside a Host call the batch that call produces carries it.
    if !crate::boundary::in_host_call() {
        crate::boundary::request_frame_from_worker();
    }
}

/// Asks the Renderer to play `animation` to its end. It goes out with the next batch.
pub fn start_animation(animation: Animation<'static>) {
    submit(Command::Start(animation));
}

/// Pauses, resumes or cancels the animation playing under `(node_id, property, slot)`,
/// if it is still the one called `animation_id`. It goes out with the next batch.
pub fn control_animation(
    node_id: u32,
    animation_id: u32,
    property: AnimatedProperty,
    slot: u8,
    op: AnimationControl,
    at_time_nanos: u64,
) {
    submit(Command::Control {
        node_id,
        animation_id,
        property,
        slot,
        op,
        at_time_nanos,
    });
}

/// Hands every queued record to `emit` and empties the queue, reusing its buffer.
pub(crate) fn drain(mut emit: impl FnMut(Mutation<'_>)) {
    if !PENDING.swap(false, Ordering::AcqRel) {
        return;
    }
    let mut taken = std::mem::take(&mut *queue());
    for command in taken.drain(..) {
        emit(match command {
            Command::Start(animation) => Mutation::StartAnimation(animation),
            Command::Control {
                node_id,
                animation_id,
                property,
                slot,
                op,
                at_time_nanos,
            } => Mutation::ControlAnimation {
                node_id,
                animation_id,
                property,
                slot,
                op,
                at_time_nanos,
            },
        });
    }
    let mut guard = queue();
    if guard.is_empty() {
        *guard = taken;
    }
}

struct Subscriber {
    id: u64,
    notify: Arc<dyn Fn() + Send + Sync>,
}

type MomentHandler = Rc<dyn Fn(AnimationMoment)>;

thread_local! {
    /// Unknown until the Renderer says, which it does once after start.
    static REDUCED_MOTION: Cell<ReducedMotion> = const { Cell::new(ReducedMotion::Unknown) };
    static SUBSCRIBERS: RefCell<Vec<Subscriber>> = const { RefCell::new(Vec::new()) };
    static MOMENT_HANDLERS: RefCell<Vec<Subscribed<MomentHandler>>> =
        const { RefCell::new(Vec::new()) };
    static NEXT_ID: Cell<u64> = const { Cell::new(1) };
}

fn next_id() -> u64 {
    NEXT_ID.with(|next| {
        let id = next.get();
        next.set(id + 1);
        id
    })
}

/// Whether the platform asks for reduced motion, as the Renderer last reported it.
///
/// What to do about it is the application's decision, the way a CSS media query is the
/// page's: the Renderer plays every animation it is sent as it was described.
pub fn reduced_motion() -> ReducedMotion {
    REDUCED_MOTION.with(Cell::get)
}

/// Records the Renderer's answer and wakes the readers. Returns whether any was woken.
pub(crate) fn publish_reduced_motion(state: ReducedMotion) -> bool {
    if REDUCED_MOTION.with(Cell::get) == state {
        return false;
    }
    REDUCED_MOTION.with(|current| current.set(state));
    SUBSCRIBERS.with_borrow(|subscribers| {
        for subscriber in subscribers {
            (subscriber.notify)();
        }
        !subscribers.is_empty()
    })
}

/// A registration for changes of the reduced motion setting, ended by dropping it.
pub struct ReducedMotionSubscription {
    id: u64,
}

/// Registers `notify` to be called each time the setting changes. A runtime's
/// `use_reduced_motion` holds one for as long as the reader it wakes is alive.
pub fn subscribe_reduced_motion(notify: Arc<dyn Fn() + Send + Sync>) -> ReducedMotionSubscription {
    let id = next_id();
    SUBSCRIBERS.with_borrow_mut(|subscribers| subscribers.push(Subscriber { id, notify }));
    ReducedMotionSubscription { id }
}

impl Drop for ReducedMotionSubscription {
    fn drop(&mut self) {
        SUBSCRIBERS.with_borrow_mut(|subscribers| subscribers.retain(|s| s.id != self.id));
    }
}

/// A registration for animation events, ended by dropping it.
pub struct AnimationEventSubscription {
    id: u64,
}

/// Calls `handler` with every animation event the Renderer reports. Only the kinds an
/// animation asked for are ever reported.
///
/// A runtime that installed a capture with
/// [`set_callback_context`](crate::runtime::set_callback_context) gets `handler` run in the
/// context it was registered from, and not at all once that context is gone.
pub fn on_animation_event(handler: Rc<dyn Fn(AnimationMoment)>) -> AnimationEventSubscription {
    let id = next_id();
    subscribe(&MOMENT_HANDLERS, id, handler);
    AnimationEventSubscription { id }
}

impl Drop for AnimationEventSubscription {
    fn drop(&mut self) {
        unsubscribe(&MOMENT_HANDLERS, self.id);
    }
}

/// Hands one moment to every registered handler. Returns whether any was registered.
pub(crate) fn deliver(moment: AnimationMoment) -> bool {
    deliver_each(&MOMENT_HANDLERS, |handler| handler(moment))
}

/// Forgets the setting, the readers, the handlers and anything still queued. Used between
/// tests.
#[doc(hidden)]
pub fn reset_animations() {
    queue().clear();
    PENDING.store(false, Ordering::Release);
    REDUCED_MOTION.with(|current| current.set(ReducedMotion::Unknown));
    SUBSCRIBERS.with_borrow_mut(Vec::clear);
    MOMENT_HANDLERS.with_borrow_mut(Vec::clear);
}

/// How long a change takes and along which curve.
///
/// A role is the default way to say this (`MotionRole`), and the design system answers
/// it; this is the escape hatch for a screen whose author has already decided, as CSS
/// does. Without one, [`AnimationSpec::STANDARD`] is used: the standard motion of
/// Material 3, the length and curve the design systems' own standard role is built on.
#[derive(Clone, Copy, Debug, PartialEq)]
pub struct AnimationSpec {
    pub duration_ms: f32,
    pub delay_ms: f32,
    pub timing: crate::schema::Timing,
}

impl AnimationSpec {
    /// 300 ms along cubic-bezier(0.2, 0, 0, 1).
    pub const STANDARD: Self = Self {
        duration_ms: 300.0,
        delay_ms: 0.0,
        timing: crate::schema::Timing::CubicBezier {
            x1: 0.2,
            y1: 0.0,
            x2: 0.0,
            y2: 1.0,
        },
    };

    /// A change of `duration_ms` along `timing`, starting at once.
    pub const fn tween(duration_ms: f32, timing: crate::schema::Timing) -> Self {
        Self {
            duration_ms,
            delay_ms: 0.0,
            timing,
        }
    }

    /// Compose's `spring(dampingRatio, stiffness)`, starting at once.
    ///
    /// The length is the time the spring takes to settle, from [`spring_settle_ms`], so
    /// the change moves at the speed Compose's spring of the same stiffness and damping
    /// would. Below a damping ratio of 1 it overshoots its target and comes back. Both
    /// numbers have to be finite and positive; anything else is refused by the Renderer
    /// as a protocol error.
    pub fn spring(stiffness: f32, damping_ratio: f32) -> Self {
        Self {
            duration_ms: spring_settle_ms(stiffness, damping_ratio),
            delay_ms: 0.0,
            timing: crate::schema::Timing::Spring {
                stiffness,
                damping_ratio,
            },
        }
    }
}

/// How long, in ms, a spring of mass 1 that starts at rest at 0 takes to come within
/// 0.001 of 1 and stay there.
///
/// This is Compose's `estimateAnimationDurationMillis` with a visibility threshold of
/// 0.001, followed step for step, so that a `Timing::Spring` stretched over this length
/// moves the way Compose's own spring does. The Renderer computes the same number from
/// the same two values, which is why it never travels on the wire. Unlike Compose's
/// estimate, the fraction of a millisecond is kept.
///
/// A stiffness or damping ratio that is not finite and positive has no settle time; the
/// result is then not a meaningful length.
pub fn spring_settle_ms(stiffness: f32, damping_ratio: f32) -> f32 {
    // Compose measures the distance in units of the threshold: the spring starts a
    // thousand of them away and has settled once it stays within one.
    const THRESHOLD: f64 = 0.001;
    let stiffness = f64::from(stiffness);
    let damping_ratio = f64::from(damping_ratio);
    let p0 = 1.0 / THRESHOLD;
    let v0 = 0.0;
    let delta = 1.0;

    // The roots of x^2 + c x + k = 0, the first of which may be complex.
    let damping = 2.0 * damping_ratio * stiffness.sqrt();
    let partial = damping * damping - 4.0 * stiffness;
    let (partial_real, partial_imaginary) = if partial < 0.0 {
        (0.0, partial.abs().sqrt())
    } else {
        (partial.sqrt(), 0.0)
    };
    let first_real = (-damping + partial_real) * 0.5;
    let first_imaginary = partial_imaginary * 0.5;
    let second_real = (-damping - partial_real) * 0.5;

    let seconds = if damping_ratio > 1.0 {
        spring_over_damped(first_real, second_real, p0, v0, delta)
    } else if damping_ratio < 1.0 {
        spring_under_damped(first_real, first_imaginary, p0, v0, delta)
    } else {
        spring_critically_damped(first_real, p0, v0, delta)
    };
    (seconds * 1000.0) as f32
}

fn spring_under_damped(r: f64, imaginary: f64, p0: f64, v0: f64, delta: f64) -> f64 {
    let c1 = p0;
    let c2 = (v0 - r * c1) / imaginary;
    let c = (c1 * c1 + c2 * c2).sqrt();
    (delta / c).ln() / r
}

fn spring_critically_damped(r: f64, p0: f64, v0: f64, delta: f64) -> f64 {
    let c1 = p0;
    let c2 = v0 - r * c1;

    // The first guess is the later of c1 e^(rt) = delta and c2 t e^(rt) = delta, the
    // second solved with a few rounds of Lambert's W.
    let t1 = (delta / c1).abs().ln() / r;
    let t2 = {
        let guess = (delta / c2).abs().ln();
        let mut t = guess;
        for _ in 0..=5 {
            t = guess - (t / r).abs().ln();
        }
        t
    } / r;
    let mut t = if !t1.is_finite() {
        t2
    } else if !t2.is_finite() {
        t1
    } else {
        t1.max(t2)
    };

    // Where the curve bends matters when it bends after the start.
    let t_inflection = -(r * c1 + c2) / (r * c2);
    let x_inflection = c1 * (r * t_inflection).exp() + c2 * t_inflection * (r * t_inflection).exp();
    let signed_delta = if t_inflection.is_nan() || t_inflection <= 0.0 {
        -delta
    } else if -x_inflection < delta {
        if c2 < 0.0 && c1 > 0.0 {
            t = 0.0;
        }
        -delta
    } else {
        // Three crossings of the threshold: start between the change of concavity and the
        // inflection, so that Newton's method lands on the last one.
        t = -(2.0 / r) - (c1 / c2);
        delta
    };

    let mut step = f64::MAX;
    let mut iterations = 0;
    while step > 0.001 && iterations < 100 {
        iterations += 1;
        let last = t;
        let value = (c1 + c2 * t) * (r * t).exp() + signed_delta;
        let slope = (c2 * (r * t + 1.0) + c1 * r) * (r * t).exp();
        t -= value / slope;
        step = (last - t).abs();
    }
    t
}

fn spring_over_damped(r1: f64, r2: f64, p0: f64, v0: f64, delta: f64) -> f64 {
    let c2 = (r1 * p0 - v0) / (r1 - r2);
    let c1 = p0 - c2;

    // The first guess is the later of c1 e^(r1 t) = delta and c2 e^(r2 t) = delta.
    let t1 = (delta / c1).abs().ln() / r1;
    let t2 = (delta / c2).abs().ln() / r2;
    let mut t = if !t1.is_finite() {
        t2
    } else if !t2.is_finite() {
        t1
    } else {
        t1.max(t2)
    };

    let t_inflection = ((c1 * r1) / (-c2 * r2)).ln() / (r2 - r1);
    let x_inflection = c1 * (r1 * t_inflection).exp() + c2 * (r2 * t_inflection).exp();
    let signed_delta = if t_inflection.is_nan() || t_inflection <= 0.0 {
        -delta
    } else if -x_inflection < delta {
        if c2 > 0.0 && c1 < 0.0 {
            t = 0.0;
        }
        -delta
    } else {
        t = (-(c2 * r2 * r2) / (c1 * r1 * r1)).ln() / (r1 - r2);
        delta
    };

    let slope_at = |t: f64| c1 * r1 * (r1 * t).exp() + c2 * r2 * (r2 * t).exp();
    if slope_at(t).abs() < 0.0001 {
        return t;
    }
    let mut step = f64::MAX;
    let mut iterations = 0;
    while step > 0.001 && iterations < 100 {
        iterations += 1;
        let last = t;
        let value = c1 * (r1 * t).exp() + c2 * (r2 * t).exp() + signed_delta;
        t -= value / slope_at(t);
        step = (last - t).abs();
    }
    t
}

impl Default for AnimationSpec {
    fn default() -> Self {
        Self::STANDARD
    }
}

/// A transition from `from` to `to`, once, along `spec`, in slot 0, with no events. What a
/// CSS transition and an `animate_*_as_state` both are.
///
/// `from` is the value before the change. Its keyframe is marked from what is presented,
/// so a transition that changes course while another is still playing carries on from
/// what the node shows instead; with nothing playing, it starts from `from`.
pub fn transition(
    node_id: u32,
    animation_id: u32,
    property: AnimatedProperty,
    from: crate::schema::KeyframeValue,
    to: crate::schema::KeyframeValue,
    spec: AnimationSpec,
) -> Animation<'static> {
    use crate::schema::{
        AnimationEvents, ColorInterpolation, FillMode, Keyframe, PlayState, PlaybackDirection,
        Timing,
    };
    let colour = matches!(
        property,
        AnimatedProperty::Color | AnimatedProperty::Background | AnimatedProperty::BorderColor
    );
    let transform = property == AnimatedProperty::Transform;
    Animation {
        node_id,
        animation_id,
        property,
        slot: 0,
        direction: PlaybackDirection::Normal,
        fill: FillMode::None,
        play_state: PlayState::Running,
        interpolation: colour.then_some(ColorInterpolation::SrgbPremultiplied),
        start_time_nanos: 0,
        delay_ms: spec.delay_ms,
        duration_ms: spec.duration_ms,
        iterations: 1.0,
        origin_x: if transform { 0.5 } else { 0.0 },
        origin_y: if transform { 0.5 } else { 0.0 },
        events: AnimationEvents::NONE,
        keyframes: std::borrow::Cow::Owned(vec![
            Keyframe {
                offset: 0.0,
                timing: spec.timing,
                from_presented: true,
                value: from,
            },
            Keyframe {
                offset: 1.0,
                timing: Timing::Linear,
                from_presented: false,
                value: to,
            },
        ]),
    }
}

/// An entrance: from `from` to `to`, once, along `spec`, in slot 0, with no events,
/// starting on the first frame that draws it. `from` shows during any delay, and `to`,
/// the node's underlying value, carries on from the end without a jump.
pub fn entrance(
    node_id: u32,
    animation_id: u32,
    property: AnimatedProperty,
    from: crate::schema::KeyframeValue,
    to: crate::schema::KeyframeValue,
    spec: AnimationSpec,
) -> Animation<'static> {
    let mut animation = transition(node_id, animation_id, property, to, spec);
    animation.fill = crate::schema::FillMode::Backwards;
    if let Some(first) = animation.keyframes.to_mut().first_mut() {
        first.from_presented = false;
        first.value = from;
    }
    animation
}

/// What Compose's `graphicsLayer` takes, drawn without moving the layout: a rotation in
/// degrees, a scale, a translation in dp, the origin they turn about as a fraction of the
/// node's size, and an opacity for the whole group.
#[derive(Clone, Copy, Debug, PartialEq)]
pub struct GraphicsLayer {
    pub rotation_z: f32,
    pub scale_x: f32,
    pub scale_y: f32,
    pub translation_x: f32,
    pub translation_y: f32,
    pub transform_origin: (f32, f32),
    pub alpha: f32,
}

impl Default for GraphicsLayer {
    fn default() -> Self {
        Self {
            rotation_z: 0.0,
            scale_x: 1.0,
            scale_y: 1.0,
            translation_x: 0.0,
            translation_y: 0.0,
            transform_origin: (0.5, 0.5),
            alpha: 1.0,
        }
    }
}

impl GraphicsLayer {
    /// The `Transform` this layer draws: scaled, then turned, about its origin, then moved,
    /// which is the order a Compose layer applies them in.
    pub fn transform(&self) -> crate::schema::Modifier {
        let radians = self.rotation_z.to_radians();
        let (sin, cos) = radians.sin_cos();
        crate::schema::Modifier::Transform {
            a: self.scale_x * cos,
            b: self.scale_x * sin,
            c: -self.scale_y * sin,
            d: self.scale_y * cos,
            e: self.translation_x,
            f: self.translation_y,
            origin_x: self.transform_origin.0,
            origin_y: self.transform_origin.1,
        }
    }

    /// The `Alpha` this layer fades its group with.
    pub fn alpha(&self) -> crate::schema::Modifier {
        crate::schema::Modifier::Alpha(self.alpha)
    }
}

/// A value the Renderer animates to whenever it changes: what [`animate_float_as_state`]
/// and its siblings return. [`value`](Self::value) is the target, because the value in
/// between is the Renderer's and is never sent back.
///
/// Given to a Modifier (`animated_alpha`, `animated_background`, `animated_offset`). The
/// first value a node is given is where it starts; every later one is a change, written
/// as one `StartAnimation` that the Renderer plays on its own clock, so nothing is composed
/// again while it plays. With an [`initial`](Self::initial) value, the first one plays
/// too: from the initial value to the target, starting on the first frame that draws the
/// node.
#[derive(Clone, Copy, Debug, PartialEq)]
pub struct Animated<T> {
    pub target: T,
    pub spec: AnimationSpec,
    /// Where a node given this value for the first time starts from, or `None` to start
    /// at the target.
    pub initial: Option<T>,
}

impl<T: Copy> Animated<T> {
    /// The target, which is also what the screen shows once the change has played.
    pub fn value(&self) -> T {
        self.target
    }

    /// Starts a node that is given this value for the first time at `value`, and plays
    /// from there to the target along the spec, from the first frame that draws it. That
    /// is an entrance: `animate_float_as_state(1.0, spec).initial(0.0)` fades a new node
    /// in. A node composed again keeps playing what it has; only a new node plays it
    /// again.
    #[must_use]
    pub fn initial(mut self, value: T) -> Self {
        self.initial = Some(value);
        self
    }
}

/// An opacity the Renderer animates to whenever `target` changes. Compose's
/// `animateFloatAsState`, for the one float a node draws without laying out again.
pub fn animate_float_as_state(target: f32, spec: AnimationSpec) -> Animated<f32> {
    Animated {
        target,
        spec,
        initial: None,
    }
}

/// A background the Renderer animates to whenever `target` changes.
pub fn animate_color_as_state(
    target: crate::schema::Paint,
    spec: AnimationSpec,
) -> Animated<crate::schema::Paint> {
    Animated {
        target,
        spec,
        initial: None,
    }
}

/// A translation in dp the Renderer animates to whenever `target` changes. Drawn as a
/// transform, so the layout does not move.
pub fn animate_offset_as_state(target: (f32, f32), spec: AnimationSpec) -> Animated<(f32, f32)> {
    Animated {
        target,
        spec,
        initial: None,
    }
}

/// How an animated value travels as a widget attribute, which carries scalars and bytes
/// only: the target's words, then the spec, then the initial value's words if there is
/// one. Without an initial value the bytes are what they always were. Read back by
/// [`read_animated`].
pub(crate) fn animated_bytes(
    target: &[u32],
    initial: Option<&[u32]>,
    spec: &AnimationSpec,
) -> Vec<u8> {
    use crate::schema::Timing;
    let mut out = Vec::with_capacity(8 * target.len() + 28);
    out.push(target.len() as u8);
    for word in target {
        out.extend_from_slice(&word.to_le_bytes());
    }
    out.extend_from_slice(&spec.duration_ms.to_le_bytes());
    out.extend_from_slice(&spec.delay_ms.to_le_bytes());
    match spec.timing {
        Timing::Linear => out.push(1),
        Timing::CubicBezier { x1, y1, x2, y2 } => {
            out.push(2);
            for value in [x1, y1, x2, y2] {
                out.extend_from_slice(&value.to_le_bytes());
            }
        }
        Timing::Steps { count, position } => {
            out.push(3);
            out.extend_from_slice(&count.to_le_bytes());
            out.extend_from_slice(&u16::from(position).to_le_bytes());
        }
        Timing::Spring {
            stiffness,
            damping_ratio,
        } => {
            out.push(4);
            out.extend_from_slice(&stiffness.to_le_bytes());
            out.extend_from_slice(&damping_ratio.to_le_bytes());
        }
    }
    for word in initial.unwrap_or_default() {
        out.extend_from_slice(&word.to_le_bytes());
    }
    out
}

/// What [`animated_bytes`] wrote, read back.
pub(crate) struct ReadAnimated {
    pub(crate) target: Vec<u32>,
    pub(crate) initial: Option<Vec<u32>>,
    pub(crate) spec: AnimationSpec,
}

/// The target's words, the spec and the initial value's words [`animated_bytes`] wrote,
/// or `None` for bytes it did not write.
pub(crate) fn read_animated(bytes: &[u8]) -> Option<ReadAnimated> {
    use crate::schema::{StepPosition, Timing};
    let word = |at: usize| -> Option<u32> {
        Some(u32::from_le_bytes(bytes.get(at..at + 4)?.try_into().ok()?))
    };
    let float = |at: usize| word(at).map(f32::from_bits);
    let count = usize::from(*bytes.first()?);
    let target = (0..count)
        .map(|index| word(1 + 4 * index))
        .collect::<Option<Vec<_>>>()?;
    let at = 1 + 4 * count;
    let duration_ms = float(at)?;
    let delay_ms = float(at + 4)?;
    let timing = match *bytes.get(at + 8)? {
        1 => Timing::Linear,
        2 => Timing::CubicBezier {
            x1: float(at + 9)?,
            y1: float(at + 13)?,
            x2: float(at + 17)?,
            y2: float(at + 21)?,
        },
        3 => Timing::Steps {
            count: word(at + 9)?,
            position: StepPosition::try_from(u16::from_le_bytes(
                bytes.get(at + 13..at + 15)?.try_into().ok()?,
            ))
            .ok()?,
        },
        4 => Timing::Spring {
            stiffness: float(at + 9)?,
            damping_ratio: float(at + 13)?,
        },
        _ => return None,
    };
    let end = at
        + 9
        + match timing {
            Timing::Linear => 0,
            Timing::CubicBezier { .. } => 16,
            Timing::Steps { .. } => 6,
            Timing::Spring { .. } => 8,
        };
    let initial = match bytes.len().checked_sub(end)? {
        0 => None,
        left if left == 4 * count => Some(
            (0..count)
                .map(|index| word(end + 4 * index))
                .collect::<Option<Vec<_>>>()?,
        ),
        _ => return None,
    };
    Some(ReadAnimated {
        target,
        initial,
        spec: AnimationSpec {
            duration_ms,
            delay_ms,
            timing,
        },
    })
}

/// How many times a [`KeyframeAnimation`] plays.
#[derive(Clone, Copy, Debug, PartialEq)]
pub enum Repeat {
    /// Until the modifier is taken away or the node leaves the tree. CSS `infinite`, and
    /// Compose's `infiniteRepeatable`.
    Forever,
    /// This many iterations. A fraction stops partway through the last one, as CSS
    /// `animation-iteration-count: 2.5` does.
    Times(f32),
}

/// One keyframe: where in an iteration it stands, from 0 to 1, the value the node shows
/// there, and, if it has its own, how the segment from it to the next keyframe is timed.
///
/// A pair `(offset, value)` converts into one with no timing of its own, which then follows
/// [`KeyframeAnimation::timing`]. [`KeyframeAt::timed`] gives one its own curve, as Compose's
/// `value at time using easing` does.
#[derive(Clone, Copy, Debug, PartialEq)]
pub struct KeyframeAt<T> {
    pub offset: f32,
    pub value: T,
    pub timing: Option<crate::schema::Timing>,
}

impl<T> KeyframeAt<T> {
    /// A keyframe whose segment follows the animation's timing.
    pub const fn new(offset: f32, value: T) -> Self {
        Self {
            offset,
            value,
            timing: None,
        }
    }

    /// A keyframe whose segment to the next keyframe follows `timing`, whatever the
    /// animation's timing is.
    pub const fn timed(offset: f32, value: T, timing: crate::schema::Timing) -> Self {
        Self {
            offset,
            value,
            timing: Some(timing),
        }
    }
}

impl<T> From<(f32, T)> for KeyframeAt<T> {
    fn from((offset, value): (f32, T)) -> Self {
        Self::new(offset, value)
    }
}

/// Why a list of keyframes is not an animation. `index` is the keyframe's place in the list.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum KeyframeError {
    /// An animation needs a keyframe to start from and one to end at.
    TooFew,
    /// The first keyframe has to stand at offset 0.
    FirstNotAtZero,
    /// The last keyframe has to stand at offset 1.
    LastNotAtOne,
    /// Offsets never go back: each keyframe stands at or after the one before it.
    Decreasing { index: usize },
    /// An offset or a value that is NaN or infinite.
    NotFinite { index: usize },
    /// A registered brush cannot be mixed with another paint, only a colour can.
    NotAColour { index: usize },
}

impl std::fmt::Display for KeyframeError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            Self::TooFew => write!(f, "a keyframe animation needs at least two keyframes"),
            Self::FirstNotAtZero => write!(f, "the first keyframe has to stand at offset 0"),
            Self::LastNotAtOne => write!(f, "the last keyframe has to stand at offset 1"),
            Self::Decreasing { index } => write!(
                f,
                "keyframe {index} stands before the keyframe ahead of it; offsets never go back"
            ),
            Self::NotFinite { index } => {
                write!(
                    f,
                    "keyframe {index} has an offset or a value that is not finite"
                )
            }
            Self::NotAColour { index } => write!(
                f,
                "keyframe {index} is a registered brush, and only a colour can be mixed with \
                 another paint"
            ),
        }
    }
}

impl std::error::Error for KeyframeError {}

/// An animation through a list of keyframes that repeats, played by the Renderer on its own
/// frame clock: Compose's `rememberInfiniteTransition` with an `infiniteRepeatable`
/// `keyframes` spec, and CSS's `@keyframes` with `animation: name 2.4s infinite`.
///
/// Given to a node with `Modifier.keyframes`. The node sends one `StartAnimation` when it is
/// first composed with it, and again only when the value changes, which plays it from the
/// start. Nothing crosses the boundary while it plays, and nothing is composed again.
///
/// ```ignore
/// let breathe = KeyframeAnimation::scale([(0.0, 1.0), (0.5, 1.05), (1.0, 1.0)])
///     .expect("the offsets start at 0, end at 1 and never go back")
///     .duration_ms(2400.0);
/// Box!(modifier = Modifier.size(40.0, 40.0).keyframes(breathe), {});
/// ```
///
/// It plays for [`Repeat::Forever`] in [`PlaybackDirection::Normal`] unless told otherwise,
/// and each segment is [`Timing::Linear`], as Compose's `keyframes` are, unless
/// [`timing`](Self::timing) or the keyframe itself says otherwise. A duration that is not
/// given is 300 ms, Compose's default for `keyframes`.
///
/// [`PlaybackDirection::Normal`]: crate::schema::PlaybackDirection::Normal
/// [`Timing::Linear`]: crate::schema::Timing::Linear
#[derive(Clone, Debug, PartialEq)]
pub struct KeyframeAnimation {
    property: AnimatedProperty,
    /// Offset, the keyframe's own timing if it has one, and the value.
    keyframes: Vec<(
        f32,
        Option<crate::schema::Timing>,
        crate::schema::KeyframeValue,
    )>,
    duration_ms: f32,
    delay_ms: f32,
    iterations: f32,
    direction: crate::schema::PlaybackDirection,
    timing: crate::schema::Timing,
    origin: (f32, f32),
}

impl KeyframeAnimation {
    /// An opacity, from 0 to 1, faded with everything in the node as one group.
    pub fn alpha<K: Into<KeyframeAt<f32>>>(
        keyframes: impl IntoIterator<Item = K>,
    ) -> Result<Self, KeyframeError> {
        Self::build(
            AnimatedProperty::Alpha,
            keyframes,
            |alpha: f32, index: usize| {
                finite(&[alpha], index).map(|()| crate::schema::KeyframeValue::Alpha(alpha))
            },
        )
    }

    /// A scale, the same in both directions, about [`origin`](Self::origin). 1 is the
    /// node's own size.
    pub fn scale<K: Into<KeyframeAt<f32>>>(
        keyframes: impl IntoIterator<Item = K>,
    ) -> Result<Self, KeyframeError> {
        Self::build(
            AnimatedProperty::Transform,
            keyframes,
            |scale: f32, index: usize| {
                finite(&[scale], index)
                    .map(|()| transform_value(vec![TransformFunction::scale(scale, scale)]))
            },
        )
    }

    /// A rotation in degrees, clockwise, about [`origin`](Self::origin). Not folded into one
    /// turn, so 0 to 720 is two turns.
    pub fn rotation<K: Into<KeyframeAt<f32>>>(
        keyframes: impl IntoIterator<Item = K>,
    ) -> Result<Self, KeyframeError> {
        Self::build(
            AnimatedProperty::Transform,
            keyframes,
            |degrees: f32, index: usize| {
                finite(&[degrees], index)
                    .map(|()| transform_value(vec![TransformFunction::rotate(degrees)]))
            },
        )
    }

    /// A translation `(x, y)` in dp, drawn without moving the layout.
    pub fn translation<K: Into<KeyframeAt<(f32, f32)>>>(
        keyframes: impl IntoIterator<Item = K>,
    ) -> Result<Self, KeyframeError> {
        Self::build(
            AnimatedProperty::Transform,
            keyframes,
            |(x, y): (f32, f32), index: usize| {
                finite(&[x, y], index)
                    .map(|()| transform_value(vec![TransformFunction::translate(x, y)]))
            },
        )
    }

    /// A whole graphics layer per keyframe: its rotation, scale and translation, applied in
    /// the order a Compose layer applies them, about [`origin`](Self::origin). The layer's
    /// own `transform_origin` and `alpha` are not part of it; an opacity is a keyframe
    /// animation of its own, made with [`alpha`](Self::alpha).
    pub fn transform<K: Into<KeyframeAt<GraphicsLayer>>>(
        keyframes: impl IntoIterator<Item = K>,
    ) -> Result<Self, KeyframeError> {
        Self::build(
            AnimatedProperty::Transform,
            keyframes,
            |layer: GraphicsLayer, index: usize| {
                finite(
                    &[
                        layer.rotation_z,
                        layer.scale_x,
                        layer.scale_y,
                        layer.translation_x,
                        layer.translation_y,
                    ],
                    index,
                )
                .map(|()| {
                    transform_value(vec![
                        TransformFunction::translate(layer.translation_x, layer.translation_y),
                        TransformFunction::rotate(layer.rotation_z),
                        TransformFunction::scale(layer.scale_x, layer.scale_y),
                    ])
                })
            },
        )
    }

    /// A background colour. A colour role is resolved against the theme every frame, so it
    /// follows a change of theme while it plays. A registered brush cannot be mixed and is
    /// refused.
    pub fn background<K: Into<KeyframeAt<crate::schema::Paint>>>(
        keyframes: impl IntoIterator<Item = K>,
    ) -> Result<Self, KeyframeError> {
        Self::build(
            AnimatedProperty::Background,
            keyframes,
            |paint: crate::schema::Paint, index: usize| {
                if matches!(paint, crate::schema::Paint::Asset(_)) {
                    return Err(KeyframeError::NotAColour { index });
                }
                Ok(crate::schema::KeyframeValue::Paint(paint))
            },
        )
    }

    /// How long one iteration takes, in ms.
    pub fn duration_ms(mut self, duration_ms: f32) -> Self {
        self.duration_ms = duration_ms;
        self
    }

    /// How long to wait before the first iteration, in ms. A negative delay starts partway
    /// through.
    pub fn delay_ms(mut self, delay_ms: f32) -> Self {
        self.delay_ms = delay_ms;
        self
    }

    /// How many times it plays. [`Repeat::Forever`] unless told otherwise.
    pub fn repeat(mut self, repeat: Repeat) -> Self {
        self.iterations = match repeat {
            Repeat::Forever => f32::INFINITY,
            Repeat::Times(times) => times,
        };
        self
    }

    /// Which way each iteration runs. `Alternate` runs every other one backwards, which is
    /// how a breath goes in and out with only the way in written down.
    pub fn direction(mut self, direction: crate::schema::PlaybackDirection) -> Self {
        self.direction = direction;
        self
    }

    /// How every segment is timed, except one whose keyframe has a timing of its own.
    pub fn timing(mut self, timing: crate::schema::Timing) -> Self {
        self.timing = timing;
        self
    }

    /// The point a scale or a rotation turns about, as a fraction of the node's size. The
    /// middle, `(0.5, 0.5)`, unless told otherwise. Only a transform has an origin; on an
    /// opacity or a background it is ignored.
    pub fn origin(mut self, x: f32, y: f32) -> Self {
        self.origin = (x, y);
        self
    }

    fn build<T, K: Into<KeyframeAt<T>>>(
        property: AnimatedProperty,
        keyframes: impl IntoIterator<Item = K>,
        value: impl Fn(T, usize) -> Result<crate::schema::KeyframeValue, KeyframeError>,
    ) -> Result<Self, KeyframeError> {
        let mut out = Vec::new();
        for (index, keyframe) in keyframes.into_iter().enumerate() {
            let KeyframeAt {
                offset,
                value: raw,
                timing,
            } = keyframe.into();
            if !offset.is_finite() {
                return Err(KeyframeError::NotFinite { index });
            }
            if let Some((previous, _, _)) = out.last() {
                if offset < *previous {
                    return Err(KeyframeError::Decreasing { index });
                }
            }
            out.push((offset, timing, value(raw, index)?));
        }
        if out.len() < 2 {
            return Err(KeyframeError::TooFew);
        }
        if out[0].0 != 0.0 {
            return Err(KeyframeError::FirstNotAtZero);
        }
        if out[out.len() - 1].0 != 1.0 {
            return Err(KeyframeError::LastNotAtOne);
        }
        Ok(Self {
            property,
            keyframes: out,
            duration_ms: 300.0,
            delay_ms: 0.0,
            iterations: f32::INFINITY,
            direction: crate::schema::PlaybackDirection::Normal,
            timing: crate::schema::Timing::Linear,
            origin: (0.5, 0.5),
        })
    }

    /// The record that plays this animation on `node_id` under `slot`.
    pub(crate) fn record(&self, node_id: u32, animation_id: u32, slot: u8) -> Animation<'static> {
        use crate::schema::{AnimationEvents, ColorInterpolation, FillMode, Keyframe, PlayState};
        let transform = self.property == AnimatedProperty::Transform;
        Animation {
            node_id,
            animation_id,
            property: self.property,
            slot,
            direction: self.direction,
            fill: FillMode::None,
            play_state: PlayState::Running,
            interpolation: (self.property == AnimatedProperty::Background)
                .then_some(ColorInterpolation::SrgbPremultiplied),
            start_time_nanos: 0,
            delay_ms: self.delay_ms,
            duration_ms: self.duration_ms,
            iterations: self.iterations,
            origin_x: if transform { self.origin.0 } else { 0.0 },
            origin_y: if transform { self.origin.1 } else { 0.0 },
            events: AnimationEvents::NONE,
            keyframes: std::borrow::Cow::Owned(
                self.keyframes
                    .iter()
                    .map(|(offset, timing, value)| Keyframe {
                        offset: *offset,
                        timing: timing.unwrap_or(self.timing),
                        from_presented: false,
                        value: value.clone(),
                    })
                    .collect(),
            ),
        }
    }

    /// The node's underlying value for this animation: its first keyframe's, as a Modifier.
    /// The Renderer plays an animation only over an underlying value of the same kind, and
    /// it is what shows while reduced motion keeps the animation from starting.
    pub(crate) fn first_value(&self) -> crate::schema::Modifier {
        use crate::schema::{KeyframeValue, Modifier, TransformFunctionKind};
        match &self.keyframes[0].2 {
            KeyframeValue::Alpha(alpha) => Modifier::Alpha(*alpha),
            KeyframeValue::Paint(paint) => Modifier::Background(*paint),
            KeyframeValue::Transform(functions) => {
                // The functions one after another, left to right, as CSS multiplies a
                // transform list: [a c e; b d f].
                let mut m = [1.0_f32, 0.0, 0.0, 1.0, 0.0, 0.0];
                for function in functions.iter() {
                    let [x, y, ..] = function.values;
                    let next = match function.kind {
                        TransformFunctionKind::Translate => [1.0, 0.0, 0.0, 1.0, x, y],
                        TransformFunctionKind::Rotate => {
                            let (sin, cos) = x.to_radians().sin_cos();
                            [cos, sin, -sin, cos, 0.0, 0.0]
                        }
                        TransformFunctionKind::Scale => [x, 0.0, 0.0, y, 0.0, 0.0],
                        TransformFunctionKind::Skew => [
                            1.0,
                            y.to_radians().tan(),
                            x.to_radians().tan(),
                            1.0,
                            0.0,
                            0.0,
                        ],
                        TransformFunctionKind::Matrix => function.values,
                    };
                    m = [
                        m[0] * next[0] + m[2] * next[1],
                        m[1] * next[0] + m[3] * next[1],
                        m[0] * next[2] + m[2] * next[3],
                        m[1] * next[2] + m[3] * next[3],
                        m[0] * next[4] + m[2] * next[5] + m[4],
                        m[1] * next[4] + m[3] * next[5] + m[5],
                    ];
                }
                let [a, b, c, d, e, f] = m;
                Modifier::Transform {
                    a,
                    b,
                    c,
                    d,
                    e,
                    f,
                    origin_x: self.origin.0,
                    origin_y: self.origin.1,
                }
            }
            KeyframeValue::Matrix3D(m) => Modifier::Transform3D {
                m: *m,
                origin_x: self.origin.0,
                origin_y: self.origin.1,
                backface_hidden: false,
            },
        }
    }
}

fn transform_value(functions: Vec<TransformFunction>) -> crate::schema::KeyframeValue {
    crate::schema::KeyframeValue::Transform(std::borrow::Cow::Owned(functions))
}

fn finite(values: &[f32], index: usize) -> Result<(), KeyframeError> {
    if values.iter().all(|value| value.is_finite()) {
        Ok(())
    } else {
        Err(KeyframeError::NotFinite { index })
    }
}

/// How a node's keyframe animations travel as one widget attribute, which carries scalars
/// and bytes only: each one's record, with no node, name or slot yet, as a batch of its own
/// behind its length. Read back by [`read_keyframes`].
pub(crate) fn keyframes_bytes(animations: &[KeyframeAnimation]) -> Vec<u8> {
    let mut out = Vec::new();
    let mut encoder = crate::protocol::BatchEncoder::with_capacity(256, 0, 0);
    for animation in animations {
        encoder.clear();
        let record = Mutation::StartAnimation(animation.record(0, 0, 0));
        if encoder.encode(&record).is_err() {
            continue;
        }
        if let Ok(bytes) = encoder.finish() {
            out.extend_from_slice(&(bytes.len() as u32).to_le_bytes());
            out.extend_from_slice(bytes);
        }
    }
    out
}

/// The records [`keyframes_bytes`] wrote, in order. One the Renderer would refuse, such as
/// a duration that is negative or a count of iterations that is not a number, is left out
/// here rather than sent and turned into a protocol error.
pub(crate) fn read_keyframes(bytes: &[u8]) -> Vec<Animation<'static>> {
    let mut out = Vec::new();
    let mut at = 0;
    while let Some(len) = bytes
        .get(at..at + 4)
        .and_then(|word| <[u8; 4]>::try_from(word).ok())
        .map(|word| u32::from_le_bytes(word) as usize)
    {
        at += 4;
        let Some(batch) = bytes.get(at..at + len) else {
            break;
        };
        at += len;
        if let Ok(mutations) = crate::protocol::decode_batch(batch) {
            for mutation in mutations {
                if let Mutation::StartAnimation(animation) = mutation {
                    out.push(Animation {
                        node_id: animation.node_id,
                        animation_id: animation.animation_id,
                        property: animation.property,
                        slot: animation.slot,
                        direction: animation.direction,
                        fill: animation.fill,
                        play_state: animation.play_state,
                        interpolation: animation.interpolation,
                        start_time_nanos: animation.start_time_nanos,
                        delay_ms: animation.delay_ms,
                        duration_ms: animation.duration_ms,
                        iterations: animation.iterations,
                        origin_x: animation.origin_x,
                        origin_y: animation.origin_y,
                        events: animation.events,
                        keyframes: std::borrow::Cow::Owned(animation.keyframes.into_owned()),
                    });
                }
            }
        }
    }
    out
}
