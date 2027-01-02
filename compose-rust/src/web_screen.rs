//! A web page in a screen of its own, in a process of its own (Android).
//!
//! A `WebView` node puts a page inside the application's window, which loads the system's
//! web view library into the application's process. Some applications cannot have that: a
//! launcher that opens an editor in a page must keep running, and stay small, whatever the
//! page does. [`open_web_screen`] shows the page in a second Activity that Android runs in the
//! application's `:web` process. The application's own process never loads the web view, and a
//! page that takes its process down takes nothing else with it.
//!
//! ```ignore
//! use compose_rust::android::{WebScreen, WebScreenClosed, open_web_screen};
//!
//! let screen = open_web_screen(WebScreen::new("http://127.0.0.1:8080/").title("Editor"))?;
//! screen.on_closed(|why| match why {
//!     WebScreenClosed::Back | WebScreenClosed::Closed => {}
//!     WebScreenClosed::ProcessGone => show_message("The editor stopped."),
//! });
//! ```
//!
//! A page that tries to leave its origins, or asks for a new window, stays as it is, and
//! [`on_blocked`](WebScreenHandle::on_blocked) says where it wanted to go.
//!
//! Nothing but opening, closing, the end and those addresses crosses between the two processes.
//! What the page and the application have to say to each other goes through the server the page
//! came from.
//!
//! Everything here is called on the UI thread: from a component, an event handler or a task of
//! the UI scope.

use crate::runtime::callback_context::Captured;
use crate::schema::{
    WEB_SCREEN_CLOSED_BACK, WEB_SCREEN_CLOSED_PROCESS_GONE, WEB_SCREEN_NO_ACTIVITY,
    WEB_SCREEN_OFF_UI_THREAD, WEB_SCREEN_OPENED,
};
use std::cell::{Cell, RefCell};
use std::fmt;
use std::marker::PhantomData;
use std::rc::Rc;

#[cfg(target_os = "android")]
use crate::web_screen_jni as platform;
#[cfg(not(target_os = "android"))]
use tests::platform;

/// What a web screen shows and where its page may go.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct WebScreen {
    url: String,
    allowed_origins: Vec<String>,
    frame_origins: Vec<String>,
    loopback_only: bool,
    title: String,
}

impl WebScreen {
    /// A screen showing `url`, which is `http` or `https`.
    ///
    /// The page may move within the origin of `url` and nowhere else, and `url` has to be on
    /// this device: see [`allow_origin`](Self::allow_origin) and
    /// [`loopback_only`](Self::loopback_only).
    pub fn new(url: impl Into<String>) -> Self {
        Self {
            url: url.into(),
            allowed_origins: Vec::new(),
            frame_origins: Vec::new(),
            loopback_only: true,
            title: String::new(),
        }
    }

    /// Lets the page move to `origin` (`https://example.com`, `http://127.0.0.1:9000`) as well
    /// as to the origin of its own address.
    ///
    /// While the screen is loopback only, an origin that is not on this device stays closed
    /// even when it is named here.
    pub fn allow_origin(mut self, origin: impl Into<String>) -> Self {
        self.allowed_origins.push(origin.into());
        self
    }

    /// Lets a frame inside the page be at `origin` as well, and nothing else: the page itself
    /// does not move there, and sends no form there. Without this a frame is held to the
    /// origins of the page.
    ///
    /// Takes one origin (`https://example.com`), every host below one
    /// (`https://*.example.com`, which leaves out `example.com` itself), or every port of this
    /// device (`http://127.0.0.1:*`, `http://localhost:*`). Anything else is refused when the
    /// screen opens, with [`WebScreenError::OriginNotAllowed`]: an `http` origin that is not on
    /// this device, and a name many owners share, such as `https://*.com` and
    /// `https://*.co.uk`. A name its owner gives out to others, as a hosting service does, is
    /// not known from its looks: name one below it instead.
    ///
    /// A frame named here opens while the screen is loopback only, too. What is in it is held
    /// to the same rules: its own frames are at its own origin or at one that is allowed.
    pub fn allow_frame_origin(mut self, origin: impl Into<String>) -> Self {
        self.frame_origins.push(origin.into());
        self
    }

