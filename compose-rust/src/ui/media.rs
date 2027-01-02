//! Playing video and sound: where a player's media comes from, what it reports, and a
//! controller that sends it commands.
//!
//! The player itself is the Renderer's. It decodes with the platform's own player, keeps the
//! position, and draws the controls the design system has. The application says what it
//! wants (playing or not, muted, how loud) as properties, sends commands (play, pause, go
//! to a place) through a [`MediaController`], and hears what happened through the state
//! handler. Nothing crosses the boundary while a frame is drawn: the position is reported
//! at the interval the application chose, once a second unless it said otherwise.

use std::cell::{Cell, RefCell};
use std::fmt;
use std::rc::Rc;
use std::time::Duration;

use crate::runtime::{MutableState, mutable_state_of, with_composer_if_idle};
use crate::schema::{MediaErrorCode, MediaOp, MediaState};

/// Where a player's media comes from.
#[derive(Clone, Debug, PartialEq)]
pub enum MediaSource {
    /// An `https:`, `http:` or `file:` URL, which the platform's player fetches itself.
    Url(String),
    /// Bytes the application has, registered with
    /// [`asset`](crate::asset::asset) as [`AssetKind::Bytes`](crate::schema::AssetKind::Bytes):
    /// a short sound or a clip shipped with the application. The Renderer keeps a copy of
    /// them while the player is open, so they are limited to 16 MiB; open anything longer
    /// with a `file:` URL.
    Asset(u32),
}

impl MediaSource {
    /// Media at `url`.
    pub fn url(url: impl Into<String>) -> Self {
        Self::Url(url.into())
    }

    /// Media in the asset `asset_id`, registered as `AssetKind::Bytes`.
    pub fn asset(asset_id: u32) -> Self {
        Self::Asset(asset_id)
    }
}

impl From<&str> for MediaSource {
    fn from(url: &str) -> Self {
        Self::Url(url.to_owned())
    }
}

impl From<String> for MediaSource {
    fn from(url: String) -> Self {
        Self::Url(url)
    }
}

/// What a player reported: its state, how long the media is and where it is.
///
/// A state handler hears one of these each time the state changes, and while the player is
/// playing, one at the position interval with [`MediaEvent::is_position_report`] true.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct MediaEvent {
    state: MediaState,
    duration: Option<Duration>,
    position: Duration,
    position_report: bool,
}

impl MediaEvent {
    /// What a `MediaStateChanged` or a `MediaPosition` event says, or None for any other
    /// payload. A renderer of another declarative layer hands its own handlers the same
    /// value this crate's hear.
    pub fn from_payload(payload: &crate::schema::EventPayload<'_>) -> Option<Self> {
        let (state, duration_ms, position_ms, position_report) = match *payload {
            crate::schema::EventPayload::MediaStateChanged {
                state,
                duration_ms,
                position_ms,
            } => (state, duration_ms, position_ms, false),
            crate::schema::EventPayload::MediaPosition {
                state,
                duration_ms,
                position_ms,
            } => (state, duration_ms, position_ms, true),
            _ => return None,
        };
        Some(Self {
            state,
            duration: duration_ms.map(Duration::from_millis),
            position: Duration::from_millis(position_ms),
            position_report,
        })
    }

    /// Where the player is: loading, ready, playing, paused, ended or failed.
    pub fn state(&self) -> MediaState {
        self.state
    }

    /// How long the media is, or `None` while the player does not know (still loading, or
    /// a live stream).
    pub fn duration(&self) -> Option<Duration> {
        self.duration
    }

    /// Where the player is, from the start.
    pub fn position(&self) -> Duration {
        self.position
    }

    /// Whether this is a position report sent at the interval while playing, rather than a
    /// change of state.
    pub fn is_position_report(&self) -> bool {
        self.position_report
    }
}

/// Why a player failed, as its error handler hears it.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct MediaFailure {
    code: MediaErrorCode,
    message: String,
}

