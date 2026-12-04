//! The media players.

use super::{set, set_some};
use crate::ui::{ContentScale, MediaController, MediaEvent, MediaFailure, MediaSource, Modifier};
use compose_rust_macros::Composable;
use std::time::Duration;

/// A video, played by the platform's player and drawn into this node like a picture.
///
/// Because the frames are drawn into the node, the node's clipping, corners, alpha and
/// transforms apply to the video, and anything laid over it draws over it. With
/// `controls` (the default) the design system draws a play and pause button, a progress
/// bar that seeks when dragged, the time, and a mute button over the bottom of the video;
/// while it plays they hide after three seconds without a pointer or a touch.
///
/// `source` is a URL or an asset registered as `AssetKind::Bytes`. `playing` is what the
/// application wants: the player follows a change of it, and the user can still pause and
/// play with the controls or a media key, which `on_state_changed` hears. The position is
/// the Renderer's; move it with a `controller`. `on_state_changed` also hears the position
/// every `position_interval` while it plays (once a second unless said; zero is never).
/// `on_error` hears it fail; a failure never stops the program.
///
/// `poster` is a raster asset drawn before the first frame; without one the node shows
/// the design system's dark surface. `content_scale` places the video as an `Image` places
/// its picture. The node's own size is the video's proportions, 16:9 until they are known.
///
/// `description` is the title the system's now playing display shows. `background` keeps
/// it playing while the application is in the background (iOS and Android need the
/// application to declare background audio for that).
///
/// `content` is drawn instead where no player can be made, such as Linux without
/// GStreamer.
#[Composable(widget)]
pub fn VideoPlayer<'a>(
    source: impl Into<MediaSource>,
    modifier: Modifier,
    #[default(false)] playing: bool,
    #[default(false)] muted: bool,
    #[default(None::<f32>)] volume: impl Into<Option<f32>>,
    #[default(false)] looping: bool,
    #[default(None::<f32>)] rate: impl Into<Option<f32>>,
    #[default(true)] controls: bool,
    #[default(None::<::std::time::Duration>)] position_interval: impl Into<Option<Duration>>,
    #[default(None::<u32>)] poster: impl Into<Option<u32>>,
    #[default(None::<::compose_rust::ui::ContentScale>)] content_scale: impl Into<
        Option<ContentScale>,
    >,
    #[default(None::<&str>)] description: impl Into<Option<&'a str>>,
    #[default(false)] background: bool,
    #[default(None::<&::compose_rust::ui::MediaController>)] controller: impl Into<
        Option<&'a MediaController>,
    >,
    #[default(None::<fn(::compose_rust::ui::MediaEvent)>)] on_state_changed: Option<
        impl FnMut(MediaEvent) + 'static,
    >,
    #[default(None::<fn(::compose_rust::ui::MediaFailure)>)] on_error: Option<
        impl FnMut(MediaFailure) + 'static,
    >,
    #[default(|| {})] content: impl FnOnce(),
) {
    let mut scope = crate::ui::widgets::VideoPlayer(source.into())
        .modifier(modifier)
        .playing(playing)
        .muted(muted)
        .looping(looping)
        .controls(controls)
        .background(background);
    set!(scope; volume, rate, position_interval, poster, content_scale, description, controller);
    set_some!(scope; on_state_changed, on_error);
    scope.content(content);
}

/// A sound, played by the platform's player, drawn as one row of the design system's
/// controls with `description` beside them.
///
/// `description` is also the player's accessible name and the title the system's now
/// playing display shows. Every other parameter is [`VideoPlayer`]'s and means the same.
/// `content` is drawn instead where no player can be made.
#[Composable(widget)]
pub fn AudioPlayer<'a>(
    source: impl Into<MediaSource>,
    modifier: Modifier,
    #[default(None::<&str>)] description: impl Into<Option<&'a str>>,
    #[default(false)] playing: bool,
    #[default(false)] muted: bool,
    #[default(None::<f32>)] volume: impl Into<Option<f32>>,
    #[default(false)] looping: bool,
    #[default(None::<f32>)] rate: impl Into<Option<f32>>,
    #[default(true)] controls: bool,
    #[default(None::<::std::time::Duration>)] position_interval: impl Into<Option<Duration>>,
    #[default(false)] background: bool,
    #[default(None::<&::compose_rust::ui::MediaController>)] controller: impl Into<
        Option<&'a MediaController>,
    >,
    #[default(None::<fn(::compose_rust::ui::MediaEvent)>)] on_state_changed: Option<
        impl FnMut(MediaEvent) + 'static,
    >,
    #[default(None::<fn(::compose_rust::ui::MediaFailure)>)] on_error: Option<
        impl FnMut(MediaFailure) + 'static,
    >,
    #[default(|| {})] content: impl FnOnce(),
) {
    let mut scope = crate::ui::widgets::AudioPlayer(source.into())
        .modifier(modifier)
        .playing(playing)
        .muted(muted)
        .looping(looping)
        .controls(controls)
        .background(background);
    set!(scope; volume, rate, position_interval, description, controller);
    set_some!(scope; on_state_changed, on_error);
    scope.content(content);
}
