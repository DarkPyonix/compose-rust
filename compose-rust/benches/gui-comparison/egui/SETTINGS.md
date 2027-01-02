# egui with eframe

## Version

`eframe` 0.38.1 and `egui_extras` 0.38.1, pinned with `=`.
<https://crates.io/crates/eframe/0.38.1>, <https://crates.io/crates/egui_extras/0.38.1>

## Release profile

`opt-level = 2`, as `eframe_template` sets it; everything else is Cargo's default. eframe's own
documentation sends a new application to that template.
<https://github.com/emilk/eframe_template/blob/main/Cargo.toml>,
<https://docs.rs/eframe/0.38.1/eframe/>

`windows_subsystem = "windows"` in release builds, as the template does.
<https://github.com/emilk/eframe_template/blob/main/src/main.rs>

## Renderer

wgpu, eframe's default on every system, with eframe's `NativeOptions` defaults: present mode
`AutoVsync`, one frame of latency, high performance adapter.
<https://github.com/emilk/egui/tree/0.38.1/crates/eframe#readme>

| System | What wgpu can use (wgpu picks) |
|---|---|
| Windows | Direct3D 12 or Vulkan, OpenGL after them |
| macOS | Metal |
| Linux | Vulkan, OpenGL after it |

On a Windows computer without a graphics card (a GitHub runner), wgpu 30 keeps Direct3D 12's
software adapter, WARP ("Microsoft Basic Render Driver"), and takes it when there is no other,
so the program is expected to start and draw in software. This is read from the source of
`wgpu-hal` and `wgpu-core` 30.0.2 and has not been run. Such a reading never counts as a target
met.

## The other way to draw

The row "egui, OpenGL" is `compare-egui-glow`, for the blank window at rest only: the same source with
eframe's `glow` feature and `Renderer::Glow`. It is a program of its own because it is a feature, and
`compare-egui` is built without it. It still draws with the graphics card, through OpenGL. eframe has
these two renderers only, so **egui with eframe has no processor one**.
<https://github.com/emilk/egui/blob/0.38.1/crates/eframe/README.md>
<https://docs.rs/eframe/0.38.1/eframe/enum.Renderer.html>

## Features

eframe's default features: `wgpu`, `default_fonts`, `system_fonts`, `accesskit`, `clipboard`,
`links`, `wayland`, `x11`, `web_screen_reader`. `persistence`, which the template turns on, is
left off: it saves state between runs and the screens have none.
<https://docs.rs/crate/eframe/0.38.1/features>

## Lists

| Screen | What makes it |
|---|---|
| `form` | `ScrollArea::show`, every row laid out |
| `list` | `ScrollArea::show_rows`, only the rows in view; the gap between rows is set to 0 so that rows are 48 apart |
| `chat` | `egui_extras::TableBuilder` with `heterogeneous_rows`, only the rows in view |

<https://docs.rs/egui/0.38.1/egui/containers/struct.ScrollArea.html#method.show_rows>,
<https://docs.rs/egui_extras/0.38.1/egui_extras/struct.TableBody.html#method.heterogeneous_rows>

`heterogeneous_rows` needs every row's height beforehand. The program measures all 400 messages
with egui's text layout once for each window width and pixel density, so the first frame of
`chat` includes that work.

## Frames

`common::frame()` is called in `eframe::App::output_hook`, once after each pass of the root
window. It is **before** painting and presenting: tessellation, the upload to the graphics card,
the submit and the present are still to come. eframe gives an application no call after present.
The first frame mark is therefore earlier than the moment the picture reaches the system, by
that work; eframe also shows its window only after the first picture is painted.
<https://docs.rs/eframe/0.38.1/eframe/trait.App.html#method.output_hook>

## Fonts and Korean

Latin text uses egui's built-in fonts, which are compiled into the program. They have no Korean.
eframe's `system_fonts` feature (a default) asks the system for a font when a character is
missing, and the program does nothing of its own. No font is shipped.
<https://docs.rs/egui_system_font_provider/0.38.1/egui_system_font_provider/>

The egui README still says to install a font with `Context::set_fonts` for other scripts. The
program follows the newer default of eframe 0.38.
<https://github.com/emilk/egui/tree/0.38.1#can-i-use-egui-with-non-latin-characters>

Which Korean font is taken depends on the system (CoreText, DirectWrite, fontconfig). On Linux
the computer needs `libfontconfig` and an installed Korean font.

## What the library cannot do

- It gives an application no moment after a picture is presented.
- A code block is a `Label` on a filled `Frame` in the monospace font. A line too wide for the
  window is cut off, not scrolled sideways.
- egui has no retained layout: every pass lays out what is in view again.

## What is shipped and what size counts

One executable. Nothing is shipped beside it, so its size is the size that counts. Graphics
drivers, the Vulkan loader and, on Linux, `libfontconfig` and the window system's libraries are
the system's. Building on Linux needs the packages eframe's README lists.
<https://github.com/emilk/egui/tree/0.38.1/crates/eframe#readme>
