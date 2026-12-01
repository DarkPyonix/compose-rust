//! The Host's side of the scenes `scripts/parity/scenes.sh` measures, for `--parity-scene=<name>`.
//!
//! Each scene is the screen the renderer's Compose twin of the same name draws
//! (`renderer/macos/src/ParityScenes.kt`), sent the way an application sends it, so the
//! renderer's frame costs and allocation can be held against the twin's:
//!
//! - `driven`: one bar in a component whose width is a state the Host's frame callback writes
//!   every frame. The `Recomposer` composes it again and its diff is the one `SetModifier` of
//!   `Width` the renderer receives.
//! - `css`: the same component, the state written by a transition the Host advances: 300
//!   frames eased in and out, sampled each frame from the frame time the way a CSS transition
//!   on a property the renderer cannot play is stepped by the Host. The same shape of batch
//!   with other values.
//! - `driven_raw`: a control, not a requirement's scene. The same bar with its `SetModifier`
//!   written by hand, no composition, so the cost of the `Recomposer` itself can be told
//!   apart from the renderer's. Its twin is `driven`'s.
//! - `renderer_played`: a hundred boxes, each with an opacity, a turn and a background the
//!   renderer plays. The Host is not called per frame.
//! - `empty`: a frame asked for every frame and answered with no records.
//! - `column` and `lazy_column`: 300 rows of a bar and a text in a column or a lazy column,
//!   the bar of row 150 growing every frame.
//! - `offsets`: a hundred boxes moved every frame.
//!
//! The renderer measures and quits by itself; this side only keeps the frames coming.

use compose_rust::protocol::{HostEvent, Mutation, PropertyValue, ProtocolError};
use compose_rust::runtime::{Composable, MutableState, Recomposer, mutable_state_of};
use compose_rust::schema::{
    AnimatedProperty, Animation, AnimationEvents, Color, ColorInterpolation, FillMode, Keyframe,
    KeyframeValue, Modifier, Paint, PlayState, PlaybackDirection, PropertyKind, Timing,
    TransformFunction, WidgetKind,
};
use compose_rust::ui::*;
use compose_rust::{Batch, Runtime};
use std::borrow::Cow;
use std::task::{Context, Poll};

const ROOT: u32 = 1;
const BAR: u32 = 2;
const LIST: u32 = 2;
const FIRST_ROW: u32 = 1000;
const FIRST_BAR: u32 = 3000;
const FIRST_TEXT: u32 = 5000;
const FIRST_BOX: u32 = 100;
const ROWS: u32 = 300;
const CHANGED_ROW: u32 = 150;

const WHITE: Paint = Paint::Literal(Color(0xFFFF_FFFF));
const RED: Paint = Paint::Literal(Color(0xFFFF_0000));
const BLUE: Paint = Paint::Literal(Color(0xFF00_00FF));

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Scene {
    Driven,
    DrivenRaw,
    Css,
    RendererPlayed,
    Empty,
    Column,
    LazyColumn,
    Offsets,
}

impl Scene {
    pub fn parse(name: &str) -> Option<Self> {
        Some(match name {
            "driven" => Self::Driven,
            "driven_raw" => Self::DrivenRaw,
            "css" => Self::Css,
            "renderer_played" => Self::RendererPlayed,
            "empty" => Self::Empty,
            "column" => Self::Column,
            "lazy_column" => Self::LazyColumn,
            "offsets" => Self::Offsets,
            _ => return None,
        })
    }
}

/// `--parity-scene=<name>`, or `None` when not asked for. An unknown name ends the program.
pub fn argument() -> Option<Scene> {
    let value = std::env::args()
        .find_map(|argument| argument.strip_prefix("--parity-scene=").map(str::to_owned))?;
    match Scene::parse(&value) {
        Some(scene) => Some(scene),
        None => {
            eprintln!("parity-scene: no scene is called {value}");
            std::process::exit(2);
        }
    }
}

/// Width of the bar on frame `frame` of `driven`, as the twin computes it.
fn driven_width(frame: u32) -> f32 {
    10.0 + (frame % 300) as f32
}

