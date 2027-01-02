//! WebP, GIF and AVIF pictures, and the animated GIF and WebP the Renderer plays.
//!
//! On the Host these are three more asset kinds, a helper that names a format from its
//! header, and one integer property on an `Image`. Playing an animation is the Renderer's
//! work: a screen with an animated picture sends nothing for its frames.

use compose_rust::ComposeHost;
use compose_rust::protocol::{BatchEncoder, Mutation, PropertyValue, decode_batch};
use compose_rust::runtime::*;
use compose_rust::schema::{AssetKind, DesignSystem, PropertyKind, Theme, WidgetKind};
use compose_rust::ui::*;
use std::alloc::{GlobalAlloc, Layout, System};
use std::cell::Cell;

static PNG: &[u8] = include_bytes!("fixtures/images/quad.png");
static WEBP: &[u8] = include_bytes!("fixtures/images/quad.webp");
static GIF: &[u8] = include_bytes!("fixtures/images/quad.gif");
static ANIMATED_GIF: &[u8] = include_bytes!("fixtures/images/anim.gif");
static ANIMATED_WEBP: &[u8] = include_bytes!("fixtures/images/anim.webp");
static AVIF: &[u8] = include_bytes!("fixtures/images/quad.avif");

// ----- the allocation count, per thread, as compose_allocations.rs keeps it -------------

struct CountingAllocator;

thread_local! {
    static TRACKING: Cell<bool> = const { Cell::new(false) };
    static ALLOCATIONS: Cell<usize> = const { Cell::new(0) };
    static CHOICE: Cell<Option<ImagePlayback>> = const { Cell::new(None) };
}

fn record_allocation() {
    let _ = TRACKING.try_with(|tracking| {
        if tracking.get() {
            let _ = ALLOCATIONS.try_with(|count| count.set(count.get() + 1));
        }
    });
}

// SAFETY: Every operation delegates to the process System allocator unchanged.
unsafe impl GlobalAlloc for CountingAllocator {
    unsafe fn alloc(&self, layout: Layout) -> *mut u8 {
        record_allocation();
        // SAFETY: Delegating the caller-provided layout to System.
        unsafe { System.alloc(layout) }
    }

    unsafe fn dealloc(&self, ptr: *mut u8, layout: Layout) {
        // SAFETY: Delegating the original pointer and layout to System.
        unsafe { System.dealloc(ptr, layout) };
    }

    unsafe fn realloc(&self, ptr: *mut u8, layout: Layout, size: usize) -> *mut u8 {
        record_allocation();
        // SAFETY: Delegating the original allocation and requested size to System.
        unsafe { System.realloc(ptr, layout, size) }
    }
}

#[global_allocator]
static GLOBAL: CountingAllocator = CountingAllocator;

fn count_allocations(work: impl FnOnce()) -> usize {
    ALLOCATIONS.with(|count| count.set(0));
    TRACKING.with(|tracking| tracking.set(true));
    work();
    TRACKING.with(|tracking| tracking.set(false));
    ALLOCATIONS.with(Cell::get)
}

// ----- screens ------------------------------------------------------------------------

#[Composable]
fn Pictures() {
    let playback = CHOICE.with(Cell::get);
    Column!({
        Image!(asset(AssetKind::Webp, WEBP));
        Image!(asset(AssetKind::Gif, ANIMATED_GIF), playback = playback);
        Image!(asset(AssetKind::Avif, AVIF));
        // An icon has no animation to play, so it is never sent a playback.
        Icon!(asset(AssetKind::Svg, b"<svg/>"), playback = playback);
    });
}

fn first_batch(playback: Option<ImagePlayback>) -> Vec<Mutation<'static>> {
    CHOICE.with(|cell| cell.set(playback));
    let mut host = ComposeHost::with_theme(Pictures, Theme::unified(DesignSystem::Material3));
    let batch: &'static [u8] = host
        .rebuild()
        .expect("the first frame encodes")
        .to_vec()
        .leak();
    CHOICE.with(|cell| cell.set(None));
    decode_batch(batch).expect("the first frame decodes")
}

