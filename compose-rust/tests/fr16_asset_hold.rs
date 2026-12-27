//! Two parts of an application that show the same bytes share one registration. Each holds
//! it for as long as it needs it, and the Renderer is told once, when the last lets go.

use std::cell::RefCell;

use compose_rust::asset::{AssetHold, hold, register_owned, release_owned};
use compose_rust::protocol::{Mutation, decode_batch};
use compose_rust::runtime::*;
use compose_rust::schema::AssetKind;
use compose_rust::ui::*;
use compose_rust::{ComposeHost, asset, lazy_asset, release_asset};

static PICTURE: &[u8] = b"<svg xmlns='http://www.w3.org/2000/svg' viewBox='0 0 4 4'/>";

#[Composable]
fn Empty() {
    Row!({});
}

/// The ids a batch registers with [`PICTURE`] and the ids it releases.
fn records(batch: &[u8]) -> (Vec<u32>, Vec<u32>) {
    let mut registered = Vec::new();
    let mut released = Vec::new();
    for mutation in decode_batch(batch).expect("the batch decodes") {
        match mutation {
            Mutation::RegisterAsset {
                asset_id, bytes, ..
            } if *bytes == *PICTURE => registered.push(asset_id),
            Mutation::ReleaseAsset { asset_id } => released.push(asset_id),
            _ => {}
        }
    }
    (registered, released)
}

fn held() -> AssetHold {
    hold(AssetKind::Svg, PICTURE.to_vec())
}

const NOTHING: (Vec<u32>, Vec<u32>) = (Vec::new(), Vec::new());

#[test]
fn fr16_4_two_places_with_the_same_bytes_each_keep_them() {
    let mut host = ComposeHost::with_content(Empty);
    let (first, second) = (held(), held());
    let id = first.id();
    assert_eq!(second.id(), id);
    assert_eq!(
        records(host.rebuild().expect("the first batch")),
        (vec![id], vec![])
    );

    drop(first);
    assert_eq!(records(host.render_frame(1).expect("a frame")), NOTHING);
    assert_eq!(held().id(), id, "the bytes are still registered");

    drop(second);
    assert_eq!(
        records(host.render_frame(2).expect("a frame")),
        (vec![], vec![id])
    );
    assert_eq!(records(host.render_frame(3).expect("a frame")), NOTHING);
    assert_ne!(held().id(), id, "a released id is not handed out again");
}

#[test]
fn fr16_4_a_clone_of_a_hold_is_one_more() {
    let mut host = ComposeHost::with_content(Empty);
    let first = held();
    let id = first.id();
    let second = first.clone();
    host.rebuild().expect("the first batch");
    drop(first);
    assert_eq!(records(host.render_frame(1).expect("a frame")), NOTHING);
    drop(second);
    assert_eq!(
        records(host.render_frame(2).expect("a frame")),
        (vec![], vec![id])
    );
}

#[test]
fn fr16_4_a_held_picture_is_sent_to_a_new_renderer_under_its_id() {
    let mut first = ComposeHost::with_content(Empty);
    let picture = held();
    let id = picture.id();
    first.rebuild().expect("the first batch");
    drop(first);

    let mut second = ComposeHost::with_content(Empty);
    assert_eq!(
        records(second.rebuild().expect("the first batch")),
        (vec![id], vec![])
    );
    drop(picture);
    assert_eq!(
        records(second.render_frame(1).expect("a frame")),
        (vec![], vec![id])
    );
}

#[test]
fn fr16_4_a_hold_dropped_before_its_batch_sends_nothing() {
    let mut host = ComposeHost::with_content(Empty);
    drop(held());
    assert_eq!(records(host.rebuild().expect("the first batch")), NOTHING);
}

