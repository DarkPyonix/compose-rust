#!/usr/bin/env bash
# Runs owner-checks on its "Accessibility still" screen on the connected emulator with the
# test accessibility service (renderer/android/accessibility-counter/, installed beforehand)
# enabled and counting the application's accessibility events, and judges the counts with
# accessibility-update-check.sh.
#
# Usage: android-accessibility.sh <check> <package>[/<activity>] <output directory>
#
# <check> is nfr9_accessibility_android_animation_sends_nothing, or its control
# nfr9_accessibility_android_service_hears_a_label_change, which starts the screen with the
# extra DXC_ACCESSIBILITY_CONTROL so its words change once.
set -euo pipefail

if [[ $# -ne 3 ]]; then
    echo "usage: $0 <check> <package>[/<activity>] <output directory>" >&2
    exit 2
fi
name="$1"
component="$2"
out="$3"
seconds="${DXC_ACCESSIBILITY_SECONDS:-6}"
here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
service=dev.darkpyonix.composerust.accessibilitycounter/.CounterService

case "$name" in
    nfr9_accessibility_android_animation_sends_nothing) control=false ;;
    nfr9_accessibility_android_service_hears_a_label_change) control=true ;;
    *) echo "android-accessibility: '$name' is not an Android accessibility check" >&2; exit 2 ;;
esac

if [[ "$component" != */* ]]; then
    component="$(adb shell cmd package resolve-activity --brief "$component" | tr -d '\r' | tail -n 1)"
    [[ "$component" == */* ]] || { echo "$name: FAIL no launcher Activity for $2" >&2; exit 1; }
fi
package="${component%%/*}"

mkdir -p "$out"
log="$out/$name.log"
adb shell am force-stop "$package"
# The service reads which application to count when it connects, so the property comes
# first, then the service is switched off and on again to connect afresh.
adb shell setprop debug.dxc.a11y.package "$package"
adb shell settings put secure enabled_accessibility_services null
adb shell settings put secure accessibility_enabled 0
sleep 1
adb logcat -c
adb shell settings put secure enabled_accessibility_services "$service"
adb shell settings put secure accessibility_enabled 1
sleep 2
adb shell am start -S -W --ez DXC_ACCESSIBILITY_STILL true --ez DXC_ACCESSIBILITY_CONTROL "$control" \
    -n "$component" > /dev/null
sleep "$seconds"
adb logcat -d -s compose-rust-a11y:I > "$log"
adb shell am force-stop "$package"
adb shell settings put secure enabled_accessibility_services null
adb shell settings put secure accessibility_enabled 0
"$here/accessibility-update-check.sh" "$name" --log "$log"
