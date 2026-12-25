//! Reports which of the system's webview libraries this process has loaded, first with no
//! `WebView` node in the window and then, with the `webview` feature, once one exists.
//!
//! It runs on its own and exits with the verdict, so the check needs no outside tool to look
//! into the process:
//!
//! - the window comes up, and after a few seconds of frames the loaded libraries are read.
//!   None may be a webview library the system did not load by itself, with the feature or
//!   without it;
//! - with the feature, a `WebView` node then enters the composition. Once its page has
//!   loaded (or after a timeout, which the next step then reports) the libraries are read
//!   again, and the webview library has to be among them.
//!
//! What the system loads by itself is nothing on Linux and Windows. On macOS it is read from
//! a control: this executable started again with `--control`, which opens a bare AppKit
//! window, never starts the renderer, and prints its webview libraries. macOS 26 loads WebKit
//! into every AppKit process when the application finishes launching, so "no WebKit in the
//! list" holds for no application there; "none the control did not load" does. When the
//! control already has the library, its presence after the first node proves nothing, and
//! the page having loaded is the proof instead.
//!
//! Every line it prints starts with `webview-load:`, and the last one is `pass` or `fail`.
//! The exit status is 0 for a pass and 1 for a fail. The libraries looked for are WebKit on
//! macOS, WebKitGTK on Linux and the WebView2 runtime's `EmbeddedBrowserWebView.dll` on
//! Windows, which is what each system's webview brings into the process that makes one.

use compose_rust::runtime::*;
use compose_rust::ui::*;
use std::time::Duration;

/// How long the window draws before the first reading. Long enough that everything the
/// renderer opens at start, it has opened.
const SETTLE: Duration = Duration::from_secs(4);

/// How long a page may take to load before the second reading is taken anyway.
#[cfg(feature = "webview")]
const PAGE_TIMEOUT: Duration = Duration::from_secs(20);

fn main() {
    #[cfg(target_os = "macos")]
    if std::env::args().any(|argument| argument == "--control") {
        control::run();
    }
    println!(
        "webview-load: feature {}",
        if cfg!(feature = "webview") { "on" } else { "off" }
    );
    // Read before the window exists: the control is a second process, and waiting for it
    // from inside the composition would hold the first frames back.
    report("loaded by the system in a process with no renderer", system_loaded());
    compose_rust::launch(app);
}

#[Composable]
fn app() {
    let shown = remember(|| mutable_state_of(false));
    let flip = shown.clone();
    launched_effect((), move || async move {
        delay(SETTLE).await;
        let system = system_loaded();
        let loaded = webview_libraries();
        report("before any WebView node", &loaded);
        let ours: Vec<String> = loaded.into_iter().filter(|library| !system.contains(library)).collect();
        if !ours.is_empty() {
            report("of those, not loaded by the system", &ours);
            finish(false, "a webview library was loaded with no WebView node");
        }
        if cfg!(feature = "webview") {
            flip.set(true);
        } else {
            finish(true, "no webview library was loaded");
        }
    });
    Column!(modifier = Modifier.fill_max_size(), {
        Text!("webview-load");
        page(shown.get());
    });
}

/// Nothing until `shown`, then the first `WebView` node.
#[cfg(feature = "webview")]
#[Composable]
fn page(shown: bool) {
    if shown {
        web_view();
    }
}

#[cfg(not(feature = "webview"))]
#[Composable]
fn page(_shown: bool) {}

#[cfg(feature = "webview")]
#[Composable]
fn web_view() {
    launched_effect((), || async {
        delay(PAGE_TIMEOUT).await;
        after_first_node(false);
    });
    WebView!(
        WebSource::html("<!DOCTYPE html><title>webview-load</title><p>webview-load</p>"),
        modifier = Modifier.fill_max_size(),
        on_load_finished = Some(|_url: String, ok: bool| after_first_node(ok)),
        on_unavailable = Some(|reason: compose_rust::web_view::WebViewUnavailable| {
            finish(false, &format!("no web view could be made: {reason:?}"))
        }),
    );
}

#[cfg(feature = "webview")]
fn after_first_node(page_loaded: bool) {
    let why = if page_loaded { "the page loaded" } else { "the page did not load" };
    let loaded = webview_libraries();
    report(&format!("after the first WebView node ({why})"), &loaded);
    if loaded.is_empty() {
        finish(false, "no webview library was loaded after a WebView node was made");
    }
    if system_loaded().is_empty() {
        finish(true, "the webview library was loaded by the first WebView node and not before");
    }
    // The system had the library in the process already, so its being there says nothing
    // about the node. A page that loaded does: only a web view the node made can load one.
    if !page_loaded {
        finish(false, "the first WebView node did not load its page");
    }
    finish(true, "the first WebView node loaded its page, and nothing but the system loaded a webview library before it");
}