fn playback_records(mutations: &[Mutation<'_>]) -> Vec<(WidgetKind, i64)> {
    let widget_of = |id: u32| {
        mutations
            .iter()
            .find_map(|mutation| match mutation {
                Mutation::Create { node_id, widget } if *node_id == id => Some(*widget),
                _ => None,
            })
            .expect("every property is written on a node the frame created")
    };
    mutations
        .iter()
        .filter_map(|mutation| match mutation {
            Mutation::SetProp {
                node_id,
                property: PropertyKind::ImagePlayback,
                value,
            } => match value {
                PropertyValue::Integer(tag) => Some((widget_of(*node_id), *tag)),
                other => panic!("the playback travels as an integer tag, not {other:?}"),
            },
            _ => None,
        })
        .collect()
}

// ----- the criteria -------------------------------------------------------------------

/// The header names the format: PNG, JPEG, WebP (still and animated), GIF (still and
/// animated), AVIF and SVG are recognised, and anything else is `None`.
#[test]
fn fr16_8_sniff_recognises_headers() {
    assert_eq!(AssetKind::sniff(PNG), Some(AssetKind::Png));
    assert_eq!(
        AssetKind::sniff(&[0xFF, 0xD8, 0xFF, 0xE0, 0, 0x10, b'J', b'F']),
        Some(AssetKind::Jpeg)
    );
    assert_eq!(AssetKind::sniff(WEBP), Some(AssetKind::Webp));
    assert_eq!(AssetKind::sniff(ANIMATED_WEBP), Some(AssetKind::Webp));
    assert_eq!(AssetKind::sniff(GIF), Some(AssetKind::Gif));
    assert_eq!(AssetKind::sniff(ANIMATED_GIF), Some(AssetKind::Gif));
    assert_eq!(AssetKind::sniff(b"GIF87a\x01\x00"), Some(AssetKind::Gif));
    assert_eq!(AssetKind::sniff(AVIF), Some(AssetKind::Avif));
    // A sequence names `avis`, here as a compatible brand behind another major brand.
    let mut sequence = Vec::new();
    sequence.extend_from_slice(&24_u32.to_be_bytes());
    sequence.extend_from_slice(b"ftypmif1\0\0\0\0avismsf1");
    assert_eq!(AssetKind::sniff(&sequence), Some(AssetKind::Avif));
    // A HEIC picture is the same box with other brands, and is not AVIF.
    let mut heic = Vec::new();
    heic.extend_from_slice(&24_u32.to_be_bytes());
    heic.extend_from_slice(b"ftypheic\0\0\0\0mif1heic");
    assert_eq!(AssetKind::sniff(&heic), None);
    assert_eq!(
        AssetKind::sniff(
            b"\xEF\xBB\xBF<?xml version='1.0'?>\n<!-- drawn -->\n<!DOCTYPE svg>\n<svg/>"
        ),
        Some(AssetKind::Svg)
    );
    assert_eq!(
        AssetKind::sniff(b"  <svg viewBox='0 0 1 1'/>"),
        Some(AssetKind::Svg)
    );
    assert_eq!(AssetKind::sniff(b"<html><svg/></html>"), None);
    assert_eq!(AssetKind::sniff(b"RIFF\0\0\0\0WAVE"), None);
    assert_eq!(AssetKind::sniff(b""), None);
    assert_eq!(AssetKind::sniff(b"GIF8"), None);
}

/// The three kinds keep the tags the Renderer's table is written against, and a
/// registration of each survives the encoder and the decoder with its bytes.
#[test]
fn fr16_8_new_kinds_round_trip_on_the_wire() {
    assert_eq!(u16::from(AssetKind::Webp), 8);
    assert_eq!(u16::from(AssetKind::Gif), 9);
    assert_eq!(u16::from(AssetKind::Avif), 10);
    assert_eq!(
        AssetKind::try_from(7),
        Ok(AssetKind::Bytes),
        "7 is the raw bytes kind"
    );

    for (asset_id, kind, bytes) in [
        (1, AssetKind::Webp, WEBP),
        (2, AssetKind::Gif, ANIMATED_GIF),
        (3, AssetKind::Avif, AVIF),
    ] {
        let mut encoder = BatchEncoder::default();
        encoder
            .encode(&Mutation::RegisterAsset {
                asset_id,
                kind,
                bytes,
            })
            .unwrap();
        let batch = encoder.finish().unwrap().to_vec();
        assert_eq!(
            decode_batch(&batch).unwrap(),
            vec![Mutation::RegisterAsset {
                asset_id,
                kind,
                bytes,
            }],
        );
    }

    // Through the application's door: one registration each, with the kind it was given.
    let mutations = first_batch(None);
    let kinds: Vec<AssetKind> = mutations
        .iter()
        .filter_map(|mutation| match mutation {
            Mutation::RegisterAsset { kind, .. } => Some(*kind),
            _ => None,
        })
        .collect();
    for kind in [AssetKind::Webp, AssetKind::Gif, AssetKind::Avif] {
        assert_eq!(
            kinds.iter().filter(|each| **each == kind).count(),
            1,
            "{kinds:?}"
        );
    }
}

/// `ImagePlayback` is property 257 and travels as its tag on the image alone. An image
/// that never chose, or chose `Auto`, sends nothing, so it writes the batch it wrote
/// before there was a choice.
#[test]
fn fr16_8_1_image_playback_round_trips() {
    assert_eq!(PropertyKind::ImagePlayback as u16, 257);
    assert_eq!(
        PropertyKind::from_name("image_playback"),
        Ok(PropertyKind::ImagePlayback)
    );
    assert_eq!(
        compose_rust::schema::IMAGE_PLAYBACK_SCHEMA
            .iter()
            .map(|variant| (variant.name, variant.tag))
            .collect::<Vec<_>>(),
        vec![("Auto", 0), ("Paused", 1), ("Once", 2)],
    );

    assert_eq!(
        playback_records(&first_batch(Some(ImagePlayback::Once))),
        vec![(WidgetKind::Image, 2)]
    );
    assert_eq!(
        playback_records(&first_batch(Some(ImagePlayback::Paused))),
        vec![(WidgetKind::Image, 1)]
    );
    assert_eq!(
        playback_records(&first_batch(Some(ImagePlayback::Auto))),
        vec![]
    );
    assert_eq!(playback_records(&first_batch(None)), vec![]);

    let mut encoder = BatchEncoder::default();
    let record = Mutation::SetProp {
        node_id: 4,
        property: PropertyKind::ImagePlayback,
        value: PropertyValue::Integer(2),
    };
    encoder.encode(&record).unwrap();
    let batch = encoder.finish().unwrap().to_vec();
    assert_eq!(decode_batch(&batch).unwrap(), vec![record]);
}

/// A screen whose picture is animating asks nothing of the Host for its frames: after
/// the first batch, the frames that follow carry no record and allocate nothing.
#[test]
fn fr16_8_1_animation_crosses_no_boundary() {
    let mut host = ComposeHost::with_content(Pictures);
    host.rebuild().unwrap();
    // Warm: the first frames size the scratch buffers the later ones reuse.
    for frame in 0..4 {
        host.render_frame(frame * 16_666_667).unwrap();
    }
    let allocations = count_allocations(|| {
        for frame in 4..64 {
            host.render_frame(frame * 16_666_667).unwrap();
        }
    });
    // Read apart from the count, because decoding the batch allocates on its own.
    for frame in 64..70 {
        let batch = host.render_frame(frame * 16_666_667).unwrap().to_vec();
        let records = decode_batch(&batch).expect("an idle frame decodes");
        assert!(records.is_empty(), "an animating screen sent {records:?}");
    }
    assert_eq!(
        allocations, 0,
        "sixty frames of an animating screen allocated {allocations} times on the Host"
    );
}