/// Width of the bar on frame `frame` of `css`: eased in and out over 300 frames.
fn css_width(frame: u32) -> f32 {
    let t = f64::from(frame % 300) / 300.0;
    (10.0 + 300.0 * (1.0 - (t * std::f64::consts::PI).cos()) / 2.0) as f32
}

/// The runtime for `scene`: a composed component for `driven` and `css`, the hand-written
/// batches for every other scene.
pub fn runtime(scene: Scene) -> std::boxed::Box<dyn Runtime> {
    match scene {
        Scene::Driven | Scene::Css => std::boxed::Box::new(ComponentScene::new(scene)),
        _ => std::boxed::Box::new(ParityScene::new(scene)),
    }
}

/// The bar of `driven` and `css`: a white square holding a red bar whose width is `width`.
#[Composable]
fn WidthBar(width: MutableState<f32>) {
    let current = width.get();
    Box!(
        modifier = compose_rust::ui::Modifier
            .size(400.0, 400.0)
            .background(WHITE),
        {
            Box!(
                modifier = compose_rust::ui::Modifier
                    .height(20.0)
                    .width(current)
                    .background(RED),
                {}
            );
        }
    );
}

/// How long the `css` transition runs, in frames of the frame clock: 300 at 60 Hz.
const CSS_TRANSITION_NANOS: u64 = 5_000_000_000;

/// `driven` and `css` as an application writes them: a component and a state.
pub struct ComponentScene {
    inner: Recomposer,
    width: MutableState<f32>,
    scene: Scene,
    frame: u32,
    started_nanos: Option<u64>,
}

impl ComponentScene {
    pub fn new(scene: Scene) -> Self {
        let width = mutable_state_of(driven_width(0));
        Self {
            inner: Recomposer::new(move || WidthBar(width)),
            width,
            scene,
            frame: 0,
            started_nanos: None,
        }
    }
}

impl Runtime for ComponentScene {
    fn batch(&self) -> &Batch {
        self.inner.batch()
    }

    fn batch_mut(&mut self) -> &mut Batch {
        self.inner.batch_mut()
    }

    fn rebuild(&mut self) {
        self.inner.rebuild();
    }

    /// The frame callback: writes the state, and the composition that follows sends the diff.
    fn render(&mut self, frame_time_nanos: Option<u64>) {
        if let Some(now) = frame_time_nanos {
            self.frame = self.frame.wrapping_add(1);
            let width = match self.scene {
                Scene::Css => {
                    // The transition restarts from the first frame each time it ends, as a
                    // style toggled back and forth would.
                    let started = *self.started_nanos.get_or_insert(now);
                    let elapsed = now.saturating_sub(started) % CSS_TRANSITION_NANOS;
                    let frame = (elapsed * 300 / CSS_TRANSITION_NANOS) as u32;
                    css_width(frame)
                }
                _ => driven_width(self.frame),
            };
            self.width.update(|value| *value = width);
        }
        self.inner.render(frame_time_nanos);
    }

    fn handle_event(&mut self, event: &HostEvent<'_>) -> Result<i64, ProtocolError> {
        self.inner.handle_event(event)
    }

    /// Always ready, so the Host asks for another frame after every one it renders.
    fn poll_work(&mut self, _context: &mut Context<'_>) -> Poll<()> {
        Poll::Ready(())
    }
}

pub struct ParityScene {
    batch: Batch,
    scene: Scene,
    frame: u32,
}

impl ParityScene {
    pub fn new(scene: Scene) -> Self {
        Self {
            batch: Batch::new(),
            scene,
            frame: 0,
        }
    }

    fn create(
        &mut self,
        node_id: u32,
        widget: WidgetKind,
        parent: u32,
        index: u32,
        modifiers: &[Modifier],
    ) {
        self.batch.write(Mutation::Create { node_id, widget });
        for (slot, modifier) in modifiers.iter().enumerate() {
            self.batch.write(Mutation::SetModifier {
                node_id,
                index: slot as u16,
                modifier: modifier.clone(),
            });
        }
        self.batch.write(Mutation::Insert {
            parent_id: parent,
            node_id,
            index,
        });
    }

