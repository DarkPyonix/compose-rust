//! The Android boundary: the generated shims, and the frame request a Renderer that is not
//! yet listening would otherwise swallow. The lifecycle events the Host answers for itself
//! are driven through an application, so they are in dioxus-compose's adapter tests.
//!
//! Each `tests/*.rs` file is its own binary, so the process-global frame state these tests
//! read belongs to this file alone. They still take `FRAME_STATE` in turn, because that
//! state is one set of flags and the test harness runs them on several threads.

use compose_rust::boundary::STATUS_OK;
use compose_rust::codegen::{
    generate_android_bridge_kotlin, generate_fast_native_kotlin, generate_jni_rust,
    generate_web_screen_jni_rust, generate_web_screen_kotlin,
};
use compose_rust::schema::{BOUNDARY_SCHEMA, BoundaryParam};
use compose_rust::{RendererApi, install_renderer_api, request_frame_from_worker};
use std::ffi::c_int;
use std::sync::atomic::{AtomicUsize, Ordering};
use std::sync::{Mutex, MutexGuard};

/// A checked-in text with the line ends the generator writes. Git for Windows may have
/// checked it out with CRLF.
fn lf(checked_in: &str) -> String {
    checked_in.replace("\r\n", "\n")
}

static FRAME_REQUESTS: AtomicUsize = AtomicUsize::new(0);
static FRAME_STATE: Mutex<()> = Mutex::new(());

extern "C" fn count_request() {
    FRAME_REQUESTS.fetch_add(1, Ordering::AcqRel);
}

extern "C" fn never_run() -> c_int {
    STATUS_OK as c_int
}

/// Installs the counting renderer and takes the frame state, counting from zero.
fn frame_state() -> MutexGuard<'static, ()> {
    let guard = FRAME_STATE
        .lock()
        .unwrap_or_else(|poison| poison.into_inner());
    let _ = install_renderer_api(RendererApi {
        run: never_run,
        request_frame: count_request,
        measure: compose_rust::measure::fake_measure,
    });
    FRAME_REQUESTS.store(0, Ordering::Release);
    guard
}

fn requests() -> usize {
    FRAME_REQUESTS.load(Ordering::Acquire)
}

/// The Renderer folds requests into its frame clock, so the Host has to keep asking.
/// Holding the flag until a frame came back lost every request that followed one the
/// Renderer was not yet listening for, and on a cold start that is the first one.
#[test]
fn pr3_a_missed_frame_request_does_not_silence_the_next() {
    let _state = frame_state();
    request_frame_from_worker();
    request_frame_from_worker();
    request_frame_from_worker();
    assert_eq!(requests(), 3);
}

