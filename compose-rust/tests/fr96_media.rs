//! `VideoPlayer` and `AudioPlayer` as they reach the wire: the widgets, their properties
//! and listeners, the `MediaAction` a controller sends, and the three events a player
//! reports, with the records the two sides must refuse.
//!
//! Playback itself (frames, positions, the controls, media keys) is the Renderer's and is
//! tested on its side, against the media fixtures under `renderer/desktop/test/media/`.

mod support;

use compose_rust::ComposeHost;
use compose_rust::protocol::{
    HostEvent, Mutation, PropertyValue, ProtocolError, decode_batch, decode_event, encode_event,
};
use compose_rust::schema::{
    EVENT_SCHEMA, EventPayload, EventPayloadType, MediaErrorCode, MediaOp, MediaState,
    PropertyKind, WidgetKind,
};
use compose_rust::ui::*;
use std::sync::Mutex;
use std::time::Duration;
use support::Tree;

const MUTATIONS: &[u8] = include_bytes!("vectors/mutations.bin");
const EVENTS: &[u8] = include_bytes!("vectors/events.bin");

/// Where the media events sit in the event vector, after the back request and the nested
/// scroll's 44 bytes.
const STATE_AT: usize = 2170;
const POSITION_AT: usize = 2210;
const ERROR_AT: usize = 2250;
const STATE_LEN: usize = 40;
/// The error's record and its twelve byte message.
const ERROR_LEN: usize = 40;
const VECTOR_DURATION_MS: u64 = 0x0000_0001_0000_07d0;

fn start(content: impl Fn() + Send + Sync + 'static) -> (ComposeHost, Tree, Vec<u8>) {
    let mut host = ComposeHost::with_content(content);
    let mut tree = Tree::default();
    let batch = host.rebuild().expect("the first batch encodes").to_vec();
    tree.apply(&batch);
    (host, tree, batch)
}

fn dispatch(host: &mut ComposeHost, tree: &mut Tree, event: HostEvent<'_>) -> Vec<u8> {
    let (batch, _) = host.dispatch(event).expect("the event is accepted");
    let batch = batch.to_vec();
    tree.apply(&batch);
    batch
}

fn click(host: &mut ComposeHost, tree: &mut Tree, label: &str) -> Vec<u8> {
    let (node, handler) = tree.find("Button", Some(label), 0, PropertyKind::OnClick);
    dispatch(
        host,
        tree,
        HostEvent::new(node, handler, EventPayload::Clicked),
    )
}

/// The `MediaAction` records of a batch, as (node, op, position).
fn actions(batch: &[u8]) -> Vec<(u32, MediaOp, i64)> {
    decode_batch(batch)
        .expect("the batch decodes")
        .into_iter()
        .filter_map(|mutation| match mutation {
            Mutation::MediaAction {
                node_id,
                op,
                position_ms,
            } => Some((node_id, op, position_ms)),
            _ => None,
        })
        .collect()
}

fn props_of(batch: &[u8], node: u32) -> Vec<(PropertyKind, String)> {
    decode_batch(batch)
        .expect("the batch decodes")
        .into_iter()
        .filter_map(|mutation| match mutation {
            Mutation::SetProp {
                node_id,
                property,
                value,
            } if node_id == node => Some((property, format!("{value:?}"))),
            _ => None,
        })
        .collect()
}

fn created(batch: &[u8], widget: WidgetKind) -> Vec<u32> {
    decode_batch(batch)
        .expect("the batch decodes")
        .into_iter()
        .filter_map(|mutation| match mutation {
            Mutation::Create {
                node_id,
                widget: kind,
            } if kind == widget => Some(node_id),
            _ => None,
        })
        .collect()
}

fn state_event(node: u32, handler: u64, state: MediaState, position_ms: u64) -> HostEvent<'static> {
    HostEvent::new(
        node,
        handler,
        EventPayload::MediaStateChanged {
            state,
            duration_ms: Some(2000),
            position_ms,
        },
    )
}