    /// Whether only addresses on this device are allowed: `127.0.0.1`, `[::1]` and
    /// `localhost`. True unless it is turned off here.
    pub fn loopback_only(mut self, only: bool) -> Self {
        self.loopback_only = only;
        self
    }

    /// The name the list of recent applications shows while the screen is in front.
    pub fn title(mut self, title: impl Into<String>) -> Self {
        self.title = title.into();
        self
    }

    /// Every origin the page may be at, its own first.
    fn origins(&self) -> Result<Vec<String>, WebScreenError> {
        let own = Origin::of(&self.url)
            .ok_or_else(|| WebScreenError::InvalidAddress(self.url.clone()))?;
        if self.loopback_only && !own.loopback {
            return Err(WebScreenError::OriginNotAllowed(own.text));
        }
        let mut origins = vec![own.text];
        for named in &self.allowed_origins {
            let origin =
                Origin::of(named).ok_or_else(|| WebScreenError::InvalidAddress(named.clone()))?;
            if !origins.contains(&origin.text) {
                origins.push(origin.text);
            }
        }
        Ok(origins)
    }

    /// What frames may be at besides, each in the form a content security policy has for it.
    fn frames(&self) -> Result<Vec<String>, WebScreenError> {
        let mut frames = Vec::new();
        for named in &self.frame_origins {
            let frame = frame_origin(named)
                .ok_or_else(|| WebScreenError::OriginNotAllowed(named.clone()))?;
            if !frames.contains(&frame) {
                frames.push(frame);
            }
        }
        Ok(frames)
    }
}

/// Why a web screen did not open.
#[derive(Clone, Debug, PartialEq, Eq)]
#[non_exhaustive]
pub enum WebScreenError {
    /// The address, or an origin named beside it, is not an `http` or `https` address this can
    /// read. Holds what was given.
    InvalidAddress(String),
    /// The screen is loopback only and its address is not on this device, or a frame was
    /// allowed in a form that is not taken. Holds the origin.
    OriginNotAllowed(String),
    /// No Activity of the application is there to open it from: the application has none on
    /// screen or in the background.
    NoActivity,
    /// Called from a thread other than the UI thread.
    OffUiThread,
    /// The system refused to start the screen. The log says why.
    Refused,
}

impl fmt::Display for WebScreenError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::InvalidAddress(given) => {
                write!(f, "`{given}` is not an http or https address")
            }
            Self::OriginNotAllowed(origin) => write!(
                f,
                "{origin} is not allowed: a page is at 127.0.0.1, [::1] or localhost unless \
                 loopback_only(false) is set, and a frame at an https origin, at \
                 https://*.example.com or at http://127.0.0.1:*"
            ),
            Self::NoActivity => {
                f.write_str("the application has no Activity to open the web screen from")
            }
            Self::OffUiThread => {
                f.write_str("a web screen is opened from the UI thread, and this is another one")
            }
            Self::Refused => f.write_str("Android did not start the web screen; the log says why"),
        }
    }
}

impl std::error::Error for WebScreenError {}

/// How a web screen ended.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum WebScreenClosed {
    /// The user went back past the page's first entry.
    Back,
    /// The application closed it, or the Activity it was opened from ended.
    Closed,
    /// The process that held the page ended, or the page's renderer in it did.
    ProcessGone,
}

impl WebScreenClosed {
    /// The reason the platform reports as `code`. A code this does not know can only come from
    /// a mismatched build, and the screen is gone all the same.
    fn from_code(code: i32) -> Self {
        match code {
            WEB_SCREEN_CLOSED_BACK => Self::Back,
            WEB_SCREEN_CLOSED_PROCESS_GONE => Self::ProcessGone,
            _ => Self::Closed,
        }
    }
}

/// Something the page of a web screen asked for and did not get.
#[derive(Clone, Debug, PartialEq, Eq)]
#[non_exhaustive]
pub struct WebScreenBlocked {
    /// The whole address, as the page gave it. It can be of any scheme, `mailto:` for one.
    pub url: String,
    /// Whether it was to open in a window of its own, which a web screen never does, whatever
    /// the address. False for a page that tried to leave its origins.
    pub new_window: bool,
    /// Whether the user's own press asked for it, and not a script by itself.
    pub by_user: bool,
}