/// A component registers on every render, so those calls are not counted, and they are not
/// undone by a hold that goes.
#[test]
fn fr16_4_a_registration_stays_when_the_last_hold_goes() {
    let registrations: [fn() -> u32; 3] = [
        || asset(AssetKind::Svg, PICTURE),
        || register_owned(AssetKind::Svg, PICTURE.to_vec()),
        || lazy_asset(AssetKind::Svg, PICTURE),
    ];
    for (at, register) in registrations.into_iter().enumerate() {
        // Registered while it is held.
        let mut host = ComposeHost::with_content(Empty);
        let picture = held();
        let id = picture.id();
        for _ in 0..3 {
            assert_eq!(register(), id, "registration {at}");
        }
        host.rebuild().expect("the first batch");
        drop(picture);
        assert_eq!(
            records(host.render_frame(1).expect("a frame")),
            NOTHING,
            "registration {at}"
        );
        assert!(release_asset(id), "registration {at}");
        assert_eq!(
            records(host.render_frame(2).expect("a frame")),
            (vec![], vec![id]),
            "registration {at}"
        );
    }

    for (at, register) in registrations.into_iter().enumerate() {
        // Registered before it is held.
        let mut host = ComposeHost::with_content(Empty);
        let id = register();
        let picture = held();
        assert_eq!(picture.id(), id, "registration {at}");
        host.rebuild().expect("the first batch");
        drop(picture);
        assert_eq!(
            records(host.render_frame(1).expect("a frame")),
            NOTHING,
            "registration {at}"
        );
        assert!(release_asset(id), "registration {at}");
        assert_eq!(
            records(host.render_frame(2).expect("a frame")),
            (vec![], vec![id]),
            "registration {at}"
        );
    }
}

/// An application may keep a hold in its own thread's storage, made before the Host. The
/// lists a release goes through are then gone before the hold is, and a panic there would end
/// the process, this test with it.
#[test]
fn fr16_4_a_hold_kept_until_its_thread_ends_gives_nothing_back() {
    thread_local! {
        static KEPT: RefCell<Option<AssetHold>> = const { RefCell::new(None) };
    }
    std::thread::spawn(|| {
        KEPT.set(Some(held()));
        let mut host = ComposeHost::with_content(Empty);
        host.rebuild().expect("the first batch");
        host.render_frame(1).expect("a frame");
    })
    .join()
    .expect("the thread ends");
}

#[test]
fn fr16_4_a_release_leaves_the_bytes_to_whoever_holds_them() {
    let mut host = ComposeHost::with_content(Empty);
    let id = register_owned(AssetKind::Svg, PICTURE.to_vec());
    let picture = held();
    host.rebuild().expect("the first batch");

    assert!(!release_owned(id, AssetKind::Png), "another kind");
    assert!(release_owned(id, AssetKind::Svg), "its own share ends");
    assert!(
        !release_owned(id, AssetKind::Svg),
        "a hold is not another's to release"
    );
    assert_eq!(records(host.render_frame(1).expect("a frame")), NOTHING);

    drop(picture);
    assert_eq!(
        records(host.render_frame(2).expect("a frame")),
        (vec![], vec![id])
    );
}

#[Composable]
fn Picture() {
    let picture = remember(held);
    Image!(picture.id());
}

#[Composable]
fn Screens(first: MutableState<bool>, second: MutableState<bool>) {
    Row!({
        if first.get() {
            Picture();
        }
        if second.get() {
            Picture();
        }
    });
}

/// The hold is remembered, so leaving the screen drops it, and the release rides out on the
/// batch that takes the picture's node away.
#[test]
fn fr16_4_a_screen_that_leaves_lets_go_of_its_own_share() {
    let first = mutable_state_of(true);
    let second = mutable_state_of(true);
    let mut host = ComposeHost::with_content(move || Screens(first, second));
    let (registered, released) = records(host.rebuild().expect("the first batch"));
    assert_eq!((registered.len(), released.len()), (1, 0));

    first.set(false);
    assert_eq!(records(host.render_frame(1).expect("a frame")), NOTHING);
    second.set(false);
    assert_eq!(
        records(host.render_frame(2).expect("a frame")),
        (vec![], registered)
    );
}