/// A renderer of another declarative layer reads a media event from its payload into the
/// same values this crate's handlers hear: the state and the position report are told apart,
/// a failure keeps its code and message, and any other payload is neither.
#[test]
fn fr96_media_events_are_read_from_their_payloads() {
    let changed = EventPayload::MediaStateChanged {
        state: MediaState::Playing,
        duration_ms: Some(2000),
        position_ms: 500,
    };
    let event = compose_rust::ui::MediaEvent::from_payload(&changed).expect("a state change");
    assert_eq!(event.state(), MediaState::Playing);
    assert_eq!(event.duration(), Some(Duration::from_millis(2000)));
    assert_eq!(event.position(), Duration::from_millis(500));
    assert!(!event.is_position_report());

    let position = EventPayload::MediaPosition {
        state: MediaState::Playing,
        duration_ms: None,
        position_ms: 1500,
    };
    let report = compose_rust::ui::MediaEvent::from_payload(&position).expect("a position report");
    assert_eq!(report.duration(), None);
    assert_eq!(report.position(), Duration::from_millis(1500));
    assert!(report.is_position_report());

    let failed = EventPayload::MediaError {
        code: MediaErrorCode::Decode,
        message: "bad frame",
    };
    let failure = compose_rust::ui::MediaFailure::from_payload(&failed).expect("a failure");
    assert_eq!(failure.code(), MediaErrorCode::Decode);
    assert_eq!(failure.message(), "bad frame");

    assert!(compose_rust::ui::MediaEvent::from_payload(&failed).is_none());
    assert!(compose_rust::ui::MediaFailure::from_payload(&changed).is_none());
}