/// The most that wait for one frame. A script can ask faster than frames come.
const MOST_BLOCKED: usize = 16;

/// An open web screen.
///
/// Dropping it does not close the screen, which stays until the user or the application
/// closes it. Two handles are equal when they are the same screen.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct WebScreenHandle {
    id: u64,
    /// The screen's state lives on the UI thread, so the handle stays there too.
    ui_thread: PhantomData<Rc<()>>,
}

impl WebScreenHandle {
    fn new(id: u64) -> Self {
        Self {
            id,
            ui_thread: PhantomData,
        }
    }

    /// Closes the screen. Does nothing when it is closed already.
    pub fn close(&self) {
        if self.is_open() {
            platform::close();
        }
    }

    /// Whether the screen is still open.
    pub fn is_open(&self) -> bool {
        CURRENT.with_borrow(|current| current.as_ref().is_some_and(|open| open.id == self.id))
    }

    /// Calls `handler` once, when the screen has closed, with how.
    ///
    /// Every handler given to one screen is called. One given after the screen closed is not:
    /// ask [`is_open`](Self::is_open) first when that can happen.
    pub fn on_closed(&self, handler: impl FnMut(WebScreenClosed) + 'static) {
        // Captured before the state is borrowed: a capture may do anything.
        let context = Captured::here();
        CURRENT.with_borrow_mut(|current| {
            if let Some(open) = current.as_mut().filter(|open| open.id == self.id) {
                open.handlers.push((context, Box::new(handler)));
            }
        });
    }

    /// Calls `handler` each time the page tried to leave its origins, or asked for a new
    /// window, and was stopped. An application that opens such links elsewhere, in the system's
    /// browser for one, does it here. Nothing is opened otherwise.
    ///
    /// The address is the page's word. A script can ask as well as the user, so look at
    /// [`by_user`](WebScreenBlocked::by_user) and at the address before opening it.
    ///
    /// A frame inside the page and a form that is sent are stopped too, and are not reported.
    /// Neither is an address of more than 65,536 characters, nor what comes after the
    /// sixteenth in one frame. Every handler given to one screen is called.
    pub fn on_blocked(&self, handler: impl FnMut(&WebScreenBlocked) + 'static) {
        let context = Captured::here();
        CURRENT.with_borrow_mut(|current| {
            if let Some(open) = current.as_mut().filter(|open| open.id == self.id) {
                open.blocked_handlers.push((context, Box::new(handler)));
            }
        });
    }
}

type Handler = (Captured, Box<dyn FnMut(WebScreenClosed)>);
type BlockedHandler = (Captured, Box<dyn FnMut(&WebScreenBlocked)>);

struct Open {
    id: u64,
    handlers: Vec<Handler>,
    blocked_handlers: Vec<BlockedHandler>,
    /// What was blocked, until the next frame calls the handlers.
    blocked: Vec<WebScreenBlocked>,
}

thread_local! {
    static CURRENT: RefCell<Option<Open>> = const { RefCell::new(None) };
    /// Screens that ended, until the next frame calls their handlers.
    static ENDED: RefCell<Vec<(Open, WebScreenClosed)>> = const { RefCell::new(Vec::new()) };
    static NEXT_ID: Cell<u64> = const { Cell::new(1) };
}

/// Shows `screen` in an Activity of its own, in the application's `:web` process.
///
/// One web screen is open at a time. While one is, this brings it to the front and returns its
/// handle, and the page stays where it is.
pub fn open_web_screen(screen: WebScreen) -> Result<WebScreenHandle, WebScreenError> {
    let origins = screen.origins()?;
    let frames = screen.frames()?;
    // The platform keeps one screen as well, so an open one is brought forward by the same call.
    match platform::open(
        &screen.url,
        &origins.join("\n"),
        &frames.join("\n"),
        screen.loopback_only,
        &screen.title,
    ) {
        WEB_SCREEN_OPENED => {}
        WEB_SCREEN_NO_ACTIVITY => return Err(WebScreenError::NoActivity),
        WEB_SCREEN_OFF_UI_THREAD => return Err(WebScreenError::OffUiThread),
        _ => return Err(WebScreenError::Refused),
    }
    let id = CURRENT.with_borrow_mut(|current| {
        current
            .get_or_insert_with(|| Open {
                id: NEXT_ID.with(|next| next.replace(next.get() + 1)),
                handlers: Vec::new(),
                blocked_handlers: Vec::new(),
                blocked: Vec::new(),
            })
            .id
    });
    Ok(WebScreenHandle::new(id))
}

