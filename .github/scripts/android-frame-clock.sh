#!/usr/bin/env bash
# Runs an installed Android application, opened on its animation that never ends
# (the boolean extra DXC_FRAME_CLOCK, which the owner-checks sample answers), on the connected device or
# emulator, with the renderer reporting its Host frames against Choreographer's vsync ticks,
# and judges the two with frame-clock-check.sh: 0.95 * D <= H <= D.
#
# The renderer reports only when the Activity is started with the boolean extra
# DXC_REPORT_FRAMES, and logs each line under the tag compose-rust.
#
# Usage: android-frame-clock.sh <check> <package>[/<activity>] <output directory>
#
# <check> is the function below named after the requirement it checks; an unknown one is an
# error.
#
# A package alone is started at its launcher Activity.
set -euo pipefail

if [[ $# -ne 3 ]]; then
    echo "usage: $0 <check> <package>[/<activity>] <output directory>" >&2
    exit 2
fi

name="$1"
component="$2"
asked="$2"
out="$3"
seconds="${DXC_FRAME_CLOCK_SECONDS:-6}"
here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"

# The application opened on its animation, with the renderer reporting, and the log judged.
nfr9_one_frame_clock_per_window_android_host_frames_equal_choreographer_ticks() {
    if [[ "$component" != */* ]]; then
        component="$(adb shell cmd package resolve-activity --brief "$component" | tr -d '\r' | tail -n 1)"
        [[ "$component" == */* ]] || { echo "$name: FAIL no launcher Activity for $asked" >&2; exit 1; }
    fi

    mkdir -p "$out"
    log="$out/$name.log"
    adb logcat -c
    adb shell am start -S -W --ez DXC_REPORT_FRAMES true --ez DXC_FRAME_CLOCK true -n "$component" > /dev/null
    sleep "$seconds"
    adb logcat -d -s compose-rust:I > "$log"
    adb shell am force-stop "${component%%/*}"
    "$here/frame-clock-check.sh" "$name" --log "$log"
}

# The same run with a frame-phase trace, from an APK built with frame-phases on a renderer
# built with framePhases: every frame has its seven phases and a record per clock tick. The
# trace is in the application's own storage, read back with run-as.
nfr9_frame_phases_android_records_every_tick() {
    if [[ "$component" != */* ]]; then
        component="$(adb shell cmd package resolve-activity --brief "$component" | tr -d '\r' | tail -n 1)"
        [[ "$component" == */* ]] || { echo "$name: FAIL no launcher Activity for $asked" >&2; exit 1; }
    fi
    local package="${component%%/*}"
    mkdir -p "$out"
    log="$out/$name.log"
    local trace="$out/$name.trace.json"
    adb shell run-as "$package" rm -f files/frame-phases.trace.json || true
    adb logcat -c
    adb shell am start -S -W --ez DXC_REPORT_FRAMES true --ez DXC_FRAME_CLOCK true \
        --ez DXC_FRAME_PHASES_TRACE true -n "$component" > /dev/null
    sleep "$seconds"
    adb logcat -d -s compose-rust:I > "$log"
    adb shell am force-stop "$package"
    local err="$out/$name.run-as.err"
    if ! adb exec-out run-as "$package" cat files/frame-phases.trace.json > "$trace" 2> "$err" ||
        ! jq -e 'type == "array"' "$trace" > /dev/null 2>&1; then
        # What came back instead of a trace, so a run that never wrote one (a renderer built
        # without framePhases, a package that is not debuggable, a wrong path) says which.
        echo "$name: the trace read back is not a JSON array. run-as said:" >&2
        sed 's/^/  /' "$err" >&2 || true
        echo "$name: its first bytes:" >&2
        head -c 200 "$trace" | od -c | head -8 >&2 || true
        echo "$name: the application's files:" >&2
        adb shell run-as "$package" ls -la files >&2 || true
    fi
    "$here/frame-phases-check.sh" "$name" --log "$log" --trace "$trace"
}

if [[ "$name" != nfr9_* ]] || [[ "$(type -t "$name" 2>/dev/null)" != function ]]; then
    echo "android-frame-clock: '$name' is not an Android check" >&2
    exit 2
fi
"$name"
