# Tauri

## Version

Tauri 2.13.1 with tauri-build 2.8.1 and the default runtime (tauri-runtime-wry, wry, tao), default
features kept. The page is plain HTML, CSS and JavaScript in `ui/`, with no npm, framework or
bundler ([Develop](https://v2.tauri.app/develop/): `build.frontendDist` names a folder of static
files). `app.withGlobalTauri` gives the page `window.__TAURI__` without the npm package
([configuration](https://v2.tauri.app/reference/config/)).

## Build

`cargo tauri build --no-bundle` in this folder, with tauri-cli 2.13.1
(`cargo install tauri-cli --version 2.13.1 --locked`). The executable is
`target/release/compare-tauri`.

`cargo build --release --locked` also embeds the page, because `Cargo.toml` names the
`custom-protocol` feature that the CLI would add. It does not apply `removeUnusedCommands`, which
the CLI passes to the build, so a reading of the shipped size uses the CLI.

## Release profile

From [App Size](https://v2.tauri.app/concept/size/): `codegen-units = 1`, `lto = true`,
`opt-level = "s"`, `panic = "abort"`, `strip = true`, and `build.removeUnusedCommands = true`
(the same page). The page's `trim-paths` needs Rust 1.101 and is left out.

## Renderer

The system's webview ([webview versions](https://v2.tauri.app/reference/webview-versions/)).

| OS | Webview |
|---|---|
| Windows | WebView2 (Chromium) |
| macOS | WKWebView (WebKit) |
| Linux | WebKitGTK 4.1 |

Each uses the graphics card or software as it decides; no flag changes that.

## The other way to draw

The row "tauri, webview without the graphics card" is on Windows only, for the blank window at rest. It sets
`WEBVIEW2_ADDITIONAL_BROWSER_ARGUMENTS=--disable-gpu`; WebView2 adds the variable to the arguments the
program gives. Microsoft documents both, and says that the flags are for development and that an
application in production should not use them, so this is not a way to ship.
<https://learn.microsoft.com/en-us/microsoft-edge/webview2/concepts/webview-features-flags>
<https://learn.microsoft.com/en-us/microsoft-edge/webview2/reference/win32/webview2-idl>

## The screens

- `list`: a windowed list written in the page. Only the rows in view and three on each side are in
  the document, as the Lighthouse page on
  [DOM size](https://developer.chrome.com/docs/lighthouse/performance/dom-size) advises (create
  nodes only when needed; window large lists). `content-visibility` alone would keep about 40,000
  elements alive, which a good web application does not do. The 10,000 rows of data are held by the
  page, as an application holds what it has fetched.
- `chat`: 400 messages of differing height, all in the document, with `content-visibility: auto`
  and `contain-intrinsic-size: auto 80px`
  ([content-visibility](https://web.dev/articles/content-visibility)). The platform then skips the
  layout and painting of messages out of view. A webview without the property (Safari before 18)
  draws them all.
- `form`: 30 native text fields and buttons.
- Content and the scroll's numbers come from `common` through the `content` command
  ([calling Rust](https://v2.tauri.app/develop/calling-rust/)). The three lines of
  `scroll_offset` are repeated in JavaScript, because asking Rust at every frame would add a round
  trip to each.

## Marks

- First frame: `Date.now()` in a `setTimeout(0)` queued from the first `requestAnimationFrame`
  after the content is in the document. That is after the engine's rendering step for the picture,
  not a presentation time: the webview does not tell a page when a picture reached the screen.
- Frames: the timestamp of each `requestAnimationFrame` callback during the scroll. This is
  **before** paint and before present. A picture dropped by the compositor after that is not seen.
- The times are handed to Rust once, after the scroll.
- The page's clock can be coarse (WebKit rounds to 1 ms), and `requestAnimationFrame` follows the
  rate the webview chooses, which may be 60 a second on a faster display.

Nothing redraws or runs on a timer when the screen is not scrolling.

## Permissions

None. There is no `capabilities` folder: the page calls only this program's own commands, which
need no permission without an application manifest
([capabilities](https://v2.tauri.app/security/capabilities/)).

## Fonts and Korean

The system's fonts through `system-ui` and `ui-monospace, monospace`; nothing is shipped. Korean
comes from the system's fallback. A Linux system needs a Korean font installed.

## Measuring memory

Memory is the program **and** the webview's processes. Reading the program alone is wrong.

- Windows: the WebView2 processes (`msedgewebview2.exe`) are children and grandchildren of the
  program. Sum the whole process tree.
- Linux: `WebKitWebProcess` and `WebKitNetworkProcess` are children. Sum the whole process tree
  (with the sandbox on, some sit under a `bwrap` child).
- macOS: WebKit's processes (`com.apple.WebKit.WebContent`, `.GPU`, `.Networking`) are XPC
  services started by `launchd`, **not** children of the program. They belong to it by
  "responsible process": ask `responsibility_get_pid_responsible_for_pid(pid)` (a private libSystem
  function) for each `com.apple.WebKit.*` process, and keep those that answer with the program's
  pid. When the program is started from a terminal or a CI shell, macOS may name that parent as
  responsible instead; then take the `com.apple.WebKit.*` processes that appeared after the launch,
  with no other WebKit application starting during the run. `footprint <pid> <pid> ...` counts
  shared memory once.

## Shipped size

The executable alone, with the page inside it. The webview runtime is **not** in that number on
Windows (WebView2, part of Windows 11, installed separately where missing) or macOS (WebKit, part
of the system). On Linux WebKitGTK 4.1 is a system package the program needs and does not carry.

## What it cannot do

- Report when a picture was presented.
- Run without the system's webview.
