//! Host DOM elements in the window, for the browser.
//!
//! On the web a `NativeView` places an `HTMLElement` the Host made, the way it places an
//! `NSView` or an `HWND` on the desktop. The Renderer cannot be handed a JavaScript object
//! through the boundary, which carries only numbers, so the element goes into a page-wide
//! registry first and the number it gets there is the [`NativeHandle`] to attach.
//!
//! The registry is `globalThis.__composeRustNativeViews`, a `Map` from a JavaScript
//! `Number` to the element. Number 1 belongs to the Renderer's overlay, the fixed, full-page
//! container the elements are placed in, so the numbers handed out here start at 2. This
//! is the Host talking to its own page through its own DOM bindings, not a boundary call:
//! the Renderer reads the registry only when an `AttachNativeView` names a number, and a
//! number missing from it is rejected with `NATIVE_VIEW_REJECTED`.
//!
//! Detaching a view (attaching [`NativeHandle::NONE`], or removing the node) takes the
//! element out of the overlay and leaves it in the registry, because the Host owns it. Call
//! [`unregister_element`] once the view is detached and the element is no longer wanted.
//!
//! Exists only when compiling for `wasm32` with the `web-dom` feature (which `webview`
//! turns on), because
//! [`HtmlElement`] comes from `web-sys` and only the browser has a DOM to register in.

use std::cell::Cell;

use js_sys::{Map, Reflect};
use wasm_bindgen::{JsCast, JsValue};
pub use web_sys::HtmlElement;

use crate::schema::NativeHandle;

/// The property on `globalThis` that holds the registry. The Renderer reads the same name.
pub const REGISTRY: &str = "__composeRustNativeViews";

/// The number the Renderer's overlay holds in the registry. Never handed out here.
pub const OVERLAY_HANDLE: NativeHandle = NativeHandle(1);

/// The first number [`register_element`] hands out.
const FIRST_HANDLE: u64 = 2;

/// The largest number a JavaScript `Number` holds exactly. A key above it would name a
/// different number on the page than the one the Host sent.
const MAX_SAFE_INTEGER: u64 = (1 << 53) - 1;

thread_local! {
    static NEXT: Cell<u64> = const { Cell::new(FIRST_HANDLE) };
}

/// The registry, made on first use if the Renderer has not made it yet.
fn registry() -> Map {
    let global = js_sys::global();
    let key = JsValue::from_str(REGISTRY);
    if let Ok(map) = Reflect::get(&global, &key).and_then(|existing| existing.dyn_into::<Map>()) {
        return map;
    }
    let map = Map::new();
    // Setting a property on the global object only fails if the page froze it, and then
    // nothing could be registered anyway; the Renderer would reject the number.
    let _ = Reflect::set(&global, &key, &map);
    map
}

/// Puts `element` in the page's registry and returns the number to attach it with:
/// `NativeView { handle, .. }` or `Batch::attach_native_view`.
///
/// Each call hands out a new number, at least 2, that no other entry in the registry
/// holds, so registering the same element twice gives two numbers for it. The element
/// stays registered until [`unregister_element`] is called with the number.
///
/// # Panics
///
/// If more numbers have been handed out than a JavaScript `Number` holds exactly (2^53),
/// since the page would then look up a different number than the one attached.
pub fn register_element(element: &HtmlElement) -> NativeHandle {
    let map = registry();
    let number = NEXT.with(|next| {
        let mut number = next.get();
        // Skip numbers something else on the page already put in the registry.
        while map.has(&JsValue::from_f64(number as f64)) {
            number += 1;
        }
        assert!(
            number <= MAX_SAFE_INTEGER,
            "the native view registry ran out of numbers a JavaScript Number holds exactly"
        );
        next.set(number + 1);
        number
    });
    map.set(&JsValue::from_f64(number as f64), element.as_ref());
    NativeHandle(number)
}

/// Takes the element registered under `handle` out of the page's registry. Detach the view
/// first: once the number is gone, attaching it again is rejected. Does nothing for
/// [`NativeHandle::NONE`], for the overlay's number, or for a number that is not
/// registered.
pub fn unregister_element(handle: NativeHandle) {
    if handle.0 < FIRST_HANDLE || handle.0 > MAX_SAFE_INTEGER {
        return;
    }
    registry().delete(&JsValue::from_f64(handle.0 as f64));
}

#[cfg(test)]
mod tests {
    use wasm_bindgen_test::wasm_bindgen_test;

    use super::*;

    wasm_bindgen_test::wasm_bindgen_test_configure!(run_in_browser);

    fn element() -> HtmlElement {
        web_sys::window()
            .and_then(|window| window.document())
            .and_then(|document| document.create_element("div").ok())
            .and_then(|element| element.dyn_into::<HtmlElement>().ok())
            .expect("a browser document makes a div")
    }

    #[wasm_bindgen_test]
    fn fr81_web_slot_register_element_puts_the_element_in_the_page_registry() {
        let div = element();
        let handle = register_element(&div);
        assert!(handle.0 >= 2, "1 is the overlay's and 0 is no view");
        let map = registry();
        let found = map.get(&JsValue::from_f64(handle.0 as f64));
        assert!(
            found.loose_eq(div.as_ref()),
            "the registry maps the number to the element"
        );
        let global = Reflect::get(&js_sys::global(), &JsValue::from_str(REGISTRY)).unwrap();
        assert!(
            global.is_instance_of::<Map>(),
            "the registry is a Map on globalThis"
        );
        unregister_element(handle);
    }

    #[wasm_bindgen_test]
    fn fr81_web_slot_register_element_skips_taken_numbers() {
        let map = registry();
        let taken = element();
        let first = register_element(&taken);
        // Something else on the page takes the next number.
        map.set(&JsValue::from_f64((first.0 + 1) as f64), taken.as_ref());
        let second = register_element(&element());
        assert_ne!(second.0, first.0 + 1);
        assert!(second.0 > first.0);
        map.delete(&JsValue::from_f64((first.0 + 1) as f64));
        unregister_element(first);
        unregister_element(second);
    }

    #[wasm_bindgen_test]
    fn fr81_web_slot_unregister_element_removes_only_that_number() {
        let a = register_element(&element());
        let b = register_element(&element());
        unregister_element(a);
        let map = registry();
        assert!(!map.has(&JsValue::from_f64(a.0 as f64)));
        assert!(map.has(&JsValue::from_f64(b.0 as f64)));
        unregister_element(b);
    }

    #[wasm_bindgen_test]
    fn fr81_web_slot_unregister_element_leaves_the_overlay_alone() {
        let map = registry();
        let overlay = element();
        let had = map.get(&JsValue::from_f64(1.0));
        map.set(&JsValue::from_f64(1.0), overlay.as_ref());
        unregister_element(OVERLAY_HANDLE);
        unregister_element(NativeHandle::NONE);
        assert!(map.has(&JsValue::from_f64(1.0)));
        if had.is_undefined() {
            map.delete(&JsValue::from_f64(1.0));
        } else {
            map.set(&JsValue::from_f64(1.0), &had);
        }
    }
}
