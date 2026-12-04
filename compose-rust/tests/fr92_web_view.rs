//! `WebView`, a web page in the window, as it reaches the wire: the widget, its properties,
//! the five commands, the eleven events, and what the Host does with each.
//!
//! What the Renderer does with a page (the platform's view, where it puts it, the page
//! bridge, the schemes) is tested on the Renderer's side, against the real web views.

mod support;

use compose_rust::codegen;
use compose_rust::protocol::{
    self, HostEvent, MAX_RECORD_LEN, Mutation, ProtocolError, WebResourceBody, decode_batch,
    decode_event, decode_string_list, encode_event, encode_string_list,
};
use compose_rust::schema::{
    AssetKind, EVENT_SCHEMA, EventPayload, NativeParentKind, PropertyKind, WEB_INLINE_BODY_LIMIT,
    WebFocusDirection, WebTextEvent, WebViewOp, WidgetKind,
};

const MUTATIONS: &[u8] = include_bytes!("vectors/mutations.bin");
const EVENTS: &[u8] = include_bytes!("vectors/events.bin");
/// The web view's eleven events and the `Dom` parent report are the last 524 bytes of
/// the event vector.
const WEB_EVENTS_LEN: usize = 524;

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
    for event in &events {
        encode_event(event, &mut encoded).expect("the event encodes");
    }
    assert_eq!(encoded.len(), WEB_EVENTS_LEN);
    assert_eq!(&EVENTS[EVENTS.len() - WEB_EVENTS_LEN..], &encoded[..]);
    let mut at = EVENTS.len() - WEB_EVENTS_LEN;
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
        mime: "text/html",
        headers: "",
        body: WebResourceBody::Asset(5),
    }])
    .unwrap();
    let record = answer
        .windows(2)
        .position(|head| head == [47, 0])
        .expect("the answer record is there");
    // u16 status at 12, u16 flags at 14 with bit 0 saying the body is an asset id.
    assert_eq!(&answer[record + 12..record + 14], &200u16.to_le_bytes());
    assert_eq!(&answer[record + 14..record + 16], &1u16.to_le_bytes());
}

#[test]
fn fr92_string_lists_round_trip_and_refuse_what_they_cannot_read() {
    let mut bytes = Vec::new();
    encode_string_list(["app", "한글", ""], &mut bytes);
    assert_eq!(bytes.len() % 4, 0);
    assert_eq!(decode_string_list(&bytes).unwrap(), ["app", "한글", ""]);
    let mut short = bytes.clone();
    short.truncate(short.len() - 4);
    assert!(decode_string_list(&short).is_err());
    let mut bad = Vec::new();
    encode_string_list(["ab"], &mut bad);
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
        json: "{}",
    }])
    .unwrap();
    let at = post.windows(2).position(|head| head == [45, 0]).unwrap();
    let mut bad_utf8 = post.clone();
    bad_utf8[at + 12] = 0xff;
    assert!(decode_batch(&bad_utf8).is_err(), "bad UTF-8 was accepted");

    // A text longer than one record is refused when it is written, not cut.
    let long = "x".repeat(MAX_RECORD_LEN);
    assert!(protocol::web_text_command_len(&long, false).is_err());
    assert!(
        encode(&[Mutation::WebPostMessage {
            node_id: 7,
            json: &long,
        }])
        .is_err()
    );
}

#[test]
fn fr92_inline_body_is_capped_and_large_bodies_need_the_asset_path() {
    assert_eq!(WEB_INLINE_BODY_LIMIT, 1 << 20);
    assert!(protocol::web_answer_record_len("text/html", "", 1024).is_ok());
    assert!(protocol::web_answer_record_len("text/html", "", WEB_INLINE_BODY_LIMIT + 1).is_err());
    // An asset id is always four bytes, whatever the body's length.
    assert!(protocol::web_answer_record_len("text/html", "", 4).is_ok());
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
        let kinds = support::kinds(&batch);
        assert!(
            kinds.iter().any(|kind| kind.contains("WebView")),
            "{kinds:?}"
        );
        let text = format!("{:?}", decode_batch(&batch).unwrap());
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
                json: "{\"a\":1}",
                ..
            }
        ));
        assert!(matches!(
            records[1],
            Mutation::WebEvaluateJavascript { request_id, script: "1 + 1", .. } if request_id == request
        ));
        assert!(matches!(
            records[2],
            Mutation::WebViewAction {
                op: WebViewOp::SetZoom,
                ..
            }
        ));
        // Nothing is kept for the frame after.
        assert!(web_records(&host.render_frame(1).unwrap().to_vec()).is_empty());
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
                mime: "text/plain",
                headers: "",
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
        assert!(web_records(&host.render_frame(1).unwrap().to_vec()).is_empty());
    }

    #[test]
    fn fr92_large_answer_goes_through_the_asset_path() {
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
        let body = vec![7u8; 200_000];
        request
            .responder
            .answer(200, "application/octet-stream", &[], body.clone());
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
        assert!(all[..answer].iter().any(|m| matches!(
            m,
            Mutation::RegisterAsset { asset_id: id, kind: AssetKind::Bytes, bytes } if *id == asset_id && bytes.len() == body.len()
        )));
        assert!(all[answer..].iter().any(|m| matches!(
            m,
            Mutation::ReleaseAsset { asset_id: id } if *id == asset_id
        )));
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
        use std::sync::atomic::{AtomicBool, Ordering};
        static PRIVATE: AtomicBool = AtomicBool::new(false);
        let (mut host, tree, _) = start(|| {
            let profile = if PRIVATE.load(Ordering::SeqCst) {
                "b"
            } else {
                "a"
            };
            WebView!(
                "https://example.com/",
                config = WebViewConfig {
                    profile: Some(profile.into()),
                    ..WebViewConfig::default()
                }
            );
            Button!(
                "toggle",
                on_click = || PRIVATE.fetch_xor(true, Ordering::SeqCst)
            );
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
}
