//! The slot table runtime's node table and the translation of a widget attribute into
//! wire records.
//!
//! The translation is the one the Dioxus adapter's renderer applies to an `rsx!`
//! attribute: the same Modifier slots, the same owners of a shared slot, the same rule
//! that a design property at its neutral value is not sent. A widget composed here and the
//! same widget written in `rsx!` therefore send the same records, which the parity tests
//! check by comparing the trees the two build. The node table is simpler than the
//! adapter's, because a composition has no placeholders and no templates: every child is
//! a node, placed after the one composed before it.

use crate::protocol::{Mutation, PropertyValue, ProtocolError};
use crate::runtime::Batch;
use crate::schema::{PropertyKind, WidgetKind};
use std::collections::{HashMap, HashSet};

/// The inclusive range of design-property tags. Extension properties follow this range.
const FIRST_OPTIONAL_PROPERTY: u16 = PropertyKind::TypeRole as u16;
const LAST_OPTIONAL_PROPERTY: u16 = PropertyKind::Variant as u16;

/// The bit that tracks whether a node has ever carried a list of text runs.
///
/// Outside the range above and kept separately, because widening that range swallowed
/// values where zero means zero: a picker whose minimum really is 0 stopped sending it
/// and got the Renderer's default instead. A list of runs has no such value. Empty and
/// absent are the same state, so the first empty one is worth no record.
const SPANS_BIT: u32 = 63;
/// A count that is absent is not a count of 0, so only `None` is neutral for it. Its own bit:
/// sharing one with another property outside the range would let one clear the other's.
const COUNT_BIT: u32 = 61;

/// The bit that tracks whether a button currently carries a kind.
///
/// Outside the range for the same reason, and safe for the same one: a button kind is a
/// role tag, its values start at 1, and the Renderer reads both 0 and nothing as the
/// standard button. So a button that names no kind sends no record, and one that drops
/// its kind sends the zero once.
const BUTTON_KIND_BIT: u32 = 62;

/// How many Modifier slots a node has. The slot numbers are assigned in `modifier_for`,
/// and this is one past the last of them.
const MODIFIER_SLOTS: usize = 45;

/// Owner tag for an unwritten or cleared Modifier slot. Any attribute that writes a slot
/// stores a non-zero tag scoped to that slot, so clearing one attribute never clears a
/// partner that shares the same slot.
const OWNER_NONE: u8 = 0;

/// Single-owner tag for shadow and background-brush slots, which have no partner
/// attributes sharing their slots.
const OWNER_LAYER: u8 = 1;

/// Compact per-node table of which attribute last wrote each Modifier slot.
///
/// Storing a 1-byte per-slot owner tag keeps each entry at 44 bytes inline with zero
/// heap indirection, instead of `[&'static str; 42]` (672 bytes).
type ModifierSlotOwners = [u8; MODIFIER_SLOTS];

/// Floor capacity retained when per-node tables shrink after a large subtree is removed.
///
/// `HashMap` rounds capacity up to 7/8 of a power of two (so `shrink_to(256)` lands at
/// 448), which releases multi-MiB transient spikes without thrashing small screens.
const MIN_RETAINED_TABLE_CAPACITY: usize = 256;

/// The first of the slots a node's shadow layers take, and how many there are.
const SHADOW_BASE: u16 = 8;
const SHADOW_LAYERS: usize = 4;
/// Bytes one shadow layer takes in the `shadows` attribute: four floats and a paint.
const SHADOW_BYTES: usize = 24;

/// The first of the slots a node's background brush layers take, and how many there are.
/// They come right after the background colour, so a layer is painted over the colour and
/// under the border, as CSS paints `background-image` over `background-color`.
const BACKGROUND_BRUSH_BASE: u16 = 15;
const BACKGROUND_BRUSH_LAYERS: usize = 4;
/// Bytes one layer takes in the `background_brushes` attribute: the rectangle as four
/// floats, the paint, the repeat as a u32 and the step as two floats.
const BACKGROUND_BRUSH_BYTES: usize = 40;

/// Node id 0 is the "no node" sentinel: a placeholder, which draws nothing and takes no
/// slot in the Compose tree. It is also the root every top-level node is inserted under.
pub(crate) const PLACEHOLDER_NODE: u32 = 0;

