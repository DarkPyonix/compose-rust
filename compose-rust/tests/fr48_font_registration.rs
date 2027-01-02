//! Font files registered as assets, the way a page's `@font-face` arrives: the same bytes are
//! one registration however often they are registered, and bytes the Host was handed at run
//! time are let go of when the font is released.

use compose_rust::ComposeHost;
use compose_rust::asset::StaticBytes;
use compose_rust::asset::register_owned;
use compose_rust::protocol::{Mutation, decode_batch};
use compose_rust::runtime::*;
use compose_rust::schema::AssetKind;
use compose_rust::ui::*;
use compose_rust::{asset, release_asset};
use std::alloc::{GlobalAlloc, Layout, System};
use std::cell::Cell;
use std::sync::atomic::{AtomicU32, Ordering};

/// Counts, on the thread that asks, the blocks of a given size range handed back to the
/// allocator. Per thread because the harness runs the tests of this file side by side.
struct FreeWatcher;

thread_local! {
    static WATCHING: Cell<Option<(usize, usize)>> = const { Cell::new(None) };
    static FREED: Cell<usize> = const { Cell::new(0) };
}

fn record_free(size: usize) {
    // `try_with` because a thread tearing down its locals must not re-enter them.
    let _ = WATCHING.try_with(|watching| {
        let Some((low, high)) = watching.get() else {
            return;
        };
        if (low..=high).contains(&size) {
            let _ = FREED.try_with(|count| count.set(count.get() + 1));
        }
    });
}

// SAFETY: Every operation delegates to the process System allocator unchanged.
unsafe impl GlobalAlloc for FreeWatcher {
    unsafe fn alloc(&self, layout: Layout) -> *mut u8 {
        // SAFETY: Delegating the caller-provided layout to System.
        unsafe { System.alloc(layout) }
    }

    unsafe fn dealloc(&self, ptr: *mut u8, layout: Layout) {
        record_free(layout.size());
        // SAFETY: Delegating the original pointer and layout to System.
        unsafe { System.dealloc(ptr, layout) };
    }

    unsafe fn realloc(&self, ptr: *mut u8, layout: Layout, size: usize) -> *mut u8 {
        // SAFETY: Delegating the original allocation and requested size to System.
        unsafe { System.realloc(ptr, layout, size) }
    }
}

#[global_allocator]
static GLOBAL: FreeWatcher = FreeWatcher;

/// Stand-in font bytes: the Host does not read them, the Renderer does.
static FONT: &[u8] = b"\x00\x01\x00\x00fr48 font registration, a face in an application binary";

static FIRST: AtomicU32 = AtomicU32::new(0);
static SECOND: AtomicU32 = AtomicU32::new(0);

/// A component that registers the same file twice on every render, as two components that
/// each name the font would.
#[Composable]
fn TwoNames() {
    Row!({
        FIRST.store(asset(AssetKind::Font, FONT), Ordering::SeqCst);
        SECOND.store(asset(AssetKind::Font, FONT), Ordering::SeqCst);
    });
}

#[Composable]
fn Empty() {
    Row!({});
}

/// The font file a `RegisterStaticFont` names, found by its address among the ones here.
fn font_at(font: StaticBytes, known: &[&'static [u8]]) -> Vec<u8> {
    known
        .iter()
        .find(|bytes| StaticBytes::new(**bytes) == font)
        .expect("the address is one of this file's fonts")
        .to_vec()
}

/// The font registrations a batch carries, as (id, bytes).
fn font_registrations(batch: &[u8]) -> Vec<(u32, Vec<u8>)> {
    decode_batch(batch)
        .expect("the batch decodes")
        .iter()
        .filter_map(|mutation| match mutation {
            Mutation::RegisterAsset {
                asset_id,
                kind: AssetKind::Font,
                bytes,
            } => Some((*asset_id, bytes.to_vec())),
            Mutation::RegisterStaticFont { asset_id, font } => {
                Some((*asset_id, font_at(*font, &[FONT])))
            }
            _ => None,
        })
        .collect()
}

fn releases(batch: &[u8]) -> Vec<u32> {
    decode_batch(batch)
        .expect("the batch decodes")
        .iter()
        .filter_map(|mutation| match mutation {
            Mutation::ReleaseAsset { asset_id } => Some(*asset_id),
            _ => None,
        })
        .collect()
}

/// A face read at run time, as dioxus-compose reads one a stylesheet names: its own bytes,
/// large enough that no other block in a frame is this size.
fn face_read_at_run_time() -> Vec<u8> {
    let mut bytes = b"\x00\x01\x00\x00".to_vec();
    bytes.extend((0..FACE_LEN - 4).map(|at| (at % 251) as u8));
    bytes
}

const FACE_LEN: usize = 64 * 1024 + 7;

#[test]
fn fr48_same_font_bytes_register_once() {
    let mut host = ComposeHost::with_content(TwoNames);
    let first = host.rebuild().expect("the first batch encodes").to_vec();
    let id = FIRST.load(Ordering::SeqCst);
    assert_ne!(id, 0);
    assert_eq!(
        SECOND.load(Ordering::SeqCst),
        id,
        "the same bytes are the same id"
    );
    assert_eq!(
        font_registrations(&first),
        vec![(id, FONT.to_vec())],
        "one registration for two names"
    );
    let next = host.render_frame(1).expect("a frame").to_vec();
    assert!(
        font_registrations(&next).is_empty(),
        "nothing registered again"
    );

    // Bytes read at run time, twice, into two buffers with the same content: one id, and
    // the second registration queues nothing.
    let owned = register_owned(AssetKind::Font, face_read_at_run_time());
    let again = register_owned(AssetKind::Font, face_read_at_run_time());
    assert_eq!(again, owned, "the same content is the same id");
    assert_ne!(owned, id);
    let batch = host.render_frame(2).expect("a frame").to_vec();
    assert_eq!(
        font_registrations(&batch)
            .iter()
            .map(|(asset_id, _)| *asset_id)
            .collect::<Vec<_>>(),
        vec![owned],
        "one registration for the two buffers"
    );
    let quiet = host.render_frame(3).expect("a frame").to_vec();
    assert!(font_registrations(&quiet).is_empty(), "sent once");
}

#[test]
fn fr48_released_owned_font_bytes_are_freed() {
    let mut host = ComposeHost::with_content(Empty);
    host.rebuild().expect("the first batch encodes");
    let id = register_owned(AssetKind::Font, face_read_at_run_time());
    let batch = host.render_frame(1).expect("a frame").to_vec();
    assert_eq!(font_registrations(&batch).len(), 1);
    drop(batch);

    // From the release to the end of the batch that carries it, the block that held the
    // face goes back to the allocator. Whatever the registry keeps the bytes in, it is the
    // face's length and a header at most.
    FREED.with(|count| count.set(0));
    WATCHING.with(|watching| watching.set(Some((FACE_LEN, FACE_LEN + 64))));
    assert!(release_asset(id));
    let after = host.render_frame(2).expect("a frame").to_vec();
    WATCHING.with(|watching| watching.set(None));
    let freed = FREED.with(Cell::get);
    assert_eq!(releases(&after), [id]);
    assert_eq!(freed, 1, "the released face's bytes are still held");

    // The same face registered again is a new registration that carries the bytes again.
    let again = register_owned(AssetKind::Font, face_read_at_run_time());
    assert_ne!(again, id, "a released id is not handed out again");
    let resent = host.render_frame(3).expect("a frame").to_vec();
    assert_eq!(
        font_registrations(&resent),
        vec![(again, face_read_at_run_time())]
    );
}
