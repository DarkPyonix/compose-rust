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

if [[ "$name" != nfr9_* ]] || [[ "$(type -t "$name" 2>/dev/null)" != function ]]; then
    echo "android-frame-clock: '$name' is not an Android check" >&2
    exit 2
fi
"$name"