    fn root(&mut self, width: f32, height: f32) {
        self.batch.write(Mutation::Create {
            node_id: ROOT,
            widget: WidgetKind::AbsoluteBox,
        });
        self.batch.write(Mutation::SetModifier {
            node_id: ROOT,
            index: 0,
            modifier: Modifier::RequiredSize { width, height },
        });
        self.batch.write(Mutation::SetModifier {
            node_id: ROOT,
            index: 1,
            modifier: Modifier::Background(WHITE),
        });
    }

    fn bar_scene(&mut self) {
        self.root(400.0, 400.0);
        self.create(
            BAR,
            WidgetKind::Box,
            ROOT,
            0,
            &[
                Modifier::Height(20.0),
                Modifier::Width(driven_width(0)),
                Modifier::Background(RED),
            ],
        );
    }

    fn played_scene(&mut self) {
        self.root(400.0, 400.0);
        for index in 0..100u32 {
            let node_id = FIRST_BOX + index;
            self.create(
                node_id,
                WidgetKind::Box,
                ROOT,
                index,
                &[
                    Modifier::RequiredSize {
                        width: 20.0,
                        height: 20.0,
                    },
                    Modifier::Offset {
                        x: (index % 10) as f32 * 40.0,
                        y: (index / 10) as f32 * 40.0,
                    },
                    Modifier::Alpha(1.0),
                    Modifier::Transform {
                        a: 1.0,
                        b: 0.0,
                        c: 0.0,
                        d: 1.0,
                        e: 0.0,
                        f: 0.0,
                        origin_x: 0.5,
                        origin_y: 0.5,
                    },
                    Modifier::Background(RED),
                ],
            );
            let played = [
                (
                    AnimatedProperty::Alpha,
                    KeyframeValue::Alpha(0.2),
                    KeyframeValue::Alpha(1.0),
                ),
                (
                    AnimatedProperty::Transform,
                    KeyframeValue::Transform(Cow::Owned(vec![TransformFunction::rotate(0.0)])),
                    KeyframeValue::Transform(Cow::Owned(vec![TransformFunction::rotate(180.0)])),
                ),
                (
                    AnimatedProperty::Background,
                    KeyframeValue::Paint(RED),
                    KeyframeValue::Paint(BLUE),
                ),
            ];
            for (offset, (property, from, to)) in played.into_iter().enumerate() {
                self.batch.write(Mutation::StartAnimation(Animation {
                    node_id,
                    animation_id: index * 3 + offset as u32 + 1,
                    property,
                    slot: 0,
                    direction: PlaybackDirection::Alternate,
                    fill: FillMode::None,
                    play_state: PlayState::Running,
                    interpolation: (property == AnimatedProperty::Background)
                        .then_some(ColorInterpolation::SrgbPremultiplied),
                    start_time_nanos: 0,
                    delay_ms: 0.0,
                    duration_ms: 1000.0,
                    iterations: f32::INFINITY,
                    origin_x: 0.5,
                    origin_y: 0.5,
                    events: AnimationEvents::NONE,
                    keyframes: Cow::Owned(vec![
                        Keyframe {
                            offset: 0.0,
                            timing: Timing::Linear,
                            from_presented: false,
                            value: from,
                        },
                        Keyframe {
                            offset: 1.0,
                            timing: Timing::Linear,
                            from_presented: false,
                            value: to,
                        },
                    ]),
                }));
            }
        }
    }

