#!/usr/bin/env bash
# Usage: renderer/ios/webview/simulator/run-probe.sh [simulator udid]
#
# Runs the iOS webview cases on a simulator: boots it to the end, installs the probe app,
# starts it and reads its verdict. "webview probe: ok" passes; "webview probe: N failed", an
# app that ends with no verdict, or no verdict in 600 s, fails. What the app prints is printed.
# With no simulator named it takes an iPhone of the newest iOS installed.
#
# The cases run in an application because WebKit loads a page in a process of its own, which
# the system keeps running for an application in the foreground. A bare test executable is not
# one, and the first pages it opened loaded late or never. The simulator is booted to the end
# first for the same process, which starts minutes late on a simulator still booting.
#
# Build the app first, from this folder, with the renderer's sources copied in:
#   ../../../scripts/probe-sources.sh ios-webview
#   ../../../kotlin build -p iosSimulatorArm64
# with the fork's window modules in mavenLocal (renderer/scripts/publish-window-mobile.sh).
set -euo pipefail

here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
limit="${WEBVIEW_PROBE_SECONDS:-600}"

app="$(find "$here/build" -type d -name '*.app' -path '*iphonesimulator*' 2>/dev/null | head -1 || true)"
[[ -n "$app" ]] || { echo "run-probe.sh: no probe app; build the probe first" >&2; exit 1; }
bundle="$(/usr/libexec/PlistBuddy -c 'Print CFBundleIdentifier' "$app/Info.plist")"
name="$(basename "$app" .app)"

# The first iPhone listed under the last iOS heading that has one; simctl lists the oldest first.
newest_iphone() {
    xcrun simctl list devices available | awk '
        /^-- / { ios = /^-- iOS /; first = 1; next }
        ios && first && /^ +iPhone / && match($0, /\([0-9A-F-]+\) \(/) {
            found = substr($0, RSTART + 1, RLENGTH - 4); first = 0
        }
        END { print found }'
}
device="${1:-$(newest_iphone)}"
[[ -n "$device" ]] || { echo "run-probe.sh: no iPhone simulator is installed" >&2; exit 1; }

echo "== booting $device"
xcrun simctl boot "$device" 2>/dev/null || true
xcrun simctl bootstatus "$device" -b
xcrun simctl install "$device" "$app"

log="$here/build/webview-probe.log"
: > "$log"
started="$here/build/webview-probe.started"
touch "$started"
echo "== $bundle on $device"
xcrun simctl launch --console-pty --terminate-running-process "$device" "$bundle" > "$log" 2>&1 &
launch=$!
for _ in $(seq 1 "$limit"); do
    kill -0 "$launch" 2>/dev/null || break
    sleep 1
done
if kill -0 "$launch" 2>/dev/null; then
    echo "run-probe.sh: the probe did not end in $limit s" >&2
    xcrun simctl terminate "$device" "$bundle" >/dev/null 2>&1 || true
    kill "$launch" 2>/dev/null || true
fi
wait "$launch" 2>/dev/null || true

# The console is a terminal, whose lines end in a carriage return as well.
lines="$(tr -d '\r' < "$log")"
echo "$lines"
if grep -qE '^webview probe: ok$' <<<"$lines"; then exit 0; fi

if ! grep -qE '^webview probe: [0-9]+ failed$' <<<"$lines"; then
    echo "run-probe.sh: the probe ended with no verdict" >&2
fi
# What the system said of the app and of WebKit's processes, and the report of a crash.
xcrun simctl spawn "$device" log show --last 10m --style compact \
    --predicate "process == \"$name\" OR process BEGINSWITH \"com.apple.WebKit\" OR (process == \"runningboardd\" AND eventMessage CONTAINS \"WebKit\")" 2>/dev/null |
    grep -iE 'error|fault|terminat|crash|suspend|assertion|jetsam' | tail -200 >&2 || true
find "$HOME/Library/Logs/DiagnosticReports" -name "$name*.ips" -newer "$started" 2>/dev/null |
    while IFS= read -r report; do
        echo "== $report" >&2
        head -c 40000 "$report" >&2
        echo >&2
    done || true
exit 1
