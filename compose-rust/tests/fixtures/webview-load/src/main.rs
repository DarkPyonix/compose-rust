//! Reports which of the system's webview libraries this process has loaded, first with no
//! `WebView` node in the window and then, with the `webview` feature, once one exists.
//!
//! It runs on its own and exits with the verdict, so the check needs no outside tool to look
//! into the process:
//!
//! - the window comes up, and after a few seconds of frames the loaded libraries are read.
//!   None may be a webview library, with the feature or without it;
//! - with the feature, a `WebView` node then enters the composition. Once its page has
//!   loaded (or after a timeout, which the next step then reports) the libraries are read
//!   again, and the webview library has to be among them.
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
    println!(
        "webview-load: feature {}",
        if cfg!(feature = "webview") { "on" } else { "off" }
    );
    compose_rust::launch(app);
}

#[Composable]
fn app() {
    let shown = remember(|| mutable_state_of(false));
    let flip = shown.clone();
    launched_effect((), move || async move {
        delay(SETTLE).await;
        let loaded = webview_libraries();
        report("before any WebView node", &loaded);
        if !loaded.is_empty() {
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
        after_first_node("the page did not finish loading in time");
    });
    WebView!(
        WebSource::html("<!DOCTYPE html><title>webview-load</title><p>webview-load</p>"),
        modifier = Modifier.fill_max_size(),
        on_load_finished = Some(|_url: String, _ok: bool| after_first_node("the page loaded")),
        on_unavailable = Some(|reason: compose_rust::web_view::WebViewUnavailable| {
            finish(false, &format!("no web view could be made: {reason:?}"))
        }),
    );
}

#[cfg(feature = "webview")]
fn after_first_node(why: &str) {
    let loaded = webview_libraries();
    report(&format!("after the first WebView node ({why})"), &loaded);
    if loaded.is_empty() {
        finish(false, "no webview library was loaded after a WebView node was made");
    }
    finish(true, "the webview library was loaded by the first WebView node and not before");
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
