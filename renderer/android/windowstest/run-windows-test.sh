#!/usr/bin/env bash
# Usage: renderer/android/windowstest/run-windows-test.sh <owner-checks.apk> [test.apk]
#
# Runs the several-window cases on the emulator adb sees: installs the owner-checks sample's
# windows check and the test app beside this script, and runs the test app's cases. A failed
# case, a missing case and a case that never ran all fail.
#
# The emulator is a tablet with Android 15 or later. The case that reads where a window opens
# needs free-form windows, which the system reads at boot, so it runs last, after a restart with
# them switched on. They are switched off again at the end. An emulator only: the script
# restarts the device it runs on.
#
# Build both first. The sample, for the emulator's ABI, from the repository's root:
#   dx build --package sample-owner-checks --platform android --target x86_64-linux-android \
#     --release --features windows-check
# and the test app, from this folder:
#   ../../kotlin build
set -euo pipefail

here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
sample="${1:-}"
test_apk="${2:-$(find "$here/build" -name '*.apk' ! -name '*unsigned*' 2>/dev/null | head -1)}"
fail() { echo "run-windows-test.sh: $*" >&2; exit 1; }
[[ -n "$sample" && -f "$sample" ]] || fail "no owner-checks APK at '$sample'"
[[ -n "$test_apk" && -f "$test_apk" ]] || fail "no test APK; build this folder first"
[[ "$(adb shell getprop ro.boot.qemu | tr -d '\r')" == 1 ||
    "$(adb shell getprop ro.kernel.qemu | tr -d '\r')" == 1 ]] ||
    fail "the device on adb is not an emulator, and this restarts the device"

package=dev.darkpyonix.composerust.windowstest
class="$package.WindowsDeviceTest"

# Runs the cases named and fails unless exactly that many passed.
run() {
    local cases=("$@") list="" name out
    for name in "${cases[@]}"; do list="$list${list:+,}$class#$name"; done
    out="$(adb shell am instrument -w -e class "$list" "$package/androidx.test.runner.AndroidJUnitRunner")"
    echo "$out"
    if ! grep -qE "^OK \(${#cases[@]} tests?\)" <<<"$(tr -d '\r' <<<"$out")"; then
        # The application's own lines from the whole run, and the system's when something does not
        # respond. The last lines of everything were from the cases after the one that failed.
        adb logcat -d -v threadtime 2>/dev/null |
            grep -E 'ownerchecks|Choreographer|HWUI|ANR in|[Nn]ot [Rr]esponding|ActivityTaskManager: (START|Displayed)' | tail -n 400 >&2 || true
        mkdir -p windows-test-pictures
        adb pull /data/local/tmp/windows-test/. windows-test-pictures >&2 || true
        return 1
    fi
}

restart() {
    adb reboot
    adb wait-for-device
    for _ in $(seq 1 180); do
        [[ "$(adb shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" == 1 ]] && { sleep 5; return 0; }
        sleep 1
    done
    fail "the emulator did not come back from a restart in 180 s"
}

adb install -r "$sample" >/dev/null
adb install -r "$test_apk" >/dev/null

status=0
adb shell rm -rf /data/local/tmp/windows-test
run fr53_android_second_window_is_a_second_activity \
    fr53_android_recreation_keeps_the_window \
    fr53_android_back_and_remove_close_the_activity \
    fr53_restored_window_is_matched_by_restore_key \
    fr53_android_drag_to_split_requests_a_window || status=1

trap 'adb shell settings delete global enable_freeform_support >/dev/null 2>&1 || true' EXIT
adb shell settings put global enable_freeform_support 1
restart
run fr53_android_launch_bounds_follow_position_and_size || status=1
exit "$status"