/// A worker posting through `NotificationSender` queues the command in the Host, asks the
/// Renderer for a frame without user code touching the boundary, and delivers the record in
/// the next `render_frame` batch, even while the UI lifecycle is stopped.
#[test]
fn fr36_a_worker_notification_sender_queues_requests_a_frame_and_rides_the_next_batch() {
    use compose_rust::notification::reset_notifications;
    use compose_rust::protocol::{HostEvent, Mutation, decode_batch, encode_event};
    use compose_rust::schema::{EventPayload, NotificationImportance, NotificationPresentation};
    use compose_rust::{ComposeHost, Notification, NotificationSender};

    let _state = frame_state();
    reset_notifications();

    let mut host = ComposeHost::with_content(|| {
        use compose_rust::ui::Text;
        Text!("idle");
    });
    host.rebuild().expect("the initial tree builds");
    FRAME_REQUESTS.store(0, Ordering::Release);

    let sender = NotificationSender::new();
    std::thread::spawn(move || {
        sender.post(
            Notification::new("Session finished")
                .body("refactor-parser: 214 tests passed")
                .key("session/7")
                .channel("Sessions")
                .presentation(NotificationPresentation::WhenInactive),
        );
    })
    .join()
    .expect("the worker thread finishes");

    assert_eq!(
        requests(),
        1,
        "posting from a worker asks the Renderer for a frame"
    );

    let batch = host
        .render_frame(16_666_667)
        .expect("the frame renders")
        .to_vec();
    assert_eq!(
        decode_batch(&batch).expect("the frame batch decodes"),
        vec![Mutation::PostNotification {
            key: "session/7",
            title: "Session finished",
            body: "refactor-parser: 214 tests passed",
            channel: "Sessions",
            action_1: "",
            action_2: "",
            importance: NotificationImportance::Normal,
            presentation: NotificationPresentation::WhenInactive,
        }]
    );

    let empty = host
        .render_frame(33_333_333)
        .expect("the next frame renders")
        .to_vec();
    assert!(
        decode_batch(&empty)
            .expect("the empty batch decodes")
            .is_empty(),
        "the queue was drained by the frame that carried the notification"
    );

    // While the UI is off screen (`LifecycleStop`), ordinary worker wakes are held back,
    // but a notification from a worker still asks for a frame immediately and goes out in
    // the batch that answers it.
    struct LifecycleStartGuard<'a>(&'a mut ComposeHost);
    impl Drop for LifecycleStartGuard<'_> {
        fn drop(&mut self) {
            let mut start_wire = Vec::new();
            if encode_event(
                &HostEvent::new(0, 0, EventPayload::LifecycleStart),
                &mut start_wire,
            )
            .is_ok()
            {
                let _ = self.0.dispatch_event(&start_wire);
            }
            reset_notifications();
        }
    }

    let mut stop_wire = Vec::new();
    encode_event(
        &HostEvent::new(0, 0, EventPayload::LifecycleStop),
        &mut stop_wire,
    )
    .expect("the stop event encodes");
    host.dispatch_event(&stop_wire).expect("the host stops");
    let guard = LifecycleStartGuard(&mut host);
    FRAME_REQUESTS.store(0, Ordering::Release);

    request_frame_from_worker();
    assert_eq!(
        requests(),
        0,
        "ordinary worker frame requests are held while the UI is stopped"
    );

    std::thread::spawn(move || {
        sender.post(
            Notification::new("Waiting for approval")
                .key("approval/3")
                .importance(NotificationImportance::Urgent),
        );
        sender.withdraw("session/7");
    })
    .join()
    .expect("the worker thread finishes");

    assert_eq!(
        requests(),
        2,
        "each notification command from a worker while stopped still requests a frame"
    );

    let stopped_batch = guard
        .0
        .render_frame(50_000_000)
        .expect("the stopped frame flushes notifications")
        .to_vec();
    assert_eq!(
        decode_batch(&stopped_batch).expect("the stopped batch decodes"),
        vec![
            Mutation::PostNotification {
                key: "approval/3",
                title: "Waiting for approval",
                body: "",
                channel: "",
                action_1: "",
                action_2: "",
                importance: NotificationImportance::Urgent,
                presentation: NotificationPresentation::Always,
            },
            Mutation::WithdrawNotification { key: "session/7" },
        ]
    );
}

/// Both halves of the boundary are generated from one table, so they cannot drift, and
/// what is checked in has to be what the generator produces today.
#[test]
fn pr5_generated_shims_match_the_boundary_schema() {
    let rust = generate_jni_rust();
    let kotlin = generate_android_bridge_kotlin();
    for op in BOUNDARY_SCHEMA {
        let symbol = format!(
            "Java_dev_darkpyonix_composerust_ui_platform_HostBridge_native{}",
            op.name
        );
        assert!(rust.contains(&symbol), "missing shim for {}", op.name);
        assert!(rust.contains(op.symbol), "shim does not call {}", op.symbol);
        assert!(
            kotlin.contains(&format!("external fun native{}(", op.name)),
            "missing declaration for {}",
            op.name
        );
        assert_eq!(
            op.fast,
            kotlin.contains(&format!("@FastNative\nexternal fun native{}(", op.name)),
            "the fast annotation on {} does not match the schema",
            op.name
        );
    }
    // The batch is read where it lies, so the shims map the arena and copy nothing.
    assert!(rust.contains("new_direct_byte_buffer"));
    assert!(!rust.contains("copy_from_slice"));
    // A worker thread attaches to the JavaVM once and stays attached.
    assert!(rust.contains("attach_current_thread_permanently"));

    assert_eq!(
        lf(include_str!(concat!(
            env!("CARGO_MANIFEST_DIR"),
            "/src/boundary_jni.gen.rs"
        ))),
        rust,
        "generated JNI shims are stale; run `cargo run -p compose-rust --bin codegen`",
    );
    assert_eq!(
        lf(include_str!(concat!(
            env!("CARGO_MANIFEST_DIR"),
            "/../renderer/android/src/bridge/HostBridge.gen.kt"
        ))),
        kotlin,
        "generated Kotlin bridge is stale; run `cargo run -p compose-rust --bin codegen`",
    );
    assert_eq!(
        lf(include_str!(concat!(
            env!("CARGO_MANIFEST_DIR"),
            "/../renderer/android/src/bridge/FastNative.gen.kt"
        ))),
        generate_fast_native_kotlin(),
        "the generated annotation is stale; run `cargo run -p compose-rust --bin codegen`",
    );
}

