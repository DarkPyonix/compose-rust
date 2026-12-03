//! The closed drawing command set a `Canvas` node carries.
//!
//! The Renderer is compiled ahead of time, so drawing code cannot cross the boundary. A
//! fixed vocabulary of commands does instead. Every command is the same 36 bytes, which is
//! what lets a reader skip a command it does not know. Anything longer than a record, a
//! path's points and verbs or a label's text, sits in the list's data area behind the
//! records and is pointed at by an offset from the start of the list, so the list is one
//! value that decodes on its own and holds no pointers.
//!
//! Colour is a [`Paint`], never a raw colour, so a canvas can draw in a `ColorRole` and the
//! design system still decides what that role looks like.

use crate::protocol::ProtocolError;
use crate::schema::{Alignment, Paint, TypeRole};
pub use crate::schema::{PathFillType, PathVerb, StrokeCap, StrokeJoin};
use std::rc::Rc;

/// Bytes of one command record: tag, length, paint, then six 32-bit words.
pub const COMMAND_LEN: usize = 36;
/// Bytes of one path point in the data area: `x` then `y`, each an `f32`.
pub const POINT_LEN: usize = 8;

pub const TAG_LINE: u16 = 1;
pub const TAG_RECT: u16 = 2;
pub const TAG_ROUND_RECT: u16 = 3;
pub const TAG_CIRCLE: u16 = 4;
pub const TAG_ARC: u16 = 5;
/// Once `PolylineRef`, which named a point asset. No asset kind ever held points, so it
/// never drew anything, and a `Path` draws the same line. The tag is never reused.
pub const TAG_RETIRED_POLYLINE_REF: u16 = 6;
pub const TAG_TEXT_AT: u16 = 7;
pub const TAG_PATH: u16 = 8;

/// Tags that once named a command and no longer do, with the name they had. A list that
/// uses one is reported and the record is not drawn.
pub const RETIRED_DRAW_TAGS: &[(u16, &str)] = &[(TAG_RETIRED_POLYLINE_REF, "PolylineRef")];

