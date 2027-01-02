# compose-rust

## Version

This checkout, by path (the crate says 0.0.12), and not the newest release on crates.io as for the
other libraries: the comparison exists to measure the code being worked on. The table names the
commit.

## Release profile

Cargo's own `release`: no `[profile.release]` in `Cargo.toml`. Neither the
[guide](http://darkpyonix.dev/compose-rust/en/getting-started.html), the
README nor the samples recommend one to an application. So there is no link time optimisation and
no stripping here, where another library's documentation may ask for both. The profile reaches the
Rust half only: the renderer is a prebuilt library, built with `--release` by its own scripts.

## Features and launch

Default features (`native-renderer`, `windows-manifest`), from "Adding it to a project" in
[Getting started](http://darkpyonix.dev/compose-rust/en/getting-started.html). The theme is the default one, `Theme::adaptive` with
Material 3 as the fallback, held to the light scheme, so the look differs by system. The title bar
is the default one. On macOS the content starts below it and the viewport is that much shorter
than 700.

## Renderer

Compose Multiplatform on Skia, compiled ahead of time by Kotlin/Native.

| OS | Drawn with | Without a graphics card |
|---|---|---|
| Windows | Direct3D 12 | Windows' software adapter (WARP) |
| macOS | Metal | |
| Linux | OpenGL through GLX, on X11 | Mesa's software rasteriser |

## The other way to draw

None: there is no such setting here.

## The screens

- `form`: a `ScrollColumn` with a `TextField` and a `Button` in each row.
- `list`, `chat`: a `LazyColumn` ("Windowed lists" in [Lists and streaming](http://darkpyonix.dev/compose-rust/en/lists-and-streaming.html)).
  The renderer asks for the rows in view and 4 on each side, and only those are made.
- Code blocks use the theme's `Mono` role. They are measured at their own width, so a long line is
  cut and not wrapped.

## Marks

An application cannot see a picture being presented. The latest point it has is
`with_frame_nanos`, which runs at the **start** of a frame: **before** that frame is laid out,
drawn and presented.

- **First frame**: the start of the frame after the one that drew the content. It is after the
  first picture was handed over, so it is up to one frame late. For `list` and `chat` the
  content is there when the renderer has asked for the rows and they have been made, which takes
  one picture more than an empty list.
- **Frames**: the start of each frame during the scroll. Each one asks for a new place, so each one
  leads to a picture. What is read is how evenly frames start and not when they were shown. A
  picture the renderer makes in between without calling the application (rows that arrived late) is
  not counted.
- While the window's frame clock is stopped (the window is covered or minimised), the renderer
  calls 250 ms after each request without a picture, and then either mark can be wrong. Measure
  with the window in view.
- The renderer writes `compose-rust: first frame drawn` to standard error after the first picture
  was handed to the window. That is a later and better point than the one above, but it is a log
  line that no application can subscribe to, so it is not used.

Nothing waits for a frame or a timer once the first picture is marked and the scroll has ended.

## The scroll

`LazyListState::scroll_to_item(item, offset)`, once a frame. That is the only way to put a lazy
list at an exact place: it has no scroll by a distance and does not report its whole length.
`animate_scroll_to_item` is what an application normally uses for a movement, but its speed is the
design system's, so it cannot follow `scroll_offset`.

- `list`: every row has one height, so the item is a division, and `end` is the rows' height minus
  the viewport the list reports.
- `chat`: the program adds up the heights of the messages it has passed. It learns each from a
  size report (`observe_size_every_dp`), which it asks for only with `--scroll`. `end` is unknown
  and given as infinite. 10 s at this speed is 15,000 pixels, short of the end at this window size.

Each frame costs one call into the application, answered by a batch with one 32 byte `ScrollTo`
record, and one `ScrollChanged` event back from the list, which a bound state always gets. A
`RangeRequested` event follows whenever another row comes into view, and making that row happens in
it. In `chat` each new message adds its size report. No wheel, drag or fling goes through any of
this: the renderer moves the list by itself then, so this measures the more expensive way to scroll.

## Fonts and Korean

The system's fonts, Korean through the system's fallback. Nothing is shipped. A Linux system needs
a Korean font installed.

## What counts for the size

The executable and nothing else. The renderer, Skia and ICU's data are linked into it on all three
systems, and it loads only the system's libraries (NFR-15 in `docs/SPEC.md`,
`.github/scripts/check-single-executable.sh`).

| OS | Linked as |
|---|---|
| Windows | the static kit, linked by MSVC; no Visual C++ runtime DLL is needed |
| macOS | `libcompose_rust_renderer.a` and system frameworks |
| Linux | `libcompose_rust_renderer.a`; X11, Xext, GL, fontconfig, freetype, libstdc++ and zlib come from the system |

It is not stripped, so on Linux the symbol table is in it. A `.pdb` file on Windows is not shipped.

## Memory at rest

On macOS the renderer itself, in every application, collects its heap twice and asks the allocator
to give back empty pages, once, 5 s after the last picture (`renderer/macos/src/RendererHeap.kt`).
The program does not ask for it and has no switch for it. The README's third rule is about the
programs, so this stands, but a reading has to say whether it was taken before or after those 5 s.

## What it cannot do

- Tell an application when a picture was presented, or how long its parts took (#1146).
- Scroll a lazy list by a distance, or say how long the whole list is.
