//! A web page in the window. Behind the `webview` feature.

use crate::runtime::composer::{EventCallback, OwnedAttr};
use crate::ui::{Modifier, Mods, emit_node, push_modifiers, widget_key};
use crate::web_view::{
    WebEvent, WebFocusDirection, WebNavigation, WebResourceRequest, WebViewHandle,
    WebViewUnavailable,
};
use compose_rust_macros::Composable;
use std::cell::{Cell, RefCell};
use std::hash::{Hash, Hasher};
use std::path::PathBuf;
use std::rc::Rc;

/// What a `WebView` shows: a page at a URL, or a document the application wrote.
#[derive(Clone, Debug, Eq, Hash, PartialEq)]
pub enum WebSource {
    Url(String),
    /// A document, with the address its relative links and its origin are read against.
    Html {
        html: String,
        base_url: Option<String>,
    },
}

impl WebSource {
    pub fn url(url: impl Into<String>) -> Self {
        Self::Url(url.into())
    }

    pub fn html(html: impl Into<String>) -> Self {
        Self::Html {
            html: html.into(),
            base_url: None,
        }
    }

    pub fn html_with_base(html: impl Into<String>, base_url: impl Into<String>) -> Self {
        Self::Html {
            html: html.into(),
            base_url: Some(base_url.into()),
        }
    }
}

impl From<&str> for WebSource {
    fn from(url: &str) -> Self {
        Self::url(url)
    }
}

impl From<String> for WebSource {
    fn from(url: String) -> Self {
        Self::Url(url)
    }
}

/// How a `WebView`'s view is made. Every field is read when the view is made, and a change
/// makes the view again, so the page loses its state; the Host says so once per node in a
/// debug build.
#[derive(Clone, Debug, Default, Eq, Hash, PartialEq)]
pub struct WebViewConfig {
    /// Whether the page's developer tools may open. A build without debug assertions sends
    /// false whatever this says.
    pub dev_tools: bool,
    /// The name of the profile that keeps cookies and storage. Web views with the same name
    /// share them; `None` is a profile that lasts as long as the view.
    pub profile: Option<String>,
    /// Scripts run at the start of every document, before the page's own.
    pub document_start_scripts: Vec<String>,
    /// Text added to the end of the user agent.
    pub user_agent_suffix: Option<String>,
    /// URL schemes the application answers itself, such as `app`. A request to one comes to
    /// `on_resource_requested`.
    pub schemes: Vec<String>,
    /// Origins that count as the application's own, beside the origin of the URL and the
    /// schemes: the page bridge is there, and navigation without a handler may go there.
    pub allowed_origins: Vec<String>,
    /// The one folder `file://` may open below. `None` blocks `file://`.
    pub file_root: Option<PathBuf>,
}

impl WebViewConfig {
    /// What the Renderer reads when it makes the view, for telling a change.
    fn create_key(&self) -> u64 {
        let mut hasher = std::collections::hash_map::DefaultHasher::new();
        (cfg!(debug_assertions) && self.dev_tools).hash(&mut hasher);
        self.profile.hash(&mut hasher);
        self.document_start_scripts.hash(&mut hasher);
        self.user_agent_suffix.hash(&mut hasher);
        self.schemes.hash(&mut hasher);
        self.allowed_origins.hash(&mut hasher);
        self.file_root.hash(&mut hasher);
        hasher.finish()
    }
}

fn string_list(items: &[String]) -> OwnedAttr {
    let mut bytes = Vec::new();
    crate::protocol::encode_string_list(items, &mut bytes);
    OwnedAttr::Bytes(bytes)
}

fn web_listener(
    name: &'static str,
    handler: impl FnMut(WebEvent) -> bool + 'static,
) -> (&'static str, EventCallback) {
    (name, EventCallback::Web(Rc::new(RefCell::new(handler))))
}

