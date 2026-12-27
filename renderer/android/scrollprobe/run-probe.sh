#!/usr/bin/env bash
# Usage: renderer/android/scrollprobe/run-probe.sh [apk]
#
# Runs the Android renderer's device cases on the device or emulator adb sees: installs the
# probe app, then for each case set starts its activity and waits for its verdict in logcat.
# The sets are the scrolling cases ("scroll probe:", DxcScrollProbe) and the picture format
# cases ("image probe:", DxcImageProbe) and the platform view slot ("nativeview probe:",
# DxcNativeViewProbe). "<set> probe: ok" passes a set; "<set> probe: N
# failed", or no verdict in 180 s, fails it. Every probe line is printed, and the script
# fails if any set failed. PROBE_SETS="image" runs only the named sets.
#
# PROBE_SETS="nativeviewcost" measures what native views cost a frame ("nativeviewcost probe:",
# DxcNativeViewCost). It takes about two minutes and is not in the usual sets: it records a
# number, which means something only on a device that is doing nothing else.
#
# Build the app first, from this folder, with the renderer's sources linked in:
#   ../../scripts/probe-sources.sh android-scroll
#   ../../kotlin build
set -euo pipefail

here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
apk="${1:-$(find "$here/build" -name '*.apk' ! -name '*unsigned*' 2>/dev/null | head -1)}"
[[ -n "$apk" && -f "$apk" ]] || { echo "run-probe.sh: no probe APK; build the probe first" >&2; exit 1; }
package=dev.darkpyonix.composerust.scrollprobe

adb install -r "$apk" >/dev/null

# <set> <activity> <logcat tag>
run_set() {
    local set="$1" activity="$2" tag="$3" lines=""
    adb shell am force-stop "$package"
    adb logcat -c
    adb shell am start -n "$package/dev.darkpyonix.composerust.android.$activity" >/dev/null
    for _ in $(seq 1 180); do
        lines="$(adb logcat -d -s "$tag:I" | grep "$set probe:" || true)"
        if grep -qE "$set probe: (ok|[0-9]+ failed)\$" <<<"$lines"; then
            echo "$lines"
            grep -qE "$set probe: ok\$" <<<"$lines"
            return
        fi
        sleep 1
    done
    echo "$lines"
    echo "run-probe.sh: no verdict from the $set cases in 180 s" >&2
    adb logcat -d | tail -200 >&2
    return 1
}

failed=0
for set in ${PROBE_SETS:-scroll image nativeview}; do
    case "$set" in
        scroll) run_set scroll ScrollProbeActivity DxcScrollProbe || failed=1 ;;
        image) run_set image ImageProbeActivity DxcImageProbe || failed=1 ;;
        nativeview) run_set nativeview NativeViewProbeActivity DxcNativeViewProbe || failed=1 ;;
        nativeviewcost) run_set nativeviewcost NativeViewCostActivity DxcNativeViewCost || failed=1 ;;
        *) echo "run-probe.sh: no case set '$set'" >&2; failed=1 ;;
    esac
done
exit $failed
