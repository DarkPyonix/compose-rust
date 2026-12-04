//! A standalone `Icon` drawn by role, and the common icon roles the vocabulary gained for it.
//!
//! The role reaches the Renderer as a `VectorIcon` asset whose bytes are the role's tag, so
//! what these tests watch is the registration: one per role, never again, and no
//! allocation once the screen is steady.

use compose_rust::ComposeHost;
use compose_rust::protocol::{Mutation, PropertyValue, decode_batch};
use compose_rust::runtime::*;
use compose_rust::schema::{AssetKind, PropertyKind, WidgetKind};
use compose_rust::ui::*;
use std::alloc::{GlobalAlloc, Layout, System};
use std::cell::Cell;

struct TrackingAllocator;

thread_local! {
    static TRACKING: Cell<bool> = const { Cell::new(false) };
    static ALLOCATIONS: Cell<usize> = const { Cell::new(0) };
}

unsafe impl GlobalAlloc for TrackingAllocator {
    unsafe fn alloc(&self, layout: Layout) -> *mut u8 {
        let _ = TRACKING.try_with(|tracking| {
            if tracking.get() {
                let _ = ALLOCATIONS.try_with(|count| count.set(count.get() + 1));
            }
        });
        unsafe { System.alloc(layout) }
    }

    unsafe fn dealloc(&self, ptr: *mut u8, layout: Layout) {
        unsafe { System.dealloc(ptr, layout) }
    }

    unsafe fn realloc(&self, ptr: *mut u8, layout: Layout, size: usize) -> *mut u8 {
        let _ = TRACKING.try_with(|tracking| {
            if tracking.get() {
                let _ = ALLOCATIONS.try_with(|count| count.set(count.get() + 1));
            }
        });
        unsafe { System.realloc(ptr, layout, size) }
    }
}

#[global_allocator]
static GLOBAL: TrackingAllocator = TrackingAllocator;

fn count_allocations(work: impl FnOnce()) -> usize {
    ALLOCATIONS.with(|count| count.set(0));
    TRACKING.with(|tracking| tracking.set(true));
    work();
    TRACKING.with(|tracking| tracking.set(false));
    ALLOCATIONS.with(|count| count.get())
}

/// The roles this change adds, in tag order from 41.
const NEW_ROLES: [IconRole; 37] = [
    IconRole::AttachFile,
    IconRole::CalendarToday,
    IconRole::Call,
    IconRole::Camera,
    IconRole::Download,
    IconRole::Edit,
    IconRole::Event,
    IconRole::Error,
    IconRole::FastForward,
    IconRole::FavoriteOff,
    IconRole::Folder,
    IconRole::Help,
    IconRole::Info,
    IconRole::LocationOn,
    IconRole::LockOpen,
    IconRole::Mail,
    IconRole::NotificationsOff,
    IconRole::Pause,
    IconRole::Payment,
    IconRole::Phone,
    IconRole::Print,
    IconRole::Rewind,
    IconRole::SkipNext,
    IconRole::SkipPrevious,
    IconRole::StarHalf,
    IconRole::StarOff,
    IconRole::Stop,
    IconRole::Upload,
    IconRole::Visibility,
    IconRole::VisibilityOff,
    IconRole::VolumeDown,
    IconRole::VolumeMute,
    IconRole::VolumeOff,
    IconRole::VolumeUp,
    IconRole::Warning,
    IconRole::MoreVertical,
    IconRole::AccountCircle,
];

/// The `VectorIcon` registrations in a batch, as (id, role tag).
fn icon_registrations(batch: &[u8]) -> Vec<(u32, u16)> {
    decode_batch(batch)
        .expect("the batch decodes")
        .iter()
        .filter_map(|mutation| match mutation {
            Mutation::RegisterAsset {
                asset_id,
                kind: AssetKind::VectorIcon,
                bytes,
            } => Some((*asset_id, u16::from_le_bytes([bytes[0], bytes[1]]))),
            _ => None,
        })
        .collect()
}

#[test]
fn fr16_7_new_icon_roles_have_stable_tags() {
    for (index, role) in NEW_ROLES.into_iter().enumerate() {
        let tag = u16::try_from(index + 41).expect("tag fits");
        assert_eq!(u16::from(role), tag, "{role:?}");
        assert_eq!(IconRole::try_from(tag), Ok(role));
    }
    // The tags before them keep theirs.
    assert_eq!(u16::from(IconRole::Back), 1);
    assert_eq!(u16::from(IconRole::More), 8);
    assert_eq!(u16::from(IconRole::Compose), 20);
    assert_eq!(u16::from(IconRole::Person), 28);
    assert_eq!(u16::from(IconRole::Delete), 40);
    for tag in 1..=40u16 {
        assert!(IconRole::try_from(tag).is_ok(), "tag {tag} is still a role");
    }
    // Past the end is still not a role.
    assert!(IconRole::try_from(78).is_err());
    assert!(IconRole::try_from(u16::MAX).is_err());
    assert!(IconRole::try_from(0).is_err());
}

#[Composable]
fn ThreeWarningsAndAnInfo(frame: MutableState<i32>) {
    let _ = frame.get();
    Row!({
        Icon!(role = IconRole::Warning);
        Icon!(
            role = IconRole::Warning,
            color = Paint::Role(ColorRole::Error)
        );
        Icon!(role = IconRole::Info);
        Icon!(role = IconRole::Warning);
    });
}