    fn list_scene(&mut self, lazy: bool) {
        self.root(400.0, 700.0);
        if lazy {
            self.create(
                LIST,
                WidgetKind::LazyColumn,
                ROOT,
                0,
                &[Modifier::Size {
                    width: 400.0,
                    height: 600.0,
                }],
            );
            self.batch.write(Mutation::SetProp {
                node_id: LIST,
                property: PropertyKind::ItemCount,
                value: PropertyValue::Integer(i64::from(ROWS)),
            });
        } else {
            self.create(LIST, WidgetKind::Column, ROOT, 0, &[]);
        }
        for index in 0..ROWS {
            let row = FIRST_ROW + index;
            self.create(row, WidgetKind::Row, LIST, index, &[Modifier::Height(2.0)]);
            if lazy {
                let key = format!("row-{index}");
                self.batch.write(Mutation::SetProp {
                    node_id: row,
                    property: PropertyKind::ItemKey,
                    value: PropertyValue::String(&key),
                });
            }
            self.create(
                FIRST_BAR + index,
                WidgetKind::Box,
                row,
                0,
                &[
                    Modifier::Height(2.0),
                    Modifier::Width(20.0 + (index % 50) as f32),
                    Modifier::Background(RED),
                    Modifier::Border {
                        width: 0.5,
                        paint: BLUE,
                    },
                ],
            );
            let label = format!("row {index}");
            self.batch.write(Mutation::Create {
                node_id: FIRST_TEXT + index,
                widget: WidgetKind::Text,
            });
            self.batch.write(Mutation::SetProp {
                node_id: FIRST_TEXT + index,
                property: PropertyKind::Text,
                value: PropertyValue::String(&label),
            });
            self.batch.write(Mutation::Insert {
                parent_id: row,
                node_id: FIRST_TEXT + index,
                index: 1,
            });
        }
    }

    fn offsets_scene(&mut self) {
        self.root(400.0, 400.0);
        for index in 0..100u32 {
            self.create(
                FIRST_BOX + index,
                WidgetKind::Box,
                ROOT,
                index,
                &[
                    Modifier::RequiredSize {
                        width: 10.0,
                        height: 10.0,
                    },
                    Modifier::Background(RED),
                    Modifier::Offset { x: 0.0, y: 0.0 },
                ],
            );
        }
    }
}

impl Runtime for ParityScene {
    fn batch(&self) -> &Batch {
        &self.batch
    }

    fn batch_mut(&mut self) -> &mut Batch {
        &mut self.batch
    }

    fn rebuild(&mut self) {
        match self.scene {
            Scene::Driven | Scene::DrivenRaw | Scene::Css | Scene::Empty => self.bar_scene(),
            Scene::RendererPlayed => self.played_scene(),
            Scene::Column => self.list_scene(false),
            Scene::LazyColumn => self.list_scene(true),
            Scene::Offsets => self.offsets_scene(),
        }
    }

    /// One frame's records, inside a frame only: a render with no frame time is an event's.
    fn render(&mut self, frame_time_nanos: Option<u64>) {
        if frame_time_nanos.is_none() {
            return;
        }
        self.frame = self.frame.wrapping_add(1);
        let frame = self.frame;
        match self.scene {
            Scene::Driven | Scene::DrivenRaw | Scene::Css => {
                let width = if self.scene == Scene::Css {
                    css_width(frame)
                } else {
                    driven_width(frame)
                };
                self.batch.write(Mutation::SetModifier {
                    node_id: BAR,
                    index: 1,
                    modifier: Modifier::Width(width),
                });
            }
            Scene::Column | Scene::LazyColumn => {
                self.batch.write(Mutation::SetModifier {
                    node_id: FIRST_BAR + CHANGED_ROW,
                    index: 1,
                    modifier: Modifier::Width(30.0 + (frame % 300) as f32),
                });
            }
            Scene::Offsets => {
                for index in 0..100u32 {
                    self.batch.write(Mutation::SetModifier {
                        node_id: FIRST_BOX + index,
                        index: 2,
                        modifier: Modifier::Offset {
                            x: (frame % 300) as f32,
                            y: (frame % 200) as f32,
                        },
                    });
                }
            }
            Scene::Empty | Scene::RendererPlayed => {}
        }
    }

    fn handle_event(&mut self, _event: &HostEvent<'_>) -> Result<i64, ProtocolError> {
        Ok(0)
    }

    /// Every scene but the one the renderer plays asks for the next frame after each one.
    fn poll_work(&mut self, _context: &mut Context<'_>) -> Poll<()> {
        if self.scene == Scene::RendererPlayed {
            Poll::Pending
        } else {
            Poll::Ready(())
        }
    }
}