/// One attribute value, as either front end hands it over.
///
/// The `rsx!` path converts `dioxus_core::AttributeValue` into this, and the slot table
/// runtime builds it directly, so the translation below never sees which one it came from.
#[derive(Clone, Copy, Debug, PartialEq)]
pub enum AttrValue<'a> {
    /// Unset, or set and then taken away.
    None,
    Text(&'a str),
    Float(f64),
    Int(i64),
    Bool(bool),
    /// An opaque run of bytes: a drawing command list or a list of text runs.
    Bytes(&'a [u8]),
}

/// One keyframe animation a node plays, as the writer started it.
struct KeyframesPlaying {
    slot: u8,
    animation_id: u32,
    /// The record as the front end wrote it, with no node, name or slot, to tell a value
    /// that changed from the same one sent again.
    template: crate::schema::Animation<'static>,
}

/// The Host's half of the node table, and the batch the current call is writing.
pub struct NodeWriter {
    /// The batch the records go into: the one the Host writes its own records into too.
    batch: Batch,
    next_node_id: u32,
    next_handler_id: u64,
    /// Which parent each drawn node hangs under.
    parents: HashMap<u32, u32>,
    /// What stands under each parent, in order.
    ///
    /// An index is read off this list rather than remembered from the Insert that put a
    /// node there. Removing a sibling moves everything after it, so a remembered index is
    /// only right until the next removal: a menu whose entries came and went handed the
    /// next set of entries the position the old last entry had held, and they piled up
    /// past the end of the list instead of taking its place.
    children: HashMap<u32, Vec<u32>>,
    /// Which design properties a node has actually been given, one bit per tag.
    optional_props: HashMap<u32, u64>,
    /// A border arrives as a width and a colour in separate attributes; this holds
    /// whichever came first until the pair can be written as one modifier.
    pending_borders: HashMap<u32, (Option<f32>, Option<crate::Paint>)>,
    /// Which attribute last wrote each of a node's Modifier slots, or `OWNER_NONE` for a
    /// slot nothing has written.
    ///
    /// Two things need the owner rather than a "written" bit. Clearing a slot that was
    /// never written would cost a mutation on the first frame of every widget, for a
    /// Modifier nobody asked for. And some slots have two attributes that can fill them,
    /// `shape_role` and `corner_radius` for the shape, `padding_role` and `padding` for
    /// the padding: the one left unset arrives as an empty attribute, and without the
    /// owner it would clear the modifier its partner had just written, which is how a
    /// rounded container came out square.
    modifier_slots: HashMap<u32, ModifierSlotOwners>,
    /// Which application token each observed node was given, for reading a report back.
    size_tokens: HashMap<u32, u32>,
    /// The last animated value each node was given, one place for each of
    /// `animated_alpha`, `animated_background` and `animated_offset`. The first value is
    /// where the node starts; every later one is a change to animate from the one before.
    animated: HashMap<u32, [Option<crate::schema::KeyframeValue>; 3]>,
    /// The keyframe animations each node plays, as they were last started.
    keyframes: HashMap<u32, Vec<KeyframesPlaying>>,
    /// The name the next animation this writer starts is given. Never 0.
    next_animation_id: u32,
    /// The `Window` nodes. Empty in a single-window application.
    windows: HashSet<u32>,
    /// Windows that left the tree since the composition last looked, so what it keeps for
    /// them can go too.
    forgotten_windows: Vec<u32>,
}

impl Default for NodeWriter {
    fn default() -> Self {
        Self::new()
    }
}

impl NodeWriter {
    pub fn new() -> Self {
        Self {
            batch: Batch::new(),
            next_node_id: 1,
            next_handler_id: 1,
            parents: HashMap::with_capacity(256),
            children: HashMap::with_capacity(256),
            optional_props: HashMap::with_capacity(64),
            pending_borders: HashMap::with_capacity(16),
            modifier_slots: HashMap::with_capacity(64),
            // Empty until a screen asks, which is the point: a tree that observes nothing
            // allocates nothing here.
            size_tokens: HashMap::new(),
            // Empty until a screen animates something, for the same reason.
            animated: HashMap::new(),
            keyframes: HashMap::new(),
            next_animation_id: 1,
            windows: HashSet::new(),
            forgotten_windows: Vec::new(),
        }
    }

    /// The batch arena, so a runtime that reads Host memory through a mapped view can be
    /// handed one.
    pub fn arena(&self) -> (*const u8, usize) {
        self.batch.arena()
    }

    /// The application's name for an observed node, if that node is observed.
    pub(crate) fn size_token(&self, node_id: u32) -> Option<u32> {
        self.size_tokens.get(&node_id).copied()
    }

    /// Every observed node and the application's name for it, as `(node_id, token)`.
    pub(crate) fn observed_nodes(&self) -> Vec<(u32, u32)> {
        let mut nodes: Vec<(u32, u32)> = self
            .size_tokens
            .iter()
            .map(|(&node_id, &token)| (node_id, token))
            .collect();
        nodes.sort_unstable();
        nodes
    }

    /// Whether `node_id` is a `Window` node.
    pub(crate) fn is_window(&self, node_id: u32) -> bool {
        self.windows.contains(&node_id)
    }

    /// Whether `node_id` stands in the tree, under the root or under another node.
    pub(crate) fn is_placed(&self, node_id: u32) -> bool {
        self.parents.contains_key(&node_id)
    }

    /// The windows that left the tree since the last call.
    pub(crate) fn take_forgotten_windows(&mut self) -> Vec<u32> {
        std::mem::take(&mut self.forgotten_windows)
    }

    /// Whether any `Window` node exists, which is whether this is a multi-window tree.
    pub(crate) fn has_windows(&self) -> bool {
        !self.windows.is_empty()
    }

    /// The `Window` node that `node_id` is, or stands under, or 0 for one that is in no
    /// window.
    pub(crate) fn window_of(&self, node_id: u32) -> u32 {
        if self.windows.is_empty() {
            return 0;
        }
        let mut current = node_id;
        // The tree is finite and acyclic, so this ends; the bound only guards a table that
        // is wrong.
        for _ in 0..=self.parents.len() {
            if self.windows.contains(&current) {
                return current;
            }
            match self.parents.get(&current) {
                Some(parent) => current = *parent,
                None => return 0,
            }
        }
        0
    }

    /// The batch, for a Host that writes its own records into it.
    pub(crate) fn batch(&self) -> &Batch {
        &self.batch
    }

    pub(crate) fn batch_mut(&mut self) -> &mut Batch {
        &mut self.batch
    }

    pub(crate) fn write(&mut self, mutation: Mutation<'_>) {
        self.batch.write(mutation);
    }

    /// The next handler id. Ids are never reused, so an event that arrives for a handler
    /// that has since gone away names nothing rather than somebody else's handler.
    pub(crate) fn allocate_handler_id(&mut self) -> u64 {
        let id = self.next_handler_id;
        self.next_handler_id += 1;
        id
    }

    /// Creates a node and says which id it was given.
    pub(crate) fn allocate_node(&mut self, widget: WidgetKind) -> u32 {
        let id = self.next_node_id;
        self.next_node_id = self.next_node_id.checked_add(1).unwrap_or(1);
        if widget == WidgetKind::Window {
            self.windows.insert(id);
        }
        self.write(Mutation::Create {
            node_id: id,
            widget,
        });
        id
    }

    /// Writes one widget attribute: a Modifier slot, a property, or nothing.
    ///
    /// This is the whole of what an attribute means on the wire, and both front ends call
    /// it with the same names and the same values for the same widget.
    pub fn set_attribute(&mut self, node_id: u32, name: &'static str, value: &AttrValue<'_>) {
        if name == "shadows" {
            self.set_shadows(node_id, value);
            return;
        }
        if name == "background_brushes" {
            self.set_background_brushes(node_id, value);
            return;
        }
        if name == "keyframes" {
            self.set_keyframes(node_id, value);
            return;
        }
        if let Some(slot) = self.modifier_for(node_id, name, value) {
            if let Some((index, modifier)) = slot {
                self.write(Mutation::SetModifier {
                    node_id,
                    index,
                    modifier,
                });
            }
            return;
        }
        self.set_property(node_id, name, value);
    }

    /// Writes a node's shadow layers, one modifier slot each, and clears the slots a
    /// shorter list leaves behind. A slot is cleared only if a shadow wrote it, so a node
    /// that never had one costs nothing.
    fn set_shadows(&mut self, node_id: u32, value: &AttrValue<'_>) {
        let mut layers: Vec<crate::Modifier> = Vec::new();
        if let AttrValue::Bytes(bytes) = value {
            for chunk in bytes.chunks_exact(SHADOW_BYTES).take(SHADOW_LAYERS) {
                let float = |at: usize| f32::from_le_bytes(chunk[at..at + 4].try_into().unwrap());
                let bits = u64::from_le_bytes(chunk[16..24].try_into().unwrap());
                if let Some(paint) = crate::Paint::from_bits(bits) {
                    layers.push(crate::Modifier::Shadow {
                        x: float(0),
                        y: float(4),
                        blur: float(8),
                        spread: float(12),
                        paint,
                    });
                }
            }
        }
        let mut writes = Vec::new();
        if layers.is_empty() {
            if let Some(owners) = self.modifier_slots.get_mut(&node_id) {
                for layer in 0..SHADOW_LAYERS {
                    let slot = SHADOW_BASE as usize + layer;
                    if owners[slot] == OWNER_LAYER {
                        owners[slot] = OWNER_NONE;
                        writes.push((slot as u16, crate::Modifier::Empty));
                    }
                }
            }
        } else {
            let owners = self
                .modifier_slots
                .entry(node_id)
                .or_insert([OWNER_NONE; MODIFIER_SLOTS]);
            for layer in 0..SHADOW_LAYERS {
                let slot = SHADOW_BASE as usize + layer;
                if let Some(modifier) = layers.get(layer) {
                    owners[slot] = OWNER_LAYER;
                    writes.push((slot as u16, modifier.clone()));
                } else if owners[slot] == OWNER_LAYER {
                    owners[slot] = OWNER_NONE;
                    writes.push((slot as u16, crate::Modifier::Empty));
                }
            }
        }
        for (index, modifier) in writes {
            self.write(Mutation::SetModifier {
                node_id,
                index,
                modifier,
            });
        }
    }

    /// Writes a node's background brush layers, one modifier slot each, the first at the
    /// bottom, and clears the slots a shorter list leaves behind. A layer the Renderer
    /// would refuse, with a repeat it does not know or a step that is not a size, is left
    /// out here rather than sent.
    fn set_background_brushes(&mut self, node_id: u32, value: &AttrValue<'_>) {
        let mut layers: Vec<crate::Modifier> = Vec::new();
        if let AttrValue::Bytes(bytes) = value {
            for chunk in bytes
                .chunks_exact(BACKGROUND_BRUSH_BYTES)
                .take(BACKGROUND_BRUSH_LAYERS)
            {
                let float = |at: usize| f32::from_le_bytes(chunk[at..at + 4].try_into().unwrap());
                let bits = u64::from_le_bytes(chunk[16..24].try_into().unwrap());
                let repeat = u32::from_le_bytes(chunk[24..28].try_into().unwrap());
                let (Some(paint), Ok(repeat)) = (
                    crate::Paint::from_bits(bits),
                    u16::try_from(repeat)
                        .map_err(|_| ())
                        .and_then(crate::BackgroundRepeat::try_from),
                ) else {
                    continue;
                };
                let values = [
                    float(0),
                    float(4),
                    float(8),
                    float(12),
                    float(28),
                    float(32),
                ];
                if values.iter().any(|value| !value.is_finite())
                    || values[4] <= 0.0
                    || values[5] <= 0.0
                {
                    continue;
                }
                layers.push(crate::Modifier::BackgroundBrush {
                    x: values[0],
                    y: values[1],
                    width: values[2],
                    height: values[3],
                    paint,
                    repeat,
                    tile_width: values[4],
                    tile_height: values[5],
                });
            }
        }
        let mut writes = Vec::new();
        if layers.is_empty() {
            if let Some(owners) = self.modifier_slots.get_mut(&node_id) {
                for layer in 0..BACKGROUND_BRUSH_LAYERS {
                    let slot = BACKGROUND_BRUSH_BASE as usize + layer;
                    if owners[slot] == OWNER_LAYER {
                        owners[slot] = OWNER_NONE;
                        writes.push((slot as u16, crate::Modifier::Empty));
                    }
                }
            }
        } else {
            let owners = self
                .modifier_slots
                .entry(node_id)
                .or_insert([OWNER_NONE; MODIFIER_SLOTS]);
            for layer in 0..BACKGROUND_BRUSH_LAYERS {
                let slot = BACKGROUND_BRUSH_BASE as usize + layer;
                if let Some(modifier) = layers.get(layer) {
                    owners[slot] = OWNER_LAYER;
                    writes.push((slot as u16, modifier.clone()));
                } else if owners[slot] == OWNER_LAYER {
                    owners[slot] = OWNER_NONE;
                    writes.push((slot as u16, crate::Modifier::Empty));
                }
            }
        }
        for (index, modifier) in writes {
            self.write(Mutation::SetModifier {
                node_id,
                index,
                modifier,
            });
        }
    }

    /// Starts and cancels a node's keyframe animations so that what plays is what the
    /// `keyframes` attribute holds.
    ///
    /// Each animation takes the next slot of its property, from 1 up, so that two of the same
    /// kind both play and a transition, which plays in slot 0, does not replace one. One
    /// whose slot holds the same animation as before keeps playing and costs nothing; one
    /// that is new or different is started, which replaces whatever played in its slot; and
    /// a slot nothing holds any more is cancelled.
    ///
    /// The front end gives the node its underlying value of each kind (an `Alpha`, a
    /// `Background` or a `Transform`), because the Renderer plays an animation only over one.
    fn set_keyframes(&mut self, node_id: u32, value: &AttrValue<'_>) {
        use crate::schema::AnimationControl;
        let templates = match value {
            AttrValue::Bytes(bytes) => crate::animation::read_keyframes(bytes),
            _ => Vec::new(),
        };
        if templates.is_empty() && !self.keyframes.contains_key(&node_id) {
            return;
        }
        let previous = self.keyframes.remove(&node_id).unwrap_or_default();
        // Slots taken so far, by property tag.
        let mut taken = [0_u8; 8];
        let mut playing = Vec::with_capacity(templates.len());
        for template in templates {
            let Some(count) = taken.get_mut(template.property as usize) else {
                continue;
            };
            let Some(slot) = count.checked_add(1) else {
                continue;
            };
            *count = slot;
            let same = previous.iter().find(|entry| {
                entry.template.property == template.property
                    && entry.slot == slot
                    && entry.template == template
            });
            let animation_id = match same {
                Some(entry) => entry.animation_id,
                None => {
                    let animation_id = self.allocate_animation_id();
                    let mut record = template.clone();
                    record.node_id = node_id;
                    record.animation_id = animation_id;
                    record.slot = slot;
                    self.write(Mutation::StartAnimation(record));
                    animation_id
                }
            };
            playing.push(KeyframesPlaying {
                slot,
                animation_id,
                template,
            });
        }
        for entry in &previous {
            let property = entry.template.property;
            if !playing
                .iter()
                .any(|now| now.template.property == property && now.slot == entry.slot)
            {
                self.write(Mutation::ControlAnimation {
                    node_id,
                    animation_id: entry.animation_id,
                    property,
                    slot: entry.slot,
                    op: AnimationControl::Cancel,
                    at_time_nanos: 0,
                });
            }
        }
        if !playing.is_empty() {
            self.keyframes.insert(node_id, playing);
        }
    }

    /// Cancels the keyframe animations of a node that is leaving the tree, and of every
    /// node under it.
    fn cancel_keyframes_under(&mut self, node_id: u32) {
        if self.keyframes.is_empty() {
            return;
        }
        for entry in self.keyframes.remove(&node_id).unwrap_or_default() {
            self.write(Mutation::ControlAnimation {
                node_id,
                animation_id: entry.animation_id,
                property: entry.template.property,
                slot: entry.slot,
                op: crate::schema::AnimationControl::Cancel,
                at_time_nanos: 0,
            });
        }
        let children = self.children.get(&node_id).cloned().unwrap_or_default();
        for child in children {
            self.cancel_keyframes_under(child);
        }
    }

    /// The name of the next animation this writer starts. Never 0.
    fn allocate_animation_id(&mut self) -> u32 {
        let animation_id = self.next_animation_id;
        self.next_animation_id = self.next_animation_id.wrapping_add(1).max(1);
        animation_id
    }

    /// Writes the handler id of an event listener under the property the Renderer fires
    /// it through. Events with no property of their own, such as a clickable modifier,
    /// write nothing here.
    pub(crate) fn set_listener(&mut self, node_id: u32, name: &str, handler_id: u64) {
        if let Some(property) = event_property(name) {
            self.write(Mutation::SetProp {
                node_id,
                property,
                value: PropertyValue::Integer(handler_id as i64),
            });
        }
    }

    /// Turns a Modifier attribute into one slot of the node's chain.
    ///
    /// The Renderer applies the chain in list order, exactly as hand-written Compose does,
    /// so the slot an attribute occupies decides what the result looks like. Padding
    /// before a background is a margin; after it, it insets the content. Fixing the slots
    /// here means `Card { background: .., padding: 16.0 }` behaves the way the person who
    /// wrote it expects, whichever order they happened to type the attributes in.
    ///
    /// The order below reads outside in: how big the widget is, what shape it is, what
    /// fills it, what outlines it, what lifts it, what responds to a press, and finally
    /// how far its content sits inside all of that.
    ///
    /// A `false` or absent value writes `Empty` into the slot rather than dropping the
    /// mutation, because a slot that keeps its old value would leave the removed modifier
    /// applied.
    fn modifier_for(
        &mut self,
        node_id: u32,
        name: &'static str,
        value: &AttrValue<'_>,
    ) -> Option<Option<(u16, crate::Modifier)>> {
        use crate::Modifier;

        // Slot assignments. A slot keeps its meaning for as long as a Host runs, because a
        // node keeps whatever a slot held until something overwrites it; the Renderer starts
        // with every slot empty, so the numbers only have to agree within one run.
        //
        // The transform and the opacity sit outside the shape, the fill and the outline, so
        // all of them turn and fade with the node, and inside the size, so the node turns
        // about itself where it was laid out.
        const WEIGHT: u16 = 0;
        const FILL_MAX_WIDTH: u16 = 1;
        const FILL_MAX_HEIGHT: u16 = 2;
        const WIDTH: u16 = 3;
        const HEIGHT: u16 = 4;
        const TRANSFORM: u16 = 5;
        const ALPHA: u16 = 6;
        // The displacement and the shadow layers (8 to 11) sit outside the shape and the
        // fill, so a shadow is cast behind the background and under the padding.
        const OFFSET: u16 = 7;
        const SHAPE: u16 = 12;
        const CLIP: u16 = 13;
        const BACKGROUND: u16 = 14;
        // The background brush layers (15 to 18) lie over the background colour and under
        // the border.
        const BORDER: u16 = 19;
        const ELEVATION: u16 = 20;
        const CLICKABLE: u16 = 21;
        const PADDING: u16 = 22;
        const OBSERVE_SIZE: u16 = 23;
        const MOTION: u16 = 24;
        const MATERIAL: u16 = 25;
        const MATCH_PARENT_SIZE: u16 = 26;
        const WINDOW_DRAG: u16 = 27;
        const PRESS_FEEDBACK: u16 = 28;
        const SEMANTICS: u16 = 29;
        const CORNER_CURVE: u16 = 30;
        const SIZE_IN: u16 = 31;
        const ASPECT_RATIO: u16 = 32;
        const MIN_TOUCH_TARGET: u16 = 33;
        const OVERLAY: u16 = 34;
        const STICKY: u16 = 35;
        // The room inside a control, between its edge and its label. It has a slot of its
        // own so that it never displaces the padding around the control, which keeps the
        // plain padding slot.
        const CONTENT_PADDING: u16 = 36;
        const UNBOUNDED_WIDTH: u16 = 37;
        const BORDER_DASH: u16 = 38;
        const HOVER_STYLE: u16 = 39;
        const FOCUS_RING: u16 = 40;
        const PRESS_STYLE: u16 = 41;
        const BACKDROP: u16 = 42;
        // The Renderer lays a mask over the node's own drawing and its children wherever it
        // sits in the list, so its slot number says nothing about what it covers.
        const MASK: u16 = 43;
        // The Renderer moves the node's bounds outside every size the node was given,
        // wherever it sits in the list, so its slot number says nothing about what it wraps.
        const SIZE_MOTION: u16 = 44;

        let float = |value: &AttrValue<'_>| match value {
            AttrValue::Float(number) => Some(*number as f32),
            AttrValue::Int(number) => Some(*number as f32),
            _ => None,
        };
        // A paint in eight bytes, where all zero is none. The outer None is a paint that
        // does not decode, which leaves the attribute unwritten.
        let optional_paint = |bytes: &[u8]| -> Option<Option<crate::Paint>> {
            let bits = u64::from_le_bytes(bytes.try_into().ok()?);
            if bits == 0 {
                Some(None)
            } else {
                crate::Paint::from_bits(bits).map(Some)
            }
        };
        let integer = |value: &AttrValue<'_>| match value {
            AttrValue::Int(number) => Some(*number),
            AttrValue::Float(number) => Some(*number as i64),
            _ => None,
        };

        let slot_and_owner = |name: &str| -> Option<(u16, u8)> {
            match name {
                "weight" => Some((WEIGHT, 1)),
                "weight_unfilled" => Some((WEIGHT, 2)),
                "fill_max_width" => Some((FILL_MAX_WIDTH, 1)),
                "match_parent_size" => Some((MATCH_PARENT_SIZE, 1)),
                "fill_max_height" => Some((FILL_MAX_HEIGHT, 1)),
                "width" => Some((WIDTH, 1)),
                "height" => Some((HEIGHT, 1)),
                "shape_role" => Some((SHAPE, 1)),
                "corner_radius" => Some((SHAPE, 2)),
                "corner_radii" => Some((SHAPE, 3)),
                "clip" => Some((CLIP, 1)),
                "window_drag" => Some((WINDOW_DRAG, 1)),
                "background" => Some((BACKGROUND, 1)),
                "animated_background" => Some((BACKGROUND, 2)),
                "transform" => Some((TRANSFORM, 1)),
                "animated_offset" => Some((TRANSFORM, 2)),
                "alpha" => Some((ALPHA, 1)),
                "animated_alpha" => Some((ALPHA, 2)),
                "offset" => Some((OFFSET, 1)),
                "border_width" => Some((BORDER, 1)),
                "border_color" => Some((BORDER, 2)),
                "border_each" => Some((BORDER, 3)),
                "border_dash" => Some((BORDER_DASH, 1)),
                "hover_style" => Some((HOVER_STYLE, 1)),
                "focus_ring" => Some((FOCUS_RING, 1)),
                "press_style" => Some((PRESS_STYLE, 1)),
                "backdrop" => Some((BACKDROP, 1)),
                "mask" => Some((MASK, 1)),
                "elevation" => Some((ELEVATION, 1)),
                "onclickable" => Some((CLICKABLE, 1)),
                "padding" => Some((PADDING, 1)),
                "padding_role" => Some((PADDING, 2)),
                "padding_each" => Some((PADDING, 3)),
                "content_padding" => Some((CONTENT_PADDING, 1)),
                "observe_size" => Some((OBSERVE_SIZE, 1)),
                "observe_size_every_dp" => Some((OBSERVE_SIZE, 2)),
                "motion" => Some((MOTION, 1)),
                "size_motion" => Some((SIZE_MOTION, 1)),
                "material" => Some((MATERIAL, 1)),
                "press_feedback" => Some((PRESS_FEEDBACK, 1)),
                "semantics" => Some((SEMANTICS, 1)),
                "corner_curve" => Some((CORNER_CURVE, 1)),
                "size_in" => Some((SIZE_IN, 1)),
                "aspect_ratio" => Some((ASPECT_RATIO, 1)),
                "min_touch_target" => Some((MIN_TOUCH_TARGET, 1)),
                "overlay" => Some((OVERLAY, 1)),
                "sticky" => Some((STICKY, 1)),
                "unbounded_width" => Some((UNBOUNDED_WIDTH, 1)),
                _ => None,
            }
        };
        let (slot, owner) = slot_and_owner(name)?;

        // An unset Modifier attribute is not a property, so it must not fall through to
        // set_property and be rejected as an unknown one. It only produces a mutation if
        // this slot already holds something, because clearing a slot that was never
        // written would cost a mutation on the first frame of every widget.
        if matches!(value, AttrValue::None) {
            let Some(owners) = self.modifier_slots.get_mut(&node_id) else {
                return Some(None);
            };
            // Only the attribute that wrote the slot may clear it. `corner_radius` being
            // unset says nothing about the `shape_role` sitting in the same slot.
            if owners[slot as usize] != owner {
                return Some(None);
            }
            owners[slot as usize] = OWNER_NONE;
            // An animated value taken away starts again from wherever it is next set.
            let place = match name {
                "animated_alpha" => Some(0),
                "animated_background" => Some(1),
                "animated_offset" => Some(2),
                _ => None,
            };
            if let (Some(place), Some(seen)) = (place, self.animated.get_mut(&node_id)) {
                seen[place] = None;
            }
            return Some(Some((slot, crate::Modifier::Empty)));
        }
        self.modifier_slots
            .entry(node_id)
            .or_insert([OWNER_NONE; MODIFIER_SLOTS])[slot as usize] = owner;

        match name {
            // The token is the application's name for this node, and it stays here: what
            // the Renderer reports back is its own node id, so the pairing has to be
            // remembered at the moment the two are both in hand.
            // `observe_size_every_dp` asks for a report on every whole dp change as well
            // as on a class change; it shares the slot, so a node holds one or the other.
            "observe_size" | "observe_size_every_dp" => {
                let token = u32::try_from(integer(value)?).ok()?;
                self.size_tokens.insert(node_id, token);
                Some(Some((
                    slot,
                    Modifier::ObserveSize {
                        token,
                        every_dp: name == "observe_size_every_dp",
                    },
                )))
            }
            "fill_max_width" | "fill_max_height" | "match_parent_size" | "sticky" => {
                let AttrValue::Bool(enabled) = value else {
                    return Some(None);
                };
                Some(Some((
                    slot,
                    if !enabled {
                        Modifier::Empty
                    } else if slot == MATCH_PARENT_SIZE {
                        Modifier::MatchParentSize
                    } else if slot == FILL_MAX_WIDTH {
                        Modifier::FillMaxWidth
                    } else if slot == STICKY {
                        Modifier::Sticky
                    } else {
                        Modifier::FillMaxHeight
                    },
                )))
            }
            "unbounded_width" => {
                let AttrValue::Bool(enabled) = value else {
                    return Some(None);
                };
                Some(Some((
                    slot,
                    if !enabled {
                        Modifier::Empty
                    } else {
                        Modifier::UnboundedWidth
                    },
                )))
            }
            "weight" => Some(Some((WEIGHT, Modifier::Weight(float(value)?)))),
            "weight_unfilled" => Some(Some((WEIGHT, Modifier::WeightUnfilled(float(value)?)))),
            "width" => Some(Some((WIDTH, Modifier::Width(float(value)?)))),
            "height" => Some(Some((HEIGHT, Modifier::Height(float(value)?)))),
            "padding" => Some(Some((PADDING, Modifier::Padding(float(value)?)))),
            "padding_role" => Some(Some((
                PADDING,
                Modifier::PaddingRole(
                    crate::SpaceRole::try_from(u16::try_from(integer(value)?).ok()?).ok()?,
                ),
            ))),
            "padding_each" => {
                let AttrValue::Bytes(bytes) = value else {
                    return Some(None);
                };
                let mut words = [0.0_f32; 4];
                for (index, word) in words.iter_mut().enumerate() {
                    *word =
                        f32::from_le_bytes(bytes.get(index * 4..index * 4 + 4)?.try_into().ok()?);
                }
                Some(Some((
                    PADDING,
                    Modifier::PaddingEach {
                        start: words[0],
                        top: words[1],
                        end: words[2],
                        bottom: words[3],
                    },
                )))
            }
            // Two words in dp: the room at each side of the content, then the room above
            // and below it. They go out as the four-sided padding, the record a control
            // reads as the room inside it.
            "content_padding" => {
                let AttrValue::Bytes(bytes) = value else {
                    return Some(None);
                };
                let horizontal = f32::from_le_bytes(bytes.get(0..4)?.try_into().ok()?);
                let vertical = f32::from_le_bytes(bytes.get(4..8)?.try_into().ok()?);
                Some(Some((
                    CONTENT_PADDING,
                    Modifier::PaddingEach {
                        start: horizontal,
                        top: vertical,
                        end: horizontal,
                        bottom: vertical,
                    },
                )))
            }
            "elevation" => Some(Some((ELEVATION, Modifier::Elevation(float(value)?)))),
            "corner_radius" => {
                let radius = float(value)?;
                Some(Some((
                    SHAPE,
                    Modifier::Shape {
                        top_start: radius,
                        top_end: radius,
                        bottom_end: radius,
                        bottom_start: radius,
                    },
                )))
            }
            "corner_radii" => {
                let AttrValue::Bytes(bytes) = value else {
                    return Some(None);
                };
                let mut words = [0.0_f32; 4];
                for (index, word) in words.iter_mut().enumerate() {
                    *word =
                        f32::from_le_bytes(bytes.get(4 * index..4 * index + 4)?.try_into().ok()?);
                }
                let [top_start, top_end, bottom_end, bottom_start] = words;
                Some(Some((
                    SHAPE,
                    Modifier::Shape {
                        top_start,
                        top_end,
                        bottom_end,
                        bottom_start,
                    },
                )))
            }
            "window_drag" => {
                let AttrValue::Bool(enabled) = value else {
                    return Some(None);
                };
                Some(Some((WINDOW_DRAG, Modifier::WindowDrag(*enabled))))
            }
            "clip" => {
                let AttrValue::Bool(enabled) = value else {
                    return Some(None);
                };
                Some(Some((
                    CLIP,
                    if *enabled {
                        Modifier::Clip(true)
                    } else {
                        Modifier::Empty
                    },
                )))
            }
            // The node says how important its changes are. Which curve and how many
            // milliseconds that means is the design system's answer, and it is never
            // asked here.
            "motion" => Some(Some((
                MOTION,
                Modifier::Motion(
                    crate::MotionRole::try_from(u16::try_from(integer(value)?).ok()?).ok()?,
                ),
            ))),
            // What the surface is made of. Blur, tone or a flat fill is the running
            // design system's answer, and the node does not get to ask for one of them.
            "material" => Some(Some((
                MATERIAL,
                Modifier::Material(
                    crate::MaterialRole::try_from(u16::try_from(integer(value)?).ok()?).ok()?,
                ),
            ))),
            "shape_role" => Some(Some((
                SHAPE,
                Modifier::ShapeRole(
                    crate::ShapeRole::try_from(u16::try_from(integer(value)?).ok()?).ok()?,
                ),
            ))),
            // Colour crosses as the bits of a Paint, so a role and a literal colour take
            // the same path and there is one wire representation of colour.
            "background" => Some(Some((
                BACKGROUND,
                Modifier::Background(crate::Paint::from_bits(integer(value)? as u64)?),
            ))),
            // A border needs a width and a colour, which arrive as two attributes. The
            // half that arrives first is remembered so the pair can be written as one
            // modifier, whichever order the front end hands them over in.
            "border_width" | "border_color" => {
                let pending = self.pending_borders.entry(node_id).or_default();
                if name == "border_width" {
                    pending.0 = Some(float(value)?);
                } else {
                    pending.1 = Some(crate::Paint::from_bits(integer(value)? as u64)?);
                }
                let (Some(width), Some(paint)) = (pending.0, pending.1) else {
                    return Some(None);
                };
                Some(Some((BORDER, Modifier::Border { width, paint })))
            }
            // Four widths in dp and then the four paints' bits, top, right, bottom, left.
            "border_each" => {
                let AttrValue::Bytes(bytes) = value else {
                    return Some(None);
                };
                let mut widths = [0.0_f32; 4];
                for (index, width) in widths.iter_mut().enumerate() {
                    *width =
                        f32::from_le_bytes(bytes.get(4 * index..4 * index + 4)?.try_into().ok()?);
                }
                let mut paints = [crate::Paint::Role(crate::ColorRole::Outline); 4];
                for (index, paint) in paints.iter_mut().enumerate() {
                    let at = 16 + 8 * index;
                    let bits = u64::from_le_bytes(bytes.get(at..at + 8)?.try_into().ok()?);
                    *paint = crate::Paint::from_bits(bits)?;
                }
                Some(Some((BORDER, Modifier::border_sides(widths, paints))))
            }
            "border_dash" => {
                let AttrValue::Bytes(bytes) = value else {
                    return Some(None);
                };
                let dash_dp = f32::from_le_bytes(bytes.get(0..4)?.try_into().ok()?);
                let gap_dp = f32::from_le_bytes(bytes.get(4..8)?.try_into().ok()?);
                Some(Some((
                    BORDER_DASH,
                    Modifier::BorderDash { dash_dp, gap_dp },
                )))
            }
            "hover_style" => {
                let AttrValue::Bytes(bytes) = value else {
                    return Some(None);
                };
                let fill = optional_paint(bytes.get(0..8)?)?;
                let border = optional_paint(bytes.get(8..16)?)?;
                let fill_alpha = f32::from_le_bytes(bytes.get(16..20)?.try_into().ok()?);
                let content_alpha = f32::from_le_bytes(bytes.get(20..24)?.try_into().ok()?);
                Some(Some((
                    HOVER_STYLE,
                    Modifier::HoverStyle {
                        fill,
                        fill_alpha,
                        border,
                        content_alpha,
                    },
                )))
            }
            "backdrop" => {
                let AttrValue::Bytes(bytes) = value else {
                    return Some(None);
                };
                let blur_dp = f32::from_le_bytes(bytes.get(0..4)?.try_into().ok()?);
                let saturation = f32::from_le_bytes(bytes.get(4..8)?.try_into().ok()?);
                let bits = u64::from_le_bytes(bytes.get(8..16)?.try_into().ok()?);
                let tint = crate::Paint::from_bits(bits)?;
                Some(Some((
                    BACKDROP,
                    Modifier::Backdrop {
                        blur_dp,
                        saturation,
                        tint,
                    },
                )))
            }
            // The four wire words, checked the way the decoder checks them.
            "size_motion" => {
                let AttrValue::Bytes(bytes) = value else {
                    return Some(None);
                };
                Some(
                    crate::protocol::size_motion_from_bytes(bytes)
                        .map(|motion| (SIZE_MOTION, motion)),
                )
            }
            "mask" => {
                let AttrValue::Bytes(bytes) = value else {
                    return Some(None);
                };
                let word =
                    |at: usize| -> Option<[u8; 4]> { bytes.get(at..at + 4)?.try_into().ok() };
                Some(Some((
                    MASK,
                    Modifier::Mask {
                        brush: u32::from_le_bytes(word(0)?),
                        repeat: *bytes.get(4)?,
                        size_mode: *bytes.get(5)?,
                        size_width: f32::from_le_bytes(word(8)?),
                        size_height: f32::from_le_bytes(word(12)?),
                        pos_x: f32::from_le_bytes(word(16)?),
                        pos_y: f32::from_le_bytes(word(20)?),
                    },
                )))
            }
            "focus_ring" => {
                let AttrValue::Bytes(bytes) = value else {
                    return Some(None);
                };
                let bits = u64::from_le_bytes(bytes.get(0..8)?.try_into().ok()?);
                let paint = crate::Paint::from_bits(bits)?;
                let width_dp = f32::from_le_bytes(bytes.get(8..12)?.try_into().ok()?);
                let offset_dp = f32::from_le_bytes(bytes.get(12..16)?.try_into().ok()?);
                Some(Some((
                    FOCUS_RING,
                    Modifier::FocusRing {
                        paint,
                        width_dp,
                        offset_dp,
                    },
                )))
            }
            "press_style" => {
                let AttrValue::Bytes(bytes) = value else {
                    return Some(None);
                };
                let tint = optional_paint(bytes.get(0..8)?)?;
                let mut points = [0.0_f32; 4];
                for (index, point) in points.iter_mut().enumerate() {
                    let at = 8 + 4 * index;
                    *point = f32::from_le_bytes(bytes.get(at..at + 4)?.try_into().ok()?);
                }
                let press_easing = if points[0].is_nan() {
                    None
                } else {
                    Some(points)
                };
                Some(Some((
                    PRESS_STYLE,
                    Modifier::PressStyle { tint, press_easing },
                )))
            }
            "alpha" => Some(Some((ALPHA, Modifier::Alpha(float(value)?)))),
            "overlay" => Some(Some((
                OVERLAY,
                Modifier::Overlay(crate::Paint::from_bits(integer(value)? as u64)?),
            ))),
            "corner_curve" => Some(Some((
                CORNER_CURVE,
                Modifier::CornerCurve {
                    smoothing: crate::schema::corner_smoothing(float(value)?),
                },
            ))),
            "size_in" => {
                let AttrValue::Bytes(bytes) = value else {
                    return Some(None);
                };
                let mut words = [0.0_f32; 4];
                for (index, word) in words.iter_mut().enumerate() {
                    *word =
                        f32::from_le_bytes(bytes.get(4 * index..4 * index + 4)?.try_into().ok()?);
                }
                let [min_width, max_width, min_height, max_height] = words;
                Some(Some((
                    SIZE_IN,
                    Modifier::SizeIn {
                        min_width,
                        max_width,
                        min_height,
                        max_height,
                    },
                )))
            }
            "aspect_ratio" => {
                let (ratio, match_height_constraints_first) = match value {
                    AttrValue::Float(r) => (*r as f32, false),
                    AttrValue::Int(r) => (*r as f32, false),
                    AttrValue::Bytes(bytes) => {
                        let ratio = f32::from_le_bytes(bytes.get(0..4)?.try_into().ok()?);
                        let match_height = *bytes.get(4)? != 0;
                        (ratio, match_height)
                    }
                    _ => return Some(None),
                };
                Some(Some((
                    ASPECT_RATIO,
                    Modifier::AspectRatio {
                        ratio,
                        match_height_constraints_first,
                    },
                )))
            }
            "min_touch_target" => Some(Some((
                MIN_TOUCH_TARGET,
                Modifier::MinTouchTarget {
                    size: float(value)?,
                },
            ))),
            "press_feedback" => {
                let AttrValue::Bytes(bytes) = value else {
                    return Some(None);
                };
                let scale = f32::from_le_bytes(bytes.get(0..4)?.try_into().ok()?);
                let tint_alpha = f32::from_le_bytes(bytes.get(4..8)?.try_into().ok()?);
                Some(Some((
                    PRESS_FEEDBACK,
                    Modifier::PressFeedback { scale, tint_alpha },
                )))
            }
            // The role in the low 16 bits and the state above them, as one integer.
            "semantics" => {
                let packed = u32::try_from(integer(value)?).ok()?;
                let state = packed >> 16;
                if state & !crate::schema::SEMANTICS_STATE_MASK != 0 {
                    return Some(None);
                }
                let role =
                    crate::SemanticsRole::try_from(u16::try_from(packed & 0xffff).ok()?).ok()?;
                Some(Some((SEMANTICS, Modifier::Semantics { role, state })))
            }
            "offset" => {
                let AttrValue::Bytes(bytes) = value else {
                    return Some(None);
                };
                let x = f32::from_le_bytes(bytes.get(0..4)?.try_into().ok()?);
                let y = f32::from_le_bytes(bytes.get(4..8)?.try_into().ok()?);
                Some(Some((OFFSET, Modifier::Offset { x, y })))
            }
            // CSS `matrix(a, b, c, d, e, f)` and the origin it turns about, eight floats.
            "transform" => {
                let AttrValue::Bytes(bytes) = value else {
                    return Some(None);
                };
                let mut words = [0.0_f32; 8];
                for (index, word) in words.iter_mut().enumerate() {
                    *word =
                        f32::from_le_bytes(bytes.get(4 * index..4 * index + 4)?.try_into().ok()?);
                }
                let [a, b, c, d, e, f, origin_x, origin_y] = words;
                Some(Some((
                    TRANSFORM,
                    Modifier::Transform {
                        a,
                        b,
                        c,
                        d,
                        e,
                        f,
                        origin_x,
                        origin_y,
                    },
                )))
            }
            // A value that is animated to. The node's underlying value becomes the target at
            // once, and from the second value on a transition from the value before to it
            // goes out in the same batch, for the Renderer to play on its own clock. Its first
            // keyframe is marked from what is presented, so a change mid-way carries on. A
            // first value with an initial one plays too, from the initial value, held
            // during any delay, starting on the first frame that draws the node.
            "animated_alpha" | "animated_background" | "animated_offset" => {
                use crate::schema::{AnimatedProperty, KeyframeValue, TransformFunction};
                let AttrValue::Bytes(bytes) = value else {
                    return Some(None);
                };
                let crate::animation::ReadAnimated {
                    target,
                    initial,
                    spec,
                } = crate::animation::read_animated(bytes)?;
                let initial = match initial {
                    Some(words) => Some(animated_keyframe(name, &words)?),
                    None => None,
                };
                let (slot, base, property, to, place) = match (name, target.as_slice()) {
                    ("animated_alpha", [alpha]) => {
                        let alpha = f32::from_bits(*alpha);
                        (
                            ALPHA,
                            Modifier::Alpha(alpha),
                            AnimatedProperty::Alpha,
                            KeyframeValue::Alpha(alpha),
                            0_usize,
                        )
                    }
                    ("animated_background", [low, high]) => {
                        let paint =
                            crate::Paint::from_bits(u64::from(*low) | (u64::from(*high) << 32))?;
                        (
                            BACKGROUND,
                            Modifier::Background(paint),
                            AnimatedProperty::Background,
                            KeyframeValue::Paint(paint),
                            1,
                        )
                    }
                    ("animated_offset", [x, y]) => {
                        let (x, y) = (f32::from_bits(*x), f32::from_bits(*y));
                        (
                            TRANSFORM,
                            Modifier::Transform {
                                a: 1.0,
                                b: 0.0,
                                c: 0.0,
                                d: 1.0,
                                e: x,
                                f: y,
                                origin_x: 0.5,
                                origin_y: 0.5,
                            },
                            AnimatedProperty::Transform,
                            KeyframeValue::Transform(std::borrow::Cow::Owned(vec![
                                TransformFunction::translate(x, y),
                            ])),
                            2,
                        )
                    }
                    _ => return None,
                };
                let seen = self.animated.entry(node_id).or_default();
                let animation = match seen[place].replace(to.clone()) {
                    None => initial.map(|from| {
                        crate::animation::entrance(node_id, 0, property, from, to, spec)
                    }),
                    Some(from) => Some(crate::animation::transition(
                        node_id, 0, property, from, to, spec,
                    )),
                };
                if let Some(mut animation) = animation {
                    animation.animation_id = self.allocate_animation_id();
                    self.write(Mutation::StartAnimation(animation));
                }
                Some(Some((slot, base)))
            }
            // No composable writes a clickable modifier; a clickable widget is a Button.
            "onclickable" => Some(None),
            _ => None,
        }
    }

    /// Role tag 0 means "not sent", so a design property at its neutral value
    /// produces no record at all. A property that was set and then cleared still sends
    /// its zero once, which is what tells the Renderer to drop the override.
    fn should_write_optional_property(
        &mut self,
        node_id: u32,
        property: PropertyKind,
        neutral: bool,
    ) -> bool {
        let tag = property as u16;
        let index = if (FIRST_OPTIONAL_PROPERTY..=LAST_OPTIONAL_PROPERTY).contains(&tag) {
            u32::from(tag - FIRST_OPTIONAL_PROPERTY)
        } else if property == PropertyKind::Spans {
            SPANS_BIT
        } else if property == PropertyKind::Count {
            COUNT_BIT
        } else if property == PropertyKind::ButtonKind {
            BUTTON_KIND_BIT
        } else {
            return true;
        };
        let bit = 1_u64 << index;
        let seen = self.optional_props.get(&node_id).copied().unwrap_or(0);
        if neutral {
            if seen & bit == 0 {
                return false;
            }
            self.optional_props.insert(node_id, seen & !bit);
        } else if seen & bit == 0 {
            self.optional_props.insert(node_id, seen | bit);
        }
        true
    }

    /// Writes a widget property. A name the schema does not know is a protocol error,
    /// kept for the end of the frame.
    pub(crate) fn set_property(&mut self, node_id: u32, name: &str, value: &AttrValue<'_>) {
        let Some(property) = property_kind(name) else {
            // Neither front end has a fallible place to report this from. Keep the
            // protocol error and surface it when the batch is finalized.
            self.batch.fail(ProtocolError::InvalidProperty(0));
            return;
        };
        let value = match value {
            AttrValue::Text(value) => PropertyValue::String(value),
            AttrValue::Float(value) => PropertyValue::Float(*value as f32),
            AttrValue::Int(value) => PropertyValue::Integer(*value),
            AttrValue::Bool(value) => PropertyValue::Bool(*value),
            AttrValue::None => PropertyValue::None,
            // A drawing command list or a list of text runs. The front end compares it
            // before calling here, so an unchanged list never reaches this point and costs
            // no record.
            AttrValue::Bytes(bytes) => PropertyValue::Bytes(bytes),
        };
        // A type role of 0 is `TypeRole::None`, which is a role of its own: text set only in
        // the fonts and sizes it names. It has to reach the Renderer, which otherwise sets
        // the text in its default role. An unset role arrives as nothing and stays unsent,
        // and one that is cleared sends nothing once, which drops the property rather than
        // turning the text into text with no role.
        //
        // Letter spacing has the same problem: CSS `letter-spacing: 0` is a real 0, drawn
        // with no extra spacing, where an unset spacing takes the role's. So its unset value
        // is NaN (or nothing), and an explicit 0 is written like any other value.
        let neutral = if matches!(property, PropertyKind::TypeRole | PropertyKind::Count) {
            matches!(value, PropertyValue::None)
        } else if property == PropertyKind::LetterSpacing {
            match value {
                PropertyValue::None => true,
                PropertyValue::Float(value) => value.is_nan(),
                _ => false,
            }
        } else {
            matches!(
                value,
                PropertyValue::None | PropertyValue::Integer(0) | PropertyValue::Float(0.0)
            )
        };
        if !self.should_write_optional_property(node_id, property, neutral) {
            return;
        }
        self.write(Mutation::SetProp {
            node_id,
            property,
            value,
        });
    }

    /// Where a drawn node stands under `parent`.
    fn position_of(&self, parent: u32, node_id: u32) -> Option<usize> {
        self.children
            .get(&parent)?
            .iter()
            .position(|child| *child == node_id)
    }

    /// Forgets a node and everything under it, as the Renderer does when it is removed.
    /// The caller has already taken the node out of its parent's list.
    fn forget(&mut self, node_id: u32) {
        if self.windows.remove(&node_id) {
            crate::windows::forget_window(node_id);
            self.forgotten_windows.push(node_id);
        }
        self.parents.remove(&node_id);
        self.animated.remove(&node_id);
        self.keyframes.remove(&node_id);
        // Everything the writer keeps per node, so that a node id that is gone leaves
        // nothing behind. Ids are never reused, so a stale entry is never read again and
        // only costs memory, for as long as the process runs.
        self.optional_props.remove(&node_id);
        self.pending_borders.remove(&node_id);
        self.modifier_slots.remove(&node_id);
        self.size_tokens.remove(&node_id);
        for child in self.children.remove(&node_id).unwrap_or_default() {
            self.forget(child);
        }
    }

    /// Releases excess capacity in the per-node tables when a large subtree leaves the
    /// tree. `HashMap::remove` keeps its bucket array forever, so a transient large screen
    /// would otherwise pin multi-MiB tables for the rest of the process lifetime.
    fn shrink_tables_if_sparse(&mut self) {
        shrink_map_if_sparse(&mut self.parents, MIN_RETAINED_TABLE_CAPACITY);
        shrink_map_if_sparse(&mut self.children, MIN_RETAINED_TABLE_CAPACITY);
        shrink_map_if_sparse(&mut self.optional_props, MIN_RETAINED_TABLE_CAPACITY);
        shrink_map_if_sparse(&mut self.pending_borders, MIN_RETAINED_TABLE_CAPACITY);
        shrink_map_if_sparse(&mut self.modifier_slots, MIN_RETAINED_TABLE_CAPACITY);
        shrink_map_if_sparse(&mut self.size_tokens, MIN_RETAINED_TABLE_CAPACITY);
        shrink_map_if_sparse(&mut self.animated, MIN_RETAINED_TABLE_CAPACITY);
    }

    /// Takes a drawn node and everything under it out of the tree, and tells the Renderer.
    pub(crate) fn remove_node(&mut self, node_id: u32) {
        if let Some(parent) = self.parents.get(&node_id).copied() {
            if let Some(position) = self.position_of(parent, node_id) {
                if let Some(list) = self.children.get_mut(&parent) {
                    list.remove(position);
                    if list.capacity() > MIN_RETAINED_TABLE_CAPACITY * 2
                        && list.len().saturating_mul(4) < list.capacity()
                    {
                        list.shrink_to(list.len().max(MIN_RETAINED_TABLE_CAPACITY));
                    }
                }
            }
        }
        // Before the removal, while the node is still there to name.
        self.cancel_keyframes_under(node_id);
        self.write(Mutation::Remove { node_id });
        self.forget(node_id);
        self.shrink_tables_if_sparse();
    }

    /// Places a node immediately after `after` under `parent`, or first when `after` is
    /// `None`, and says nothing when it is already somewhere after it.
    ///
    /// This is how a front end that knows the order its children came out in keeps the
    /// Renderer's order without recounting it. A node that stands anywhere past the one
    /// placed before it is left alone: whatever stands between the two is either about to
    /// be placed after it or about to be removed, and moving it would cost a record that
    /// the removal makes unnecessary. A node that stands before it has really moved, and
    /// gets one `Move`. A node that is not in the tree yet gets its `Insert`.
    pub(crate) fn place_after(&mut self, parent: u32, node_id: u32, after: Option<u32>) {
        // A window is a child of the root and of nothing else, and a node never leaves its
        // window for another. Both are refused before anything is
        // written, the way the Renderer refuses them, so a tree that asks for either fails
        // the batch it is in.
        if self.windows.contains(&node_id) && parent != PLACEHOLDER_NODE {
            self.batch.fail(ProtocolError::MisplacedWindow);
            return;
        }
        if let Some(from) = self.parents.get(&node_id).copied() {
            if from != parent {
                let (leaving, entering) = (self.window_of(from), self.window_of(parent));
                if leaving != entering && leaving != 0 && entering != 0 {
                    self.batch.fail(ProtocolError::MisplacedWindow);
                    return;
                }
            }
        }
        let mut target = match after.and_then(|previous| self.position_of(parent, previous)) {
            Some(position) => position + 1,
            None => 0,
        };
        let current = self.parents.get(&node_id).copied();
        if current == Some(parent) {
            // The common case is a node standing exactly where it belongs, so look there
            // before scanning the whole list.
            let standing = self.children.get(&parent).and_then(|list| list.get(target));
            if standing == Some(&node_id) {
                return;
            }
            if let Some(position) = self.position_of(parent, node_id) {
                if position >= target {
                    return;
                }
                // Taken out from before the target, so the target shifts down by one.
                if let Some(list) = self.children.get_mut(&parent) {
                    list.remove(position);
                }
                target -= 1;
            }
        } else if let Some(from) = current {
            if let Some(position) = self.position_of(from, node_id) {
                if let Some(list) = self.children.get_mut(&from) {
                    list.remove(position);
                }
            }
        }
        let list = self.children.entry(parent).or_default();
        let target = target.min(list.len());
        list.insert(target, node_id);
        self.parents.insert(node_id, parent);
        let index = target as u32;
        self.write(if current.is_some() {
            Mutation::Move {
                parent_id: parent,
                node_id,
                index,
            }
        } else {
            Mutation::Insert {
                parent_id: parent,
                node_id,
                index,
            }
        });
    }
}