/// The platform's report that the open screen ended, on the UI thread.
///
/// It may arrive inside a Host call (the application closed the screen from a handler) or
/// outside one, so the handlers wait for the frame this asks for.
pub(crate) fn closed(code: i32) {
    let Some(open) = CURRENT.with_borrow_mut(Option::take) else {
        return;
    };
    ENDED.with_borrow_mut(|ended| ended.push((open, WebScreenClosed::from_code(code))));
    // The screen covers the application, so the application may be stopped while it closes.
    // This asks for a frame then too.
    crate::boundary::request_frame_for_notifications();
}

/// The platform's report that the open screen stopped its page, on the UI thread. The handlers
/// wait for a frame, as they do when the screen ends.
pub(crate) fn blocked(url: String, new_window: bool, by_user: bool) {
    let waits = CURRENT.with_borrow_mut(|current| {
        let Some(open) = current
            .as_mut()
            .filter(|open| !open.blocked_handlers.is_empty() && open.blocked.len() < MOST_BLOCKED)
        else {
            return false;
        };
        open.blocked.push(WebScreenBlocked {
            url,
            new_window,
            by_user,
        });
        true
    });
    if waits {
        crate::boundary::request_frame_for_notifications();
    }
}

/// Whether a screen has something to tell that its handlers have not been told.
pub(crate) fn has_news() -> bool {
    ENDED.with_borrow(|ended| !ended.is_empty())
        || CURRENT.with_borrow(|current| {
            current
                .as_ref()
                .is_some_and(|open| !open.blocked.is_empty())
        })
}

/// Calls the handlers of every screen with something to tell.
pub(crate) fn deliver_news() {
    deliver_ended();
    deliver_blocked();
}

fn call_blocked(handlers: &mut [BlockedHandler], blocked: &[WebScreenBlocked]) {
    for what in blocked {
        for (context, handler) in handlers.iter_mut() {
            context.run(&mut || handler(what));
        }
    }
}

fn deliver_blocked() {
    // Taken out while they run: a handler may close the screen or add another handler.
    let Some((id, mut handlers, blocked)) = CURRENT.with_borrow_mut(|current| {
        let open = current.as_mut().filter(|open| !open.blocked.is_empty())?;
        Some((
            open.id,
            std::mem::take(&mut open.blocked_handlers),
            std::mem::take(&mut open.blocked),
        ))
    }) else {
        return;
    };
    call_blocked(&mut handlers, &blocked);
    CURRENT.with_borrow_mut(|current| {
        if let Some(open) = current.as_mut().filter(|open| open.id == id) {
            handlers.append(&mut open.blocked_handlers);
            open.blocked_handlers = handlers;
        }
    });
}

/// Calls the handlers of every screen that ended, each once, after what it blocked before that.
fn deliver_ended() {
    // Taken out first: a handler may open the next screen or close it.
    for (mut open, why) in ENDED.take() {
        call_blocked(&mut open.blocked_handlers, &open.blocked);
        for (context, handler) in &mut open.handlers {
            context.run(&mut || handler(why));
        }
    }
}

/// The origin of an address: its scheme, host and port, as a browser compares them.
#[derive(Debug, PartialEq, Eq)]
struct Origin {
    text: String,
    loopback: bool,
}