fn report(when: &str, loaded: &[String]) {
    println!("webview-load: {when}: {} webview libraries loaded", loaded.len());
    for library in loaded {
        println!("webview-load:   {library}");
    }
}

fn finish(pass: bool, why: &str) -> ! {
    println!("webview-load: {} ({why})", if pass { "pass" } else { "fail" });
    std::process::exit(if pass { 0 } else { 1 })
}

/// The webview libraries the system loads by itself into a process that draws a window, with
/// no renderer in it. Read once, from the control process on macOS; nothing elsewhere.
fn system_loaded() -> &'static [String] {
    static SYSTEM: std::sync::OnceLock<Vec<String>> = std::sync::OnceLock::new();
    SYSTEM.get_or_init(read_system_loaded)
}

#[cfg(target_os = "macos")]
fn read_system_loaded() -> Vec<String> {
    control::read()
}

#[cfg(not(target_os = "macos"))]
fn read_system_loaded() -> Vec<String> {
    Vec::new()
}

/// The control process: this executable with a bare AppKit window and no renderer.
#[cfg(target_os = "macos")]
mod control {
    use std::ffi::{c_char, c_void};

    const PREFIX: &str = "webview-load-control: ";
    const DONE: &str = "webview-load-control-done";

    /// Starts the control and returns the webview libraries it printed.
    pub fn read() -> Vec<String> {
        let executable = std::env::current_exe().unwrap_or_else(|error| {
            super::finish(false, &format!("this executable's own path is not known: {error}"))
        });
        let output = std::process::Command::new(executable)
            .arg("--control")
            .output()
            .unwrap_or_else(|error| super::finish(false, &format!("the control process did not start: {error}")));
        let text = String::from_utf8_lossy(&output.stdout);
        if !output.status.success() || !text.lines().any(|line| line == DONE) {
            super::finish(false, &format!("the control process did not finish ({})", output.status));
        }
        text.lines().filter_map(|line| line.strip_prefix(PREFIX)).map(str::to_owned).collect()
    }

    #[repr(C)]
    #[derive(Clone, Copy)]
    struct Rect {
        x: f64,
        y: f64,
        width: f64,
        height: f64,
    }

    type Id = *mut c_void;

    #[link(name = "objc")]
    unsafe extern "C" {
        fn objc_getClass(name: *const c_char) -> Id;
        fn sel_registerName(name: *const c_char) -> Id;
        fn objc_msgSend();
    }

    fn class(name: &std::ffi::CStr) -> Id {
        // SAFETY: a NUL-terminated name; AppKit and Foundation are linked, so the class exists.
        unsafe { objc_getClass(name.as_ptr()) }
    }

    fn selector(name: &std::ffi::CStr) -> Id {
        // SAFETY: a NUL-terminated name.
        unsafe { sel_registerName(name.as_ptr()) }
    }

    /// Opens a window the way any AppKit application does, lets the application finish
    /// launching and handle events for two seconds, then prints its webview libraries.
    pub fn run() -> ! {
        // SAFETY: each call casts objc_msgSend to the signature of the method it sends, as
        // the Objective-C runtime requires; the receivers are the objects the calls before
        // returned, on the main thread.
        unsafe {
            let send: unsafe extern "C" fn(Id, Id) -> Id = std::mem::transmute(objc_msgSend as unsafe extern "C" fn());
            let send_long: unsafe extern "C" fn(Id, Id, isize) -> Id = std::mem::transmute(objc_msgSend as unsafe extern "C" fn());
            let send_id: unsafe extern "C" fn(Id, Id, Id) -> Id = std::mem::transmute(objc_msgSend as unsafe extern "C" fn());
            let send_double: unsafe extern "C" fn(Id, Id, f64) -> Id = std::mem::transmute(objc_msgSend as unsafe extern "C" fn());
            let init_window: unsafe extern "C" fn(Id, Id, Rect, usize, usize, bool) -> Id =
                std::mem::transmute(objc_msgSend as unsafe extern "C" fn());

            let application = send(class(c"NSApplication"), selector(c"sharedApplication"));
            // NSApplicationActivationPolicyRegular: an ordinary application with a window.
            send_long(application, selector(c"setActivationPolicy:"), 0);
            let window = init_window(
                send(class(c"NSWindow"), selector(c"alloc")),
                selector(c"initWithContentRect:styleMask:backing:defer:"),
                Rect { x: 100.0, y: 100.0, width: 520.0, height: 360.0 },
                // Titled, closable, miniaturizable, resizable; a buffered backing store.
                15,
                2,
                false,
            );
            send_id(window, selector(c"makeKeyAndOrderFront:"), std::ptr::null_mut());
            send(application, selector(c"finishLaunching"));
            let run_loop = send(class(c"NSRunLoop"), selector(c"mainRunLoop"));
            let until = send_double(class(c"NSDate"), selector(c"dateWithTimeIntervalSinceNow:"), 2.0);
            send_id(run_loop, selector(c"runUntilDate:"), until);
        }
        for library in super::webview_libraries() {
            println!("{PREFIX}{library}");
        }
        println!("{DONE}");
        std::process::exit(0)
    }
}

