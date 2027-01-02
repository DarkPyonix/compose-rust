#!/usr/bin/env bash
# Sourced by the smoke runs of the desktop renderers, smoke-test-kn.sh and
# .github/scripts/check-single-executable.sh. Decides whether a smoke run came up.
#
# A renderer that returns 0 has not shown that it drew anything, so the run must also have
# printed the window start lines (renderer/desktop/src/WindowStartReport.kt, which every
# desktop renderer compiles). In order, they say: the window opened, a Compose scene was made
# with Compose's main-thread work on the dispatcher this renderer has to have, and a frame
# reached the window.
#
# Kept apart from the smoke scripts so scripts/tests/kn-start-report.test.sh can run it without
# a renderer, a toolchain or a display.

# The class each renderer's `Dispatchers.Main` is. macOS has
# kotlinx.coroutines' dispatcher onto the main run loop, which is where the fork's window
# sends the scene's work. Linux has none of its own, so the renderer installs
# the window's frame dispatcher as `Dispatchers.Main` before it makes the scene. A Linux run
# that names kotlinx.coroutines' stand-in instead has a `Dispatchers.Main` that throws.
smoke_main_dispatcher_kn_macos="kotlinx.coroutines.DarwinMainDispatcher"
smoke_main_dispatcher_kn_linux="dev.darkpyonix.composerust.ui.platform.FrameDispatcher"

# check_window_start <everything the run printed> <its exit status> <main dispatcher class>
# Prints why and returns 1 when the run did not come up: it exited with anything but 0, or
# one of the three start lines is missing, or the scene's main dispatcher is another class.
check_window_start() {
    local out="$1" status="$2" dispatcher="$3" needed
    if [[ "$status" != 0 ]]; then
        echo "error: the smoke run exited with status $status" >&2
        echo "  A run that came up and was closed by the application's self-check once its" >&2
        echo "  frames were in exits 0." >&2
        # What it said last, and on macOS what the system recorded about the crash: an abort
        # (134) or a crash (139) otherwise leaves nothing in the log to say where.
        echo "-- the last lines it printed:" >&2
        tail -40 <<< "$out" >&2
        if [[ "$status" -gt 128 && "$(uname -s)" == Darwin ]]; then
            local report
            report="$(ls -t "$HOME"/Library/Logs/DiagnosticReports/*.ips 2>/dev/null | head -1 || true)"
            if [[ -n "$report" ]]; then
                echo "-- crash report $report (first 120 lines):" >&2
                head -120 "$report" >&2
            else
                echo "-- no crash report in ~/Library/Logs/DiagnosticReports" >&2
            fi
        fi
        return 1
    fi
    for needed in \
        "compose-rust: a window of our own" \
        "compose-rust: Compose scene created, main dispatcher $dispatcher," \
        "compose-rust: first frame drawn"; do
        if ! grep -qF -- "$needed" <<< "$out"; then
            echo "error: the smoke run never printed '$needed'" >&2
            echo "  The renderer did not open its window, make a Compose scene with its" >&2
            echo "  main-thread work on $dispatcher and draw a frame." >&2
            return 1
        fi
    done
}
