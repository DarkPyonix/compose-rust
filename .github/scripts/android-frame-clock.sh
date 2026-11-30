#!/usr/bin/env bash
# Runs an installed Android application, opened on its animation that never ends
# (the boolean extra DXC_FRAME_CLOCK, which the owner-checks sample answers), on the connected device or
# emulator, with the renderer reporting its Host frames against Choreographer's vsync ticks,
# and judges the two with frame-clock-check.sh: 0.95 * D <= H <= D.
#
# The renderer reports only when the Activity is started with the boolean extra
# DXC_REPORT_FRAMES, and logs each line under the tag compose-rust.
#
# Usage: android-frame-clock.sh <package>/<activity> <output directory>
set -euo pipefail

if [[ $# -ne 2 ]]; then
    echo "usage: $0 <package>/<activity> <output directory>" >&2
    exit 2
fi

component="$1"
out="$2"
name=nfr9_one_frame_clock_per_window_android_host_frames_equal_choreographer_ticks
seconds="${DXC_FRAME_CLOCK_SECONDS:-6}"
here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"

mkdir -p "$out"
log="$out/$name.log"
adb logcat -c
adb shell am start -S -W --ez DXC_REPORT_FRAMES true --ez DXC_FRAME_CLOCK true -n "$component" > /dev/null
sleep "$seconds"
adb logcat -d -s compose-rust:I > "$log"
adb shell am force-stop "${component%%/*}"
"$here/frame-clock-check.sh" --log "$log" 1 "$name"