/// Every tag the item reserved, and every record in the checked-in vectors, byte for byte:
/// the two widgets, the fourteen properties, the three events and the command, after
/// every older record.
#[test]
fn fr96_media_records_round_trip() {
    assert_eq!(WidgetKind::VideoPlayer as u16, 50);
    assert_eq!(WidgetKind::AudioPlayer as u16, 51);
    let properties = [
        (PropertyKind::MediaUrl, 258, "media_url"),
        (PropertyKind::MediaAsset, 259, "media_asset"),
        (PropertyKind::MediaPlaying, 260, "media_playing"),
        (PropertyKind::MediaMuted, 261, "media_muted"),
        (PropertyKind::MediaVolume, 262, "media_volume"),
        (PropertyKind::MediaLooping, 263, "media_looping"),
        (PropertyKind::MediaRate, 264, "media_rate"),
        (PropertyKind::MediaControls, 265, "media_controls"),
        (
            PropertyKind::MediaPositionIntervalMs,
            266,
            "media_position_interval_ms",
        ),
        (PropertyKind::VideoPoster, 267, "video_poster"),
        (PropertyKind::MediaDescription, 268, "media_description"),
        (
            PropertyKind::OnMediaStateChanged,
            269,
            "on_media_state_changed",
        ),
        (PropertyKind::MediaBackground, 270, "media_background"),
        (PropertyKind::OnMediaError, 271, "on_media_error"),
    ];
    for (kind, tag, name) in properties {
        assert_eq!(kind as u16, tag, "{name}");
        assert_eq!(PropertyKind::from_name(name), Ok(kind), "{name}");
    }
    for (name, tag, payload) in [
        ("MediaStateChanged", 86, EventPayloadType::MediaState),
        ("MediaPosition", 87, EventPayloadType::MediaState),
        ("MediaError", 88, EventPayloadType::MediaError),
    ] {
        let schema = EVENT_SCHEMA
            .iter()
            .find(|event| event.name == name)
            .unwrap_or_else(|| panic!("{name} is in the event schema"));
        assert_eq!(schema.tag, tag);
        assert_eq!(schema.payload, payload);
    }
    assert_eq!(
        [
            MediaOp::Play,
            MediaOp::Pause,
            MediaOp::Seek,
            MediaOp::SeekBy
        ]
        .map(u16::from),
        [1, 2, 3, 4]
    );
    assert_eq!(
        [
            MediaState::Loading,
            MediaState::Ready,
            MediaState::Playing,
            MediaState::Paused,
            MediaState::Ended,
            MediaState::Error
        ]
        .map(u16::from),
        [1, 2, 3, 4, 5, 6]
    );
    assert_eq!(
        [
            MediaErrorCode::Network,
            MediaErrorCode::Decode,
            MediaErrorCode::Unsupported,
            MediaErrorCode::Unavailable,
            MediaErrorCode::NotAllowed
        ]
        .map(u16::from),
        [1, 2, 3, 4, 5]
    );
    assert_eq!(u16::from(compose_rust::schema::AssetKind::Bytes), 7);

    // The mutation vector's players and commands.
    let mutations = decode_batch(MUTATIONS).expect("the mutation vector decodes");
    for expected in [
        Mutation::Create {
            node_id: 29,
            widget: WidgetKind::VideoPlayer,
        },
        Mutation::SetProp {
            node_id: 29,
            property: PropertyKind::MediaUrl,
            value: PropertyValue::String("file:///clips/한글.mp4"),
        },
        Mutation::SetProp {
            node_id: 29,
            property: PropertyKind::OnMediaStateChanged,
            value: PropertyValue::Integer(401),
        },
        Mutation::Create {
            node_id: 30,
            widget: WidgetKind::AudioPlayer,
        },
        Mutation::SetProp {
            node_id: 30,
            property: PropertyKind::MediaDescription,
            value: PropertyValue::String("에피소드 12"),
        },
        Mutation::MediaAction {
            node_id: 29,
            op: MediaOp::Seek,
            position_ms: 1500,
        },
        Mutation::MediaAction {
            node_id: 29,
            op: MediaOp::SeekBy,
            position_ms: -2500,
        },
        Mutation::MediaAction {
            node_id: 30,
            op: MediaOp::Play,
            position_ms: 0,
        },
    ] {
        assert!(mutations.contains(&expected), "{expected:?}");
    }

    // The command is 24 bytes: the head, the node, the op, two reserved fields and the
    // position on an eight byte boundary.
    let mut batch = compose_rust::Batch::new();
    batch.begin();
    batch.media_action(28, MediaOp::SeekBy, -2500);
    let written = batch.finish().expect("the batch encodes").to_vec();
    let record = &written[written.len() - 24..];
    assert_eq!(&record[0..2], &49_u16.to_le_bytes());
    assert_eq!(&record[4..8], &28_u32.to_le_bytes());
    assert_eq!(&record[8..10], &4_u16.to_le_bytes());
    assert_eq!(&record[10..16], &[0; 6]);
    assert_eq!(&record[16..24], &(-2500_i64).to_le_bytes());

    // The three events, where the vector holds them.
    let vectors = [
        (
            STATE_AT,
            STATE_LEN,
            HostEvent::new(
                29,
                401,
                EventPayload::MediaStateChanged {
                    state: MediaState::Ready,
                    duration_ms: Some(VECTOR_DURATION_MS),
                    position_ms: 0,
                },
            ),
        ),
        (
            POSITION_AT,
            STATE_LEN,
            HostEvent::new(
                29,
                401,
                EventPayload::MediaPosition {
                    state: MediaState::Playing,
                    duration_ms: Some(VECTOR_DURATION_MS),
                    position_ms: 1500,
                },
            ),
        ),
        (
            ERROR_AT,
            ERROR_LEN,
            HostEvent::new(
                29,
                402,
                EventPayload::MediaError {
                    code: MediaErrorCode::Network,
                    message: "no such file",
                },
            ),
        ),
    ];
    // The web view block and the power mode report follow the media events.
    assert_eq!(EVENTS.len(), ERROR_AT + ERROR_LEN + 568 + 20 + 47 + 43);
    for (at, len, event) in vectors {
        let bytes = &EVENTS[at..at + len];
        assert_eq!(decode_event(bytes), Ok(event.clone()));
        let mut encoded = Vec::new();
        encode_event(&event, &mut encoded).unwrap();
        assert_eq!(encoded, bytes);
    }

    // A length the player does not know is every bit of the word.
    let unknown = HostEvent::new(
        3,
        4,
        EventPayload::MediaStateChanged {
            state: MediaState::Loading,
            duration_ms: None,
            position_ms: 0,
        },
    );
    let mut encoded = Vec::new();
    encode_event(&unknown, &mut encoded).unwrap();
    assert_eq!(&encoded[24..32], &u64::MAX.to_le_bytes());
    assert_eq!(decode_event(&encoded), Ok(unknown));
}