impl MediaFailure {
    /// What a `MediaError` event says, or None for any other payload.
    pub fn from_payload(payload: &crate::schema::EventPayload<'_>) -> Option<Self> {
        let crate::schema::EventPayload::MediaError { code, message } = *payload else {
            return None;
        };
        Some(Self {
            code,
            message: message.to_owned(),
        })
    }

    /// The reason: the network, decoding, an unsupported format, no player on this
    /// platform, or a refusal by the platform.
    pub fn code(&self) -> MediaErrorCode {
        self.code
    }

    /// What the platform's player said, for a log. Not meant to be shown as it is.
    pub fn message(&self) -> &str {
        &self.message
    }
}

/// What a controller and the composition share: the node the controller is bound to (0
/// while it is bound to none), and the commands waiting for the next batch.
#[derive(Default)]
pub(crate) struct MediaTarget {
    pub(crate) node: Cell<u32>,
    /// Whether the composer already has this target on its list of work for the next batch.
    pub(crate) queued: Cell<bool>,
    pending: RefCell<Vec<(MediaOp, i64)>>,
}

impl MediaTarget {
    /// Whether a command is waiting.
    pub(crate) fn has_pending(&self) -> bool {
        !self.pending.borrow().is_empty()
    }

    /// Drops the commands waiting.
    pub(crate) fn clear(&self) {
        self.pending.borrow_mut().clear();
    }

    /// Hands over each command waiting, in the order it was given. The buffer is kept for
    /// its capacity, so a player sent a command every frame allocates nothing.
    pub(crate) fn drain(&self, mut write: impl FnMut(MediaOp, i64)) {
        let mut pending = self.pending.borrow_mut();
        for (op, position_ms) in pending.drain(..) {
            write(op, position_ms);
        }
    }

    fn push(&self, op: MediaOp, position_ms: i64) {
        let mut pending = self.pending.borrow_mut();
        // Two moves in a row end where the second one says, so the first need not be sent;
        // a relative move after a relative move adds up.
        if let Some(last) = pending.last_mut() {
            match (last.0, op) {
                (MediaOp::Seek, MediaOp::Seek) | (MediaOp::SeekBy, MediaOp::Seek) => {
                    *last = (op, position_ms);
                    return;
                }
                (MediaOp::Seek, MediaOp::SeekBy) | (MediaOp::SeekBy, MediaOp::SeekBy) => {
                    last.1 = last.1.saturating_add(position_ms);
                    return;
                }
                (MediaOp::Play | MediaOp::Pause, MediaOp::Play | MediaOp::Pause) => {
                    *last = (op, 0);
                    return;
                }
                _ => {}
            }
        }
        pending.push((op, position_ms));
    }
}

/// A way to play, pause and move one [`VideoPlayer`](fn@crate::ui::VideoPlayer) or
/// [`AudioPlayer`](fn@crate::ui::AudioPlayer), and to read where it is.
///
/// The player's state is the Renderer's. Commands go out with the next batch, as
/// `MediaAction` records for the player's node, and the controller keeps what the player
/// last reported as observable states: a composable that reads
/// [`MediaController::position`] runs again when the next report comes. Before the first
/// report the state is `Loading`, the position zero and the length unknown.
///
/// Make one with [`use_media_controller`] and give it to a player with
/// `controller = &player`. Cloning is cheap: every clone is the same controller. A command
/// given before the player is on screen waits for it and goes out with the first batch the
/// player is in.
///
/// ```ignore
/// use compose_rust::runtime::*;
/// use compose_rust::ui::*;
/// use std::time::Duration;
///
/// #[Composable]
/// fn Episode() {
///     let player = use_media_controller();
///     Column!({
///         AudioPlayer!(MediaSource::url("https://example.com/episode.mp3"),
///             description = "Episode 12", controller = &player);
///         let skip = player.clone();
///         Button!("Skip 30 s", move || skip.seek_by(Duration::from_secs(30)));
///     });
/// }
/// ```
#[derive(Clone)]
pub struct MediaController {
    target: Rc<MediaTarget>,
    state: MutableState<MediaState>,
    position_ms: MutableState<u64>,
    duration_ms: MutableState<Option<u64>>,
}