fn shrink_map_if_sparse<K: Eq + std::hash::Hash, V>(map: &mut HashMap<K, V>, min_capacity: usize) {
    // `HashMap` rounds capacity up to 7/8 of a power of two (e.g. `shrink_to(256)` lands
    // at 448). Checking `capacity > min_capacity * 2` keeps tables that are already at
    // their floor from re-entering `shrink_to` on every removal.
    let cap = map.capacity();
    if cap > min_capacity.saturating_mul(2) && map.len().saturating_mul(4) < cap {
        map.shrink_to(map.len().max(min_capacity));
    }
}

fn property_kind(name: &str) -> Option<PropertyKind> {
    match name {
        "hairline" => Some(PropertyKind::Separator),
        _ => PropertyKind::from_name(name).ok(),
    }
}

/// The property an event listener's handler id is written under.
pub(crate) fn event_property(name: &str) -> Option<PropertyKind> {
    match name {
        "click" | "onclick" => Some(PropertyKind::OnClick),
        "valuechange" | "onvaluechange" => Some(PropertyKind::OnValueChange),
        "submit" | "onsubmit" => Some(PropertyKind::OnSubmit),
        "focuslost" | "onfocuslost" => Some(PropertyKind::OnFocusLost),
        "focusgained" | "onfocusgained" | "focusin" | "onfocusin" => {
            Some(PropertyKind::OnFocusGained)
        }
        "keydown" | "onkeydown" => Some(PropertyKind::OnKeyDown),
        "keyup" | "onkeyup" => Some(PropertyKind::OnKeyUp),
        "rangerequest" | "onrangerequest" => Some(PropertyKind::OnRangeRequested),
        "dismiss" | "ondismiss" => Some(PropertyKind::OnDismiss),
        "filesentered" | "onfilesentered" => Some(PropertyKind::OnFilesEntered),
        "filesleft" | "onfilesleft" => Some(PropertyKind::OnFilesLeft),
        "paste" | "onpaste" => Some(PropertyKind::OnPaste),
        "filesdropped" | "onfilesdropped" => Some(PropertyKind::OnFilesDropped),
        "pointer" | "onpointer" => Some(PropertyKind::OnPointer),
        "nestedscroll" | "onnestedscroll" => Some(PropertyKind::OnNestedScroll),
        "scrollchanged" | "onscrollchanged" => Some(PropertyKind::OnScrollChanged),
        "motionfinished" | "onmotionfinished" => Some(PropertyKind::OnMotionFinished),
        "nativeviewfocus" | "onnativeviewfocus" => Some(PropertyKind::OnNativeViewFocus),
        "backrequested" | "onbackrequested" => Some(PropertyKind::OnBackRequested),
        "mediastatechanged" | "onmediastatechanged" => Some(PropertyKind::OnMediaStateChanged),
        "mediaerror" | "onmediaerror" => Some(PropertyKind::OnMediaError),
        "imageerror" | "onimageerror" => Some(PropertyKind::OnImageError),
        "webnavigationstarting" | "onwebnavigationstarting" => {
            Some(PropertyKind::OnWebNavigationStarting)
        }
        "webnewwindowrequested" | "onwebnewwindowrequested" => {
            Some(PropertyKind::OnWebNewWindowRequested)
        }
        "webloadfinished" | "onwebloadfinished" => Some(PropertyKind::OnWebLoadFinished),
        "webtitlechanged" | "onwebtitlechanged" => Some(PropertyKind::OnWebTitleChanged),
        "webmessage" | "onwebmessage" => Some(PropertyKind::OnWebMessage),
        "webresourcerequested" | "onwebresourcerequested" => {
            Some(PropertyKind::OnWebResourceRequested)
        }
        "webresourcecancelled" | "onwebresourcecancelled" => {
            Some(PropertyKind::OnWebResourceCancelled)
        }
        "webscriptresult" | "onwebscriptresult" => Some(PropertyKind::OnWebScriptResult),
        "webfocusleaving" | "onwebfocusleaving" => Some(PropertyKind::OnWebFocusLeaving),
        "webprocessgone" | "onwebprocessgone" => Some(PropertyKind::OnWebProcessGone),
        "webviewunavailable" | "onwebviewunavailable" => Some(PropertyKind::OnWebViewUnavailable),
        "textinput" | "ontextinput" => Some(PropertyKind::OnTextInput),
        "windowclose" | "onwindowclose" => Some(PropertyKind::OnWindowCloseRequested),
        "windowfocus" | "onwindowfocus" => Some(PropertyKind::OnWindowFocusChanged),
        "windowmoved" | "onwindowmoved" => Some(PropertyKind::OnWindowMoved),
        "windowdrag" | "onwindowdrag" => Some(PropertyKind::OnWindowDrag),
        "windowunavailable" | "onwindowunavailable" => Some(PropertyKind::OnWindowUnavailable),
        "windowclosed" | "onwindowclosed" => Some(PropertyKind::OnWindowClosed),
        "windowdragover" | "onwindowdragover" => Some(PropertyKind::OnWindowDragOver),
        "compositionchange" | "oncompositionchange" => Some(PropertyKind::OnCompositionChange),
        "textformat" | "ontextformat" => Some(PropertyKind::OnTextFormat),
        "richtextchanged" | "onrichtextchanged" => Some(PropertyKind::OnRichTextChanged),
        "change" | "onchange" => Some(PropertyKind::OnValueChange),
        _ => None,
    }
}

