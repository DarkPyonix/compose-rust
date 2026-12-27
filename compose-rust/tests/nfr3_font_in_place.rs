//! A font file that is part of the program is named to the Renderer by its address, so it is
//! in memory once, where the program has it. Bytes the application read or built are copied,
//! because they go away when they are released.
//!
//! That owned bytes cannot be named by address is the compiler's to check: the
//! `compile_fail` example on `StaticBytes` is that test.

use compose_rust::ComposeHost;
use compose_rust::asset::{StaticBytes, register_owned};
use compose_rust::codegen::generate_mutation_vector;
use compose_rust::protocol::{BatchEncoder, Mutation, ProtocolError, decode_batch};
use compose_rust::runtime::*;
use compose_rust::schema::AssetKind;
use compose_rust::ui::*;
use compose_rust::{FontStack, asset, release_asset};

static FONT: &[u8] = b"\x00\x01\x00\x00nfr3 a face in the application's own binary";
static PICTURE: &[u8] = b"\x89PNG\r\n\x1a\nnfr3 a picture in the application's own binary";

#[Composable]
fn Empty() {
    Row!({});
}

fn contains(haystack: &[u8], needle: &[u8]) -> bool {
    haystack
        .windows(needle.len())
        .any(|window| window == needle)
}

fn host() -> ComposeHost {
    let mut host = ComposeHost::with_content(Empty);
    host.rebuild().expect("the first batch encodes");
    host
}

/// The registrations and releases a batch carries, in order.
fn assets(batch: &[u8]) -> Vec<Mutation<'_>> {
    let mut mutations = decode_batch(batch).expect("the batch decodes");
    mutations.retain(|mutation| {
        matches!(
            mutation,
            Mutation::RegisterAsset { .. }
                | Mutation::RegisterStaticFont { .. }
                | Mutation::ReleaseAsset { .. }
        )
    });
    mutations
}

fn frame(host: &mut ComposeHost, at: u64) -> Vec<u8> {
    host.render_frame(at).expect("a frame").to_vec()
}

#[test]
fn nfr3_a_static_font_is_sent_by_address() {
    let mut host = host();
    let id = asset(AssetKind::Font, FONT);
    let batch = frame(&mut host, 1);
    assert_eq!(
        assets(&batch),
        [Mutation::RegisterStaticFont {
            asset_id: id,
            font: StaticBytes::new(FONT),
        }]
    );
    assert!(!contains(&batch, FONT), "the batch has none of the file");
    assert_eq!(StaticBytes::new(FONT).address(), FONT.as_ptr() as u64);
    assert_eq!(StaticBytes::new(FONT).len() as usize, FONT.len());

    // Released and registered again, it is a new id at the same address.
    assert!(release_asset(id));
    let again = asset(AssetKind::Font, FONT);
    assert_ne!(again, id);
    assert_eq!(
        assets(&frame(&mut host, 2)),
        [
            Mutation::RegisterStaticFont {
                asset_id: again,
                font: StaticBytes::new(FONT),
            },
            Mutation::ReleaseAsset { asset_id: id },
        ]
    );
}

#[test]
fn nfr3_an_owned_font_is_still_copied() {
    let mut host = host();
    let owned = b"\x00\x01\x00\x00nfr3 a face read at run time".to_vec();
    let id = register_owned(AssetKind::Font, owned.clone());
    let batch = frame(&mut host, 1);
    assert_eq!(
        assets(&batch),
        [Mutation::RegisterAsset {
            asset_id: id,
            kind: AssetKind::Font,
            bytes: &owned,
        }]
    );
}

/// Only a font file is read in place. A picture is decoded once into pixels, and a font list
/// is a few words the Renderer keeps itself.
#[test]
fn nfr3_other_static_assets_and_font_lists_are_still_copied() {
    let mut host = host();
    let picture = asset(AssetKind::Png, PICTURE);
    let face = asset(AssetKind::Font, FONT);
    let list: &'static [u8] = Vec::leak(FontStack::new().family([face]).to_bytes());
    let stack = asset(AssetKind::Font, list);
    let batch = frame(&mut host, 1);
    assert_eq!(
        assets(&batch),
        [
            Mutation::RegisterAsset {
                asset_id: picture,
                kind: AssetKind::Png,
                bytes: PICTURE,
            },
            Mutation::RegisterStaticFont {
                asset_id: face,
                font: StaticBytes::new(FONT),
            },
            Mutation::RegisterAsset {
                asset_id: stack,
                kind: AssetKind::Font,
                bytes: list,
            },
        ]
    );
}

#[test]
fn pr4_register_static_font_is_a_24_byte_record() {
    let mut encoder = BatchEncoder::default();
    encoder
        .encode(&Mutation::RegisterStaticFont {
            asset_id: 7,
            font: StaticBytes::new(FONT),
        })
        .expect("the record encodes");
    let batch = encoder.finish().expect("the batch is finished").to_vec();
    let record = &batch[batch.len() - 24..];
    assert_eq!(record[..2], 50_u16.to_le_bytes());
    assert_eq!(record[2..4], 24_u16.to_le_bytes());
    assert_eq!(record[4..8], 7_u32.to_le_bytes());
    assert_eq!(record[8..16], (FONT.as_ptr() as u64).to_le_bytes());
    assert_eq!(record[16..20], (FONT.len() as u32).to_le_bytes());
    assert_eq!(record[20..], [0; 4]);

    let at = batch.len() - 24;
    let mut reserved = batch.clone();
    reserved[at + 20] = 1;
    assert_eq!(
        decode_batch(&reserved).err(),
        Some(ProtocolError::InvalidValueKind(1))
    );
    let mut short = batch;
    short[at + 2] = 20;
    assert_eq!(
        decode_batch(&short).err(),
        Some(ProtocolError::InvalidRecordLength)
    );
}

/// The Renderer reads at the address, so one that safe code can make from any bytes must not
/// reach it: a decoded record is refused, and with it the batch it was written into.
#[test]
fn nfr3_an_address_read_out_of_a_batch_is_not_sent() {
    let vector = generate_mutation_vector().expect("the vector encodes");
    let mutations = decode_batch(&vector).expect("the vector decodes");
    let decoded = mutations
        .iter()
        .find(|mutation| matches!(mutation, Mutation::RegisterStaticFont { .. }))
        .expect("the vector has a static font");
    let mut encoder = BatchEncoder::default();
    assert_eq!(
        encoder.encode(decoded),
        Err(ProtocolError::DecodedAddress(10))
    );

    // The same through the batch a runtime outside this crate writes into.
    let mut batch = compose_rust::runtime::Batch::default();
    batch.begin();
    batch.write(decoded.clone());
    assert_eq!(batch.finish(), Err(ProtocolError::DecodedAddress(10)));
}

/// The vector's two records are there for the Renderer's decoder. Neither names memory: a
/// Renderer that applies the whole vector must report them and read nothing.
#[test]
fn pr4_the_vector_has_two_static_fonts_that_name_no_memory() {
    let vector = generate_mutation_vector().expect("the vector encodes");
    let fonts: Vec<_> = decode_batch(&vector)
        .expect("the vector decodes")
        .iter()
        .filter_map(|mutation| match mutation {
            Mutation::RegisterStaticFont { asset_id, font } => {
                Some((*asset_id, font.address(), font.len()))
            }
            _ => None,
        })
        .collect();
    assert_eq!(
        fonts,
        [(10, 0, 0x0001_2345), (11, 0x0102_0304_0506_0708, 0)]
    );
}