/// A web page in the node's rectangle, in the platform's own web view: WKWebView on macOS
/// and iOS, WebView2 on Windows, WebKitGTK on Linux, Android's WebView, and an `<iframe>`
/// on the web.
///
/// It is for web content the application did not write (a sign-in page, a plugin's page, a
/// document preview), not for building the application's own interface. The Renderer makes
/// the view and places it the way it places a `NativeView`: it follows the layout in the
/// same frame, is cut to what its ancestors and any menu, popover or dialog above it leave
/// showing, and takes keyboard focus in and back out with Tab.
///
/// `content` is the fallback: drawn until the view is ready, when no web view can be made
/// (`on_unavailable` says why, once), and after the page's content process has gone
/// (`on_process_gone`). With none, the rectangle is empty.
///
/// `source` is the page; a change loads the new one. `config` is read when the view is made
/// and a change makes it again. `visible` hides the view and keeps its page. `handle` asks
/// things of the page: see [`WebViewHandle`].
///
/// The handlers hear the page:
/// - `on_navigation_starting`: the main frame is about to go somewhere. Consume the event
///   to stop it. Without this handler only the application's own origins are allowed.
/// - `on_new_window_requested`: the page asked for a window. None opens; the URL and
///   whether the user asked are here, for the system browser for example.
/// - `on_load_finished`: a load ended, with its URL and whether it succeeded.
/// - `on_title_changed`, `on_message` (the JSON text the page sent with
///   `window.darkpyonix.postMessage`), `on_process_gone` (the reason).
/// - `on_resource_requested`: a request to one of `config.schemes`, with its responder.
///   `on_resource_cancelled` hears the page let go of one.
/// - `on_script_result`: the result of `handle.evaluate_javascript`, by its number.
/// - `on_focus_leaving`: Tab or Shift+Tab went past the end of the page.
/// - `on_focus_change`: the page took keyboard focus (`true`) or lost it.
/// - `on_unavailable`: no web view could be made.
#[Composable(widget)]
pub fn WebView<'a>(
    source: impl Into<WebSource>,
    modifier: Modifier,
    #[default(true)] visible: bool,
    #[default(None::<&::compose_rust::web_view::WebViewHandle>)] handle: impl Into<
        Option<&'a WebViewHandle>,
    >,
    #[default(::compose_rust::ui::WebViewConfig::default())] config: WebViewConfig,
    #[default(None::<fn(::compose_rust::web_view::WebNavigation)>)] on_navigation_starting: Option<
        impl FnMut(WebNavigation) + 'static,
    >,
    #[default(None::<fn(String, bool)>)] on_new_window_requested: Option<
        impl FnMut(String, bool) + 'static,
    >,
    #[default(None::<fn(String, bool)>)] on_load_finished: Option<
        impl FnMut(String, bool) + 'static,
    >,
    #[default(None::<fn(String)>)] on_title_changed: Option<impl FnMut(String) + 'static>,
    #[default(None::<fn(String)>)] on_message: Option<impl FnMut(String) + 'static>,
    #[default(None::<fn(::compose_rust::web_view::WebResourceRequest)>)]
    on_resource_requested: Option<impl FnMut(WebResourceRequest) + 'static>,
    #[default(None::<fn(u32)>)] on_resource_cancelled: Option<impl FnMut(u32) + 'static>,
    #[default(None::<fn(u32, ::std::result::Result<String, String>)>)] on_script_result: Option<
        impl FnMut(u32, Result<String, String>) + 'static,
    >,
    #[default(None::<fn(::compose_rust::web_view::WebFocusDirection)>)] on_focus_leaving: Option<
        impl FnMut(WebFocusDirection) + 'static,
    >,
    #[default(None::<fn(bool)>)] on_focus_change: Option<impl FnMut(bool) + 'static>,
    #[default(None::<fn(String)>)] on_process_gone: Option<impl FnMut(String) + 'static>,
    #[default(None::<fn(::compose_rust::web_view::WebViewUnavailable)>)] on_unavailable: Option<
        impl FnMut(WebViewUnavailable) + 'static,
    >,
    #[default(|| {})] content: impl FnOnce(),
) {
    let source = source.into();
    let target = handle.into().map(WebViewHandle::target);
    let create_key = config.create_key();
    // The listeners in property tag order, then the focus listener the place shares with
    // a `NativeView`.
    let mut listeners = Vec::new();
    if let Some(mut handler) = on_navigation_starting {
        listeners.push(web_listener("onwebnavigationstarting", move |event| {
            let WebEvent::Navigation(navigation) = event else {
                return false;
            };
            handler(navigation.clone());
            navigation.consumed()
        }));
    }
    if let Some(mut handler) = on_new_window_requested {
        listeners.push(web_listener("onwebnewwindowrequested", move |event| {
            if let WebEvent::NewWindow {
                url,
                user_initiated,
            } = event
            {
                handler(url, user_initiated);
            }
            false
        }));
    }
    if let Some(mut handler) = on_load_finished {
        listeners.push(web_listener("onwebloadfinished", move |event| {
            if let WebEvent::LoadFinished { url, success } = event {
                handler(url, success);
            }
            false
        }));
    }
    if let Some(mut handler) = on_title_changed {
        listeners.push(web_listener("onwebtitlechanged", move |event| {
            if let WebEvent::Title(title) = event {
                handler(title);
            }
            false
        }));
    }
    if let Some(mut handler) = on_message {
        listeners.push(web_listener("onwebmessage", move |event| {
            if let WebEvent::Message(json) = event {
                handler(json);
            }
            false
        }));
    }
    let answers_requests = on_resource_requested.is_some();
    if let Some(mut handler) = on_resource_requested {
        listeners.push(web_listener("onwebresourcerequested", move |event| {
            if let WebEvent::Resource(request) = event {
                handler(request);
            }
            false
        }));
    }
    // Heard whenever requests are answered, so the Host knows which requests the page let
    // go of and drops their answers, with or without the application listening.
    if answers_requests || on_resource_cancelled.is_some() {
        let mut handler = on_resource_cancelled;
        listeners.push(web_listener("onwebresourcecancelled", move |event| {
            if let (WebEvent::Cancelled(request), Some(handler)) = (event, handler.as_mut()) {
                handler(request);
            }
            false
        }));
    }
    if let Some(mut handler) = on_script_result {
        listeners.push(web_listener("onwebscriptresult", move |event| {
            if let WebEvent::ScriptResult(request, result) = event {
                handler(request, result);
            }
            false
        }));
    }
    if let Some(mut handler) = on_focus_leaving {
        listeners.push(web_listener("onwebfocusleaving", move |event| {
            if let WebEvent::FocusLeaving(direction) = event {
                handler(direction);
            }
            false
        }));
    }
    if let Some(mut handler) = on_process_gone {
        listeners.push(web_listener("onwebprocessgone", move |event| {
            if let WebEvent::ProcessGone(reason) = event {
                handler(reason);
            }
            false
        }));
    }
    if let Some(mut handler) = on_unavailable {
        listeners.push(web_listener("onwebviewunavailable", move |event| {
            if let WebEvent::Unavailable(unavailable) = event {
                handler(unavailable);
            }
            false
        }));
    }
    if let Some(mut handler) = on_focus_change {
        listeners.push((
            "onnativeviewfocus",
            EventCallback::Value(Rc::new(RefCell::new(move |value: f64| {
                handler(value != 0.0)
            }))),
        ));
    }
    let _group = crate::runtime::group_guard(widget_key("compose_rust::ui::WebView"));
    // The node and the create-only properties last written for it, and whether the
    // warning about a change to them has been given.
    let sent: Rc<Cell<(u32, u64)>> = crate::runtime::remember(|| Rc::new(Cell::new((0, 0))));
    // The handle learns when the widget leaves, so a call made between Host calls, with no
    // composer to ask, still does nothing for a widget that is gone.
    if let Some(target) = &target {
        let left = Rc::clone(target);
        crate::runtime::disposable_effect(Rc::as_ptr(target) as usize, move || {
            crate::runtime::on_dispose(move || left.placed.set(false))
        });
    }
    emit_node(
        crate::schema::WidgetKind::WebView,
        |attrs| {
            push_modifiers(&modifier, Mods::Standard, attrs);
            if !visible {
                attrs.push(("native_visible", OwnedAttr::Bool(false)));
            }
            match &source {
                WebSource::Url(url) => attrs.push(("web_url", OwnedAttr::Text(url.clone()))),
                WebSource::Html { html, base_url } => {
                    attrs.push(("web_html", OwnedAttr::Text(html.clone())));
                    if let Some(base_url) = base_url {
                        attrs.push(("web_base_url", OwnedAttr::Text(base_url.clone())));
                    }
                }
            }
            // The Renderer cannot see the Rust profile, so the Host decides: a release
            // build never opens the page's developer tools.
            if cfg!(debug_assertions) && config.dev_tools {
                attrs.push(("web_dev_tools", OwnedAttr::Bool(true)));
            }
            if let Some(profile) = config.profile.as_ref().filter(|name| !name.is_empty()) {
                attrs.push(("web_profile", OwnedAttr::Text(profile.clone())));
            }
            if !config.document_start_scripts.is_empty() {
                attrs.push((
                    "web_document_start_scripts",
                    string_list(&config.document_start_scripts),
                ));
            }
            if let Some(suffix) = &config.user_agent_suffix {
                attrs.push(("web_user_agent_suffix", OwnedAttr::Text(suffix.clone())));
            }
            if !config.schemes.is_empty() {
                attrs.push(("web_schemes", string_list(&config.schemes)));
            }
            if !config.allowed_origins.is_empty() {
                attrs.push(("web_allowed_origins", string_list(&config.allowed_origins)));
            }
            if let Some(root) = &config.file_root {
                attrs.push((
                    "web_file_root",
                    OwnedAttr::Text(root.to_string_lossy().into_owned()),
                ));
            }
        },
        listeners,
        || {
            let node = crate::runtime::with_composer(|composer| {
                composer.node_stack.last().map(|context| context.parent)
            })
            .flatten();
            if let Some(node) = node {
                if let Some(target) = &target {
                    target.node.set(node);
                    target.placed.set(true);
                }
                let (sent_node, sent_key) = sent.get();
                if sent_node == node && sent_key != create_key {
                    crate::web_view::note_create_only_change(node);
                }
                sent.set((node, create_key));
            }
            content();
        },
    );
}