/// The keyframe value an animated attribute's words stand for: what `animated_bytes`
/// wrote for `animated_alpha`, `animated_background` or `animated_offset`.
fn animated_keyframe(name: &str, words: &[u32]) -> Option<crate::schema::KeyframeValue> {
    use crate::schema::{KeyframeValue, TransformFunction};
    Some(match (name, words) {
        ("animated_alpha", [alpha]) => KeyframeValue::Alpha(f32::from_bits(*alpha)),
        ("animated_background", [low, high]) => {
            let bits = u64::from(*low) | (u64::from(*high) << 32);
            KeyframeValue::Paint(crate::Paint::from_bits(bits)?)
        }
        ("animated_offset", [x, y]) => {
            let (x, y) = (f32::from_bits(*x), f32::from_bits(*y));
            KeyframeValue::Transform(std::borrow::Cow::Owned(vec![TransformFunction::translate(
                x, y,
            )]))
        }
        _ => return None,
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    /// Two windows under the root, and a node in the first.
    fn two_windows() -> (NodeWriter, u32, u32, u32) {
        let mut writer = NodeWriter::new();
        let first = writer.allocate_node(WidgetKind::Window);
        let second = writer.allocate_node(WidgetKind::Window);
        writer.place_after(PLACEHOLDER_NODE, first, None);
        writer.place_after(PLACEHOLDER_NODE, second, Some(first));
        let tab = writer.allocate_node(WidgetKind::Box);
        writer.place_after(first, tab, None);
        (writer, first, second, tab)
    }

    /// Each property kept outside the optional range has a bit of its own: a count never
    /// sent stays unsent on a node that carries a button kind, and the other way round.
    #[test]
    fn fr30_1_properties_outside_the_optional_range_keep_separate_sent_bits() {
        let bits = [SPANS_BIT, COUNT_BIT, BUTTON_KIND_BIT];
        for (i, a) in bits.iter().enumerate() {
            assert!(*a > u32::from(LAST_OPTIONAL_PROPERTY - FIRST_OPTIONAL_PROPERTY));
            for b in &bits[i + 1..] {
                assert_ne!(a, b, "two properties share a sent bit");
            }
        }
        let mut writer = NodeWriter::new();
        assert!(writer.should_write_optional_property(1, PropertyKind::ButtonKind, false));
        assert!(
            !writer.should_write_optional_property(1, PropertyKind::Count, true),
            "a count never sent is not cleared because a button kind was"
        );
        assert!(writer.should_write_optional_property(2, PropertyKind::Count, false));
        assert!(
            !writer.should_write_optional_property(2, PropertyKind::ButtonKind, true),
            "a button kind never sent is not cleared because a count was"
        );
    }

    #[test]
    fn nfr7_moving_a_node_between_windows_is_a_protocol_error() {
        let (mut writer, _first, second, tab) = two_windows();
        assert!(writer.batch_mut().finish().is_ok());
        writer.place_after(second, tab, None);
        assert_eq!(
            writer.batch_mut().finish().err(),
            Some(ProtocolError::MisplacedWindow)
        );
    }

    #[test]
    fn fr53_moving_a_node_inside_its_window_is_a_move() {
        let (mut writer, first, _second, tab) = two_windows();
        let inner = writer.allocate_node(WidgetKind::Column);
        writer.place_after(first, inner, Some(tab));
        writer.place_after(inner, tab, None);
        assert!(writer.batch_mut().finish().is_ok());
        assert_eq!(writer.window_of(tab), first);
    }

    #[test]
    fn nfr7_a_window_under_anything_but_the_root_is_a_protocol_error() {
        let mut writer = NodeWriter::new();
        let column = writer.allocate_node(WidgetKind::Column);
        writer.place_after(PLACEHOLDER_NODE, column, None);
        let window = writer.allocate_node(WidgetKind::Window);
        writer.place_after(column, window, None);
        assert_eq!(
            writer.batch_mut().finish().err(),
            Some(ProtocolError::MisplacedWindow)
        );
    }

    #[test]
    fn nfr7_unknown_semantics_bit_is_a_protocol_error() {
        let mut writer = NodeWriter::new();
        let role = i64::from(u16::from(crate::SemanticsRole::Group));
        let accepted =
            writer.modifier_for(1, "semantics", &AttrValue::Int(role | (1 << (16 + 14))));
        assert!(matches!(accepted, Some(Some(_))));
        let refused = writer.modifier_for(1, "semantics", &AttrValue::Int(role | (1 << (16 + 15))));
        assert!(matches!(refused, Some(None)));
    }

    #[test]
    fn nfr_17_node_writer_modifier_slots_compacts_and_shrinks_after_removal() {
        assert!(
            std::mem::size_of::<ModifierSlotOwners>() <= 64,
            "ModifierSlotOwners grew to {} bytes",
            std::mem::size_of::<ModifierSlotOwners>()
        );
        assert!(
            std::mem::size_of::<(u32, ModifierSlotOwners)>() <= 64,
            "(u32, ModifierSlotOwners) grew to {} bytes",
            std::mem::size_of::<(u32, ModifierSlotOwners)>()
        );

        let mut writer = NodeWriter::new();
        let root = writer.allocate_node(WidgetKind::Column);
        writer.place_after(PLACEHOLDER_NODE, root, None);

        let mut previous = None;
        for _ in 0..5_000 {
            let child = writer.allocate_node(WidgetKind::Box);
            writer.place_after(root, child, previous);
            writer.set_attribute(child, "width", &AttrValue::Float(120.0));
            writer.set_attribute(child, "padding", &AttrValue::Float(8.0));
            writer.set_attribute(child, "corner_radius", &AttrValue::Float(4.0));
            writer.set_attribute(child, "type_role", &AttrValue::Int(1));
            previous = Some(child);
        }

        assert_eq!(writer.modifier_slots.len(), 5_000);
        assert!(writer.modifier_slots.capacity() >= 5_000);
        assert!(writer.parents.capacity() >= 5_000);

        writer.remove_node(root);

        assert!(writer.modifier_slots.is_empty());
        assert!(
            writer.modifier_slots.capacity() <= 512,
            "modifier_slots retained capacity {} after subtree removal",
            writer.modifier_slots.capacity()
        );
        assert!(writer.parents.is_empty());
        assert!(
            writer.parents.capacity() <= 512,
            "parents retained capacity {} after subtree removal",
            writer.parents.capacity()
        );
        assert!(
            writer.children.capacity() <= 512,
            "children retained capacity {} after subtree removal",
            writer.children.capacity()
        );
        assert!(
            writer.optional_props.capacity() <= 512,
            "optional_props retained capacity {} after subtree removal",
            writer.optional_props.capacity()
        );
    }

    #[test]
    fn nfr_17_modifier_slot_ownership_semantics_preserved() {
        let mut writer = NodeWriter::new();
        let node = writer.allocate_node(WidgetKind::Box);

        // Unsetting a modifier on a node that never had one does nothing and does not
        // allocate a `modifier_slots` entry.
        assert_eq!(
            writer.modifier_for(node, "corner_radius", &AttrValue::None),
            Some(None)
        );
        assert!(!writer.modifier_slots.contains_key(&node));

        // `shape_role` and `corner_radius` share the SHAPE slot: unsetting the partner
        // must not clear what `shape_role` wrote.
        let shape_role = i64::from(u16::from(crate::ShapeRole::Large));
        assert!(matches!(
            writer.modifier_for(node, "shape_role", &AttrValue::Int(shape_role)),
            Some(Some((_, crate::Modifier::ShapeRole(_))))
        ));
        assert_eq!(
            writer.modifier_for(node, "corner_radius", &AttrValue::None),
            Some(None)
        );
        assert!(matches!(
            writer.modifier_for(node, "shape_role", &AttrValue::None),
            Some(Some((_, crate::Modifier::Empty)))
        ));
        // Clearing an already-empty slot emits nothing.
        assert_eq!(
            writer.modifier_for(node, "shape_role", &AttrValue::None),
            Some(None)
        );

        // Overriding `padding` with `padding_role` transfers slot ownership.
        assert!(matches!(
            writer.modifier_for(node, "padding", &AttrValue::Float(12.0)),
            Some(Some((_, crate::Modifier::Padding(_))))
        ));
        let space_role = i64::from(u16::from(crate::SpaceRole::Md));
        assert!(matches!(
            writer.modifier_for(node, "padding_role", &AttrValue::Int(space_role)),
            Some(Some((_, crate::Modifier::PaddingRole(_))))
        ));
        assert_eq!(
            writer.modifier_for(node, "padding", &AttrValue::None),
            Some(None)
        );
        assert!(matches!(
            writer.modifier_for(node, "padding_role", &AttrValue::None),
            Some(Some((_, crate::Modifier::Empty)))
        ));

        // Shadow layers track ownership across slots and clear only previously written
        // layers when the list shrinks or empties.
        let mut shadow_layer = [0u8; SHADOW_BYTES];
        shadow_layer[16..24].copy_from_slice(
            &crate::Paint::Role(crate::ColorRole::Outline)
                .to_bits()
                .to_le_bytes(),
        );
        let mut two_shadows = Vec::with_capacity(SHADOW_BYTES * 2);
        two_shadows.extend_from_slice(&shadow_layer);
        two_shadows.extend_from_slice(&shadow_layer);

        writer.set_attribute(node, "shadows", &AttrValue::Bytes(&two_shadows));
        assert_eq!(
            writer.modifier_slots[&node][SHADOW_BASE as usize],
            OWNER_LAYER
        );
        assert_eq!(
            writer.modifier_slots[&node][SHADOW_BASE as usize + 1],
            OWNER_LAYER
        );

        writer.set_attribute(node, "shadows", &AttrValue::Bytes(&shadow_layer));
        assert_eq!(
            writer.modifier_slots[&node][SHADOW_BASE as usize],
            OWNER_LAYER
        );
        assert_eq!(
            writer.modifier_slots[&node][SHADOW_BASE as usize + 1],
            OWNER_NONE
        );

        writer.set_attribute(node, "shadows", &AttrValue::None);
        assert_eq!(
            writer.modifier_slots[&node][SHADOW_BASE as usize],
            OWNER_NONE
        );
    }

    #[test]
    fn fr80_writer_maps_on_nested_scroll() {
        assert_eq!(
            event_property("nestedscroll"),
            Some(PropertyKind::OnNestedScroll)
        );
        assert_eq!(
            event_property("onnestedscroll"),
            Some(PropertyKind::OnNestedScroll)
        );
        let mut writer = NodeWriter::new();
        let column = writer.allocate_node(WidgetKind::ScrollColumn);
        writer.place_after(PLACEHOLDER_NODE, column, None);
        writer.set_listener(column, "onnestedscroll", 116);
        writer.set_attribute(column, "nested_scroll_kinds", &AttrValue::Int(19));
        let bytes = writer
            .batch_mut()
            .finish()
            .expect("the batch is valid")
            .to_vec();
        let mutations = crate::protocol::decode_batch(&bytes).expect("the batch decodes");
        assert!(mutations.contains(&Mutation::SetProp {
            node_id: column,
            property: PropertyKind::OnNestedScroll,
            value: PropertyValue::Integer(116),
        }));
        assert!(mutations.contains(&Mutation::SetProp {
            node_id: column,
            property: PropertyKind::NestedScrollKinds,
            value: PropertyValue::Integer(19),
        }));
    }
}