/// The loaded libraries that belong to the system's webview.
fn webview_libraries() -> Vec<String> {
    loaded_libraries()
        .into_iter()
        .filter(|path| is_webview_library(path))
        .collect()
}

fn is_webview_library(path: &str) -> bool {
    let lower = path.to_ascii_lowercase();
    if cfg!(target_os = "macos") {
        lower.contains("/webkit.framework/")
    } else if cfg!(target_os = "linux") {
        lower.contains("libwebkit2gtk") || lower.contains("libwebkitgtk")
    } else if cfg!(target_os = "windows") {
        lower.contains("embeddedbrowserwebview") || lower.contains("webview2loader")
    } else {
        false
    }
}

#[cfg(target_os = "macos")]
fn loaded_libraries() -> Vec<String> {
    use std::ffi::{CStr, c_char};
    unsafe extern "C" {
        fn _dyld_image_count() -> u32;
        fn _dyld_get_image_name(index: u32) -> *const c_char;
    }
    // SAFETY: dyld's own functions; a name is valid while its image stays loaded, and it is
    // copied at once.
    unsafe {
        (0.._dyld_image_count())
            .filter_map(|index| {
                let name = _dyld_get_image_name(index);
                (!name.is_null()).then(|| CStr::from_ptr(name).to_string_lossy().into_owned())
            })
            .collect()
    }
}

#[cfg(target_os = "linux")]
fn loaded_libraries() -> Vec<String> {
    let maps = std::fs::read_to_string("/proc/self/maps").unwrap_or_default();
    let mut paths: Vec<String> = maps
        .lines()
        .filter_map(|line| line.split_whitespace().nth(5))
        .filter(|path| path.starts_with('/'))
        .map(str::to_owned)
        .collect();
    paths.sort();
    paths.dedup();
    paths
}

#[cfg(target_os = "windows")]
fn loaded_libraries() -> Vec<String> {
    use std::ffi::c_void;
    #[link(name = "kernel32")]
    unsafe extern "system" {
        fn GetCurrentProcess() -> *mut c_void;
        fn K32EnumProcessModules(
            process: *mut c_void,
            modules: *mut *mut c_void,
            bytes: u32,
            needed: *mut u32,
        ) -> i32;
        fn GetModuleFileNameW(module: *mut c_void, name: *mut u16, size: u32) -> u32;
    }
    let mut modules = vec![std::ptr::null_mut::<c_void>(); 1024];
    let mut needed = 0u32;
    // SAFETY: the buffers are as large as the sizes passed with them.
    unsafe {
        let process = GetCurrentProcess();
        let bytes = (modules.len() * size_of::<*mut c_void>()) as u32;
        if K32EnumProcessModules(process, modules.as_mut_ptr(), bytes, &mut needed) == 0 {
            return Vec::new();
        }
        let count = (needed as usize / size_of::<*mut c_void>()).min(modules.len());
        modules[..count]
            .iter()
            .map(|&module| {
                let mut name = [0u16; 1024];
                let length = GetModuleFileNameW(module, name.as_mut_ptr(), name.len() as u32);
                String::from_utf16_lossy(&name[..length as usize])
            })
            .collect()
    }
}

#[cfg(not(any(target_os = "macos", target_os = "linux", target_os = "windows")))]
fn loaded_libraries() -> Vec<String> {
    Vec::new()
}