/// A command the Renderer could not read the same way is refused on the Host's side too:
/// an operation nobody named, a reserved field that is not zero, a play or a pause that
/// carries a position, and a record of another length. An event with a state or a code
/// nobody named is refused as well.
#[test]
fn fr96_bad_media_records_are_protocol_errors() {
    let mut batch = compose_rust::Batch::new();
    batch.begin();
    batch.media_action(5, MediaOp::Seek, 1500);
    let good = batch.finish().expect("the batch encodes").to_vec();
    let at = good.len() - 24;
    assert!(decode_batch(&good).is_ok());

    for (offset, bytes, what) in [
        (8, 0_u16.to_le_bytes().to_vec(), "op 0"),
        (8, 5_u16.to_le_bytes().to_vec(), "op 5"),
        (10, 1_u16.to_le_bytes().to_vec(), "reserved half word"),
        (12, 1_u32.to_le_bytes().to_vec(), "reserved word"),
    ] {
        let mut bad = good.clone();
        bad[at + offset..at + offset + bytes.len()].copy_from_slice(&bytes);
        assert!(decode_batch(&bad).is_err(), "{what} was read");
    }
    // A play that carries a position.
    let mut bad = good.clone();
    bad[at + 8..at + 10].copy_from_slice(&1_u16.to_le_bytes());
    assert!(matches!(
        decode_batch(&bad),
        Err(ProtocolError::InvalidValueKind(_))
    ));
    // The encoder never writes one: a position given with a play is not sent.
    let mut batch = compose_rust::Batch::new();
    batch.begin();
    batch.media_action(5, MediaOp::Play, 1500);
    let play = batch.finish().expect("the batch encodes").to_vec();
    assert_eq!(actions(&play), vec![(5, MediaOp::Play, 0)]);

    // Events with a state or a code nobody named, a reserved word set, or another length.
    let mut state = Vec::new();
    encode_event(&state_event(1, 2, MediaState::Ready, 0), &mut state).unwrap();
    for unknown in [0_u32, 7, 0x1_0003] {
        let mut bytes = state.clone();
        bytes[16..20].copy_from_slice(&unknown.to_le_bytes());
        assert!(matches!(
            decode_event(&bytes),
            Err(ProtocolError::InvalidValueKind(_))
        ));
    }
    let mut reserved = state.clone();
    reserved[20..24].copy_from_slice(&1_u32.to_le_bytes());
    assert!(decode_event(&reserved).is_err());
    let mut short = state.clone();
    short[2..4].copy_from_slice(&36_u16.to_le_bytes());
    short.truncate(36);
    assert_eq!(
        decode_event(&short),
        Err(ProtocolError::InvalidRecordLength)
    );

    let mut error = Vec::new();
    encode_event(
        &HostEvent::new(
            1,
            2,
            EventPayload::MediaError {
                code: MediaErrorCode::Decode,
                message: "bad bytes",
            },
        ),
        &mut error,
    )
    .unwrap();
    let mut bytes = error.clone();
    bytes[16..20].copy_from_slice(&9_u32.to_le_bytes());
    assert!(matches!(
        decode_event(&bytes),
        Err(ProtocolError::InvalidValueKind(_))
    ));
}

