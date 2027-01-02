//! What an `Image` tells about a picture the Renderer refused: the event, the handler
//! property, and the handler an application gives.
//!
//! Which pictures are refused, and that a refusal is told once for each registration, is the
//! Renderer's, and is tested on its side. Here the Host's half.

mod support;

use compose_rust::ComposeHost;
use compose_rust::protocol::{HostEvent, ProtocolError, decode_event, encode_event};
use compose_rust::schema::{EVENT_SCHEMA, EventPayload, EventPayloadType, PropertyKind};
use compose_rust::ui::*;
use std::sync::Mutex;
use support::Tree;

const EVENTS: &[u8] = include_bytes!("vectors/events.bin");
/// Where the image error sits in the event vector: after the paste request, the last record.
const ERROR_AT: usize = 2925;
/// The header, the code, the text's reference and "too many pixels".
const ERROR_LEN: usize = 28 + 15;

fn error(node_id: u32, handler_id: u64, code: ImageErrorCode, message: &str) -> HostEvent<'_> {
    HostEvent::new(
        node_id,
        handler_id,
        EventPayload::ImageError { code, message },
    )
}

fn start(content: impl Fn() + Send + Sync + 'static) -> (ComposeHost, Tree) {
    let mut host = ComposeHost::with_content(content);
    let mut tree = Tree::default();
    tree.apply(host.rebuild().expect("the first batch encodes"));
    (host, tree)
}

/// The event is a 28 byte record under tag 90 followed by its text, and the handler travels
/// as property 283. A code no reason has, and a record of another length, are refused.
#[test]
fn fr16_image_error_record_round_trips() {
    assert_eq!(PropertyKind::OnImageError as u16, 283);
    assert_eq!(
        PropertyKind::from_name("on_image_error"),
        Ok(PropertyKind::OnImageError)
    );
    let schema = EVENT_SCHEMA
        .iter()
        .find(|event| event.name == "ImageError")
        .expect("ImageError is in the event schema");
    assert_eq!(schema.tag, 90);
    assert_eq!(schema.payload, EventPayloadType::ImageError);
    assert_eq!(
        [
            ImageErrorCode::Unreadable,
            ImageErrorCode::TooLarge,
            ImageErrorCode::Unsupported
        ]
        .map(u16::from),
        [1, 2, 3]
    );

    let vector = error(2, 305, ImageErrorCode::TooLarge, "too many pixels");
    assert_eq!(EVENTS.len(), ERROR_AT + ERROR_LEN);
    assert_eq!(decode_event(&EVENTS[ERROR_AT..]), Ok(vector.clone()));
    let mut bytes = Vec::new();
    encode_event(&vector, &mut bytes).unwrap();
    assert_eq!(bytes, &EVENTS[ERROR_AT..]);

    for code in [0_u32, 4, 70_000] {
        let mut unknown = bytes.clone();
        unknown[16..20].copy_from_slice(&code.to_le_bytes());
        assert!(
            matches!(
                decode_event(&unknown),
                Err(ProtocolError::InvalidValueKind(_))
            ),
            "code {code} is none"
        );
    }
    let mut short = bytes;
    short[2..4].copy_from_slice(&24_u16.to_le_bytes());
    assert!(decode_event(&short).is_err());
}

/// The handler hears the reason and the text, and what it writes is on the next screen: the
/// words an application puts where the picture would have been.
#[test]
fn fr16_image_error_reaches_the_handler() {
    static HEARD: Mutex<Vec<(ImageErrorCode, String)>> = Mutex::new(Vec::new());
    let (mut host, mut tree) = start(|| {
        let failed =
            compose_rust::runtime::remember(|| compose_rust::runtime::mutable_state_of(false));
        Column!({
            if failed.get() {
                Text!("No picture");
            } else {
                Image!(
                    7,
                    on_error = Some(move |failure: ImageFailure| {
                        HEARD
                            .lock()
                            .unwrap()
                            .push((failure.code(), failure.message().to_owned()));
                        failed.set(true);
                    })
                );
            }
        });
    });
    let handlers = tree.handled("Image", PropertyKind::OnImageError);
    let [(node, handler)] = handlers[..] else {
        panic!("the image has one handler: {handlers:?}");
    };
    let (batch, _) = host
        .dispatch(error(
            node,
            handler,
            ImageErrorCode::Unreadable,
            "asset 7 is damaged",
        ))
        .expect("the event is accepted");
    tree.apply(batch);
    assert_eq!(
        *HEARD.lock().unwrap(),
        vec![(ImageErrorCode::Unreadable, "asset 7 is damaged".to_owned())]
    );
    assert_eq!(tree.texts(), ["No picture"]);
}

/// An image that did not ask writes no handler, and neither does an icon.
#[test]
fn fr16_image_without_on_error_writes_no_handler() {
    let (_host, tree) = start(|| {
        Column!({
            Image!(7);
            Icon!(8);
        });
    });
    for widget in ["Image", "Icon"] {
        assert!(tree.handled(widget, PropertyKind::OnImageError).is_empty());
    }
}