#[test]
fn fr16_7_icon_by_role_registers_once() {
    let frame = mutable_state_of(0);
    let state = frame;
    let mut host = ComposeHost::with_content(move || ThreeWarningsAndAnInfo(state));
    let first = host.rebuild().expect("the first batch encodes").to_vec();

    let registered = icon_registrations(&first);
    let warning = u16::from(IconRole::Warning);
    let info = u16::from(IconRole::Info);
    let warnings: Vec<_> = registered
        .iter()
        .filter(|(_, tag)| *tag == warning)
        .collect();
    let infos: Vec<_> = registered.iter().filter(|(_, tag)| *tag == info).collect();
    assert_eq!(
        warnings.len(),
        1,
        "one registration for three warnings: {registered:?}"
    );
    assert_eq!(infos.len(), 1, "{registered:?}");
    assert_ne!(warnings[0].0, infos[0].0, "two roles are two ids");

    // Every icon names the id its role was registered under, on the plain asset property.
    let mutations = decode_batch(&first).expect("the batch decodes");
    let icons: Vec<u32> = mutations
        .iter()
        .filter_map(|mutation| match mutation {
            Mutation::Create {
                node_id,
                widget: WidgetKind::Icon,
            } => Some(*node_id),
            _ => None,
        })
        .collect();
    assert_eq!(icons.len(), 4, "{mutations:?}");
    let asset_of = |id: u32| {
        mutations.iter().find_map(|mutation| match mutation {
            Mutation::SetProp {
                node_id,
                property: PropertyKind::Asset,
                value: PropertyValue::Integer(asset),
            } if *node_id == id => Some(*asset),
            _ => None,
        })
    };
    let warning_id = i64::from(warnings[0].0);
    let info_id = i64::from(infos[0].0);
    assert_eq!(asset_of(icons[0]), Some(warning_id));
    assert_eq!(asset_of(icons[1]), Some(warning_id));
    assert_eq!(asset_of(icons[2]), Some(info_id));
    assert_eq!(asset_of(icons[3]), Some(warning_id));

    // The next frame registers nothing.
    frame.set(1);
    let second = host.render_frame(1).expect("the frame encodes").to_vec();
    assert!(icon_registrations(&second).is_empty());
}

fn icon_frame_allocations(by_role: bool) -> usize {
    let count = mutable_state_of(0);
    let state = count;
    // The same icons with the ids already in hand, so the difference between the two is
    // only what drawing by role costs on each frame.
    let mut host = ComposeHost::with_content(move || {
        let _ = state.get();
        Row!({
            if by_role {
                Icon!(role = IconRole::Warning);
                Icon!(role = IconRole::VolumeUp);
            } else {
                Icon!(asset_id = 1);
                Icon!(asset_id = 2);
            }
        });
    });
    host.rebuild().unwrap();
    for frame in 1..10u64 {
        count.set(frame as i32);
        host.render_frame(frame).unwrap();
    }
    count_allocations(|| {
        for frame in 10..50u64 {
            count.set(frame as i32);
            host.render_frame(frame).unwrap();
        }
    })
}

#[test]
fn fr16_7_icon_by_role_does_not_allocate_in_steady_state() {
    // The harness and the runtime now and then allocate on their own during a measured
    // stretch, so each side keeps its fewest over several interleaved passes.
    let mut by_id = usize::MAX;
    let mut by_role = usize::MAX;
    for _ in 0..5 {
        by_id = by_id.min(icon_frame_allocations(false));
        by_role = by_role.min(icon_frame_allocations(true));
    }
    assert_eq!(
        by_role, by_id,
        "icons by role allocated {by_role} where icons by id took {by_id}"
    );
}

#[test]
fn fr16_7_standalone_icon_is_decorative_unless_named() {
    let mut host = ComposeHost::with_content(|| {
        Column!({
            Icon!(role = IconRole::Info);
            Icon!(
                role = IconRole::Warning,
                modifier = Modifier.label("Details")
            );
        });
    });
    let batch = host.rebuild().expect("the first batch encodes").to_vec();
    let mutations = decode_batch(&batch).expect("the batch decodes");
    let icons: Vec<u32> = mutations
        .iter()
        .filter_map(|mutation| match mutation {
            Mutation::Create {
                node_id,
                widget: WidgetKind::Icon,
            } => Some(*node_id),
            _ => None,
        })
        .collect();
    assert_eq!(icons.len(), 2);
    let named = |id: u32| {
        mutations.iter().find_map(|mutation| match mutation {
            Mutation::SetProp {
                node_id,
                property: PropertyKind::AccessibleName,
                value,
            } if *node_id == id && *value != PropertyValue::None => Some(value.clone()),
            _ => None,
        })
    };
    assert_eq!(
        named(icons[0]),
        None,
        "a bare icon sends no name, not even its role's"
    );
    assert_eq!(
        named(icons[1]),
        Some(PropertyValue::String("Details")),
        "{mutations:?}"
    );
}

#[test]
fn fr16_7_more_and_more_vertical_differ() {
    let mut host = ComposeHost::with_content(|| {
        Row!({
            Icon!(role = IconRole::More);
            Icon!(role = IconRole::MoreVertical);
        });
    });
    let batch = host.rebuild().expect("the first batch encodes").to_vec();
    let registered = icon_registrations(&batch);
    let tags: Vec<u16> = registered.iter().map(|(_, tag)| *tag).collect();
    assert!(tags.contains(&8), "{tags:?}");
    assert!(tags.contains(&76), "{tags:?}");
    assert_eq!(registered.len(), 2, "two meanings, two registrations");
}