/// A video player writes its widget, its source and every property it was given, and the
/// two listeners; one given none of the optional values writes only its source and the
/// booleans, so the Renderer's defaults stand.
#[test]
fn fr96_video_and_audio_players_write_their_properties() {
    let (_host, tree, batch) = start(|| {
        Column!({
            VideoPlayer!(
                "https://example.com/clip.mp4",
                playing = true,
                volume = 0.25,
                rate = 3.0,
                position_interval = Duration::from_millis(250),
                poster = 9_u32,
                content_scale = ContentScale::Crop,
                description = "Clip",
                background = true,
                on_state_changed = Some(|_: MediaEvent| {}),
                on_error = Some(|_: MediaFailure| {}),
                {
                    Text!("No video here");
                }
            );
            AudioPlayer!(
                MediaSource::asset(7),
                description = "Episode 12",
                controls = false
            );
        });
    });
    let video = created(&batch, WidgetKind::VideoPlayer)[0];
    let audio = created(&batch, WidgetKind::AudioPlayer)[0];
    let video_props = props_of(&batch, video);
    for expected in [
        (
            PropertyKind::MediaUrl,
            "String(\"https://example.com/clip.mp4\")".to_owned(),
        ),
        (PropertyKind::MediaPlaying, "Bool(true)".to_owned()),
        (PropertyKind::MediaVolume, "Float(0.25)".to_owned()),
        // A rate past the end is taken to it.
        (PropertyKind::MediaRate, "Float(2.0)".to_owned()),
        (
            PropertyKind::MediaPositionIntervalMs,
            "Integer(250)".to_owned(),
        ),
        (PropertyKind::VideoPoster, "Integer(9)".to_owned()),
        (PropertyKind::ContentScale, "Integer(2)".to_owned()),
        (
            PropertyKind::MediaDescription,
            "String(\"Clip\")".to_owned(),
        ),
        (PropertyKind::MediaBackground, "Bool(true)".to_owned()),
    ] {
        assert!(
            video_props.contains(&expected),
            "{expected:?} in {video_props:?}"
        );
    }
    assert_eq!(
        tree.handled("VideoPlayer", PropertyKind::OnMediaStateChanged)
            .len(),
        1
    );
    assert_eq!(
        tree.handled("VideoPlayer", PropertyKind::OnMediaError)
            .len(),
        1
    );
    // The fallback is the player's child.
    assert!(tree.texts().contains(&"No video here".to_owned()));

    let audio_props = props_of(&batch, audio);
    assert!(audio_props.contains(&(PropertyKind::MediaAsset, "Integer(7)".to_owned())));
    assert!(audio_props.contains(&(PropertyKind::MediaControls, "Bool(false)".to_owned())));
    for absent in [
        PropertyKind::MediaUrl,
        PropertyKind::MediaVolume,
        PropertyKind::MediaRate,
        PropertyKind::MediaPositionIntervalMs,
        PropertyKind::VideoPoster,
        PropertyKind::MediaBackground,
    ] {
        assert!(
            audio_props.iter().all(|(kind, _)| *kind != absent),
            "{absent:?} was written for a player that did not set it"
        );
    }
    // A player with no handler and no controller listens for nothing.
    assert!(
        tree.handled("AudioPlayer", PropertyKind::OnMediaStateChanged)
            .is_empty()
    );
}

/// A controller's commands go out with the next batch as `MediaAction` records for its
/// player's node, in order, with a run of moves sent as where they end up. A command given
/// before the player is on screen waits for it.
#[test]
fn fr96_controller_sends_media_actions_for_its_player() {
    let (mut host, mut tree, first) = start(|| {
        let player = use_media_controller();
        Column!({
            VideoPlayer!("file:///clip.mp4", controller = &player);
            let play = player.clone();
            Button!("Play", move || play.play());
            let seek = player.clone();
            Button!("Seek", move || {
                seek.seek(Duration::from_millis(1000));
                seek.seek(Duration::from_millis(1500));
            });
            let skip = player.clone();
            Button!("Skip", move || {
                skip.seek_by(Duration::from_secs(30));
                skip.seek_back(Duration::from_secs(10));
            });
            let pause = player.clone();
            Button!("Pause", move || pause.pause());
        });
    });
    assert!(actions(&first).is_empty(), "nothing was asked yet");
    let video = created(&first, WidgetKind::VideoPlayer)[0];
    // The controller listens even with no handler of the application's.
    assert_eq!(
        tree.handled("VideoPlayer", PropertyKind::OnMediaStateChanged)
            .len(),
        1
    );

    let batch = click(&mut host, &mut tree, "Play");
    assert_eq!(actions(&batch), vec![(video, MediaOp::Play, 0)]);
    let batch = click(&mut host, &mut tree, "Seek");
    assert_eq!(actions(&batch), vec![(video, MediaOp::Seek, 1500)]);
    let batch = click(&mut host, &mut tree, "Skip");
    assert_eq!(actions(&batch), vec![(video, MediaOp::SeekBy, 20_000)]);
    let batch = click(&mut host, &mut tree, "Pause");
    assert_eq!(actions(&batch), vec![(video, MediaOp::Pause, 0)]);
    // A batch with no command carries none.
    let batch = click(&mut host, &mut tree, "Seek");
    assert_eq!(actions(&batch).len(), 1);
}

