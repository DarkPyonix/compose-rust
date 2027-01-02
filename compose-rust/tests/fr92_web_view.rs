//! `WebView`, a web page in the window, as it reaches the wire: the widget, its properties,
//! the five commands, the eleven events, and what the Host does with each.
//!
//! What the Renderer does with a page (the platform's view, where it puts it, the page
//! bridge, the schemes) is tested on the Renderer's side, against the real web views.

mod support;

use compose_rust::codegen;
use compose_rust::protocol::{
    self, HostEvent, MAX_RECORD_LEN, Mutation, ProtocolError, WebAnswerHead, WebResourceBody,
    WebTextBody, decode_batch, decode_event, decode_string_list, encode_event, encode_string_list,
};
use compose_rust::schema::{
    AssetKind, EVENT_SCHEMA, EventPayload, NativeParentKind, PropertyKind, WebFocusDirection,
    WebTextEvent, WebViewOp, WidgetKind,
};

const MUTATIONS: &[u8] = include_bytes!("vectors/mutations.bin");
const EVENTS: &[u8] = include_bytes!("vectors/events.bin");
/// The web view's eleven events and the `Dom` parent report take 568 bytes of the event
/// vector, followed only by the 20-byte power mode report, the 47-byte paste request and the
/// 43-byte image error.
const WEB_EVENTS_LEN: usize = 568;
const AFTER_WEB_EVENTS_LEN: usize = 20 + 47 + 43;

/// Where the records of a one record batch end, which is where its only record ends.
fn records_end(batch: &[u8]) -> usize {
    u32::from_le_bytes(batch[4..8].try_into().unwrap()) as usize
}

fn web_records(batch: &[u8]) -> Vec<Mutation<'_>> {
    decode_batch(batch)
        .expect("the batch decodes")
        .into_iter()
        .filter(|mutation| {
            matches!(
                mutation,
                Mutation::WebViewAction { .. }
                    | Mutation::WebPostMessage { .. }
                    | Mutation::WebEvaluateJavascript { .. }
                    | Mutation::WebAnswerResource { .. }
                    | Mutation::WebFailResource { .. }
            )
        })
        .collect()
}

