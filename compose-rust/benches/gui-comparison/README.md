# compose-rust beside other Rust GUI libraries

The same four screens, written once per library in that library's own way, and measured by one
script on one machine in one run (#1453). The point is to find where compose-rust loses, so a
place where it loses is written down like any other.

| Folder | Library |
|---|---|
| `compose-rust/` | this repository |
| `egui/` | egui, with eframe |
| `iced/` | iced |
| `slint/` | Slint |
| `gpui/` | GPUI |
| `tauri/` | Tauri, the system's webview |
| `common/` | what every program shares: the content, the scroll, the marks |
| `measure/` | starts the programs, reads them from outside, writes the table |

Each program is a workspace of its own with its own lock file. None of them is in the
repository's workspace or in its `Cargo.lock`.

## Fairness

1. Each library is at its newest release on crates.io (compose-rust: this checkout), with the renderer its documentation
   recommends. The release profile is the one its documentation recommends; where it names none,
   the one its own repository releases desktop applications with; where there is none, Cargo's
   `release`. The same rule holds for compose-rust. Each folder's `SETTINGS.md` names the page or
   file each setting comes from. Any other setting stays at its default.
2. Each screen is written as that library's documentation writes one. Where the library has a
   list that makes only the rows in view, the program uses it.
3. No program does anything for the measurement that an application would not do: no cache is
   emptied, no working set is trimmed, no page is given back.
4. Content comes from `common`, so the text, its length and its order are the same. The window
   is 1000 by 700 logical pixels, in the light theme, with the text at 14.
5. Fonts are the system's. A library that cannot draw Korean from them ships the font its
   documentation says to, and its size counts.
6. What a library cannot do is written in its `SETTINGS.md` and in the table, not worked around.
7. A program measured on a computer without a graphics card draws in software. The table says
   so, and such a reading never counts as a target met.

## The programs

`<program> <screen>`, where the screen is one of:

| Screen | What is on it |
|---|---|
| `blank` | a window and nothing in it |
| `form` | 30 rows in one scrolling column, each a label, a text field and a button |
| `list` | 10,000 rows, each a title, a line of text and a number, `ROW_HEIGHT` high |
| `chat` | 400 messages: Korean, English and code blocks in a fixed-width font on a background |

With `--scroll`, `list` and `chat` scroll for 10 s as soon as they have been drawn for 2 s: the
place follows `common::scroll_offset(elapsed)`, so a slow library shows fewer pictures of the
same movement and not a slower movement. Without it nothing moves, which is how memory and the
processor at rest are read.

## Marks

A program prints to standard output, one a line, through `common`:

| Line | When |
|---|---|
| `mark first-frame <unix ns>` | the first picture with the screen's content was handed to the system |
| `mark scroll-start <unix ns>`, `mark scroll-end <unix ns>` | around the 10 s |
| `frames <ns> <ns> ...` | after `scroll-end`: the time of every picture made between the two, from `scroll-start` |

Each library is asked for these at the latest point it gives an application, and its
`SETTINGS.md` says which point that is, because they are not all the same one. A library whose
frames an application cannot see prints no `frames` line, and the table says "not readable"; it
is never filled with a guess. Nothing is asked to draw while nothing changes.

## Another way to draw

A library that can also draw another way has a second row, "iced, processor" for one, for memory and
the processor at rest with the blank window. The recommended row stays as it is, and compose-rust's
place is given beside the recommended rows and beside any setting. "The other way to draw" in each
`SETTINGS.md` names the setting and its source, or says that there is none.

Every memory row also names the graphics libraries its processes had loaded, on Windows and Linux. A
loaded library is not always the one that drew. Without a graphics card, a row that asks for one is
drawn by a software adapter inside the process, which adds to its private memory; the table says so
beside those rows.

## The pictures Windows shows

On Windows the main frame numbers come from outside the programs: the script turns a real wheel
over each window, the same for every library, and
[PresentMon](https://github.com/GameTechDev/PresentMon) 2.6.1 (MIT licence) records the pictures
the system showed. CI downloads it on the Windows runner only and checks its SHA-256. It is in no
product, not in this repository, and in no artifact or cache. Elsewhere give its path with
`--presentmon`; without it, and on macOS and Linux, the table says "not measured" and has the
programs' own `frames` only.

## What the numbers do not say

- The frame times are not all taken at the same point. A library that reports after the picture was
  presented shows its drops; a web page reads `requestAnimationFrame`, which is before the paint, so
  drops of the browser's compositor do not show. The table names the point beside each number.
- The web page holds the data of all 10,000 rows, as a page holds what it has fetched. The other
  programs make a row's text when the row is drawn. That counts a few MB against the web page.
- The first picture of the web page is marked after the engine's rendering step and not at the
  moment it is presented.
- Scroll bars are each library's default: some draw one and some do not.
- The window measured has to be the active one. GPUI draws an inactive window at about 30 frames a
  second by default, so a reading of a window without the focus is not counted.
- A library that tells an application nothing about its pictures (Slint with its software renderer,
  on a computer without a graphics card) has no first picture to report: its start reads "not
  readable", and its rest is counted from when its window is visible.

- On macOS compose-rust's renderer collects its heap and gives empty pages back once, 5 s after the
  last picture, in every application. Rule 3 is about the programs, so this stays, and the reading
  at 10 s is after it.
- compose-rust marks a picture at the start of the next frame: it gives an application nothing
  after present (#1146).

The built programs are not published, not as an artifact and not in a cache: some of these
libraries ask for more once a program made with them is given to others (`slint/SETTINGS.md`).
