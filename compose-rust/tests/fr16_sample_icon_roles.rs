//! Sample icon roles keep their wire tags and work on icon-only buttons.

mod support;

use compose_rust::ui::*;
use compose_rust::{ComposeHost, IconRole};
use support::Tree;

#[test]
fn fr16_sample_icon_roles_have_stable_tags_and_reach_buttons() {
    let roles = [
        IconRole::Lock,
        IconRole::Favorite,
        IconRole::Book,
        IconRole::Play,
        IconRole::Shuffle,
        IconRole::ExpandMore,
        IconRole::Person,
        IconRole::Clock,
        IconRole::Tune,
        IconRole::Chat,
        IconRole::Star,
        IconRole::Bag,
        IconRole::Bell,
        IconRole::Share,
        IconRole::Language,
        IconRole::CompactOverlay,
        IconRole::Calculator,
        IconRole::Refresh,
        IconRole::Delete,
    ];
    for (index, role) in roles.into_iter().enumerate() {
        let tag = u16::try_from(index + 22).expect("tag fits");
        assert_eq!(u16::from(role), tag);
        assert_eq!(IconRole::try_from(tag), Ok(role));
        let mut host = ComposeHost::with_content(move || {
            Button!("", || {}, icon = role, accessible_name = "sample action");
        });
        let mut tree = Tree::default();
        tree.apply(host.rebuild().expect("encode icon button"));
        let dump = tree.dump();
        assert!(dump.contains(&format!("Icon=Integer({tag})")), "{dump}");
        assert!(dump.contains("sample action"), "{dump}");
    }
    assert!(IconRole::try_from(u16::MAX).is_err());
}

/// The roles an agent-built screen names (#1166) take tags 41 to 77 in order, decode back,
/// and reach an icon-only button.
#[test]
fn fr16_a2ui_icon_roles_have_stable_tags_and_reach_buttons() {
    let roles = [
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
        IconRole::MoreVert,
        IconRole::AccountCircle,
    ];
    for (index, role) in roles.into_iter().enumerate() {
        let tag = u16::try_from(index + 41).expect("tag fits");
        assert_eq!(u16::from(role), tag);
        assert_eq!(IconRole::try_from(tag), Ok(role));
        let mut host = ComposeHost::with_content(move || {
            Button!("", || {}, icon = role, accessible_name = "agent action");
        });
        let mut tree = Tree::default();
        tree.apply(host.rebuild().expect("encode icon button"));
        let dump = tree.dump();
        assert!(dump.contains(&format!("Icon=Integer({tag})")), "{dump}");
    }
    // The roles before them keep theirs, and the tag after the last one is still unknown.
    assert_eq!(u16::from(IconRole::Delete), 40);
    assert_eq!(u16::from(IconRole::More), 8);
    assert_eq!(u16::from(IconRole::Person), 28);
    assert!(IconRole::try_from(78).is_err());
}