fn encode(mutations: &[Mutation<'_>]) -> Result<Vec<u8>, ProtocolError> {
    let mut batch = compose_rust::Batch::new();
    batch.begin();
    for mutation in mutations {
        batch.write(mutation.clone());
    }
    batch.finish().map(<[u8]>::to_vec)
}

#[test]
fn fr92_web_view_tags_are_appended_and_fixed() {
    assert_eq!(WidgetKind::WebView as u16, 49);
    assert_eq!(PropertyKind::WebUrl as u16, 234);
    assert_eq!(PropertyKind::WebFileRoot as u16, 243);
    assert_eq!(PropertyKind::OnWebNavigationStarting as u16, 244);
    assert_eq!(PropertyKind::OnWebViewUnavailable as u16, 254);
    assert_eq!(
        PropertyKind::from_name("web_file_root"),
        Ok(PropertyKind::WebFileRoot)
    );
    assert_eq!(protocol::TAG_WEB_VIEW_ACTION, 44);
    assert_eq!(protocol::TAG_WEB_POST_MESSAGE, 45);
    assert_eq!(protocol::TAG_WEB_EVALUATE_JAVASCRIPT, 46);
    assert_eq!(protocol::TAG_WEB_ANSWER_RESOURCE, 47);
    assert_eq!(protocol::TAG_WEB_FAIL_RESOURCE, 48);
    assert_eq!(NativeParentKind::Dom as u16, 6);
    assert_eq!(NativeParentKind::try_from(6), Ok(NativeParentKind::Dom));
    assert_eq!(NativeParentKind::try_from(7), Err(()));
    assert_eq!(AssetKind::Bytes as u16, 7);
    assert_eq!(WebViewOp::Reload as u32, 0);
    assert_eq!(WebViewOp::SetZoom as u32, 4);
    assert_eq!(WebFocusDirection::Backward as u32, 1);
    let events: Vec<(&str, u16)> = EVENT_SCHEMA
        .iter()
        .filter(|event| (74..=84).contains(&event.tag))
        .map(|event| (event.name, event.tag))
        .collect();
    assert_eq!(events.len(), 11);
    assert_eq!(events[0], ("WebViewUnavailable", 74));
    assert_eq!(events[6], ("WebResourceRequested", 80));
    assert_eq!(events[10], ("WebProcessGone", 84));
}

#[test]
fn fr92_web_records_round_trip_through_the_protocol_vectors() {
    let lists = codegen::WebViewVectorLists::new();
    let expected = codegen::web_view_vector_mutations(&lists);
    let all = decode_batch(MUTATIONS).expect("the vector decodes");
    assert_eq!(&all[all.len() - expected.len()..], &expected[..]);
    let written = encode(&expected).expect("the records encode");
    assert_eq!(web_records(&written), web_records(MUTATIONS));

    let events = codegen::web_view_vector_events();
    let mut encoded = Vec::new();
    let mut one = Vec::new();
    for event in &events {
        // encode_event clears its buffer, so each event is appended from its own.
        encode_event(event, &mut one).expect("the event encodes");
        encoded.extend_from_slice(&one);
    }
    assert_eq!(encoded.len(), WEB_EVENTS_LEN);
    assert_eq!(
        &EVENTS[EVENTS.len() - AFTER_WEB_EVENTS_LEN - WEB_EVENTS_LEN
            ..EVENTS.len() - AFTER_WEB_EVENTS_LEN],
        &encoded[..]
    );
    let mut at = EVENTS.len() - AFTER_WEB_EVENTS_LEN - WEB_EVENTS_LEN;
    for event in &events {
        let len = u16::from_le_bytes([EVENTS[at + 2], EVENTS[at + 3]]) as usize;
        assert_eq!(&decode_event(&EVENTS[at..at + len]).unwrap(), event);
        at += len;
    }
}

#[test]
fn fr92_web_record_layout_is_fixed() {
    let action = encode(&[Mutation::WebViewAction {
        node_id: 7,
        op: WebViewOp::SetZoom,
        value: 1.5,
    }])
    .unwrap();
    let record = action
        .windows(4)
        .position(|head| head == [44, 0, 16, 0])
        .expect("the action record is there");
    assert_eq!(&action[record + 4..record + 8], &7u32.to_le_bytes());
    assert_eq!(&action[record + 8..record + 12], &4u32.to_le_bytes());
    assert_eq!(&action[record + 12..record + 16], &1.5f32.to_le_bytes());

    let answer = encode(&[Mutation::WebAnswerResource {
        node_id: 7,
        request_id: 9,
        status: 200,
        head: WebAnswerHead::Inline {
            mime: "text/html",
            headers: "",
        },
        body: WebResourceBody::Asset(5),
    }])
    .unwrap();
    assert_eq!(
        web_records(&answer),
        [Mutation::WebAnswerResource {
            node_id: 7,
            request_id: 9,
            status: 200,
            head: WebAnswerHead::Inline {
                mime: "text/html",
                headers: "",
            },
            body: WebResourceBody::Asset(5),
        }]
    );
    // 28 bytes of head, nine of MIME type and four of asset id, padded to 44.
    let record = records_end(&answer) - 44;
    assert_eq!(&answer[record..record + 2], &47u16.to_le_bytes());
    // u16 status at 12, u16 flags at 14 with bit 0 saying the body is an asset id.
    assert_eq!(&answer[record + 12..record + 14], &200u16.to_le_bytes());
    assert_eq!(&answer[record + 14..record + 16], &1u16.to_le_bytes());

    // `WebPostMessage`: u16 flags at 8, a zero half at 10, the length at 12, then an asset
    // id where the text would be.
    let post = encode(&[Mutation::WebPostMessage {
        node_id: 7,
        json: WebTextBody::Asset(6),
    }])
    .unwrap();
    let record = records_end(&post) - 20;
    assert_eq!(&post[record..record + 2], &45u16.to_le_bytes());
    assert_eq!(&post[record + 8..record + 10], &1u16.to_le_bytes());
    assert_eq!(&post[record + 10..record + 12], &0u16.to_le_bytes());
    assert_eq!(&post[record + 12..record + 16], &4u32.to_le_bytes());
    assert_eq!(&post[record + 16..record + 20], &6u32.to_le_bytes());

    // `WebEvaluateJavascript`: the same after the request number.
    let script = encode(&[Mutation::WebEvaluateJavascript {
        node_id: 7,
        request_id: 3,
        script: WebTextBody::Inline("1"),
    }])
    .unwrap();
    let record = records_end(&script) - 24;
    assert_eq!(&script[record..record + 2], &46u16.to_le_bytes());
    assert_eq!(&script[record + 8..record + 12], &3u32.to_le_bytes());
    assert_eq!(&script[record + 12..record + 14], &0u16.to_le_bytes());
    assert_eq!(&script[record + 16..record + 20], &1u32.to_le_bytes());
    assert_eq!(script[record + 20], b'1');
}

#[test]
fn fr92_string_lists_round_trip_and_refuse_what_they_cannot_read() {
    let mut bytes = Vec::new();
    encode_string_list(&["app", "한글", ""], &mut bytes);
    assert_eq!(bytes.len() % 4, 0);
    assert_eq!(decode_string_list(&bytes).unwrap(), ["app", "한글", ""]);
    let mut short = bytes.clone();
    short.truncate(short.len() - 4);
    assert!(decode_string_list(&short).is_err());
    let mut bad = Vec::new();
    encode_string_list(&["ab"], &mut bad);
    bad[4] = 0xff;
    bad[5] = 0xfe;
    assert!(decode_string_list(&bad).is_err());
}

#[test]
fn fr92_web_records_refuse_what_they_cannot_read() {
    let good = encode(&[Mutation::WebViewAction {
        node_id: 7,
        op: WebViewOp::Reload,
        value: 0.0,
    }])
    .unwrap();
    let at = good
        .windows(4)
        .position(|head| head == [44, 0, 16, 0])
        .unwrap();
    let mut unknown_op = good.clone();
    unknown_op[at + 8] = 9;
    assert!(
        decode_batch(&unknown_op).is_err(),
        "an unknown op was accepted"
    );

    let post = encode(&[Mutation::WebPostMessage {
        node_id: 7,
        json: WebTextBody::Inline("{}"),
    }])
    .unwrap();
    // 16 bytes of head and two of text, padded to 20.
    let at = records_end(&post) - 20;
    let mut bad_utf8 = post.clone();
    bad_utf8[at + 16] = 0xff;
    assert!(decode_batch(&bad_utf8).is_err(), "bad UTF-8 was accepted");
    let mut unknown_flag = post.clone();
    unknown_flag[at + 8] = 2;
    assert!(
        decode_batch(&unknown_flag).is_err(),
        "an unknown flag was accepted"
    );
    let mut reserved = post.clone();
    reserved[at + 10] = 1;
    assert!(
        decode_batch(&reserved).is_err(),
        "a reserved half that is not zero was accepted"
    );

    // An inline text longer than one record is refused when it is written, not cut. The
    // Host sends such a text as an asset instead.
    let long = "x".repeat(MAX_RECORD_LEN);
    assert!(protocol::web_text_command_len(&long, false).is_err());
    assert!(
        encode(&[Mutation::WebPostMessage {
            node_id: 7,
            json: WebTextBody::Inline(&long),
        }])
        .is_err()
    );
}

#[test]
fn fr92_inline_content_goes_up_to_the_record_limit() {
    // A record holds 65,532 bytes; the answer's 28 byte head leaves the rest for the body.
    assert_eq!(MAX_RECORD_LEN, 65_532);
    assert!(protocol::web_answer_record_len("", "", MAX_RECORD_LEN - 28).is_ok());
    assert!(protocol::web_answer_record_len("", "", MAX_RECORD_LEN - 27).is_err());
    assert!(protocol::web_answer_record_len("text/html", "", 1024).is_ok());
    // An asset id is always four bytes, whatever the body's length.
    assert!(protocol::web_answer_record_len("text/html", "", 4).is_ok());
    // A message has a 16 byte head and a script a 20 byte one.
    let message = "x".repeat(MAX_RECORD_LEN - 16);
    assert!(protocol::web_text_command_len(&message, false).is_ok());
    assert!(protocol::web_text_command_len(&message, true).is_err());
    let script = "x".repeat(MAX_RECORD_LEN - 20);
    assert!(protocol::web_text_command_len(&script, true).is_ok());
    let body = vec![1u8; MAX_RECORD_LEN - 28];
    let batch = encode(&[Mutation::WebAnswerResource {
        node_id: 7,
        request_id: 1,
        status: 200,
        head: WebAnswerHead::Inline {
            mime: "",
            headers: "",
        },
        body: WebResourceBody::Inline(&body),
    }])
    .expect("a body up to the record limit rides in the record");
    assert!(matches!(
        web_records(&batch)[..],
        [Mutation::WebAnswerResource { body: WebResourceBody::Inline(inline), .. }] if inline == &body[..]
    ));
}

#[test]
fn fr92_page_text_record_layout_and_asset_flag() {
    let event = HostEvent::new(
        3,
        4,
        EventPayload::WebText {
            event: WebTextEvent::Message,
            request_id: 0,
            flags: 0,
            text: "{}",
        },
    );
    let mut bytes = Vec::new();
    encode_event(&event, &mut bytes).unwrap();
    // 32 bytes of head and two of text, padded to 36.
    assert_eq!(bytes.len(), 36);
    assert_eq!(&bytes[24..26], &0u16.to_le_bytes(), "asset flags");
    assert_eq!(&bytes[26..28], &0u16.to_le_bytes(), "reserved");
    assert_eq!(&bytes[28..32], &2u32.to_le_bytes(), "text length");
    assert_eq!(&bytes[32..34], b"{}");
    assert_eq!(decode_event(&bytes).unwrap(), event);

    let mut reserved = bytes.clone();
    reserved[26] = 1;
    assert!(decode_event(&reserved).is_err());
    let mut unknown = bytes.clone();
    unknown[24] = 2;
    assert!(decode_event(&unknown).is_err());
    // Nothing may follow a text that rides in its record.
    let mut trailing = bytes.clone();
    trailing.extend_from_slice(b"xxxx");
    assert!(decode_event(&trailing).is_err());

    // A text longer than a record follows a 32 byte record in the same buffer, bit 0 of
    // the asset flags set and the length counting the bytes that follow.
    let long = format!("\"{}\"", "한".repeat(MAX_RECORD_LEN / 3));
    let event = HostEvent::new(
        3,
        4,
        EventPayload::WebText {
            event: WebTextEvent::Message,
            request_id: 0,
            flags: 0,
            text: &long,
        },
    );
    let mut after = Vec::new();
    encode_event(&event, &mut after).unwrap();
    assert_eq!(after.len(), 32 + long.len());
    assert_eq!(&after[2..4], &32u16.to_le_bytes(), "record length");
    assert_eq!(&after[24..26], &1u16.to_le_bytes(), "asset flags");
    assert_eq!(
        &after[28..32],
        &(long.len() as u32).to_le_bytes(),
        "text length"
    );
    assert_eq!(&after[32..], long.as_bytes());
    assert_eq!(decode_event(&after).unwrap(), event);
    // The buffer ends where the text does: short or long is a protocol error.
    assert!(decode_event(&after[..after.len() - 1]).is_err());
    let mut longer = after.clone();
    longer.push(b' ');
    assert!(decode_event(&longer).is_err());
    // The record itself is 32 bytes when bit 0 is set.
    let mut padded_record = after[..32].to_vec();
    padded_record[2..4].copy_from_slice(&36u16.to_le_bytes());
    padded_record.extend_from_slice(&[0; 4]);
    padded_record.extend_from_slice(long.as_bytes());
    assert!(decode_event(&padded_record).is_err());
}

#[test]
fn fr92_scheme_request_record_layout_and_asset_flag() {
    let event = HostEvent::new(
        3,
        4,
        EventPayload::WebResourceRequest {
            request_id: 9,
            method: "POST",
            url: "app://a/",
            headers: "k\0v\0",
            body: &[1, 2, 3],
        },
    );
    let mut bytes = Vec::new();
    encode_event(&event, &mut bytes).unwrap();
    // 40 bytes of head and 4 + 8 + 4 + 3 of parts, padded to 60.
    assert_eq!(bytes.len(), 60);
    assert_eq!(&bytes[2..4], &60u16.to_le_bytes(), "record length");
    assert_eq!(&bytes[16..20], &9u32.to_le_bytes(), "request");
    assert_eq!(&bytes[20..24], &4u32.to_le_bytes(), "method length");
    assert_eq!(&bytes[24..28], &8u32.to_le_bytes(), "url length");
    assert_eq!(&bytes[28..32], &4u32.to_le_bytes(), "headers length");
    assert_eq!(&bytes[32..36], &3u32.to_le_bytes(), "body length");
    assert_eq!(&bytes[36..38], &0u16.to_le_bytes(), "asset flags");
    assert_eq!(&bytes[38..40], &0u16.to_le_bytes(), "reserved");
    assert_eq!(&bytes[40..59], b"POSTapp://a/k\0v\0\x01\x02\x03");
    assert_eq!(decode_event(&bytes).unwrap(), event);

    let mut reserved = bytes.clone();
    reserved[38] = 1;
    assert!(decode_event(&reserved).is_err());
    let mut unknown = bytes.clone();
    unknown[36] = 2;
    assert!(decode_event(&unknown).is_err());
    // Nothing may follow parts that ride in their record.
    let mut trailing = bytes.clone();
    trailing.extend_from_slice(b"xxxx");
    assert!(decode_event(&trailing).is_err());

    // Parts longer than a record follow a 40 byte record in the same buffer, in order,
    // with bit 0 of the asset flags set.
    let body = vec![0xa5_u8; MAX_RECORD_LEN];
    let event = HostEvent::new(
        3,
        4,
        EventPayload::WebResourceRequest {
            request_id: 9,
            method: "POST",
            url: "app://a/",
            headers: "k\0v\0",
            body: &body,
        },
    );
    let mut after = Vec::new();
    encode_event(&event, &mut after).unwrap();
    assert_eq!(after.len(), 40 + 16 + body.len());
    assert_eq!(&after[2..4], &40u16.to_le_bytes(), "record length");
    assert_eq!(&after[32..36], &(body.len() as u32).to_le_bytes());
    assert_eq!(&after[36..38], &1u16.to_le_bytes(), "asset flags");
    assert_eq!(&after[40..56], b"POSTapp://a/k\0v\0");
    assert_eq!(&after[56..], &body[..]);
    assert_eq!(decode_event(&after).unwrap(), event);
    // The buffer ends where the parts do: short or long is a protocol error.
    assert!(decode_event(&after[..after.len() - 1]).is_err());
    let mut longer = after.clone();
    longer.push(0);
    assert!(decode_event(&longer).is_err());
    // The record itself is 40 bytes when bit 0 is set.
    let mut padded_record = after[..40].to_vec();
    padded_record[2..4].copy_from_slice(&44u16.to_le_bytes());
    padded_record.extend_from_slice(&[0; 4]);
    padded_record.extend_from_slice(&after[40..]);
    assert!(decode_event(&padded_record).is_err());
}

#[test]
fn fr92_web_events_decode_with_their_flags() {
    for (tag, event) in [
        (74, WebTextEvent::Unavailable),
        (75, WebTextEvent::NavigationStarting),
        (79, WebTextEvent::Message),
        (82, WebTextEvent::ScriptResult),
        (84, WebTextEvent::ProcessGone),
    ] {
        assert_eq!(WebTextEvent::try_from(tag), Ok(event));
    }
    assert!(
        WebTextEvent::try_from(80).is_err(),
        "80 is a request, not text"
    );
    let focus = HostEvent::new(
        3,
        4,
        EventPayload::WebText {
            event: WebTextEvent::FocusLeaving,
            request_id: 0,
            flags: 7,
            text: "",
        },
    );
    let mut bytes = Vec::new();
    // A direction that is not one is refused on the way in or the way out.
    if encode_event(&focus, &mut bytes).is_ok() {
        assert!(decode_event(&bytes).is_err());
    }
}

#[cfg(feature = "webview")]
mod runtime {
    use super::*;
    use compose_rust::ComposeHost;
    use compose_rust::ui::*;
    use compose_rust::web_view::{WebResourceRequest, WebViewHandle};
    use std::sync::Mutex;
    use support::Tree;

    fn start(content: impl Fn() + Send + Sync + 'static) -> (ComposeHost, Tree, Vec<u8>) {
        let mut host = ComposeHost::with_content(content);
        let mut tree = Tree::default();
        let batch = host.rebuild().expect("the first batch encodes").to_vec();
        tree.apply(&batch);
        (host, tree, batch)
    }

    fn text_event(
        node: u32,
        handler: u64,
        event: WebTextEvent,
        flags: u32,
        text: &str,
    ) -> HostEvent<'_> {
        HostEvent::new(
            node,
            handler,
            EventPayload::WebText {
                event,
                request_id: 0,
                flags,
                text,
            },
        )
    }

    fn request(node: u32, handler: u64, request_id: u32) -> HostEvent<'static> {
        HostEvent::new(
            node,
            handler,
            EventPayload::WebResourceRequest {
                request_id,
                method: "GET",
                url: "app://local/index.html",
                headers: "Accept\0*/*\0",
                body: &[],
            },
        )
    }

    #[test]
    fn fr92_web_view_writes_its_source_and_config() {
        let (_, _, batch) = start(|| {
            WebView!(
                "https://example.com/",
                config = WebViewConfig {
                    schemes: vec!["app".into()],
                    profile: Some("work".into()),
                    ..WebViewConfig::default()
                }
            );
        });
        let text = format!("{:?}", decode_batch(&batch).unwrap());
        assert!(text.contains("widget: WebView"), "{text}");
        assert!(text.contains("https://example.com/"));
        assert!(text.contains("WebSchemes"));
        assert!(text.contains("WebProfile"));
    }

    #[test]
    fn fr92_release_build_never_turns_dev_tools_on() {
        let (_, _, batch) = start(|| {
            WebView!(
                "https://example.com/",
                config = WebViewConfig {
                    dev_tools: true,
                    ..WebViewConfig::default()
                }
            );
        });
        let text = format!("{:?}", decode_batch(&batch).unwrap());
        assert_eq!(text.contains("WebDevTools"), cfg!(debug_assertions));
    }

    #[test]
    fn fr92_handle_commands_reach_the_next_batch() {
        thread_local!(static KEPT: std::cell::RefCell<Option<WebViewHandle>> = const { std::cell::RefCell::new(None) });
        let (mut host, _tree, _) = start(|| {
            let handle = use_web_view_handle();
            KEPT.with_borrow_mut(|kept| *kept = Some(handle.clone()));
            WebView!("https://example.com/", handle = &handle);
        });
        let handle = KEPT
            .with_borrow(|kept| kept.clone())
            .expect("the handle is kept");
        assert!(handle.is_bound());
        assert!(handle.post_message("{\"a\":1}"));
        let request = handle
            .evaluate_javascript("1 + 1")
            .expect("the script is queued");
        assert_ne!(request, 0);
        handle.set_zoom(1.25);
        let batch = host.render_frame(0).expect("the frame encodes").to_vec();
        let records = web_records(&batch);
        assert_eq!(records.len(), 3, "{records:?}");
        assert!(matches!(
            records[0],
            Mutation::WebPostMessage {
                json: WebTextBody::Inline("{\"a\":1}"),
                ..
            }
        ));
        assert!(matches!(
            records[1],
            Mutation::WebEvaluateJavascript { request_id, script: WebTextBody::Inline("1 + 1"), .. } if request_id == request
        ));
        assert!(matches!(
            records[2],
            Mutation::WebViewAction {
                op: WebViewOp::SetZoom,
                ..
            }
        ));
        // Nothing is kept for the frame after.
        assert!(web_records(host.render_frame(1).unwrap()).is_empty());
    }

    #[test]
    fn fr92_worker_answer_is_written_into_the_next_batch() {
        static TAKEN: Mutex<Vec<WebResourceRequest>> = Mutex::new(Vec::new());
        let (mut host, tree, _) = start(|| {
            WebView!(
                "app://local/",
                config = WebViewConfig {
                    schemes: vec!["app".into()],
                    ..WebViewConfig::default()
                },
                on_resource_requested = Some(|request: WebResourceRequest| {
                    TAKEN.lock().unwrap().push(request);
                })
            );
        });
        let (node, handler) = tree.handled("WebView", PropertyKind::OnWebResourceRequested)[0];
        let (batch, _) = host.dispatch(request(node, handler, 1)).unwrap();
        assert!(web_records(batch).is_empty(), "no answer yet");
        let request = TAKEN.lock().unwrap().pop().expect("the handler heard it");
        assert_eq!(request.headers, [("Accept".to_owned(), "*/*".to_owned())]);
        std::thread::spawn(move || {
            request
                .responder
                .answer(200, "text/plain", &[], b"hello".to_vec());
        })
        .join()
        .unwrap();
        let batch = host.render_frame(0).unwrap().to_vec();
        assert_eq!(
            web_records(&batch),
            [Mutation::WebAnswerResource {
                node_id: node,
                request_id: 1,
                status: 200,
                head: WebAnswerHead::Inline {
                    mime: "text/plain",
                    headers: "",
                },
                body: WebResourceBody::Inline(b"hello"),
            }]
        );
    }

    #[test]
    fn fr92_dropped_responder_fails_and_cancelled_answer_is_dropped() {
        static TAKEN: Mutex<Vec<WebResourceRequest>> = Mutex::new(Vec::new());
        let (mut host, tree, _) = start(|| {
            WebView!(
                "app://local/",
                on_resource_requested = Some(|request: WebResourceRequest| {
                    TAKEN.lock().unwrap().push(request);
                })
            );
        });
        let (node, handler) = tree.handled("WebView", PropertyKind::OnWebResourceRequested)[0];
        let (_, cancel) = tree.handled("WebView", PropertyKind::OnWebResourceCancelled)[0];
        host.dispatch(request(node, handler, 1)).unwrap();
        host.dispatch(request(node, handler, 2)).unwrap();
        let mut taken = std::mem::take(&mut *TAKEN.lock().unwrap());
        let second = taken.pop().unwrap();
        drop(taken);
        let batch = host.render_frame(0).unwrap().to_vec();
        assert_eq!(
            web_records(&batch),
            [Mutation::WebFailResource {
                node_id: node,
                request_id: 1,
            }]
        );
        host.dispatch(HostEvent::new(
            node,
            cancel,
            EventPayload::WebText {
                event: WebTextEvent::ResourceCancelled,
                request_id: 2,
                flags: 0,
                text: "",
            },
        ))
        .unwrap();
        second
            .responder
            .answer(200, "text/plain", &[], b"late".to_vec());
        assert!(web_records(host.render_frame(1).unwrap()).is_empty());
    }

    /// The batch's records with the asset each `Bytes` asset id names, checked to be
    /// registered before `record` and released after it.
    fn by_asset<'a>(all: &[Mutation<'a>], record: usize, asset_id: u32) -> &'a [u8] {
        let bytes = all[..record]
            .iter()
            .find_map(|m| match m {
                Mutation::RegisterAsset {
                    asset_id: id,
                    kind: AssetKind::Bytes,
                    bytes,
                } if *id == asset_id => Some(*bytes),
                _ => None,
            })
            .expect("the asset is registered before the record that names it");
        assert!(
            all[record..]
                .iter()
                .any(|m| matches!(m, Mutation::ReleaseAsset { asset_id: id } if *id == asset_id)),
            "the asset is released after the record that names it"
        );
        bytes
    }

    fn kept_handle() -> (ComposeHost, WebViewHandle) {
        thread_local!(static KEPT: std::cell::RefCell<Option<WebViewHandle>> = const { std::cell::RefCell::new(None) });
        let (host, _tree, _) = start(|| {
            let handle = use_web_view_handle();
            KEPT.with_borrow_mut(|kept| *kept = Some(handle.clone()));
            WebView!("https://example.com/", handle = &handle);
        });
        let handle = KEPT
            .with_borrow(|kept| kept.clone())
            .expect("the handle is kept");
        (host, handle)
    }

    #[test]
    fn fr92_a_post_message_over_the_record_limit_goes_by_asset() {
        let (mut host, handle) = kept_handle();
        let json = format!("\"{}한\"", "x".repeat(MAX_RECORD_LEN));
        assert!(handle.post_message(&json));
        let batch = host.render_frame(0).unwrap().to_vec();
        let all = decode_batch(&batch).unwrap();
        let record = all
            .iter()
            .position(|m| matches!(m, Mutation::WebPostMessage { .. }))
            .expect("the message is there");
        let Mutation::WebPostMessage {
            json: WebTextBody::Asset(asset_id),
            ..
        } = all[record]
        else {
            panic!("a long message rides as an asset: {:?}", all[record]);
        };
        assert_eq!(by_asset(&all, record, asset_id), json.as_bytes());
    }

    #[test]
    fn fr92_a_script_over_the_record_limit_goes_by_asset() {
        let (mut host, handle) = kept_handle();
        let script = format!("/* {} */ 1", "한".repeat(MAX_RECORD_LEN / 3));
        let request = handle
            .evaluate_javascript(&script)
            .expect("a long script is sent");
        let batch = host.render_frame(0).unwrap().to_vec();
        let all = decode_batch(&batch).unwrap();
        let record = all
            .iter()
            .position(|m| matches!(m, Mutation::WebEvaluateJavascript { .. }))
            .expect("the script is there");
        let Mutation::WebEvaluateJavascript {
            request_id,
            script: WebTextBody::Asset(asset_id),
            ..
        } = all[record]
        else {
            panic!("a long script rides as an asset: {:?}", all[record]);
        };
        assert_eq!(request_id, request);
        assert_eq!(by_asset(&all, record, asset_id), script.as_bytes());
    }

    #[test]
    fn fr92_hosts_on_other_threads_keep_their_own_answers() {
        use std::sync::mpsc;
        static TAKEN: Mutex<Vec<WebResourceRequest>> = Mutex::new(Vec::new());
        let (answered, wait_answered) = mpsc::channel::<()>();
        let (other_done, wait_other) = mpsc::channel::<()>();
        let first = std::thread::spawn(move || {
            let (mut host, tree, _) = start(|| {
                WebView!(
                    "app://local/",
                    on_resource_requested = Some(|request: WebResourceRequest| {
                        TAKEN.lock().unwrap().push(request);
                    })
                );
            });
            let (node, handler) = tree.handled("WebView", PropertyKind::OnWebResourceRequested)[0];
            host.dispatch(request(node, handler, 1)).unwrap();
            let request = TAKEN.lock().unwrap().pop().expect("the handler heard it");
            request
                .responder
                .answer(200, "text/plain", &[], b"mine".to_vec());
            answered.send(()).unwrap();
            // Another Host is made and draws a frame on its own thread meanwhile.
            wait_other.recv().unwrap();
            let batch = host.render_frame(0).unwrap().to_vec();
            assert_eq!(
                web_records(&batch),
                [Mutation::WebAnswerResource {
                    node_id: node,
                    request_id: 1,
                    status: 200,
                    head: WebAnswerHead::Inline {
                        mime: "text/plain",
                        headers: "",
                    },
                    body: WebResourceBody::Inline(b"mine"),
                }],
                "the answer stays with the Host whose page asked"
            );
        });
        let second = std::thread::spawn(move || {
            wait_answered.recv().unwrap();
            let (mut host, _, first_batch) = start(|| {
                Text!("another host");
            });
            assert!(web_records(&first_batch).is_empty());
            let batch = host.render_frame(0).unwrap().to_vec();
            assert!(
                web_records(&batch).is_empty(),
                "another Host's answer was written into this one's batch"
            );
            other_done.send(()).unwrap();
        });
        second.join().unwrap();
        first.join().unwrap();
    }

    #[test]
    fn fr92_a_body_over_the_record_limit_goes_by_asset() {
        static TAKEN: Mutex<Vec<WebResourceRequest>> = Mutex::new(Vec::new());
        let (mut host, tree, _) = start(|| {
            WebView!(
                "app://local/",
                on_resource_requested = Some(|request: WebResourceRequest| {
                    TAKEN.lock().unwrap().push(request);
                })
            );
        });
        let (node, handler) = tree.handled("WebView", PropertyKind::OnWebResourceRequested)[0];
        host.dispatch(request(node, handler, 3)).unwrap();
        let request = TAKEN.lock().unwrap().pop().unwrap();
        // One byte more than the record holds after the head and the MIME type.
        let mime = "application/octet-stream";
        let body: Vec<u8> = (0..MAX_RECORD_LEN - 28 - mime.len() + 1)
            .map(|index| (index % 251) as u8)
            .collect();
        request.responder.answer(200, mime, &[], body.clone());
        let batch = host.render_frame(0).unwrap().to_vec();
        let all = decode_batch(&batch).unwrap();
        let answer = all
            .iter()
            .position(|m| matches!(m, Mutation::WebAnswerResource { .. }))
            .expect("the answer is there");
        let Mutation::WebAnswerResource {
            body: WebResourceBody::Asset(asset_id),
            ..
        } = all[answer]
        else {
            panic!("a large body rides as an asset: {:?}", all[answer]);
        };
        assert_eq!(by_asset(&all, answer, asset_id), &body[..]);
    }

    #[test]
    fn fr92_large_answer_headers_go_by_asset() {
        static TAKEN: Mutex<Vec<WebResourceRequest>> = Mutex::new(Vec::new());
        let (mut host, tree, _) = start(|| {
            WebView!(
                "app://local/",
                on_resource_requested = Some(|request: WebResourceRequest| {
                    TAKEN.lock().unwrap().push(request);
                })
            );
        });
        let (node, handler) = tree.handled("WebView", PropertyKind::OnWebResourceRequested)[0];
        host.dispatch(request(node, handler, 4)).unwrap();
        host.dispatch(request(node, handler, 5)).unwrap();
        let mut taken = std::mem::take(&mut *TAKEN.lock().unwrap());
        let both = taken.pop().unwrap();
        let headers_only = taken.pop().unwrap();
        // Headers alone longer than a record: once with a small body, once with a large one.
        let cookie = "c".repeat(MAX_RECORD_LEN);
        let headers = vec![("Set-Cookie".to_owned(), cookie.clone())];
        let wire_headers = format!("Set-Cookie\0{cookie}\0");
        let mime = "text/plain";
        let large: Vec<u8> = (0..MAX_RECORD_LEN + 1)
            .map(|index| (index % 251) as u8)
            .collect();
        headers_only
            .responder
            .answer(200, mime, &headers, b"small".to_vec());
        both.responder.answer(200, mime, &headers, large.clone());
        let batch = host.render_frame(0).unwrap().to_vec();
        let all = decode_batch(&batch).unwrap();
        let mut answers = all
            .iter()
            .enumerate()
            .filter(|(_, m)| matches!(m, Mutation::WebAnswerResource { .. }));
        let mut head_bytes = format!("{mime}\0").into_bytes();
        head_bytes.extend_from_slice(wire_headers.as_bytes());
        for (index, expected_body) in [(4, &b"small"[..]), (5, &large[..])] {
            let (at, answer) = answers.next().expect("both requests are answered");
            let Mutation::WebAnswerResource {
                request_id,
                head: WebAnswerHead::Asset(head_asset),
                body,
                ..
            } = *answer
            else {
                panic!("large headers ride as an asset: {answer:?}");
            };
            assert_eq!(request_id, index);
            assert_eq!(by_asset(&all, at, head_asset), &head_bytes[..]);
            match body {
                WebResourceBody::Inline(inline) => assert_eq!(inline, expected_body),
                WebResourceBody::Asset(body_asset) => {
                    assert_ne!(body_asset, head_asset);
                    assert_eq!(by_asset(&all, at, body_asset), expected_body);
                }
            }
        }
        assert!(
            !all.iter()
                .any(|m| matches!(m, Mutation::WebFailResource { .. })),
            "nothing fails for its size"
        );

        // The record: bit 1 set, no MIME type, four header bytes holding the asset id.
        let answer = encode(&[Mutation::WebAnswerResource {
            node_id: 7,
            request_id: 9,
            status: 200,
            head: WebAnswerHead::Asset(12),
            body: WebResourceBody::Asset(13),
        }])
        .unwrap();
        let record = records_end(&answer) - 36;
        assert_eq!(&answer[record..record + 2], &47u16.to_le_bytes());
        assert_eq!(&answer[record + 14..record + 16], &3u16.to_le_bytes());
        assert_eq!(&answer[record + 16..record + 20], &0u32.to_le_bytes());
        assert_eq!(&answer[record + 20..record + 24], &4u32.to_le_bytes());
        assert_eq!(&answer[record + 24..record + 28], &4u32.to_le_bytes());
        assert_eq!(&answer[record + 28..record + 32], &12u32.to_le_bytes());
        assert_eq!(&answer[record + 32..record + 36], &13u32.to_le_bytes());
    }

    #[test]
    fn fr92_a_page_message_over_the_record_limit_arrives_whole() {
        static HEARD: Mutex<Option<String>> = Mutex::new(None);
        let (mut host, tree, _) = start(|| {
            WebView!(
                "https://example.com/",
                on_message = Some(|json: String| {
                    *HEARD.lock().unwrap() = Some(json);
                })
            );
        });
        let (node, handler) = tree.handled("WebView", PropertyKind::OnWebMessage)[0];
        let json = format!("{{\"a\":\"{}\"}}", "x".repeat(100_000 - 8));
        assert_eq!(json.len(), 100_000);
        let mut wire = Vec::new();
        encode_event(
            &text_event(node, handler, WebTextEvent::Message, 0, &json),
            &mut wire,
        )
        .unwrap();
        assert_eq!(wire.len(), 32 + json.len(), "the text follows the record");
        host.dispatch(decode_event(&wire).expect("the long message decodes"))
            .unwrap();
        assert_eq!(HEARD.lock().unwrap().as_deref(), Some(json.as_str()));
    }

    #[test]
    fn fr92_a_large_scheme_request_body_reaches_the_host() {
        static TAKEN: Mutex<Vec<WebResourceRequest>> = Mutex::new(Vec::new());
        let (mut host, tree, _) = start(|| {
            WebView!(
                "app://local/",
                config = WebViewConfig {
                    schemes: vec!["app".into()],
                    ..WebViewConfig::default()
                },
                on_resource_requested = Some(|request: WebResourceRequest| {
                    TAKEN.lock().unwrap().push(request);
                })
            );
        });
        let (node, handler) = tree.handled("WebView", PropertyKind::OnWebResourceRequested)[0];
        let body: Vec<u8> = (0..200_000_u32).map(|index| (index % 251) as u8).collect();
        let mut wire = Vec::new();
        encode_event(
            &HostEvent::new(
                node,
                handler,
                EventPayload::WebResourceRequest {
                    request_id: 5,
                    method: "POST",
                    url: "app://local/upload",
                    headers: "Content-Type\0application/octet-stream\0",
                    body: &body,
                },
            ),
            &mut wire,
        )
        .unwrap();
        assert_eq!(
            &wire[2..4],
            &40u16.to_le_bytes(),
            "the parts follow the record"
        );
        host.dispatch(decode_event(&wire).expect("the large request decodes"))
            .unwrap();
        let request = TAKEN.lock().unwrap().pop().expect("the handler heard it");
        assert_eq!(request.request_id, 5);
        assert_eq!(request.method, "POST");
        assert_eq!(request.url, "app://local/upload");
        assert_eq!(
            request.headers,
            [(
                "Content-Type".to_owned(),
                "application/octet-stream".to_owned()
            )]
        );
        assert_eq!(request.body.len(), 200_000);
        assert!(request.body == body, "the body arrives whole");
    }

    #[test]
    fn fr92_navigation_consumed_by_handler_is_reported_consumed() {
        let (mut host, tree, _) = start(|| {
            WebView!(
                "https://example.com/",
                on_navigation_starting =
                    Some(|navigation: compose_rust::web_view::WebNavigation| {
                        if navigation.url().starts_with("https://evil") {
                            navigation.consume();
                        }
                    })
            );
        });
        let (node, handler) = tree.handled("WebView", PropertyKind::OnWebNavigationStarting)[0];
        let (_, stopped) = host
            .dispatch(text_event(
                node,
                handler,
                WebTextEvent::NavigationStarting,
                1,
                "https://evil.example/",
            ))
            .unwrap();
        assert_eq!(stopped, 1);
        let (_, allowed) = host
            .dispatch(text_event(
                node,
                handler,
                WebTextEvent::NavigationStarting,
                0,
                "https://example.com/a",
            ))
            .unwrap();
        assert_eq!(allowed, 0);
    }

    #[test]
    fn fr92_unavailable_reaches_the_handler() {
        static REASON: Mutex<Option<String>> = Mutex::new(None);
        let (mut host, tree, _) = start(|| {
            WebView!(
                "https://example.com/",
                on_unavailable = Some(|unavailable: compose_rust::web_view::WebViewUnavailable| {
                    *REASON.lock().unwrap() = Some(unavailable.reason().to_owned());
                }),
                content = || Text!("no web view")
            );
        });
        assert!(tree.texts().iter().any(|text| text == "no web view"));
        let (node, handler) = tree.handled("WebView", PropertyKind::OnWebViewUnavailable)[0];
        host.dispatch(text_event(
            node,
            handler,
            WebTextEvent::Unavailable,
            0,
            "libwebkit2gtk-4.1.so.0",
        ))
        .unwrap();
        assert_eq!(
            REASON.lock().unwrap().as_deref(),
            Some("libwebkit2gtk-4.1.so.0")
        );
    }

    #[test]
    fn fr92_create_only_change_is_warned_once_per_node() {
        use compose_rust::runtime::{mutable_state_of, remember};
        // A state, so a click recomposes the view with the other profile.
        let (mut host, tree, _) = start(|| {
            let private = remember(|| mutable_state_of(false));
            let profile = if private.get() { "b" } else { "a" };
            WebView!(
                "https://example.com/",
                config = WebViewConfig {
                    profile: Some(profile.into()),
                    ..WebViewConfig::default()
                }
            );
            Button!("toggle", on_click = move || private.update(|on| *on = !*on));
        });
        let before = compose_rust::web_view::create_only_warnings().len();
        for _ in 0..2 {
            let (node, handler) = tree.find("Button", Some("toggle"), 0, PropertyKind::OnClick);
            host.dispatch(HostEvent::new(node, handler, EventPayload::Clicked))
                .unwrap();
            host.render_frame(0).unwrap();
        }
        assert_eq!(
            compose_rust::web_view::create_only_warnings().len(),
            before + 1
        );
    }

    /// What a renderer of another declarative layer needs to host a `WebView` it writes
    /// itself: the events read from their payloads into the values `WebView!`'s handlers
    /// hear, and a handle bound to the node it wrote and let go of when the node leaves.
    #[test]
    fn fr92_another_layer_reads_web_events_and_binds_a_handle() {
        use compose_rust::schema::WebTextEvent;
        use compose_rust::web_view::WebEvent;

        let title = EventPayload::WebText {
            event: WebTextEvent::TitleChanged,
            request_id: 0,
            flags: 0,
            text: "Home",
        };
        assert!(matches!(
            WebEvent::from_payload(7, &title),
            Some(WebEvent::Title(text)) if text == "Home"
        ));
        let going = EventPayload::WebText {
            event: WebTextEvent::NavigationStarting,
            request_id: 0,
            flags: 0,
            text: "https://example.com/next",
        };
        let Some(WebEvent::Navigation(navigation)) = WebEvent::from_payload(7, &going) else {
            panic!("a navigation is read as one");
        };
        assert_eq!(navigation.url(), "https://example.com/next");
        assert!(!navigation.consumed());
        assert!(WebEvent::from_payload(7, &EventPayload::Clicked).is_none());

        let handle = WebViewHandle::new();
        assert!(!handle.is_bound());
        assert!(
            !handle.post_message("{}"),
            "an unbound handle sends nothing"
        );
        handle.bind(7);
        assert!(handle.is_bound());
        handle.unbind();
        assert!(!handle.is_bound());
        assert!(
            !handle.post_message("{}"),
            "a handle let go of sends nothing"
        );
    }
}
