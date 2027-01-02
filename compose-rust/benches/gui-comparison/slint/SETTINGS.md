# Slint

Documentation links point at the `v1.19.1` tag, where G is
<https://github.com/slint-ui/slint/blob/v1.19.1/docs/astro/src/content/docs>.

## Version and build

| Setting | Value | From |
|---|---|---|
| `slint`, `slint-build` | 1.19.1 (needs Rust 1.95) | <https://crates.io/crates/slint> |
| UI code | `ui/app.slint`, compiled by `build.rs` | <https://github.com/slint-ui/slint-rust-template> |
| Release profile | `codegen-units = 1`, `lto = true` | the template's `Cargo.toml` |
| Windows subsystem | `windows` in release builds; inherited pipes still work | the template's `src/main.rs` |
| Features | defaults: winit backend, FemtoVG and software renderers, accessibility, system tray, `compat-1-2` | the template; <https://crates.io/crates/slint/1.19.1> |
| Widget style | `fluent-light`. `fluent` is the default on every OS and follows the system, so `-light` is chosen | G/reference/std-widgets/style.mdx |

## Renderer

The same on Windows, macOS and Linux: winit with FemtoVG on OpenGL, and the software renderer when
FemtoVG cannot start. Skia is optional, is not a default feature and the documentation calls its
disk footprint heavy, so it is not built. The Qt backend is not built.

- G/guide/backends-and-renderers/backends_and_renderers.mdx
- G/guide/backends-and-renderers/backend_winit.md

### A Windows computer without a graphics card

Such a computer usually offers OpenGL 1.1 only. The winit backend probes for OpenGL 2 before it
makes a window and falls back to the software renderer
(`internal/backends/winit/renderer/femtovg/glprobe.rs`). The software renderer has no rendering
notifier, so **Windows runners without a GPU are expected to give no first-frame mark and no
`frames` line**. The program says `frames not readable` on standard error, starts the scroll 2 s
after it enters the event loop, and marks its start and end only.

## The other way to draw

The row "slint, processor" sets `SLINT_BACKEND=winit-software`, for the blank window at rest only: winit
with Slint's own software renderer, which is in the default features. The program is the same. Slint
falls back to its default with a line on standard error where it does not know the name, and the
measuring script then fails the row. Without a first-frame mark, its rest is counted from its window.
On a computer where the recommended row falls back to this renderer, the two rows are the same one.
<https://github.com/slint-ui/slint/blob/v1.19.1/docs/astro/src/content/docs/guide/backends-and-renderers/backend_winit.md>

## Screens

- List and chat: `ListView`, which makes only the rows in view
  (G/reference/std-widgets/views/listview.mdx). Rows come from a `Model` that makes each on demand.
  Chat rows differ in height.
- Form: `ScrollView` with all 30 rows, each a `Text`, `LineEdit` and `Button`. The button counts
  presses.

## Frames

`common::frame()` is called in `Window::set_rendering_notifier` at
`RenderingState::AfterRendering`: after the scene is drawn and **before** it is presented (before
the buffer swap). It is the latest point the stable API gives. FemtoVG supports it; the software
renderer does not.

## Scroll

While scrolling, a `changed` handler on `animation-tick()` moves `content-y` once for each
animation tick. Nothing ticks before or after.

The move is the difference between two `common::scroll_offset` values, not the absolute value. A
`ListView` estimates its content height from the rows it has made and shifts `content-y` when the
estimate changes, so writing an absolute place would jump in the chat. For the list, whose rows are
one height, the two are the same. `end` is `content-height - visible-height` at each tick, an
estimate in the chat.

## Fonts and Korean

Fonts come from the system, with system fallback for Korean
(G/guide/development/fonts.mdx). No font is shipped. The code block names Consolas, Menlo or DejaVu
Sans Mono, because Slint looks `font-family` up by name and `monospace` is not one everywhere.

The renderer page says the software renderer's text is limited to western scripts. The 1.19.1
source draws system fonts through Parley in that renderer too. **Check Korean on screen** on a
computer that falls back to it.

## What Slint cannot do here

- Give frame times or a first-frame mark with the software renderer.
- Give a content height for the chat that is exact before every row has been made.

## Shipped files and size

One executable; its size is what counts. It uses the system's libraries: on Linux fontconfig (also
`libfontconfig1-dev` and `pkg-config` to build), OpenGL or EGL, xkbcommon and X11 or Wayland; on
Windows the Microsoft Visual C++ runtime.

## Licence

Slint is offered under GPL-3.0-only, the Royalty-free License 2.0 or a commercial licence
(<https://github.com/slint-ui/slint/blob/v1.19.1/FAQ.md#licensing>). This program's own source
stays Apache-2.0: "whichever Slint license you use, your own source files can stay under a
permissive license such as MIT or Apache-2.0."

The program is not published (`publish = false`) and Slint is only its dependency. **As long as no
built binary is given to anyone, no owner decision is needed**: both free licences set their
conditions on distribution.

**NEEDS THE OWNER'S DECISION if a built `compare-slint` is ever distributed**, including as a
downloadable CI artifact of a public repository:

- Royalty-free 2.0
  (<https://github.com/slint-ui/slint/blob/v1.19.1/LICENSES/LicenseRef-Slint-Royalty-free-2.0.md>):
  "You may distribute the Software as part of an Application [...] provided that You do either of the
  following": show the `AboutSlint` widget, or the Slint badge on a public download page. The
  program does neither.
- GPL-3.0-only: the FAQ says "the combined product you distribute" is then GPL as a whole.

So the CI job measures the binary and does not upload it.
