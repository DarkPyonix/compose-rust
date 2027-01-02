# gpui: settings

Read from the source of each crate at the pinned version and from the pages named here on
2027-01-02. Nothing here has been compiled or run yet.

| What | Setting | Where it comes from |
|---|---|---|
| Version | `gpui` and `gpui_platform` 0.3.0, the newest release | <https://crates.io/crates/gpui> |
| Features | gpui's defaults; `font-kit`, `wayland`, `x11` on `gpui_platform` | <https://gpui.rs/docs/installation/> |
| Release profile | `lto = "thin"`, `codegen-units = 1`, `strip = "symbols"` | see below |
| Window | `application()`, `QuitMode::LastWindowClosed`, `open_window` | <https://gpui.rs/docs/> |
| List | `uniform_list` with `UniformListScrollHandle` | <https://docs.rs/gpui/0.3.0/gpui/fn.uniform_list.html> |
| Chat | `list` with `ListState`, 500 px of overdraw | <https://docs.rs/gpui/0.3.0/gpui/struct.ListState.html>, `examples/list_example.rs` |
| Text field, button | `gpui-component` 1.2.0 | <https://gpui-kit.com/component/input/>, <https://gpui-kit.com/component/button/> |

**Release profile.** gpui's documentation names none. Its repository at `v0.3.0` builds with thin
LTO and one codegen unit (<https://github.com/zed-industries/gpui/blob/v0.3.0/Cargo.toml>), and
gpui-component's removes symbols (<https://github.com/longbridge/gpui-kit/blob/main/Cargo.toml>).
This program takes both. gpui's also has `debug = "limited"`, left out because it would only add
debug information to the size.

**Optional patches.** gpui's README offers patched forks of `calloop` and `khronos-egl` for Linux.
It calls them optional, so they are not used.

## Renderer

| System | Renderer |
|---|---|
| macOS | Metal |
| Windows | Direct3D 11, text by DirectWrite |
| Linux | wgpu, on Vulkan or OpenGL |

Source: <https://gpui.rs/docs/platforms/macos/>, <https://gpui.rs/docs/platforms/windows/>,
<https://gpui.rs/docs/platforms/linux/>.

**Without a graphics card.** gpui has no software renderer of its own, and refuses none at start.

- Windows: it takes the first DXGI adapter that gives a Direct3D 11 device (feature level 10.1 or
  higher, `directx_devices.rs` in `gpui_renderer_d3d11`). With no card that should be Windows' own
  Microsoft Basic Render Driver (WARP), which draws on the processor. Not yet seen on a runner.
- Linux: it tries every wgpu adapter and puts processor ones last (`wgpu_context.rs` in
  `gpui_renderer_wgpu`), so Mesa's lavapipe or llvmpipe is used if installed. With no adapter the
  window does not open, and the program prints why and ends with 1. With neither `DISPLAY` nor
  `WAYLAND_DISPLAY`, gpui runs headless: the window opens and shows nothing
  (<https://gpui.rs/docs/troubleshooting/>), so such a run must not be counted.

## The other way to draw

None: gpui has no setting that draws with the processor, as the section above says.

## The text field

gpui has no text field. Its `examples/input.rs` builds one by hand from the input handler, several
hundred lines that every application would have to own. An ordinary application takes a component
library, and gpui-component is the common one. Release 1.2.0 on crates.io depends on
`gpui = "=0.3.0"` from crates.io, so there is one gpui in the lock file and no git revision.

It is used for the form alone: `gpui_component::init` and its `Root` run only there. The other
three screens are gpui's own elements. It is still linked into the one executable, so the size
includes what the linker keeps of it. Its documentation suggests the `gpui-kit` crate, which adds
icons this program has no use for; the two crates are named directly instead.

## First frame and frames

Both marks are made **after present returns**. That is after the picture was handed to the
system, not when it is on the screen; gpui tells an application nothing later than this.

- `Window::on_next_frame` and `request_animation_frame` run at the start of the next frame, before
  it is drawn, so they are not used for the marks themselves.
- Every picture after the first: `cx.defer` in `render`. gpui draws and presents inside one update
  of the application and runs deferred calls at the end of that update (`window.rs`, the
  `on_request_frame` callback; `app.rs`, `flush_effects`).
- The first picture: gpui builds it while opening the window and presents it in the first frame
  after that, without calling `render` again. An `on_next_frame` callback runs at the start of that
  frame and leaves a task, which the main thread runs once the frame is over.

This relies on the order in gpui's 0.3.0 source. Its documentation promises only that `defer` runs
at the end of the current effect cycle.

## Scroll

The program sets the offset in `render` and calls `request_animation_frame` until the 10 s are
over, then asks for nothing more. The end comes from `ScrollHandle::max_offset` for the list and
from `ListState::max_offset_for_scrollbar` for the chat.

The chat measures only the messages it makes. `with_uniform_item_height(110)` gives the height of
the others, near their average, so the end is an estimate that improves as messages are drawn.
The scroll covers 15,000 of about 44,000 pixels and never reaches it. `measure_all()` would give
the exact end, but lays out all 400 messages for the first frame, which the comparison's rule
about rows in view speaks against.

**gpui limits its own frames**, and these defaults are kept:

- 30 a second while the window is not the active one. The window must have the focus during
  `--scroll`. On a bare X server with no window manager it may never get it.
- 30 a second in the system's low power mode, 60 under heat.

Source: `WindowOptions`, <https://docs.rs/gpui/0.3.0/gpui/struct.WindowOptions.html>.

At rest the program has no timer. gpui has its own: on X11 a timer at the display's refresh rate
while the window is visible, on Windows a thread that waits for each refresh. Neither draws when
nothing changed, but both count in the processor at rest.

## Fonts and Korean

Text is the system font at 14, and no font is shipped. Code is in Menlo, Consolas or DejaVu Sans
Mono, the ones gpui-component uses, because gpui has no name for a fixed-width font.

| System | Text | Korean |
|---|---|---|
| macOS | the system font | the system's fallback |
| Windows | the system's message font | DirectWrite's fallback |
| Linux | IBM Plex Sans if installed, or the first of a list with Ubuntu, Cantarell, Noto Sans and DejaVu Sans | an installed font, through cosmic-text |

A Linux runner needs at least one font of that list, or gpui stops with a panic, and a Korean font
such as `fonts-noto-cjk`.

## What it cannot do

- No text field and no button of its own.
- No scrollbar on its lists. This program adds none, so none is drawn.

## Size

One executable and nothing beside it: shaders are inside. Its size is what counts.

- Linux uses the system's libraries: xcb, xkbcommon and its x11 part, Wayland, and the Vulkan or
  OpenGL loader and driver.
- macOS and Windows need only what comes with the system.

## To build

- Rust 1.100 or newer: gpui's repository pins 1.100.0, and gpui-component's installation page asks
  for it (<https://gpui-kit.com/docs/installation/>).
- macOS: full Xcode, for the Metal compiler. Windows: the Windows SDK, for `fxc.exe`.
- Linux: the packages on <https://gpui.rs/docs/platforms/linux/>.
