#!/usr/bin/env bash
# Usage: renderer/android/scrollprobe/run-probe.sh [apk]
#
# Runs the Android renderer's scrolling cases on the device or emulator adb sees: installs the
# probe app, starts it and waits for its verdict in logcat. "scroll probe: ok" passes;
# "scroll probe: N failed", or no verdict in 180 s, fails. Every "scroll probe:" line is
# printed.
#
# Build the app first, from this folder:
#   ../../kotlin build
set -euo pipefail

here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
apk="${1:-$(find "$here/build" -name '*.apk' ! -name '*unsigned*' 2>/dev/null | head -1)}"
[[ -n "$apk" && -f "$apk" ]] || { echo "run-probe.sh: no probe APK; build the probe first" >&2; exit 1; }
package=dev.darkpyonix.composerust.scrollprobe
activity=dev.darkpyonix.composerust.android.ScrollProbeActivity

adb install -r "$apk" >/dev/null
adb shell am force-stop "$package"
adb logcat -c
adb shell am start -n "$package/$activity" >/dev/null

lines=""
for _ in $(seq 1 180); do
    lines="$(adb logcat -d -s DxcScrollProbe:I | grep 'scroll probe:' || true)"
    if grep -qE 'scroll probe: (ok|[0-9]+ failed)$' <<<"$lines"; then
        echo "$lines"
        grep -qE 'scroll probe: ok$' <<<"$lines"
        exit
    fi
    sleep 1
done
echo "$lines"
echo "run-probe.sh: no verdict from the scroll cases in 180 s" >&2
adb logcat -d | tail -200 >&2
exit 1