impl Origin {
    /// Reads the origin of an `http` or `https` address, or `None` when it is not one.
    ///
    /// Strict where browsers are forgiving. A browser reads `\` as `/`, drops tabs and line
    /// breaks, and takes what is before an `@` for a user name, so an address with any of them
    /// may lead somewhere other than where it seems to. None of them is accepted.
    fn of(address: &str) -> Option<Self> {
        if address
            .chars()
            .any(|c| c == '\\' || c.is_whitespace() || c.is_control())
        {
            return None;
        }
        let (scheme, rest) = address.split_once("://")?;
        let scheme = scheme.to_ascii_lowercase();
        let default_port = match scheme.as_str() {
            "http" => 80,
            "https" => 443,
            _ => return None,
        };
        let authority = rest.split(['/', '?', '#']).next()?;
        if authority.contains('@') {
            return None;
        }
        // An IPv6 address keeps its brackets, and the colons inside them are not the port's.
        let host_end = match authority.strip_prefix('[') {
            Some(inside) => inside.find(']')? + 2,
            None => authority.find(':').unwrap_or(authority.len()),
        };
        let (host, port) = authority.split_at(host_end);
        if host.is_empty() {
            return None;
        }
        let port = match port.strip_prefix(':') {
            Some("") => default_port,
            Some(digits) if digits.bytes().all(|b| b.is_ascii_digit()) => {
                digits.parse::<u16>().ok()?
            }
            Some(_) => return None,
            None if port.is_empty() => default_port,
            None => return None,
        };
        let host = host.to_ascii_lowercase();
        let loopback = matches!(host.as_str(), "127.0.0.1" | "[::1]" | "localhost");
        let text = if port == default_port {
            format!("{scheme}://{host}")
        } else {
            format!("{scheme}://{host}:{port}")
        };
        Some(Self { text, loopback })
    }
}

/// Reads what [`WebScreen::allow_frame_origin`] was given, or `None` when it is not one of its
/// forms.
///
/// What comes out goes into the page's content security policy, so the host is letters, digits,
/// dots and hyphens and nothing else.
fn frame_origin(named: &str) -> Option<String> {
    if let Some(base) = named.strip_suffix(":*") {
        let origin = Origin::of(base)?;
        // Nothing but the scheme and the host: a port or a path there is a mistake.
        let host = base.split_once("://")?.1;
        let plain = origin.loopback && !host.contains([':', '/', '?', '#']);
        return plain.then(|| format!("{}:*", origin.text));
    }
    let Some((scheme, below)) = named.split_once("://*.") else {
        let origin = Origin::of(named)?;
        let known = host_labels(&origin.text).is_some();
        return (known && (origin.loopback || origin.text.starts_with("https://")))
            .then_some(origin.text);
    };
    if !scheme.eq_ignore_ascii_case("https") {
        return None;
    }
    let origin = Origin::of(&format!("https://{below}"))?;
    let labels = host_labels(&origin.text)?;
    if labels.len() < 2 || shared_name(&labels) {
        return None;
    }
    Some(origin.text.replacen("://", "://*.", 1))
}

/// The parts of the host of an origin, or `None` when it is not a host name or an IPv4 address.
fn host_labels(origin: &str) -> Option<Vec<&str>> {
    let authority = origin.split_once("://")?.1;
    let host = authority.split(':').next()?;
    let labels: Vec<&str> = host.split('.').collect();
    labels
        .iter()
        .all(|label| {
            !label.is_empty()
                && !label.starts_with('-')
                && !label.ends_with('-')
                && label
                    .bytes()
                    .all(|b| b.is_ascii_alphanumeric() || b == b'-')
        })
        .then_some(labels)
}

/// Whether a name is one under which a country's registry gives names to anybody, such as
/// `co.uk` and `or.kr`, or is no name at all but the end of an address (`0.0.1`).
fn shared_name(labels: &[&str]) -> bool {
    const SECOND: [&str; 17] = [
        "ac", "co", "com", "edu", "go", "gob", "gov", "gub", "mil", "ne", "net", "nom", "or",
        "org", "re", "sch", "web",
    ];
    let last = labels[labels.len() - 1];
    last.bytes().all(|b| b.is_ascii_digit())
        || (labels.len() == 2 && last.len() == 2 && SECOND.contains(&labels[0]))
}

#[cfg(test)]
pub(crate) mod tests {
    use super::*;
    use crate::schema::{WEB_SCREEN_CLOSED_BY_APPLICATION, WEB_SCREEN_REFUSED};

    /// The Android side, as these tests drive it.
    pub(crate) mod platform {
        use std::cell::{Cell, RefCell};