/// How one of the six words of a command is read back.
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum DrawFieldType {
    /// A dp measurement, or degrees for an arc.
    Float,
    /// A count, a length or a packed set of small values.
    U32,
    /// A role enum, named so codegen can emit the matching Kotlin type.
    Role(&'static str),
    /// A byte offset from the start of the list into its data area. The smallest one a
    /// list holds is where its records end.
    DataOffset,
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub struct DrawFieldSchema {
    pub name: &'static str,
    pub ty: DrawFieldType,
    /// Which of the six words, counting from zero.
    pub word: u8,
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub struct DrawCommandSchema {
    pub name: &'static str,
    pub tag: u16,
    pub fields: &'static [DrawFieldSchema],
}

const fn float(name: &'static str, word: u8) -> DrawFieldSchema {
    DrawFieldSchema {
        name,
        ty: DrawFieldType::Float,
        word,
    }
}

const fn unsigned(name: &'static str, word: u8) -> DrawFieldSchema {
    DrawFieldSchema {
        name,
        ty: DrawFieldType::U32,
        word,
    }
}

const fn data_offset(name: &'static str, word: u8) -> DrawFieldSchema {
    DrawFieldSchema {
        name,
        ty: DrawFieldType::DataOffset,
        word,
    }
}

/// Every command in wire order. A command is only ever appended. One that is retired
/// leaves this table and its tag moves to [`RETIRED_DRAW_TAGS`], so no tag means two
/// things.
pub const DRAW_COMMAND_SCHEMA: &[DrawCommandSchema] = &[
    DrawCommandSchema {
        name: "Line",
        tag: TAG_LINE,
        fields: &[
            float("x1", 0),
            float("y1", 1),
            float("x2", 2),
            float("y2", 3),
            float("strokeWidth", 4),
        ],
    },
    DrawCommandSchema {
        name: "Rect",
        tag: TAG_RECT,
        fields: &[
            float("x", 0),
            float("y", 1),
            float("width", 2),
            float("height", 3),
            // Zero fills the rectangle rather than stroking an invisible outline.
            float("strokeWidth", 4),
        ],
    },
    DrawCommandSchema {
        name: "RoundRect",
        tag: TAG_ROUND_RECT,
        fields: &[
            float("x", 0),
            float("y", 1),
            float("width", 2),
            float("height", 3),
            float("radius", 4),
            float("strokeWidth", 5),
        ],
    },
    DrawCommandSchema {
        name: "Circle",
        tag: TAG_CIRCLE,
        fields: &[
            float("centerX", 0),
            float("centerY", 1),
            float("radius", 2),
            float("strokeWidth", 3),
        ],
    },
    DrawCommandSchema {
        name: "Arc",
        tag: TAG_ARC,
        fields: &[
            float("centerX", 0),
            float("centerY", 1),
            float("radius", 2),
            float("startDegrees", 3),
            float("sweepDegrees", 4),
            float("strokeWidth", 5),
        ],
    },
    DrawCommandSchema {
        name: "TextAt",
        tag: TAG_TEXT_AT,
        fields: &[
            data_offset("textOffset", 0),
            unsigned("textLength", 1),
            float("x", 2),
            float("y", 3),
            DrawFieldSchema {
                name: "typeRole",
                ty: DrawFieldType::Role("TypeRole"),
                word: 4,
            },
            // An `Alignment` tag, or 0 for `TopStart`. Read as a number rather than a role
            // so that an unknown value still draws the text, at `TopStart`, and is
            // reported, instead of losing the label.
            unsigned("alignment", 5),
        ],
    },
    DrawCommandSchema {
        name: "Path",
        tag: TAG_PATH,
        fields: &[
            data_offset("dataOffset", 0),
            unsigned("verbCount", 1),
            unsigned("pointCount", 2),
            // Zero fills the path, anything else strokes it at that many dp.
            float("strokeWidth", 3),
            // Byte 0 the fill type, byte 1 the cap, byte 2 the join, byte 3 zero. A zero
            // byte is Compose's default for that field.
            unsigned("style", 4),
            unsigned("reserved", 5),
        ],
    },
];

/// The fill type, cap and join one `Path` command draws with, packed into one word.
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub struct PathStyle {
    pub fill_type: PathFillType,
    pub cap: StrokeCap,
    pub join: StrokeJoin,
}

impl Default for PathStyle {
    fn default() -> Self {
        Self {
            fill_type: PathFillType::NonZero,
            cap: StrokeCap::Butt,
            join: StrokeJoin::Miter,
        }
    }
}

impl PathStyle {
    pub fn to_bits(self) -> u32 {
        u32::from(u16::from(self.fill_type))
            | (u32::from(u16::from(self.cap)) << 8)
            | (u32::from(u16::from(self.join)) << 16)
    }

    /// `None` where a byte names no value or the fourth byte is not zero. A zero byte is
    /// the default for its field, which is what a writer that leaves it out means.
    pub fn from_bits(bits: u32) -> Option<Self> {
        if bits >> 24 != 0 {
            return None;
        }
        let byte = |shift: u32| ((bits >> shift) & 0xff) as u16;
        let defaults = Self::default();
        Some(Self {
            fill_type: match byte(0) {
                0 => defaults.fill_type,
                tag => PathFillType::try_from(tag).ok()?,
            },
            cap: match byte(8) {
                0 => defaults.cap,
                tag => StrokeCap::try_from(tag).ok()?,
            },
            join: match byte(16) {
                0 => defaults.join,
                tag => StrokeJoin::try_from(tag).ok()?,
            },
        })
    }
}

/// How many points a verb consumes.
pub const fn verb_points(verb: PathVerb) -> u32 {
    match verb {
        PathVerb::MoveTo | PathVerb::LineTo => 1,
        PathVerb::QuadraticTo => 2,
        PathVerb::CubicTo => 3,
        PathVerb::Close => 0,
    }
}

/// One drawing command. Coordinates are dp from the widget's top-left corner.
#[derive(Clone, Copy, Debug, PartialEq)]
pub enum DrawCommand {
    Line {
        paint: Paint,
        x1: f32,
        y1: f32,
        x2: f32,
        y2: f32,
        stroke_width: f32,
    },
    /// A stroke width of zero fills the rectangle.
    Rect {
        paint: Paint,
        x: f32,
        y: f32,
        width: f32,
        height: f32,
        stroke_width: f32,
    },
    RoundRect {
        paint: Paint,
        x: f32,
        y: f32,
        width: f32,
        height: f32,
        radius: f32,
        stroke_width: f32,
    },
    Circle {
        paint: Paint,
        center_x: f32,
        center_y: f32,
        radius: f32,
        stroke_width: f32,
    },
    Arc {
        paint: Paint,
        center_x: f32,
        center_y: f32,
        radius: f32,
        start_degrees: f32,
        sweep_degrees: f32,
        stroke_width: f32,
    },
    /// The text bytes sit in the list's data area, and the offset is measured from the
    /// start of the list, so the list decodes on its own. `alignment` says which point of
    /// the text's box sits on (`x`, `y`).
    TextAt {
        paint: Paint,
        text_offset: u32,
        text_length: u32,
        x: f32,
        y: f32,
        type_role: TypeRole,
        alignment: Alignment,
    },
    /// A path of lines and curves. Its points and verbs sit in the list's data area at
    /// `data_offset`, measured from the start of the list: `point_count` points of eight
    /// bytes, then `verb_count` one-byte verbs. A stroke width of zero fills it.
    Path {
        paint: Paint,
        data_offset: u32,
        verb_count: u32,
        point_count: u32,
        stroke_width: f32,
        style: PathStyle,
    },
}

impl DrawCommand {
    pub const fn tag(&self) -> u16 {
        match self {
            Self::Line { .. } => TAG_LINE,
            Self::Rect { .. } => TAG_RECT,
            Self::RoundRect { .. } => TAG_ROUND_RECT,
            Self::Circle { .. } => TAG_CIRCLE,
            Self::Arc { .. } => TAG_ARC,
            Self::TextAt { .. } => TAG_TEXT_AT,
            Self::Path { .. } => TAG_PATH,
        }
    }

    pub const fn paint(&self) -> Paint {
        match *self {
            Self::Line { paint, .. }
            | Self::Rect { paint, .. }
            | Self::RoundRect { paint, .. }
            | Self::Circle { paint, .. }
            | Self::Arc { paint, .. }
            | Self::TextAt { paint, .. }
            | Self::Path { paint, .. } => paint,
        }
    }

    /// Where this command's bytes start in the data area, for the commands that have any.
    pub const fn data_offset(&self) -> Option<u32> {
        match *self {
            Self::TextAt { text_offset, .. } => Some(text_offset),
            Self::Path { data_offset, .. } => Some(data_offset),
            _ => None,
        }
    }

    /// The six words, in order, as raw 32-bit patterns.
    fn words(&self) -> [u32; 6] {
        let mut words = [0_u32; 6];
        match *self {
            Self::Line {
                x1,
                y1,
                x2,
                y2,
                stroke_width,
                ..
            } => {
                words[0] = x1.to_bits();
                words[1] = y1.to_bits();
                words[2] = x2.to_bits();
                words[3] = y2.to_bits();
                words[4] = stroke_width.to_bits();
            }
            Self::Rect {
                x,
                y,
                width,
                height,
                stroke_width,
                ..
            } => {
                words[0] = x.to_bits();
                words[1] = y.to_bits();
                words[2] = width.to_bits();
                words[3] = height.to_bits();
                words[4] = stroke_width.to_bits();
            }
            Self::RoundRect {
                x,
                y,
                width,
                height,
                radius,
                stroke_width,
                ..
            } => {
                words[0] = x.to_bits();
                words[1] = y.to_bits();
                words[2] = width.to_bits();
                words[3] = height.to_bits();
                words[4] = radius.to_bits();
                words[5] = stroke_width.to_bits();
            }
            Self::Circle {
                center_x,
                center_y,
                radius,
                stroke_width,
                ..
            } => {
                words[0] = center_x.to_bits();
                words[1] = center_y.to_bits();
                words[2] = radius.to_bits();
                words[3] = stroke_width.to_bits();
            }
            Self::Arc {
                center_x,
                center_y,
                radius,
                start_degrees,
                sweep_degrees,
                stroke_width,
                ..
            } => {
                words[0] = center_x.to_bits();
                words[1] = center_y.to_bits();
                words[2] = radius.to_bits();
                words[3] = start_degrees.to_bits();
                words[4] = sweep_degrees.to_bits();
                words[5] = stroke_width.to_bits();
            }
            Self::TextAt {
                text_offset,
                text_length,
                x,
                y,
                type_role,
                alignment,
                ..
            } => {
                words[0] = text_offset;
                words[1] = text_length;
                words[2] = x.to_bits();
                words[3] = y.to_bits();
                words[4] = u32::from(type_role as u16);
                // `TopStart` is written as 0, the value a list from before alignment
                // existed carries, so those lists stay byte for byte what they were.
                words[5] = match alignment {
                    Alignment::TopStart => 0,
                    other => u32::from(u16::from(other)),
                };
            }
            Self::Path {
                data_offset,
                verb_count,
                point_count,
                stroke_width,
                style,
                ..
            } => {
                words[0] = data_offset;
                words[1] = verb_count;
                words[2] = point_count;
                words[3] = stroke_width.to_bits();
                words[4] = style.to_bits();
            }
        }
        words
    }

    fn write_to(&self, output: &mut Vec<u8>) {
        output.extend_from_slice(&self.tag().to_le_bytes());
        output.extend_from_slice(&(COMMAND_LEN as u16).to_le_bytes());
        output.extend_from_slice(&self.paint().to_bits().to_le_bytes());
        for word in self.words() {
            output.extend_from_slice(&word.to_le_bytes());
        }
    }

    /// Reads the record at position `index` of its list. Every way a record can fail to be
    /// a command is [`ProtocolError::InvalidDrawCommand`] naming `index`, except a length
    /// that is not 36, which is [`ProtocolError::InvalidRecordLength`] because nothing
    /// after it can be found either.
    fn read_from(record: &[u8], index: u32) -> Result<Self, ProtocolError> {
        let invalid = ProtocolError::InvalidDrawCommand {
            command: index,
            verb: None,
        };
        let tag = u16::from_le_bytes([record[0], record[1]]);
        let length = u16::from_le_bytes([record[2], record[3]]);
        if usize::from(length) != COMMAND_LEN {
            return Err(ProtocolError::InvalidRecordLength);
        }
        let paint_bits = u64::from_le_bytes(record[4..12].try_into().expect("eight bytes"));
        let paint = Paint::from_bits(paint_bits).ok_or(invalid.clone())?;
        let word = |index: usize| {
            let start = 12 + index * 4;
            u32::from_le_bytes(
                record[start..start + 4]
                    .try_into()
                    .expect("four bytes inside a 36 byte record"),
            )
        };
        let real = |index: usize| f32::from_bits(word(index));
        Ok(match tag {
            TAG_LINE => Self::Line {
                paint,
                x1: real(0),
                y1: real(1),
                x2: real(2),
                y2: real(3),
                stroke_width: real(4),
            },
            TAG_RECT => Self::Rect {
                paint,
                x: real(0),
                y: real(1),
                width: real(2),
                height: real(3),
                stroke_width: real(4),
            },
            TAG_ROUND_RECT => Self::RoundRect {
                paint,
                x: real(0),
                y: real(1),
                width: real(2),
                height: real(3),
                radius: real(4),
                stroke_width: real(5),
            },
            TAG_CIRCLE => Self::Circle {
                paint,
                center_x: real(0),
                center_y: real(1),
                radius: real(2),
                stroke_width: real(3),
            },
            TAG_ARC => Self::Arc {
                paint,
                center_x: real(0),
                center_y: real(1),
                radius: real(2),
                start_degrees: real(3),
                sweep_degrees: real(4),
                stroke_width: real(5),
            },
            TAG_TEXT_AT => {
                let raw_role = u16::try_from(word(4)).map_err(|_| invalid.clone())?;
                let type_role = TypeRole::try_from(raw_role).map_err(|()| invalid.clone())?;
                let alignment = match word(5) {
                    0 => Alignment::TopStart,
                    raw => u16::try_from(raw)
                        .ok()
                        .and_then(|raw| Alignment::try_from(raw).ok())
                        .ok_or(invalid.clone())?,
                };
                Self::TextAt {
                    paint,
                    text_offset: word(0),
                    text_length: word(1),
                    x: real(2),
                    y: real(3),
                    type_role,
                    alignment,
                }
            }
            TAG_PATH => {
                if word(5) != 0 {
                    return Err(invalid);
                }
                Self::Path {
                    paint,
                    data_offset: word(0),
                    verb_count: word(1),
                    point_count: word(2),
                    stroke_width: real(3),
                    style: PathStyle::from_bits(word(4)).ok_or(invalid.clone())?,
                }
            }
            _ => return Err(invalid),
        })
    }
}

/// A shape made of lines and curves, in the order they are drawn.
///
/// The names are Compose `Path`'s, so a path reads the same on both sides. A `Path` is a
/// Host value: it costs nothing on the wire until a [`DrawListBuilder`] writes it into a
/// list, and a list that draws it twice, filled and stroked, carries it once.
#[derive(Clone, Debug, PartialEq)]
pub struct Path {
    verbs: Vec<PathVerb>,
    points: Vec<(f32, f32)>,
    fill_type: PathFillType,
}

impl Default for Path {
    fn default() -> Self {
        Self::new()
    }
}

impl Path {
    pub const fn new() -> Self {
        Self {
            verbs: Vec::new(),
            points: Vec::new(),
            fill_type: PathFillType::NonZero,
        }
    }

    /// Starts a new contour at (`x`, `y`). Every path starts with one.
    pub fn move_to(mut self, x: f32, y: f32) -> Self {
        self.verbs.push(PathVerb::MoveTo);
        self.points.push((x, y));
        self
    }

    pub fn line_to(mut self, x: f32, y: f32) -> Self {
        self.verbs.push(PathVerb::LineTo);
        self.points.push((x, y));
        self
    }

    /// A quadratic curve through the control point (`x1`, `y1`) to (`x2`, `y2`).
    pub fn quadratic_to(mut self, x1: f32, y1: f32, x2: f32, y2: f32) -> Self {
        self.verbs.push(PathVerb::QuadraticTo);
        self.points.extend_from_slice(&[(x1, y1), (x2, y2)]);
        self
    }

    /// A cubic curve through the control points (`x1`, `y1`) and (`x2`, `y2`) to
    /// (`x3`, `y3`).
    pub fn cubic_to(mut self, x1: f32, y1: f32, x2: f32, y2: f32, x3: f32, y3: f32) -> Self {
        self.verbs.push(PathVerb::CubicTo);
        self.points
            .extend_from_slice(&[(x1, y1), (x2, y2), (x3, y3)]);
        self
    }

    /// Closes the current contour with a straight line back to where it started.
    pub fn close(mut self) -> Self {
        self.verbs.push(PathVerb::Close);
        self
    }

    /// Which side of a self-crossing path is inside when it is filled.
    pub fn fill_type(mut self, fill_type: PathFillType) -> Self {
        self.fill_type = fill_type;
        self
    }

    /// Straight lines through `points`, in order. Empty for no points.
    pub fn polyline(points: &[(f32, f32)]) -> Self {
        let mut path = Self::new();
        let Some((&(x, y), rest)) = points.split_first() else {
            return path;
        };
        path.verbs.reserve(points.len());
        path.points.reserve(points.len());
        path = path.move_to(x, y);
        for &(x, y) in rest {
            path = path.line_to(x, y);
        }
        path
    }

    /// A smooth curve through `points` that never overshoots them: between two points it
    /// stays inside their vertical range, so a chart line does not dip below zero or peak
    /// above its highest sample. The points are expected in increasing `x`, as a series
    /// is. This is the Fritsch-Carlson monotone cubic, computed here on the Host; the wire
    /// carries the cubic segments it produces.
    pub fn monotone_cubic_through(points: &[(f32, f32)]) -> Self {
        let count = points.len();
        if count < 3 {
            return Self::polyline(points);
        }
        // The secant slope of each interval, then a tangent at each point.
        let slopes: Vec<f32> = points
            .windows(2)
            .map(|pair| {
                let width = pair[1].0 - pair[0].0;
                if width == 0.0 {
                    0.0
                } else {
                    (pair[1].1 - pair[0].1) / width
                }
            })
            .collect();
        let mut tangents = vec![0.0_f32; count];
        tangents[0] = slopes[0];
        tangents[count - 1] = slopes[count - 2];
        for index in 1..count - 1 {
            let (before, after) = (slopes[index - 1], slopes[index]);
            tangents[index] = if before * after <= 0.0 {
                0.0
            } else {
                (before + after) / 2.0
            };
        }
        // Where a tangent is steep enough to overshoot its interval, scale both ends back.
        for index in 0..count - 1 {
            let slope = slopes[index];
            if slope == 0.0 {
                tangents[index] = 0.0;
                tangents[index + 1] = 0.0;
                continue;
            }
            let a = tangents[index] / slope;
            let b = tangents[index + 1] / slope;
            let length = a * a + b * b;
            if length > 9.0 {
                let scale = 3.0 / length.sqrt();
                tangents[index] = scale * a * slope;
                tangents[index + 1] = scale * b * slope;
            }
        }
        let mut path = Self::new();
        path.verbs.reserve(count);
        path.points.reserve(1 + (count - 1) * 3);
        path = path.move_to(points[0].0, points[0].1);
        for index in 0..count - 1 {
            let (x0, y0) = points[index];
            let (x1, y1) = points[index + 1];
            let third = (x1 - x0) / 3.0;
            if third == 0.0 {
                path = path.line_to(x1, y1);
                continue;
            }
            path = path.cubic_to(
                x0 + third,
                y0 + tangents[index] * third,
                x1 - third,
                y1 - tangents[index + 1] * third,
                x1,
                y1,
            );
        }
        path
    }

    pub fn verbs(&self) -> &[PathVerb] {
        &self.verbs
    }

    pub fn points(&self) -> &[(f32, f32)] {
        &self.points
    }

    /// The fill type [`Path::fill_type`] set, `NonZero` when nothing did.
    pub fn fill_rule(&self) -> PathFillType {
        self.fill_type
    }

    pub fn is_empty(&self) -> bool {
        self.verbs.is_empty()
    }
}

/// How a path is stroked: its width in dp, and how its ends and corners are drawn.
#[derive(Clone, Copy, Debug, PartialEq)]
pub struct Stroke {
    /// In dp, never scaled by a view box. Zero fills instead of stroking, as it does for
    /// every other command.
    pub width: f32,
    pub cap: StrokeCap,
    pub join: StrokeJoin,
}

impl Stroke {
    /// A stroke `width` dp wide with Compose's defaults: butt ends and mitred corners.
    pub const fn new(width: f32) -> Self {
        Self {
            width,
            cap: StrokeCap::Butt,
            join: StrokeJoin::Miter,
        }
    }

    /// Round ends and round corners, which is what a chart line usually wants.
    pub const fn round(mut self) -> Self {
        self.cap = StrokeCap::Round;
        self.join = StrokeJoin::Round;
        self
    }

    pub const fn cap(mut self, cap: StrokeCap) -> Self {
        self.cap = cap;
        self
    }

    pub const fn join(mut self, join: StrokeJoin) -> Self {
        self.join = join;
        self
    }
}

/// An encoded drawing command list, ready to go on the wire as one property value.
///
/// Cloning shares the bytes, and equality compares them, so a frame that rebuilds the same
/// list produces no `SetProp` at all: the runtime compares the attribute and skips it.
#[derive(Clone, Default, PartialEq)]
pub struct DrawList {
    bytes: Option<Rc<[u8]>>,
    view_box: Option<(f32, f32)>,
}

impl Eq for DrawList {}

impl std::fmt::Debug for DrawList {
    fn fmt(&self, formatter: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        formatter
            .debug_struct("DrawList")
            .field("bytes", &self.as_bytes().len())
            .field("view_box", &self.view_box)
            .finish()
    }
}

impl DrawList {
    pub fn builder() -> DrawListBuilder {
        DrawListBuilder::default()
    }

    /// Adopts an already encoded list, which is what the protocol vectors carry.
    pub fn from_bytes(bytes: impl Into<Rc<[u8]>>) -> Self {
        Self {
            bytes: Some(bytes.into()),
            view_box: None,
        }
    }

    /// The reference `(width, height)` coordinate space this list's commands were written
    /// in, or `None` when coordinates are in dp.
    pub fn view_box(&self) -> Option<(f32, f32)> {
        self.view_box
    }

    pub fn as_bytes(&self) -> &[u8] {
        self.bytes.as_deref().unwrap_or(&[])
    }

    pub fn is_empty(&self) -> bool {
        self.as_bytes().is_empty()
    }

    /// The commands, in order. Errors if the bytes are not a well-formed list.
    pub fn decode(&self) -> Result<Vec<DrawCommand>, ProtocolError> {
        decode_commands(self.as_bytes())
    }

    /// The string a `TextAt` command points at.
    pub fn text_at(&self, offset: u32, length: u32) -> Result<&str, ProtocolError> {
        let bytes = self.as_bytes();
        let start = usize::try_from(offset).map_err(|_| ProtocolError::LengthOverflow)?;
        let len = usize::try_from(length).map_err(|_| ProtocolError::LengthOverflow)?;
        let end = start
            .checked_add(len)
            .ok_or(ProtocolError::InvalidStringRange)?;
        let slice = bytes
            .get(start..end)
            .ok_or(ProtocolError::InvalidStringRange)?;
        std::str::from_utf8(slice).map_err(|_| ProtocolError::InvalidUtf8)
    }

    /// The path a `Path` command points at, read back out of the data area. The fill type
    /// is the command's, not the data's, so the result has the default `NonZero`.
    pub fn path_at(
        &self,
        data_offset: u32,
        verb_count: u32,
        point_count: u32,
    ) -> Result<Path, ProtocolError> {
        let (points, verbs) = path_data(self.as_bytes(), data_offset, verb_count, point_count)
            .ok_or(ProtocolError::LengthOverflow)?;
        let mut path = Path::new();
        path.points.reserve(points.len() / POINT_LEN);
        for point in points.chunks_exact(POINT_LEN) {
            path.points.push((
                f32::from_le_bytes(point[0..4].try_into().expect("four bytes")),
                f32::from_le_bytes(point[4..8].try_into().expect("four bytes")),
            ));
        }
        for &verb in verbs {
            path.verbs.push(
                PathVerb::try_from(u16::from(verb))
                    .map_err(|()| ProtocolError::InvalidTag(u16::from(verb)))?,
            );
        }
        Ok(path)
    }
}

/// The point bytes and the verb bytes of one path, or `None` where they do not fit in the
/// list or their length overflows.
fn path_data(
    bytes: &[u8],
    data_offset: u32,
    verb_count: u32,
    point_count: u32,
) -> Option<(&[u8], &[u8])> {
    let start = usize::try_from(data_offset).ok()?;
    let points_len = usize::try_from(point_count).ok()?.checked_mul(POINT_LEN)?;
    let verbs_start = start.checked_add(points_len)?;
    let end = verbs_start.checked_add(usize::try_from(verb_count).ok()?)?;
    Some((bytes.get(start..verbs_start)?, bytes.get(verbs_start..end)?))
}

/// Checks a `Path` command's data: every verb known, a `MoveTo` first, the points the verbs
/// use adding up to `point_count`, every coordinate finite, all of it inside the list and
/// past its records.
fn check_path(
    bytes: &[u8],
    records_end: usize,
    index: u32,
    command: &DrawCommand,
) -> Result<(), ProtocolError> {
    let DrawCommand::Path {
        data_offset,
        verb_count,
        point_count,
        stroke_width,
        ..
    } = *command
    else {
        return Ok(());
    };
    let invalid = |verb: Option<u32>| ProtocolError::InvalidDrawCommand {
        command: index,
        verb,
    };
    if !stroke_width.is_finite() || stroke_width < 0.0 {
        return Err(invalid(None));
    }
    if verb_count == 0 && point_count == 0 {
        return Ok(());
    }
    if (data_offset as usize) < records_end {
        return Err(invalid(None));
    }
    let (points, verbs) =
        path_data(bytes, data_offset, verb_count, point_count).ok_or(invalid(None))?;
    let mut used: u64 = 0;
    for (position, &raw) in verbs.iter().enumerate() {
        let at = Some(position as u32);
        let verb = PathVerb::try_from(u16::from(raw)).map_err(|()| invalid(at))?;
        if position == 0 && verb != PathVerb::MoveTo {
            return Err(invalid(at));
        }
        used += u64::from(verb_points(verb));
        if used > u64::from(point_count) {
            return Err(invalid(at));
        }
    }
    if used != u64::from(point_count) {
        return Err(invalid(None));
    }
    for coordinate in points.chunks_exact(4) {
        if !f32::from_le_bytes(coordinate.try_into().expect("four bytes")).is_finite() {
            return Err(invalid(None));
        }
    }
    Ok(())
}

/// Decodes a command list: fixed-size records, then the data area the records point into.
///
/// The records end at the smallest data offset any of them carries. Binary point data can
/// look like a record by chance, so where the records stop cannot be guessed from the
/// bytes; a list with no data offsets is records all the way to its end. Any record that
/// is not a command it can draw, a path whose data does not hold together, or text with
/// an alignment nobody defined is an error naming the record.
pub fn decode_commands(bytes: &[u8]) -> Result<Vec<DrawCommand>, ProtocolError> {
    let mut commands = Vec::new();
    let mut end = bytes.len();
    let mut position = 0;
    let mut index = 0_u32;
    while position + COMMAND_LEN <= end {
        let record = &bytes[position..position + COMMAND_LEN];
        let command = DrawCommand::read_from(record, index)?;
        if let Some(offset) = command.data_offset() {
            let offset = offset as usize;
            if offset >= position + COMMAND_LEN && offset < end {
                end = offset;
            }
        }
        commands.push(command);
        position += COMMAND_LEN;
        index += 1;
    }
    for (index, command) in commands.iter().enumerate() {
        check_path(bytes, position, index as u32, command)?;
    }
    Ok(commands)
}

/// Builds a command list. Each call appends one fixed-size record. A path's points and
/// verbs go to the path data and a label's bytes to the text, and [`DrawListBuilder::build`]
/// lays them out records first, then path data, then text.
#[derive(Debug, Default)]
pub struct DrawListBuilder {
    records: Vec<u8>,
    paths: Vec<u8>,
    text: Vec<u8>,
    view_box: Option<(f32, f32)>,
}

impl DrawListBuilder {
    pub fn with_capacity(commands: usize, text_bytes: usize) -> Self {
        Self {
            records: Vec::with_capacity(commands * COMMAND_LEN),
            paths: Vec::new(),
            text: Vec::with_capacity(text_bytes),
            view_box: None,
        }
    }

    /// Room for `points` path points and `verbs` path verbs, so a chart that knows its
    /// series lengths writes them without growing the buffer.
    pub fn reserve_paths(mut self, points: usize, verbs: usize) -> Self {
        self.paths.reserve(points * POINT_LEN + verbs);
        self
    }

    /// Interprets command coordinates in a `(width, height)` reference coordinate space
    /// scaled to the `Canvas` container's measured size. Stroke widths stay in dp.
    pub fn view_box(mut self, width: f32, height: f32) -> Self {
        self.view_box = Some((width, height));
        self
    }

    /// Interprets command coordinates as `0.0..=1.0` fractions of the `Canvas` container's
    /// width and height. Stroke widths stay in dp.
    pub fn fractional(self) -> Self {
        self.view_box(1.0, 1.0)
    }

    /// Appends any command. A `TextAt` offset is taken as relative to the text this builder
    /// holds and a `Path` offset as relative to its path data, and [`DrawListBuilder::build`]
    /// moves both to the start of the list. Prefer [`DrawListBuilder::text`] and
    /// [`DrawListBuilder::path`], which write the data as well.
    pub fn push(mut self, command: DrawCommand) -> Self {
        command.write_to(&mut self.records);
        self
    }

    /// Appends a record as raw bytes, written exactly as given. It exists so the protocol
    /// vector can keep a retired command where it always was, and so tests can write a
    /// record no builder call would.
    #[doc(hidden)]
    pub fn push_raw(mut self, record: [u8; COMMAND_LEN]) -> Self {
        self.records.extend_from_slice(&record);
        self
    }

    pub fn line(self, paint: Paint, x1: f32, y1: f32, x2: f32, y2: f32, stroke_width: f32) -> Self {
        self.push(DrawCommand::Line {
            paint,
            x1,
            y1,
            x2,
            y2,
            stroke_width,
        })
    }

    /// A stroke width of zero fills the rectangle.
    pub fn rect(
        self,
        paint: Paint,
        x: f32,
        y: f32,
        width: f32,
        height: f32,
        stroke_width: f32,
    ) -> Self {
        self.push(DrawCommand::Rect {
            paint,
            x,
            y,
            width,
            height,
            stroke_width,
        })
    }

    #[allow(clippy::too_many_arguments)]
    pub fn round_rect(
        self,
        paint: Paint,
        x: f32,
        y: f32,
        width: f32,
        height: f32,
        radius: f32,
        stroke_width: f32,
    ) -> Self {
        self.push(DrawCommand::RoundRect {
            paint,
            x,
            y,
            width,
            height,
            radius,
            stroke_width,
        })
    }

    pub fn circle(
        self,
        paint: Paint,
        center_x: f32,
        center_y: f32,
        radius: f32,
        stroke_width: f32,
    ) -> Self {
        self.push(DrawCommand::Circle {
            paint,
            center_x,
            center_y,
            radius,
            stroke_width,
        })
    }

    #[allow(clippy::too_many_arguments)]
    pub fn arc(
        self,
        paint: Paint,
        center_x: f32,
        center_y: f32,
        radius: f32,
        start_degrees: f32,
        sweep_degrees: f32,
        stroke_width: f32,
    ) -> Self {
        self.push(DrawCommand::Arc {
            paint,
            center_x,
            center_y,
            radius,
            start_degrees,
            sweep_degrees,
            stroke_width,
        })
    }

    /// Fills `path` with `paint`, which may be a registered brush.
    pub fn fill_path(self, path: &Path, paint: Paint) -> Self {
        self.path(path, Some(paint), None)
    }

    /// Strokes `path` with `paint` at `stroke`'s width, cap and join.
    pub fn stroke_path(self, path: &Path, paint: Paint, stroke: Stroke) -> Self {
        self.path(path, None, Some((paint, stroke)))
    }

    /// Fills `path`, strokes it, or both, writing its points and verbs once. Both records
    /// point at the same data, and the fill is drawn first so the stroke sits on top. An
    /// empty path, or neither paint, adds nothing.
    pub fn path(
        mut self,
        path: &Path,
        fill: Option<Paint>,
        stroke: Option<(Paint, Stroke)>,
    ) -> Self {
        if path.is_empty() || (fill.is_none() && stroke.is_none()) {
            return self;
        }
        let data_offset = self.paths.len() as u32;
        for &(x, y) in &path.points {
            self.paths.extend_from_slice(&x.to_le_bytes());
            self.paths.extend_from_slice(&y.to_le_bytes());
        }
        self.paths
            .extend(path.verbs.iter().map(|&verb| u16::from(verb) as u8));
        let verb_count = path.verbs.len() as u32;
        let point_count = path.points.len() as u32;
        if let Some(paint) = fill {
            self = self.push(DrawCommand::Path {
                paint,
                data_offset,
                verb_count,
                point_count,
                stroke_width: 0.0,
                style: PathStyle {
                    fill_type: path.fill_type,
                    ..PathStyle::default()
                },
            });
        }
        if let Some((paint, stroke)) = stroke {
            self = self.push(DrawCommand::Path {
                paint,
                data_offset,
                verb_count,
                point_count,
                stroke_width: stroke.width,
                style: PathStyle {
                    fill_type: path.fill_type,
                    cap: stroke.cap,
                    join: stroke.join,
                },
            });
        }
        self
    }

    /// Draws `text` at the type role's size with its top-left corner at (`x`, `y`). The
    /// point is the top of the line, not its baseline, so text placed near a canvas's
    /// bottom edge needs the role's whole line height above that edge.
    pub fn text_at(self, paint: Paint, text: &str, x: f32, y: f32, type_role: TypeRole) -> Self {
        self.text(paint, text, x, y, type_role, Alignment::TopStart)
    }

    /// Draws `text` in one line, set in the type role's size, weight and font, with the
    /// point of its box that `alignment` names on (`x`, `y`). `CenterEnd` puts the text's
    /// right edge on the point and centres it vertically, which is a Y axis label beside
    /// its tick. Inside a canvas `Start` is always left and `End` always right, because
    /// canvas coordinates do not flip with the layout direction.
    pub fn text(
        mut self,
        paint: Paint,
        text: &str,
        x: f32,
        y: f32,
        type_role: TypeRole,
        alignment: Alignment,
    ) -> Self {
        // Relative to the text region while building; `build` adds the length of what
        // comes before it so the offset ends up relative to the whole list.
        let offset = self.text.len() as u32;
        self.text.extend_from_slice(text.as_bytes());
        self.push(DrawCommand::TextAt {
            paint,
            text_offset: offset,
            text_length: text.len() as u32,
            x,
            y,
            type_role,
            alignment,
        })
    }

    pub fn build(mut self) -> DrawList {
        let records_len = self.records.len() as u32;
        let text_start = records_len.saturating_add(self.paths.len() as u32);
        let mut position = 0;
        while position + COMMAND_LEN <= self.records.len() {
            let shift =
                match u16::from_le_bytes([self.records[position], self.records[position + 1]]) {
                    TAG_TEXT_AT => Some(text_start),
                    TAG_PATH => Some(records_len),
                    _ => None,
                };
            if let Some(shift) = shift {
                let field = position + 12;
                let relative = u32::from_le_bytes(
                    self.records[field..field + 4]
                        .try_into()
                        .expect("four bytes inside a 36 byte record"),
                );
                self.records[field..field + 4]
                    .copy_from_slice(&relative.saturating_add(shift).to_le_bytes());
            }
            position += COMMAND_LEN;
        }
        self.records.append(&mut self.paths);
        self.records.append(&mut self.text);
        let mut list = DrawList::from_bytes(self.records);
        list.view_box = self.view_box;
        list
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::schema::{Color, ColorRole};

    #[test]
    fn fr17_every_command_round_trips_in_a_fixed_length_record() {
        let list = DrawList::builder()
            .line(Paint::Role(ColorRole::Primary), 1.0, 2.0, 3.0, 4.0, 1.5)
            .rect(
                Paint::Literal(Color::rgb(0x1b1b1f)),
                0.0,
                0.0,
                8.0,
                9.0,
                0.0,
            )
            .round_rect(
                Paint::Role(ColorRole::Surface),
                1.0,
                2.0,
                3.0,
                4.0,
                5.0,
                6.0,
            )
            .circle(Paint::Role(ColorRole::Error), 4.0, 5.0, 6.0, 0.5)
            .arc(
                Paint::Role(ColorRole::Outline),
                1.0,
                2.0,
                3.0,
                0.0,
                90.0,
                2.0,
            )
            .text_at(
                Paint::Role(ColorRole::OnSurface),
                "한글",
                7.0,
                8.0,
                TypeRole::Label,
            )
            .stroke_path(
                &Path::new().move_to(0.0, 0.0).line_to(1.0, 1.0),
                Paint::Role(ColorRole::Secondary),
                Stroke::new(3.0),
            )
            .build();

        let commands = list.decode().unwrap();

        assert_eq!(commands.len(), DRAW_COMMAND_SCHEMA.len());
        assert_eq!(
            list.as_bytes().len(),
            DRAW_COMMAND_SCHEMA.len() * COMMAND_LEN + 2 * POINT_LEN + 2 + "한글".len(),
        );
        for (command, schema) in commands.iter().zip(DRAW_COMMAND_SCHEMA) {
            assert_eq!(command.tag(), schema.tag, "{} is out of order", schema.name);
        }
    }

    #[test]
    fn fr17_text_offsets_are_relative_to_the_list_itself() {
        let list = DrawList::builder()
            .circle(Paint::Role(ColorRole::Primary), 0.0, 0.0, 1.0, 0.0)
            .text_at(
                Paint::Role(ColorRole::OnSurface),
                "hi",
                1.0,
                2.0,
                TypeRole::Body,
            )
            .text_at(
                Paint::Role(ColorRole::OnSurface),
                "there",
                3.0,
                4.0,
                TypeRole::Body,
            )
            .build();

        let texts: Vec<_> = list
            .decode()
            .unwrap()
            .into_iter()
            .filter_map(|command| match command {
                DrawCommand::TextAt {
                    text_offset,
                    text_length,
                    ..
                } => Some(list.text_at(text_offset, text_length).unwrap().to_owned()),
                _ => None,
            })
            .collect();

        assert_eq!(texts, ["hi", "there"]);
    }

    #[test]
    fn fr17_paint_carries_a_color_role_into_the_canvas() {
        let list = DrawList::builder()
            .line(Paint::Role(ColorRole::Primary), 0.0, 0.0, 1.0, 1.0, 1.0)
            .build();

        assert_eq!(
            list.decode().unwrap()[0].paint(),
            Paint::Role(ColorRole::Primary),
        );
    }

    #[test]
    fn fr17_two_identical_lists_compare_equal() {
        let build = || {
            DrawList::builder()
                .rect(Paint::Role(ColorRole::Surface), 0.0, 0.0, 4.0, 4.0, 0.0)
                .build()
        };

        assert_eq!(build(), build());
    }
}