/// The web screen's two halves come from one generator as well, and what is checked in has to
/// be what it produces today. The Rust half finds the Kotlin one by names and signatures, so
/// both have to spell them the same.
#[test]
fn fr92_generated_web_screen_shims_are_current_and_agree() {
    let rust = generate_web_screen_jni_rust();
    let kotlin = generate_web_screen_kotlin();
    assert_eq!(
        lf(include_str!(concat!(
            env!("CARGO_MANIFEST_DIR"),
            "/src/web_screen_jni.gen.rs"
        ))),
        rust,
        "generated web screen shims are stale; run `cargo run -p compose-rust --bin codegen`",
    );
    assert_eq!(
        lf(include_str!(concat!(
            env!("CARGO_MANIFEST_DIR"),
            "/../renderer/android/webview/WebScreenBridge.gen.kt"
        ))),
        kotlin,
        "generated Kotlin is stale; run `cargo run -p compose-rust --bin codegen`",
    );
    assert!(kotlin.contains("@file:JvmName(\"WebScreenBridge\")"));
    assert!(rust.contains(
        "fn Java_dev_darkpyonix_composerust_ui_platform_WebScreenBridge_nativeWebScreenClosed("
    ));
    assert!(kotlin.contains("external fun nativeWebScreenClosed(reason: Int)"));
    assert!(rust.contains(
        "fn Java_dev_darkpyonix_composerust_ui_platform_WebScreenBridge_nativeWebScreenBlocked("
    ));
    assert!(kotlin.contains(
        "external fun nativeWebScreenBlocked(url: String, newWindow: Boolean, byUser: Boolean)"
    ));
    assert!(rust.contains("\"onWebScreenOpen\""));
    assert!(kotlin.contains(
        "fun onWebScreenOpen(url: String, allowedOrigins: String, frameOrigins: String, loopbackOnly: Boolean, title: String): Int"
    ));
    assert!(
        rust.contains(
            "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;ZLjava/lang/String;)I"
        )
    );
    assert!(rust.contains("\"onWebScreenClose\""));
    assert!(kotlin.contains("fun onWebScreenClose()"));
    // An application without web content has neither class, so nothing may look for one.
    assert!(generate_jni_rust().contains(
        "#[cfg(feature = \"webview\")]\n    if crate::web_screen_jni::resolve(&mut env).is_err() {"
    ));
}

/// The two halves have to agree on how many arguments each call takes and on how many
/// slots the reply has. A mismatch is not a compile error on either side: it is an
/// unsatisfied link at the first call, on a device, after everything else looked fine.
#[test]
fn pr5_both_halves_agree_on_the_argument_and_slot_counts() {
    let rust = generate_jni_rust();
    let kotlin = generate_android_bridge_kotlin();

    for op in BOUNDARY_SCHEMA {
        // Bytes arrive as a buffer and a length, everything else as one argument, and a
        // call that answers with a batch takes the reply array as well.
        let expected: usize = op
            .params
            .iter()
            .map(|param| match param {
                BoundaryParam::Bytes { .. } => 2,
                BoundaryParam::Nanos { .. } => 1,
            })
            .sum::<usize>()
            + usize::from(op.returns_batch);

        let declaration = format!("external fun native{}(", op.name);
        let kotlin_arguments = signature_after(&kotlin, &declaration, ')');
        assert_eq!(
            arguments_in(&kotlin_arguments),
            expected,
            "{} takes {expected} arguments in Kotlin",
            op.name
        );

        let shim = format!(
            "pub extern \"system\" fn Java_dev_darkpyonix_composerust_ui_platform_HostBridge_native{}(",
            op.name
        );
        let rust_arguments = signature_after(&rust, &shim, ')');
        // The environment and the class are the JNI calling convention, not arguments of
        // the operation, so they do not appear on the Kotlin side.
        assert_eq!(
            arguments_in(&rust_arguments),
            expected + 2,
            "{} takes {expected} arguments plus the JNI pair in the shim",
            op.name
        );
    }

    let slots = format!("pub const OUT_SLOTS: usize = {};", OUT_SLOT_COUNT);
    assert!(
        rust.contains(&slots),
        "the shims write {OUT_SLOT_COUNT} slots"
    );
    assert!(
        kotlin.contains(&format!("const val OUT_SLOTS: Int = {OUT_SLOT_COUNT}")),
        "the caller sizes its reply array for {OUT_SLOT_COUNT} slots"
    );
}

/// The batch offset, its length, the handler result, and the arena's address and capacity.
const OUT_SLOT_COUNT: usize = 5;

/// The text between `opening` and the first `closing` after it.
fn signature_after(source: &str, opening: &str, closing: char) -> String {
    let start = source
        .find(opening)
        .unwrap_or_else(|| panic!("no `{opening}` in the generated source"))
        + opening.len();
    let rest = &source[start..];
    let end = rest.find(closing).expect("unterminated argument list");
    rest[..end].to_owned()
}

fn arguments_in(signature: &str) -> usize {
    signature
        .split(',')
        .filter(|argument| !argument.trim().is_empty())
        .count()
}
