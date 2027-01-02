#!/usr/bin/env bash
# Runs a sample's simulator bundle opened on its animation that never ends (DXC_FRAME_CLOCK,
# which the owner-checks sample answers), with the renderer reporting its frame clock
# (DXC_REPORT_FRAMES) and the Host writing a frame-phase trace (DXC_FRAME_PHASES_TRACE), and
# judges the two with frame-phases-check.sh. The bundle is built with frame-phases on a
# renderer built with framePhases.
#
# A simulator application runs as a process of this machine, so the trace is written straight
# into the output directory.
#
# Usage: ios-frame-phases.sh <check> <app bundle> <output directory>
set -euo pipefail

if [[ $# -ne 3 ]]; then
    echo "usage: $0 <check> <app bundle> <output directory>" >&2
    exit 2
fi
name="$1"
app="$2"
out="$3"
seconds="${DXC_FRAME_CLOCK_SECONDS:-6}"
here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"

[[ -d "$app" ]] || { echo "$name: FAIL no bundle at $app" >&2; exit 1; }
mkdir -p "$out"
out="$(cd "$out" && pwd)"
log="$out/$name.log"
trace="$out/$name.trace.json"
rm -f -- "${trace:?}"

bundle_id="$(/usr/libexec/PlistBuddy -c 'Print CFBundleIdentifier' "$app/Info.plist")"
# The first available iPhone, booted if it is not.
device="$(xcrun simctl list devices available | sed -n 's/^ *iPhone[^(]*(\([0-9A-F-]\{36\}\)).*/\1/p' | head -1)"
[[ -n "$device" ]] || { echo "$name: FAIL no iPhone simulator is available" >&2; exit 1; }
xcrun simctl boot "$device" 2>/dev/null || true
xcrun simctl bootstatus "$device" -b > /dev/null
xcrun simctl uninstall "$device" "$bundle_id" > /dev/null 2>&1 || true
xcrun simctl install "$device" "$app"

# simctl passes anything prefixed SIMCTL_CHILD_ through to the application.
SIMCTL_CHILD_DXC_FRAME_CLOCK=1 SIMCTL_CHILD_DXC_REPORT_FRAMES=1 SIMCTL_CHILD_DXC_FRAME_PHASES_TRACE="$trace" \
    xcrun simctl launch --console-pty --terminate-running-process "$device" "$bundle_id" > "$log" 2>&1 &
launch=$!
sleep $((seconds + 4))
xcrun simctl terminate "$device" "$bundle_id" > /dev/null 2>&1 || true
sleep 2
kill "$launch" 2>/dev/null || true
wait "$launch" 2>/dev/null || true

"$here/frame-phases-check.sh" "$name" --log "$log" --trace "$trace"