impl Default for MediaController {
    fn default() -> Self {
        Self::new()
    }
}

impl MediaController {
    /// A controller bound to no player yet.
    pub fn new() -> Self {
        Self {
            target: Rc::default(),
            state: mutable_state_of(MediaState::Loading),
            position_ms: mutable_state_of(0),
            duration_ms: mutable_state_of(None),
        }
    }

    /// Starts playing, or goes on from where the player paused. A player at its end
    /// starts again from the beginning.
    pub fn play(&self) {
        self.command(MediaOp::Play, 0);
    }

    /// Pauses where the player is.
    pub fn pause(&self) {
        self.command(MediaOp::Pause, 0);
    }

    /// Goes to `position` from the start. The player stops at the end.
    pub fn seek(&self, position: Duration) {
        self.command(MediaOp::Seek, millis(position));
    }

    /// Goes forward by `amount` from where the player is. The player stops at the end.
    pub fn seek_by(&self, amount: Duration) {
        self.command(MediaOp::SeekBy, millis(amount));
    }

    /// Goes back by `amount` from where the player is. The player stops at the start.
    pub fn seek_back(&self, amount: Duration) {
        self.command(MediaOp::SeekBy, millis(amount).saturating_neg());
    }

    /// The state the player last reported. A composable that reads this runs again when it
    /// changes.
    pub fn state(&self) -> MediaState {
        self.state.get()
    }

    /// Where the player last said it was. A composable that reads this runs again at each
    /// report.
    pub fn position(&self) -> Duration {
        Duration::from_millis(self.position_ms.get())
    }

    /// How long the media is, or `None` while the player does not know.
    pub fn duration(&self) -> Option<Duration> {
        self.duration_ms.get().map(Duration::from_millis)
    }

    /// Whether the controller is bound to a player. A player that has since left the
    /// screen still counts until another player takes the controller.
    pub fn is_bound(&self) -> bool {
        self.target.node.get() != 0
    }

    pub(crate) fn target(&self) -> Rc<MediaTarget> {
        Rc::clone(&self.target)
    }

    /// Keeps what a report says.
    pub(crate) fn read(&self, event: &MediaEvent) {
        self.state.set(event.state);
        self.position_ms
            .set(u64::try_from(event.position.as_millis()).unwrap_or(u64::MAX));
        self.duration_ms.set(
            event
                .duration
                .map(|duration| u64::try_from(duration.as_millis()).unwrap_or(u64::MAX)),
        );
    }

    /// Keeps that the player failed.
    pub(crate) fn failed(&self) {
        self.state.set(MediaState::Error);
    }

    fn command(&self, op: MediaOp, position_ms: i64) {
        self.target.push(op, position_ms);
        let target = Rc::clone(&self.target);
        with_composer_if_idle(|composer| composer.request_media(target));
    }
}

fn millis(duration: Duration) -> i64 {
    i64::try_from(duration.as_millis()).unwrap_or(i64::MAX)
}

impl fmt::Debug for MediaController {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("MediaController")
            .field("node", &self.target.node.get())
            .field("pending", &self.target.pending.borrow().len())
            .finish()
    }
}

impl PartialEq for MediaController {
    fn eq(&self, other: &Self) -> bool {
        Rc::ptr_eq(&self.target, &other.target)
    }
}

/// A [`MediaController`] this call site keeps across compositions.
#[track_caller]
pub fn use_media_controller() -> MediaController {
    crate::runtime::remember(MediaController::new)
}

/// Binds `controller` to the node the player being composed is about to create or update.
/// Called right before the player's `emit`.
pub(crate) fn bind_media_controller(controller: Option<&MediaController>) {
    if let Some(controller) = controller {
        let target = controller.target();
        with_composer_if_idle(|composer| composer.bind_media_to_next_node(target));
    }
}
