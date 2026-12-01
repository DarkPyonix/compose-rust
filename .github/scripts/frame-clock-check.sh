#!/usr/bin/env bash
# Runs an application that animates without end, with the renderer reporting how often it
# called the Host (H) against how often each window's display refreshed (D), and checks that
# no window gives the Host more frames than its display shows and not many fewer:
# 0.95 * D <= H <= D, over at least two seconds. On a fallback clock (clock=fallback-*, where
# the window has no display to count) it checks H <= D and that H is above 0.
#
# The renderer writes `compose-rust: frame clock window=<n> host_frames=<H> display_ticks=<D>
# millis=<t> clock=<c>` once a second per window, each counted from when that window opened. H is the
# Host frames made for that window's own frames, so with several windows each is judged on
# its own. D is the ticks of that window's clock, which <c> names: a display link, the
# compositor, or, where the window has no synchronisation signal, a timer at the fallback
# rate. The first
# second is left out (the window is still starting), and what is judged is the difference
# between the line after it and the last line.
#
# Usage: frame-clock-check.sh <check> <application> <output directory>
#        frame-clock-check.sh <check> --log <log>
#
# <check> is one of the functions below, each named after the requirement it checks. It says
# how many windows are judged and which argument starts the application's animation. The
# second form judges a log another script already collected, for a platform whose
# application is not started from here (a simulator, an emulator, a browser). An unknown
# check is an error.
set -euo pipefail

# One window, started with --frame-clock, or two, started with --frame-clock-windows.
one_window() { windows=1; argument=--frame-clock; }
two_windows() { windows=2; argument=--frame-clock-windows; }

nfr9_one_frame_clock_per_window_macos_host_frames_equal_display_ticks() { one_window; }
nfr9_one_frame_clock_per_window_macos_two_windows_do_not_double_host_frames() { two_windows; }
nfr9_one_frame_clock_per_window_linux_host_frames_equal_clock_ticks() { one_window; }
nfr9_one_frame_clock_per_window_linux_two_windows_do_not_double_host_frames() { two_windows; }
nfr9_one_frame_clock_per_window_windows_host_frames_equal_clock_ticks() { one_window; }
nfr9_one_frame_clock_per_window_graalvm_macos_host_frames_equal_clock_ticks() { one_window; }
nfr9_one_frame_clock_per_window_graalvm_linux_host_frames_equal_clock_ticks() { one_window; }
nfr9_one_frame_clock_per_window_graalvm_windows_host_frames_equal_clock_ticks() { one_window; }
nfr9_one_frame_clock_per_window_ios_host_frames_equal_display_link_ticks() { one_window; }
nfr9_one_frame_clock_per_window_android_host_frames_equal_choreographer_ticks() { one_window; }
nfr9_one_frame_clock_per_window_web_host_frames_equal_animation_frames() { one_window; }

usage() {
    echo "usage: $0 <check> <application> <output directory>" >&2
    echo "       $0 <check> --log <log>" >&2
    exit 2
}

[[ $# -eq 3 ]] || usage
name="$1"
if [[ "$name" != nfr9_one_frame_clock_per_window_* ]] || [[ "$(type -t "$name" 2>/dev/null)" != function ]]; then
    echo "frame-clock-check: '$name' is not a frame clock check" >&2
    exit 2
fi
"$name"

if [[ "$2" == "--log" ]]; then
    log="$3"
    [[ -f "$log" ]] || { echo "$name: FAIL no log at $log" >&2; exit 1; }
else
    app="$2"
    out="$3"
    seconds="${DXC_FRAME_CLOCK_SECONDS:-6}"

    mkdir -p "$out"
    log="$out/$name.log"
    : > "$log"

    DXC_REPORT_FRAMES=1 "$app" "$argument" > "$log" 2>&1 &
    pid=$!
    sleep "$seconds"
    kill "$pid" 2>/dev/null || true
    sleep 1
    kill -9 "$pid" 2>/dev/null || true
    wait "$pid" 2>/dev/null || true
fi

status=0
for window in $(seq 1 "$windows"); do
    if ! awk -v window="$window" -v name="$name" '
        index($0, "compose-rust: frame clock window=" window " ") {
            for (i = 1; i <= NF; i++) {
                split($i, kv, "=")
                if (kv[1] == "host_frames") h = kv[2] + 0
                else if (kv[1] == "display_ticks") d = kv[2] + 0
                else if (kv[1] == "millis") t = kv[2] + 0
                else if (kv[1] == "clock") clock = kv[2]
            }
            if (!started && t >= 1000) { started = 1; h0 = h; d0 = d; t0 = t }
            h1 = h; d1 = d; t1 = t
        }
        END {
            if (!started || t1 - t0 < 2000) {
                printf "%s: FAIL window %d reported under two seconds of frames after the first\n", name, window
                exit 1
            }
            H = h1 - h0; D = d1 - d0; S = (t1 - t0) / 1000
            printf "%s: window %d host frames %d, display ticks %d over %.2f s (%.1f Hz display, %.1f Host frames a second, clock %s)\n", name, window, H, D, S, D / S, H / S, (clock == "" ? "display" : clock)
            if (D <= 0) { printf "%s: FAIL the display clock did not tick\n", name; exit 1 }
            if (H > D) { printf "%s: FAIL the Host was called %d times for %d display refreshes\n", name, H, D; exit 1 }
            # A fallback clock counts time, not refreshes of a screen, so only the upper bound
            # means anything there; a window given no Host frame at all still fails.
            if (index(clock, "fallback-") == 1) {
                if (H == 0) { printf "%s: FAIL window %d was given no Host frame\n", name, window; exit 1 }
                printf "%s: ok\n", name
                exit 0
            }
            if (H < 0.95 * D) { printf "%s: FAIL the Host was called %d times, under 95%% of %d display refreshes\n", name, H, D; exit 1 }
            printf "%s: ok\n", name
        }
    ' "$log"; then
        status=1
    fi
done
if [[ $status -ne 0 ]]; then
    echo "--- $log" >&2
    tail -n 40 "$log" >&2
fi
exit "$status"
