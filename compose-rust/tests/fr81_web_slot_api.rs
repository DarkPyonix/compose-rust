//! `ui::web::register_element` and `unregister_element`, read from the sources on every
//! target. The calls themselves run in a browser (the `wasm_bindgen_test`s beside them in
//! `src/ui/web.rs`); what this checks is that the API has the shape the Renderer's web slot
//! expects and that it is compiled only where there is a DOM.

const WEB: &str = include_str!("../src/ui/web.rs");
const UI: &str = include_str!("../src/ui/mod.rs");
const MANIFEST: &str = include_str!("../Cargo.toml");
const RENDERER_SLOT: &str = include_str!("../../renderer/web/src/WebNativeViewWindow.kt");

#[test]
fn fr81_web_slot_api_has_the_specified_signatures() {
    assert!(
        WEB.contains("pub fn register_element(element: &HtmlElement) -> NativeHandle"),
        "register_element takes the Host's element and returns the handle to attach"
    );
    assert!(
        WEB.contains("pub fn unregister_element(handle: NativeHandle)"),
        "unregister_element takes the handle register_element returned"
    );
}

#[test]
fn fr81_web_slot_api_exists_only_in_a_browser_build_with_web_dom() {
    // Git for Windows may have checked the source out with CRLF line ends.
    let ui = UI.replace("\r\n", "\n");
    assert!(
        ui.contains("#[cfg(all(feature = \"web-dom\", target_arch = \"wasm32\"))]\npub mod web;"),
        "ui::web is compiled only for wasm32 with the web-dom feature"
    );
    assert!(
        MANIFEST.contains("web-dom = [\"dep:web-sys\", \"dep:js-sys\", \"dep:wasm-bindgen\"]"),
        "the web-dom feature is what brings the DOM bindings in"
    );
    assert!(
        MANIFEST.contains("webview = [\"web-dom\"]"),
        "webview turns web-dom on"
    );
    let wasm_only = MANIFEST
        .split("[target.'cfg(target_arch = \"wasm32\")'.dependencies]")
        .nth(1)
        .expect("the DOM bindings are wasm32-only dependencies")
        .split("\n[")
        .next()
        .unwrap();
    for dependency in ["js-sys", "wasm-bindgen", "web-sys"] {
        assert!(
            wasm_only
                .lines()
                .any(|line| line.starts_with(dependency) && line.contains("optional = true")),
            "{dependency} is an optional wasm32-only dependency"
        );
    }
}

#[test]
fn fr81_web_slot_api_uses_the_registry_the_renderer_reads() {
    assert!(WEB.contains("pub const REGISTRY: &str = \"__composeRustNativeViews\";"));
    assert!(
        RENDERER_SLOT.contains("globalThis.__composeRustNativeViews"),
        "the Renderer's web slot reads the same registry"
    );
    // The Renderer keys the registry with JavaScript Numbers and keeps 1 for its overlay.
    assert!(RENDERER_SLOT.contains("__composeRustNativeViews.set(1, host)"));
    assert!(
        WEB.contains("JsValue::from_f64("),
        "keys are Numbers, not BigInts"
    );
    assert!(
        WEB.contains("const FIRST_HANDLE: u64 = 2;"),
        "1 is the overlay's"
    );
}