/// What a player reports reaches the application's handler and the controller's
/// observable state, and a position report is told apart from a change of state.
#[test]
fn fr96_state_reports_reach_the_handler_and_the_controller() {
    static HEARD: Mutex<Vec<(MediaState, u64, bool)>> = Mutex::new(Vec::new());
    static FAILED: Mutex<Vec<(MediaErrorCode, String)>> = Mutex::new(Vec::new());
    let (mut host, mut tree, _) = start(|| {
        let player = use_media_controller();
        Column!({
            Text!(format!(
                "{:?} {} {:?}",
                player.state(),
                player.position().as_millis(),
                player.duration().map(|duration| duration.as_millis())
            ));
            AudioPlayer!(
                "file:///episode.mp3",
                controller = &player,
                on_state_changed = Some(|event: MediaEvent| {
                    HEARD.lock().unwrap().push((
                        event.state(),
                        event.position().as_millis() as u64,
                        event.is_position_report(),
                    ));
                }),
                on_error = Some(|failure: MediaFailure| {
                    FAILED
                        .lock()
                        .unwrap()
                        .push((failure.code(), failure.message().to_owned()));
                })
            );
        });
    });
    assert_eq!(tree.texts()[0], "Loading 0 None");
    let (node, handler) = tree.handled("AudioPlayer", PropertyKind::OnMediaStateChanged)[0];
    dispatch(
        &mut host,
        &mut tree,
        state_event(node, handler, MediaState::Playing, 0),
    );
    dispatch(
        &mut host,
        &mut tree,
        HostEvent::new(
            node,
            handler,
            EventPayload::MediaPosition {
                state: MediaState::Playing,
                duration_ms: Some(2000),
                position_ms: 1000,
            },
        ),
    );
    assert_eq!(tree.texts()[0], "Playing 1000 Some(2000)");
    assert_eq!(
        *HEARD.lock().unwrap(),
        vec![
            (MediaState::Playing, 0, false),
            (MediaState::Playing, 1000, true)
        ]
    );

    let (node, handler) = tree.handled("AudioPlayer", PropertyKind::OnMediaError)[0];
    dispatch(
        &mut host,
        &mut tree,
        HostEvent::new(
            node,
            handler,
            EventPayload::MediaError {
                code: MediaErrorCode::Unavailable,
                message: "GStreamer is not installed",
            },
        ),
    );
    assert_eq!(
        *FAILED.lock().unwrap(),
        vec![(
            MediaErrorCode::Unavailable,
            "GStreamer is not installed".to_owned()
        )]
    );
    assert!(tree.texts()[0].starts_with("Error"));
}

/// While a player plays, nothing is written between position reports: a frame the Host
/// renders with no report and no command writes no record for the player, and a report
/// that changes nothing the composition reads writes none either.
#[test]
fn fr96_playback_crosses_the_boundary_only_at_the_interval() {
    let (mut host, mut tree, _) = start(|| {
        Column!({
            VideoPlayer!(
                "file:///clip.mp4",
                playing = true,
                position_interval = Duration::from_millis(500),
                on_state_changed = Some(|_: MediaEvent| {})
            );
        });
    });
    let (node, handler) = tree.handled("VideoPlayer", PropertyKind::OnMediaStateChanged)[0];
    for frame in 1..=10_u64 {
        let batch = host
            .render_frame(frame * 16_666_667)
            .expect("the frame renders")
            .to_vec();
        assert!(
            decode_batch(&batch).expect("the batch decodes").is_empty(),
            "frame {frame} wrote {batch:?}"
        );
    }
    let batch = dispatch(
        &mut host,
        &mut tree,
        HostEvent::new(
            node,
            handler,
            EventPayload::MediaPosition {
                state: MediaState::Playing,
                duration_ms: Some(2000),
                position_ms: 500,
            },
        ),
    );
    assert!(decode_batch(&batch).expect("the batch decodes").is_empty());
}
