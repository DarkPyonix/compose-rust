#!/usr/bin/env bash
# Usage: ./scripts/fr48-android-device-check.sh [path/to/owner-checks.apk]
#
# The registered fonts check on an Android phone, made by a person with the phone on adb.
# This is a device check, not a CI job: no runner has the phone, and two of the three things
# it checks are read off a screenshot by eye.
#
# Android reads font files through its own loader, not through Skia, so the font tests the
# other renderers run in CI say nothing about it. The phone the check was agreed on is a
# Galaxy Z Flip 4 (SM-F721N); another phone is allowed and named in what is recorded.
#
# What it does:
#   1. installs the Owner checks APK (built by ./scripts/build-sample-apks.sh, which leaves
#      it at target/sample-apks/owner-checks-android-arm64-v8a.apk) and starts it with an
#      empty log;
#   2. waits while you press "Registered fonts" in the list, then takes a screenshot;
#   3. reads the log: one protocol error for the bytes that are not a font, one for the WOFF
#      bytes, no FATAL EXCEPTION, and the application still running.
#
# Look at the screenshot for the rest, which the screen also says:
#   - the first line is one solid block one and a half times as wide as it is tall (the icon
#     font's private use glyph, not an empty box);
#   - the second line (weight 300) is a block as wide as it is tall, and the third (weight 700)
#     is 1.8 times as wide as it is tall (the variable font's `wght` axis, set per weight).
#
# Everything it writes goes to .scratch/fr48-android-device-check/<time>/ in this checkout,
# and it prints the line to record under the requirement's platform criterion.
set -euo pipefail

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
package=dev.darkpyonix.composerust.samples.ownerchecks
apk="${1:-$repo_root/target/sample-apks/owner-checks-android-arm64-v8a.apk}"

fail() {
    echo "FAIL - $*" >&2
    exit 1
}

command -v adb >/dev/null || fail "adb is not on PATH; it comes with the Android SDK platform tools"
[[ -f "$apk" ]] || fail "no APK at $apk. Build it with ./scripts/build-sample-apks.sh, or pass its path"

devices="$(adb devices | awk 'NR > 1 && $2 == "device" { print $1 }')"
[[ -n "$devices" ]] || fail "no phone on adb: connect it and accept the debugging prompt"
[[ "$(printf '%s\n' "$devices" | grep -c .)" -eq 1 ]] ||
    fail "more than one device on adb; set ANDROID_SERIAL to the phone to check"

model="$(adb shell getprop ro.product.model | tr -d '\r')"
fingerprint="$(adb shell getprop ro.build.fingerprint | tr -d '\r')"
if [[ "$model" != "SM-F721N" ]]; then
    echo "note - the check was agreed on a Galaxy Z Flip 4 (SM-F721N); this phone is $model"
fi

out="$repo_root/.scratch/fr48-android-device-check/$(date +%Y%m%d-%H%M%S)"
mkdir -p "$out"

echo "==> installing $apk"
adb install -r "$apk" >"$out/install.log"
adb shell am force-stop "$package"
adb logcat -c
echo "==> starting Owner checks"
adb shell monkey -p "$package" -c android.intent.category.LAUNCHER 1 >/dev/null

echo
echo "Press \"Registered fonts\" in the list on the phone, wait until the three lines are drawn,"
read -r -p "then press Enter here. " _

adb exec-out screencap -p >"$out/registered-fonts.png"
adb logcat -d >"$out/logcat.txt"

refused_garbage="$(grep -cE 'protocol error [0-9]+: asset [0-9]+ is not a font file' "$out/logcat.txt" || true)"
refused_woff="$(grep -cE 'protocol error [0-9]+: asset [0-9]+ is WOFF' "$out/logcat.txt" || true)"
fatal="$(grep -c 'FATAL EXCEPTION' "$out/logcat.txt" || true)"
running="$(adb shell pidof "$package" | tr -d '\r' || true)"

failures=0
report() { # ok description
    if [[ "$1" == true ]]; then echo "ok   - $2"; else echo "FAIL - $2"; failures=$((failures + 1)); fi
}
[[ "$refused_garbage" -eq 1 ]] && ok=true || ok=false
report "$ok" "one protocol error for the bytes that are not a font (found $refused_garbage)"
[[ "$refused_woff" -eq 1 ]] && ok=true || ok=false
report "$ok" "one protocol error for the WOFF bytes (found $refused_woff)"
[[ "$fatal" -eq 0 ]] && ok=true || ok=false
report "$ok" "no FATAL EXCEPTION in the log (found $fatal)"
[[ -n "$running" ]] && ok=true || ok=false
report "$ok" "Owner checks is still running"

apk_sum="$(shasum -a 256 "$apk" | awk '{ print $1 }')"
commit="$(git -C "$repo_root" rev-parse --short HEAD)"
echo
echo "Screenshot: $out/registered-fonts.png"
echo "Log:        $out/logcat.txt"
echo "Look at the screenshot: the icon block 1.5 times as wide as tall, the 300 block square,"
echo "the 700 block 1.8 times as wide as tall. All three solid, none an empty box."
echo
echo "To record under the platform criterion once the screenshot is right:"
echo "  $(date +%Y-%m-%d), $model ($fingerprint), owner-checks at $commit, APK sha256 $apk_sum"
[[ "$failures" -eq 0 ]] || exit 1