        thread_local! {
            pub(crate) static ANSWER: Cell<i32> = const { Cell::new(super::WEB_SCREEN_OPENED) };
            pub(crate) static CALLS: RefCell<Vec<String>> = const { RefCell::new(Vec::new()) };
        }

        pub(crate) fn open(
            url: &str,
            origins: &str,
            frames: &str,
            loopback_only: bool,
            title: &str,
        ) -> i32 {
            CALLS.with_borrow_mut(|calls| {
                calls.push(format!(
                    "open {url} [{origins}] [{frames}] {loopback_only} {title}"
                ))
            });
            ANSWER.get()
        }

        pub(crate) fn close() {
            CALLS.with_borrow_mut(|calls| calls.push("close".to_owned()));
            // Android's side reports the end before this returns.
            super::closed(super::WEB_SCREEN_CLOSED_BY_APPLICATION);
        }
    }

    fn calls() -> Vec<String> {
        platform::CALLS.take()
    }

    fn origin(address: &str) -> Option<String> {
        Origin::of(address).map(|origin| origin.text)
    }

    /// Records what the handler of `screen` hears.
    fn listen(screen: &WebScreenHandle) -> Rc<RefCell<Vec<WebScreenClosed>>> {
        let heard = Rc::new(RefCell::new(Vec::new()));
        let sink = heard.clone();
        screen.on_closed(move |why| sink.borrow_mut().push(why));
        heard
    }

    #[test]
    fn fr92_a_web_screen_address_off_this_device_is_refused() {
        for address in [
            "https://example.com/",
            "http://127.0.0.1.example.com/",
            "http://localhost.example.com:8080/",
            "http://10.0.2.2:8080/",
            "http://[::2]/",
        ] {
            assert!(
                matches!(
                    open_web_screen(WebScreen::new(address)),
                    Err(WebScreenError::OriginNotAllowed(_))
                ),
                "{address}"
            );
        }
        assert_eq!(calls(), Vec::<String>::new(), "nothing was started");
        assert!(
            open_web_screen(WebScreen::new("https://example.com/a").loopback_only(false)).is_ok()
        );
        assert_eq!(
            calls(),
            ["open https://example.com/a [https://example.com] false "]
        );
        closed(WEB_SCREEN_CLOSED_BACK);
        deliver_news();
    }

    #[test]
    fn fr92_a_web_screen_address_a_browser_reads_differently_is_refused() {
        for address in [
            "http://127.0.0.1@example.com/",
            "http://127.0.0.1\\@example.com/",
            "http://127.0.0.1\t.example.com/",
            "http://127.0.0.1:80x/",
            "http://127.0.0.1:99999/",
            "http://[::1/",
            "http://[::1]x/",
            "http://",
            "file:///sdcard/page.html",
            "javascript:alert(1)",
            "127.0.0.1:8080",
        ] {
            assert_eq!(
                open_web_screen(WebScreen::new(address)),
                Err(WebScreenError::InvalidAddress(address.to_owned()))
            );
        }
        assert_eq!(calls(), Vec::<String>::new(), "nothing was started");
    }

    #[test]
    fn fr92_a_web_screen_origin_is_scheme_host_and_port() {
        assert_eq!(
            origin("HTTP://LocalHost:80/a?b#c").as_deref(),
            Some("http://localhost")
        );
        assert_eq!(
            origin("https://127.0.0.1:/x").as_deref(),
            Some("https://127.0.0.1")
        );
        assert_eq!(
            origin("http://[::1]:8080?q=http://x").as_deref(),
            Some("http://[::1]:8080")
        );
    }

    #[test]
    fn fr92_a_web_screen_takes_its_own_origin_and_the_ones_named() {
        let screen = WebScreen::new("http://127.0.0.1:8080/ide")
            .allow_origin("http://127.0.0.1:9000/")
            .allow_origin("http://127.0.0.1:8080")
            .title("Editor");
        assert!(open_web_screen(screen).is_ok());
        assert_eq!(
            calls(),
            [
                "open http://127.0.0.1:8080/ide [http://127.0.0.1:8080\nhttp://127.0.0.1:9000] [] true Editor"
            ]
        );
        closed(WEB_SCREEN_CLOSED_BACK);
        deliver_news();
    }

