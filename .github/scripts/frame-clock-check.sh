#!/usr/bin/env bash
# Runs an application that animates without end, with the renderer reporting how often it
# called the Host (H) against how often each window's display refreshed (D), and checks that
# no window gives the Host more frames than its display shows and not many fewer:
# 0.95 * D <= H <= D, over at least two seconds.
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
# Usage: frame-clock-check.sh <application> <argument> <windows> <test name> <output directory>
#        frame-clock-check.sh --log <log> <windows> <test name>
#
# The second form judges a log another script already collected, for a platform whose
# application is not started from here (a simulator, an emulator, a browser).
set -euo pipefail

if [[ $# -eq 4 && "$1" == "--log" ]]; then
    log="$2"
    windows="$3"
    name="$4"
    [[ -f "$log" ]] || { echo "$name: FAIL no log at $log" >&2; exit 1; }
elif [[ $# -eq 5 ]]; then
    app="$1"
    argument="$2"
    windows="$3"
    name="$4"
    out="$5"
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
else
    echo "usage: $0 <application> <argument> <windows> <test name> <output directory>" >&2
    echo "       $0 --log <log> <windows> <test name>" >&2
    exit 2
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
