# What a window costs on Windows, one part at a time

The renderer's blank window holds far more memory than a window needs. These programs start from an
empty window in C and add one part of the renderer at a time, so the difference between two rows is
what that part costs.

| Step | Program | What it adds |
|---|---|---|
| 1 | `floor-c 0` | a Win32 window, in C |
| 2 | `floor-runtime 0`, `1` | the Kotlin/Native runtime: linked, then started |
| 3 | `floor-skia 0` | Skia, linked and not called |
| 4 | `floor-compose 0`, `1` | Compose: linked, then one scene composed and laid out, not drawn |
| 5 | `windows-graphics-cost.exe` | the graphics device, in C++ with none of the above |
| 6 | `blank-window.exe` | the renderer's own blank window |
| 7 | Ember | an application's main screen |

More rows say what a window without a graphics device would cost. They draw on the CPU into a
bitmap and copy it to the window, and with `--frames` they print how long each frame took:

- `floor-skia 2` and `floor-compose 2`: every line of the window changes with each frame.
- `floor-compose 3`: a list of ten thousand rows scrolls 24 dp a frame, drawn and copied whole. A
  renderer that moved the rows already drawn would do less.
- `floor-compose 4`: one line changes, and only its rectangle is drawn and copied.

Steps 1 to 4 and 6 open an 800 by 600 dp window. Steps 1 to 4 are measured at 100% and 200% scale.
Steps 5 and 6 come from `renderer/desktop/scripts/` and `compose-rust/tests/fixtures/`.

## Running it

On Windows, in Git Bash, with `cl.exe` on `PATH`:

```bash
renderer/desktop/scripts/build-windows.sh --release
experiments/windows-memory-floor/build.sh .scratch/memory-floor
```

then in PowerShell:

```powershell
experiments/windows-memory-floor/measure.ps1 -Programs .scratch/memory-floor -Out .scratch/memory-floor/report
```

## Reading it

- Every row has the working set, the private working set, private bytes, the shared part and the
  graphics card's memory. Judge by the largest: a smaller private value with a larger shared one is
  not a saving.
- "Linked" rows say what the size of the executable costs before any of it runs.
- A build machine has no graphics card, so its device rows are of Windows' software adapter (WARP).
  A computer with a card has its driver's memory there instead, which only a run on it can show.
- Skia has no Direct3D 11 backend in the version this project uses, so the Direct3D 11 row is the
  cost of showing pixels that were drawn on the CPU, not of drawing with the card.