    #[test]
    fn fr92_a_web_screen_takes_origins_for_frames_alone() {
        let screen = WebScreen::new("http://127.0.0.1:8080/")
            .allow_frame_origin("https://*.VSCode-cdn.net")
            .allow_frame_origin("https://example.com/")
            .allow_frame_origin("http://127.0.0.1:*")
            .allow_frame_origin("http://localhost:9000")
            .allow_frame_origin("https://*.a.example.com:8443")
            .allow_frame_origin("https://example.com");
        assert!(open_web_screen(screen).is_ok());
        assert_eq!(
            calls(),
            [
                "open http://127.0.0.1:8080/ [http://127.0.0.1:8080] [https://*.vscode-cdn.net\n\
              https://example.com\nhttp://127.0.0.1:*\nhttp://localhost:9000\n\
              https://*.a.example.com:8443] true "
            ]
        );
        closed(WEB_SCREEN_CLOSED_BACK);
        deliver_news();
    }

    #[test]
    fn fr92_a_web_screen_refuses_wide_origins_for_frames() {
        for named in [
            "*",
            "https://*",
            "https://*.",
            "https://*.com",
            "https://*.com.",
            "https://*.co.uk",
            "https://*.or.kr",
            "https://*.0.0.1",
            "https://*.*.example.com",
            "https://a.*.example.com",
            "https://a*.example.com",
            "https://*example.com",
            "https://*.example.com:*",
            "https://example.com:*",
            "http://*.example.com",
            "http://example.com",
            "http://127.0.0.1:80:*",
            "http://127.0.0.1:9000:*",
            "http://127.0.0.1/:*",
            "http://[::1]:*",
            "http://[::1]:9000",
            "https://*.example.com; script-src *",
            "https://a;b.example.com",
            "https://a\"b.example.com",
            "https://-a.example.com",
            "https://me@example.com",
            "data:",
            "",
        ] {
            assert_eq!(
                open_web_screen(WebScreen::new("http://localhost/").allow_frame_origin(named)),
                Err(WebScreenError::OriginNotAllowed(named.to_owned()))
            );
        }
        assert_eq!(calls(), Vec::<String>::new(), "nothing was started");
    }

    #[test]
    fn fr92_a_second_web_screen_open_returns_the_open_one() {
        let first = open_web_screen(WebScreen::new("http://127.0.0.1:1/")).unwrap();
        let second = open_web_screen(WebScreen::new("http://127.0.0.1:2/")).unwrap();
        assert_eq!(first, second);
        first.close();
        assert!(!second.is_open());
        let third = open_web_screen(WebScreen::new("http://127.0.0.1:1/")).unwrap();
        assert_ne!(
            first, third,
            "a closed screen's handle is not the next one's"
        );
        first.close();
        assert!(
            third.is_open(),
            "an old handle does not close the next screen"
        );
        third.close();
        deliver_news();
    }

    #[test]
    fn fr92_a_web_screen_reports_how_it_closed_once() {
        for (code, why) in [
            (WEB_SCREEN_CLOSED_BACK, WebScreenClosed::Back),
            (WEB_SCREEN_CLOSED_BY_APPLICATION, WebScreenClosed::Closed),
            (WEB_SCREEN_CLOSED_PROCESS_GONE, WebScreenClosed::ProcessGone),
        ] {
            let screen = open_web_screen(WebScreen::new("http://localhost/")).unwrap();
            let heard = listen(&screen);
            let also = listen(&screen);
            closed(code);
            closed(code);
            assert!(heard.borrow().is_empty(), "the handlers wait for the frame");
            assert!(has_news());
            deliver_news();
            deliver_news();
            assert_eq!(*heard.borrow(), [why]);
            assert_eq!(*also.borrow(), [why]);
            assert!(!has_news());
        }
    }

