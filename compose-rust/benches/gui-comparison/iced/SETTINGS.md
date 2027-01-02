# iced

## Version

`iced` 0.14.0, the newest release on crates.io.
<https://crates.io/crates/iced/0.14.0>

## Release profile

`opt-level = 3`, `lto = true`, `codegen-units = 1`, `debug = false`, `incremental = false`,
`overflow-checks = false`, `strip = "debuginfo"`.

This is `release-opt` from iced's own manifest, written here as `release`. iced's README, API
documentation and book name no release profile; its build workflow makes the desktop releases of
its `todos` example for Linux, Windows and macOS with this one.
<https://github.com/iced-rs/iced/blob/0.14.0/Cargo.toml>
<https://github.com/iced-rs/iced/blob/0.14.0/.github/workflows/build.yml>

## Features

The default features, and `lazy`.
<https://docs.rs/crate/iced/0.14.0/features>

## Renderer

`iced_wgpu` first, `iced_tiny_skia` (software) when wgpu cannot start. Nothing sets
`ICED_BACKEND`. Vsync and antialiasing are on, which is the default.
<https://github.com/iced-rs/iced/blob/0.14.0/README.md>

| System | What wgpu picks |
|---|---|
| Windows | Vulkan where a driver is installed, otherwise DirectX 12 |
| macOS | Metal |
| Linux | Vulkan, otherwise OpenGL |

On a Windows computer without a graphics card, wgpu still starts: it takes DirectX 12 on WARP
(the Microsoft Basic Render Driver), a processor adapter, and does not fall back to tiny-skia.
This is read from the source of wgpu 27 and not yet seen on a runner. Such a reading is software
drawing.

## The other way to draw

The row "iced, processor" sets `ICED_BACKEND=tiny-skia`, for the blank window at rest only. iced reads it
where the application names no backend, and then asks wgpu for nothing. An unknown name ends the
program, so the row cannot be wgpu by mistake.
<https://github.com/iced-rs/iced/blob/0.14.0/renderer/src/fallback.rs>
<https://github.com/iced-rs/iced/blob/0.14.0/tiny_skia/src/window/compositor.rs>

## The list

iced 0.14 has no list that makes only the rows in view, and its documentation recommends nothing
for 10,000 rows. The list and the conversation are a `column` of every row in a `scrollable`.
`column` draws only the rows in view, but it lays out every row. The column is wrapped in `lazy`,
"a widget that only rebuilds its contents when necessary", so the widgets are built once.
`keyed_column` is not used: it keeps widget state when children move, and these do not.
<https://docs.rs/iced/0.14.0/iced/widget/struct.Lazy.html>
<https://github.com/iced-rs/iced/tree/0.14.0/examples/lazy>

## Scrolling

`widget::operation::scroll_to` on each frame. The end is `content_bounds - bounds` from the
`Viewport` that `scrollable::on_scroll` reports on the first picture.
<https://github.com/iced-rs/iced/tree/0.14.0/examples/scrollable>

Each step is a message, and iced builds and lays out the view again after a message. Scrolling
with a wheel or a scroll bar sends no message in iced and does neither. The frame times here are
therefore those of an application that scrolls by program, and include laying out every row.

The wait of 2 s is a sleeping thread, because the default executor has no timer. It exists only
with `--scroll` and ends before the scroll starts.

## The frame point

`window::frames()`, which carries the `RedrawRequested` event. iced sends it after it has built
the drawing commands and before it presents. The application receives it as a message, and the
event loop handles that message after `present` has returned, so `common::frame()` runs after
present. A present that failed is counted too, since the application is not told.
<https://docs.rs/iced/0.14.0/iced/window/fn.frames.html>

The subscription is on only until the first picture and while scrolling. At other times nothing
asks for a redraw.

## Fonts and Korean

The system's fonts, through cosmic-text. The default font is the generic sans-serif, and the code
blocks use `Font::MONOSPACE`. cosmic-text names Open Sans and Noto Sans Mono for those two, and
takes another installed font where they are missing. Text with non-ASCII characters gets
`Shaping::Auto`'s advanced shaping with font fallback, so Korean comes from Malgun Gothic on
Windows, Apple SD Gothic Neo on macOS and Noto Sans CJK KR on Linux. No font is shipped for it;
iced's own small icon font is inside the executable.
<https://docs.rs/iced/0.14.0/iced/widget/text/enum.Shaping.html>

## What iced cannot do

- Make only the rows in view of a long list.
- Tell an application when a picture has been presented, other than as described above.

## What is shipped and counted

The executable alone. The graphics drivers, the Vulkan loader, DirectX and the window system's
libraries belong to the system.