    #[test]
    fn fr92_closing_a_web_screen_that_ended_does_nothing() {
        for (code, why) in [
            (WEB_SCREEN_CLOSED_PROCESS_GONE, WebScreenClosed::ProcessGone),
            (WEB_SCREEN_CLOSED_BACK, WebScreenClosed::Back),
        ] {
            let screen = open_web_screen(WebScreen::new("http://localhost/")).unwrap();
            let heard = listen(&screen);
            closed(code);
            calls();
            // Before its handlers have run, and after.
            screen.close();
            deliver_news();
            screen.close();
            deliver_news();
            assert_eq!(calls(), Vec::<String>::new(), "the platform is not asked");
            assert_eq!(*heard.borrow(), [why]);
        }
    }

    #[test]
    fn fr92_a_web_screen_reports_what_it_blocked() {
        let screen = open_web_screen(WebScreen::new("http://localhost/")).unwrap();
        blocked("https://example.com/unheard".to_owned(), false, true);
        assert!(!has_news(), "nobody asked");

        let heard = Rc::new(RefCell::new(Vec::new()));
        let sink = heard.clone();
        screen.on_blocked(move |what| sink.borrow_mut().push(format!("{what:?}")));
        let sink = heard.clone();
        screen.on_closed(move |why| sink.borrow_mut().push(format!("{why:?}")));
        let line = |url: &str, new_window: bool, by_user: bool| {
            format!(
                "WebScreenBlocked {{ url: {url:?}, new_window: {new_window}, by_user: {by_user} }}"
            )
        };

        blocked("https://example.com/a".to_owned(), false, true);
        blocked("mailto:a@example.com".to_owned(), true, false);
        assert!(heard.borrow().is_empty(), "the handlers wait for the frame");
        assert!(has_news());
        deliver_news();
        deliver_news();
        assert_eq!(
            heard.take(),
            [
                line("https://example.com/a", false, true),
                line("mailto:a@example.com", true, false)
            ]
        );

        for _ in 0..MOST_BLOCKED + 5 {
            blocked("https://example.com/loop".to_owned(), false, false);
        }
        deliver_news();
        assert_eq!(heard.take().len(), MOST_BLOCKED);

        // What came before the end is told before it.
        blocked("https://example.com/b".to_owned(), false, true);
        closed(WEB_SCREEN_CLOSED_BACK);
        blocked("https://example.com/late".to_owned(), false, true);
        deliver_news();
        assert_eq!(
            heard.take(),
            [
                line("https://example.com/b", false, true),
                "Back".to_owned()
            ]
        );
        assert!(!has_news());
    }

    #[test]
    fn fr92_a_web_screen_may_be_closed_for_what_it_blocked() {
        let screen = open_web_screen(WebScreen::new("http://localhost/")).unwrap();
        let heard = listen(&screen);
        let handle = screen.clone();
        screen.on_blocked(move |_| handle.close());
        blocked("https://example.com/".to_owned(), false, true);
        deliver_news();
        assert!(!screen.is_open());
        deliver_news();
        assert_eq!(*heard.borrow(), [WebScreenClosed::Closed]);
        assert!(!has_news());
    }

    #[test]
    fn fr92_a_web_screen_handler_may_open_the_next_screen() {
        let screen = open_web_screen(WebScreen::new("http://localhost/")).unwrap();
        let next = Rc::new(RefCell::new(None));
        let slot = next.clone();
        screen.on_closed(move |_| {
            *slot.borrow_mut() = open_web_screen(WebScreen::new("http://localhost/")).ok();
        });
        screen.close();
        deliver_news();
        let next = next
            .borrow_mut()
            .take()
            .expect("the handler opened a screen");
        assert!(next.is_open());
        next.close();
        deliver_news();
    }

    #[test]
    fn fr92_a_web_screen_that_did_not_start_has_no_handle() {
        for (answer, error) in [
            (WEB_SCREEN_NO_ACTIVITY, WebScreenError::NoActivity),
            (WEB_SCREEN_OFF_UI_THREAD, WebScreenError::OffUiThread),
            (WEB_SCREEN_REFUSED, WebScreenError::Refused),
        ] {
            platform::ANSWER.set(answer);
            assert_eq!(
                open_web_screen(WebScreen::new("http://localhost/")),
                Err(error)
            );
        }
        platform::ANSWER.set(WEB_SCREEN_OPENED);
        assert!(CURRENT.with_borrow(Option::is_none));
    }
}
